#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# GodViewer mod 注入入口
#
#   仓库主树 = 上游 tobbytian/GodViewer 的原始内容（不含任何本地定制）
#   本地所有定制 = mod/ 目录（files 快照 + patch + workflow）
#
# 用法（仓库根目录）：
#   bash mod/apply.sh                     # 注入（构建前必跑）
#   GV_VERSION=5.4.3.2 GV_CODE=14002 bash mod/apply.sh   # 同时写版本号
#
# 设计原则：
#   1. 能整文件覆盖的，一律用 mod/files 覆盖（不碰上游逻辑，上游改坏也只影响单个文件）；
#   2. 绝不能整文件覆盖的（app/build.gradle —— 上游版本号就写在这里），走 patch/*.py
#      的幂等锚点注入，找不到锚点只告警不失败；
#   3. 上游漂移检测：mod/files.manifest 记录覆盖过的文件在上游基线时的 sha256，
#      构建时若发现上游已改动 → 打 WARN，提示"我们的快照可能盖掉上游新代码"。
# ---------------------------------------------------------------------------
set -euo pipefail

MOD_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$MOD_DIR/.." && pwd)"
cd "$ROOT"

log()  { printf '[mod] %s\n' "$*"; }
warn() { printf '[mod][WARN] %s\n' "$*" >&2; }

# --- 0. 上游漂移检测（只在主树仍为上游版本时有意义：CI 每次 checkout 都是干净的） ---
if [ -f "$MOD_DIR/files.manifest" ]; then
  drift=0
  while read -r hash path; do
    [ -n "${hash:-}" ] || continue
    [ -f "$path" ] || continue
    cur="$(sha256sum "$path" | cut -d' ' -f1)"
    # 已经是我们快照的内容 = 本次已注入过，不算漂移
    if [ "$cur" != "$hash" ] && ! cmp -s "$MOD_DIR/files/$path" "$path"; then
      warn "upstream drifted: $path  （我们的快照会覆盖上游的这次改动，请人工核对）"
      drift=$((drift + 1))
    fi
  done < "$MOD_DIR/files.manifest"
  [ "$drift" -eq 0 ] && log "upstream baseline clean ($(wc -l < "$MOD_DIR/files.manifest") files)"
fi

# --- 1. 覆盖 mod/files 到仓库同名路径 ---
count=0
while IFS= read -r -d '' f; do
  rel="${f#"$MOD_DIR/files/"}"
  mkdir -p "$(dirname "$rel")"
  cp "$f" "$rel"
  count=$((count + 1))
done < <(find "$MOD_DIR/files" -type f -print0)
log "overlaid $count files from mod/files"

# --- 1.5 删除清单（主树保持上游原样，只在构建时移除冲突资源） ---
if [ -f "$MOD_DIR/delete.list" ]; then
  while IFS= read -r line; do
    case "$line" in ''|'#'*) continue;; esac
    if [ -e "$line" ]; then rm -f "$line" && log "removed $line"; fi
  done < "$MOD_DIR/delete.list"
fi

# --- 2. 安装 workflow 与 Maven 镜像 init script ---
mkdir -p .github/workflows
cp "$MOD_DIR/workflows/ci.yml" .github/workflows/ci.yml
cp "$MOD_DIR/ci-mirrors.gradle" .github/ci-mirrors.gradle
log "installed .github/workflows/ci.yml + .github/ci-mirrors.gradle"

# --- 3. patch app/build.gradle（版本号显示 / versionCode 覆盖） ---
if [ -f app/build.gradle ]; then
  python3 "$MOD_DIR/patch/patch_build_gradle.py" app/build.gradle
else
  warn "app/build.gradle not found"
fi

# --- 4. 版本号（CI 通过环境变量传入） ---
if [ -n "${GV_VERSION:-}" ]; then
  python3 "$MOD_DIR/patch/set_version.py" app/build.gradle "$GV_VERSION" "${GV_CODE:-}"
fi

log "done"
