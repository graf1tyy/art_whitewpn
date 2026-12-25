#!/usr/bin/env python3
"""Download the feeds declared in ArtCore.SOURCES into APK assets."""
import re
import sys
from pathlib import Path
from urllib.request import Request, urlopen

core, out = Path(sys.argv[1]).read_text(encoding="utf-8"), Path(sys.argv[2])
out.mkdir(parents=True, exist_ok=True)

sources = [(i, "igareck/vpn-configs-for-russia", f) for i, f in re.findall(r'igareck\("([\w-]+)", "([^"]+)"\)', core)]
sources += [(i, "zieng2/wl", f) for i, f in re.findall(r'zieng\("([\w-]+)", "([^"]+)"\)', core)]
sources += [(i, f"{o}/{r}", f) for i, o, r, f in
            re.findall(r'Source\("([\w-]+)", [01], github\("([^"]+)", "([^"]+)", "([^"]+)"\)\)', core)]

total = 0
for name, repo, path in sources:
    try:
        request = Request(f"https://raw.githubusercontent.com/{repo}/main/{path}", headers={"User-Agent": "ART-build"})
        body = urlopen(request, timeout=30).read(4 * 1024 * 1024)
    except OSError as error:
        print(f"warning: {name}: {error}")
        continue
    (out / f"{name}.txt").write_bytes(body)
    total += body.count(b"://")
    print(f"{name}: {len(body)} bytes")

if len(sources) < 9 or total < 50:
    raise SystemExit(f"Server list snapshot is too small: {len(sources)} sources, {total} links")
