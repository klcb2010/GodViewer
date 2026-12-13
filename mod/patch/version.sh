#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# 版本号规则（在 apply.sh 之后执行，读的是上游那些常量）
#
#   上游 RELEASE_VERSION_NAME = "5.4.3"
#     第一次本地构建  -> 5.4.3.1   code = 14001
#     第二次本地构建  -> 5.4.3.2   code = 14002
#   上游升到 "5.4.4"
#     下一次构建      -> 5.4.4.1   code = 14001   （小数点重新从 1 开始）
#
# 实现：不加任何本地状态文件，直接用 git tag `v<上游版本>.<序号>` 作为唯一真值，
# 所以 CI 全新 checkout / 重跑 / 换机器都能算出同一个"下一个版本"。
# ---------------------------------------------------------------------------
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."

BUILD_GRADLE="app/build.gradle"
[ -f "$BUILD_GRADLE" ] || { echo "[mod][ERR] $BUILD_GRADLE not found" >&2; exit 1; }

UP_NAME="$(sed -n 's/^def RELEASE_VERSION_NAME = "\(.*\)"[[:space:]]*$/\1/p' "$BUILD_GRADLE" | head -1)"
UP_CODE="$(sed -n 's/^def RELEASE_VERSION_CODE = \([0-9][0-9]*\)[[:space:]]*$/\1/p' "$BUILD_GRADLE" | head -1)"
[ -n "$UP_NAME" ] || { echo "[mod][ERR] cannot parse RELEASE_VERSION_NAME" >&2; exit 1; }
[ -n "$UP_CODE" ] || UP_CODE=1

git fetch --tags --quiet 2>/dev/null || true

LAST="$(git tag -l "v${UP_NAME}.*" 2>/dev/null | sed "s|^v${UP_NAME}\.||" | grep -E '^[0-9]+$' | sort -n | tail -1 || true)"
NEXT=$(( ${LAST:-0} + 1 ))
VERSION="${UP_NAME}.${NEXT}"
VCODE=$(( UP_CODE * 1000 + NEXT ))

echo "[mod] upstream=${UP_NAME} (code ${UP_CODE})"
echo "[mod] local build #${NEXT} -> version ${VERSION} (code ${VCODE})"

if [ -n "${GITHUB_OUTPUT:-}" ]; then
  {
    echo "version=${VERSION}"
    echo "code=${VCODE}"
    echo "upstream=${UP_NAME}"
    echo "serial=${NEXT}"
  } >> "$GITHUB_OUTPUT"
fi
