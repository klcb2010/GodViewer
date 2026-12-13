#!/usr/bin/env python3
"""把 CI 算好的版本号写进 app/build.gradle。

用法：set_version.py <build.gradle> <versionName> [versionCode]

只改这两行，不碰其它内容：
    def RELEASE_VERSION_CODE = 14
    def RELEASE_VERSION_NAME = "5.4.3"
"""
import re
import sys


def main(path, name, code=None):
    with open(path, encoding="utf-8") as f:
        text = f.read()

    new = re.sub(
        r"^def RELEASE_VERSION_NAME = .*$",
        'def RELEASE_VERSION_NAME = "{}"'.format(name),
        text,
        count=1,
        flags=re.M,
    )
    if new == text:
        print("[mod][WARN] RELEASE_VERSION_NAME anchor not found", file=sys.stderr)
    text = new

    if code:
        new = re.sub(
            r"^def RELEASE_VERSION_CODE = .*$",
            "def RELEASE_VERSION_CODE = {}".format(code),
            text,
            count=1,
            flags=re.M,
        )
        if new == text:
            print("[mod][WARN] RELEASE_VERSION_CODE anchor not found", file=sys.stderr)
        text = new

    with open(path, "w", encoding="utf-8") as f:
        f.write(text)
    print("[mod] version -> {} (code {})".format(name, code or "unchanged"))


if __name__ == "__main__":
    if len(sys.argv) < 3:
        raise SystemExit("usage: set_version.py <build.gradle> <versionName> [versionCode]")
    main(sys.argv[1], sys.argv[2], sys.argv[3] if len(sys.argv) > 3 else None)
