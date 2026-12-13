#!/usr/bin/env python3
"""给 app/build.gradle 打「版本号显示」补丁（幂等 + 多候选锚点）。

为什么不用整文件覆盖：RELEASE_VERSION_NAME / RELEASE_VERSION_CODE 就写在这个文件里，
上游每发一版都会改它，整文件覆盖会把上游的版本号一起吃掉。

改的三处（都在 debug 相关配置里，目标是让 CI 出的 debug APK 显示
`5.4.3.1` 这样的四级版本号，而不是内部自增数字）：

  output.versionCodeOverride = debugVersionCode        -> RELEASE_VERSION_CODE
  output.versionNameOverride  = String.valueOf(...)    -> RELEASE_VERSION_NAME
  buildConfigField("String","VERSION_NAME","\"...\"")  -> "\"${RELEASE_VERSION_NAME}\""

任何一处锚点找不到都只打 WARNING，不中断构建。
"""
import re
import sys

WARN = []


def find_one(text, patterns):
    """返回 (match, pattern) —— 多个候选 pattern 命中同一行时按 span 去重。"""
    hits = []
    seen = set()
    for pat in patterns:
        for m in re.finditer(pat, text, re.M):
            key = (m.start(), m.end())
            if key in seen:
                continue
            seen.add(key)
            hits.append((m, pat))
    if len(hits) == 1:
        return hits[0]
    if not hits:
        return None
    WARN.append("ambiguous anchor ({} distinct hits): {}".format(len(hits), patterns[0]))
    return hits[0]


def patch_line(text, patterns, repl, desc, marker=""):
    hit = find_one(text, patterns)
    if hit is None:
        if marker and marker in text:
            return text  # 已打过（锚点当然找不到了）
        WARN.append("anchor not found: " + desc)
        return text
    m = hit[0]
    if m.group(0).strip() == repl.strip():
        return text  # 已打过
    return text[:m.start()] + repl + text[m.end():]


def main(path):
    with open(path, encoding="utf-8") as f:
        text = f.read()
    orig = text

    text = patch_line(
        text,
        [r"^\s*output\.versionCodeOverride\s*=\s*debugVersionCode\s*$"],
        "                output.versionCodeOverride = RELEASE_VERSION_CODE",
        "versionCodeOverride",
        "output.versionCodeOverride = RELEASE_VERSION_CODE",
    )
    text = patch_line(
        text,
        [r"^\s*output\.versionNameOverride\s*=\s*String\.valueOf\(debugVersionCode\)\s*$",
         r"^\s*output\.versionNameOverride\s*=\s*String\.valueOf\([A-Za-z_.]+\)\s*$"],
        "                output.versionNameOverride = RELEASE_VERSION_NAME",
        "versionNameOverride",
        "output.versionNameOverride = RELEASE_VERSION_NAME",
    )
    text = patch_line(
        text,
        [r'^\s*buildConfigField\("String",\s*"VERSION_NAME",\s*"\\"\$\{debugVersionCode\}\\""\)\s*$'],
        '            buildConfigField("String", "VERSION_NAME", "\\"${RELEASE_VERSION_NAME}\\"")',
        "buildConfigField VERSION_NAME",
        '"VERSION_NAME", "\\"${RELEASE_VERSION_NAME}',
    )

    if text != orig:
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)
        print("[mod] patched app/build.gradle")
    else:
        print("[mod] app/build.gradle already patched (or nothing to do)")
    for w in WARN:
        print("[mod][WARN] " + w, file=sys.stderr)


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "app/build.gradle")
