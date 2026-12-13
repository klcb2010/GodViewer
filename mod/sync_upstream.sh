#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# 定时同步上游 tobbytian/GodViewer
#
# 保护清单（上游对它们的改动一律丢弃，永远以本仓库为准）：
#   README.md / README.en.md / mod/ / .github/
#
# 之所以能干净合并：仓库主树 = 上游原样，本地定制全部在 mod/ 里（构建时才注入）。
# ---------------------------------------------------------------------------
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

UPSTREAM_URL="${UPSTREAM_URL:-https://github.com/tobbytian/GodViewer.git}"
TARGET_BRANCH="${TARGET_BRANCH:-main}"
PROTECT=(README.md README.en.md mod .github)

out() { if [ -n "${GITHUB_OUTPUT:-}" ]; then echo "$*" >> "$GITHUB_OUTPUT"; fi; }

git config user.name  "GodViewer CI"
git config user.email "ci@users.noreply.github.com"

# CI 里保证在目标分支上（schedule/dispatch 可能是 detached HEAD）
if [ "$(git rev-parse --abbrev-ref HEAD)" != "$TARGET_BRANCH" ]; then
  git checkout -B "$TARGET_BRANCH"
fi

KEEP="$(mktemp -d)"
for p in "${PROTECT[@]}"; do
  if [ -e "$p" ]; then cp -a "$p" "$KEEP/"; fi
done

git remote remove upstream >/dev/null 2>&1 || true
git remote add upstream "$UPSTREAM_URL"
git fetch --quiet upstream "$TARGET_BRANCH" || {
  echo "[mod][WARN] fetch upstream failed, skip sync"; out "synced=false"; rm -rf "$KEEP"; exit 0;
}

UP_SHA="$(git rev-parse "upstream/$TARGET_BRANCH")"
if git merge-base --is-ancestor "$UP_SHA" HEAD; then
  echo "[mod] upstream already merged (${UP_SHA:0:8}), nothing to do"
  out "synced=false"
  rm -rf "$KEEP"
  exit 0
fi

echo "[mod] new upstream commit ${UP_SHA:0:8}, merging…"
set +e
git merge --no-edit -X ours "upstream/$TARGET_BRANCH"
RC=$?
set -e
if [ $RC -ne 0 ]; then
  echo "[mod][WARN] merge conflict -> keep ours"
  git checkout --ours -- . 2>/dev/null || true
  git add -A
  git commit -m "chore: merge upstream ${UP_SHA:0:8} (keep ours) [skip ci]" || true
fi

# 上游对保护路径的改动一律丢弃
for p in "${PROTECT[@]}"; do
  if [ -e "$KEEP/$p" ]; then rm -rf "$p"; cp -a "$KEEP/$p" "$p"; fi
done
rm -rf "$KEEP"

git add -A
if git diff --cached --quiet; then
  echo "[mod] upstream changes were all inside protected paths, nothing to commit"
  out "synced=false"
else
  git commit -m "chore: sync upstream ${UP_SHA:0:8} [skip ci]"
  out "synced=true"
fi
echo "[mod] head=$(git rev-parse --short HEAD)"
