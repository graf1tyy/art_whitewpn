#!/usr/bin/env python3
"""Download the feeds declared in ArtCore.SOURCES into APK assets."""
import re
import sys
from pathlib import Path
from urllib.request import Request, urlopen


IGARECK_RE = re.compile(r'igareck\("([\w-]+)", "([^"]+)"\)')
ZIENG_RE = re.compile(r'zieng\("([\w-]+)", "([^"]+)"\)')
SOURCE_RE = re.compile(
    r'Source\(\s*"([\w-]+)"\s*,\s*\d+\s*,\s*'
    r'github\(\s*"([^"]+)"\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"\s*\)\s*\)',
    re.DOTALL,
)


def extract_sources(core: str) -> list[tuple[str, str, str]]:
    """Return (source_id, owner/repository, path), regardless of numeric tier."""
    sources = [
        (source_id, "igareck/vpn-configs-for-russia", path)
        for source_id, path in IGARECK_RE.findall(core)
    ]
    sources.extend(
        (source_id, "zieng2/wl", path)
        for source_id, path in ZIENG_RE.findall(core)
    )
    sources.extend(
        (source_id, f"{owner}/{repository}", path)
        for source_id, owner, repository, path in SOURCE_RE.findall(core)
    )
    return sources


def main() -> None:
    if len(sys.argv) != 3:
        raise SystemExit("usage: fetch-seed.py <ArtCore.kt> <output-directory>")
    core = Path(sys.argv[1]).read_text(encoding="utf-8")
    out = Path(sys.argv[2])
    out.mkdir(parents=True, exist_ok=True)

    sources = extract_sources(core)
    total = 0
    for name, repo, path in sources:
        try:
            request = Request(
                f"https://raw.githubusercontent.com/{repo}/main/{path}",
                headers={"User-Agent": "ART-build"},
            )
            with urlopen(request, timeout=30) as response:
                body = response.read(4 * 1024 * 1024)
        except OSError as error:
            print(f"warning: {name}: {error}")
            continue
        (out / f"{name}.txt").write_bytes(body)
        total += body.count(b"://")
        print(f"{name}: {len(body)} bytes")

    if len(sources) < 8 or total < 50:
        raise SystemExit(f"Server list snapshot is too small: {len(sources)} sources, {total} links")


if __name__ == "__main__":
    main()
