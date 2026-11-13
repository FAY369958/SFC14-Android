import re, zipfile
from pathlib import Path

archive = Path("sfc14_source.zip")
if not archive.is_file():
    raise SystemExit("sfc14_source.zip missing")
with zipfile.ZipFile(archive) as z:
    candidates = [n for n in z.namelist() if n.endswith(("SportteryAdapter.kt", "RemoteOddsFeed.kt"))]
    if not candidates:
        raise SystemExit("No legacy network adapter found in source archive")
    for name in candidates:
        raw = z.read(name)
        text = raw.decode("utf-8", errors="replace")
        print("\\n===== LEGACY SOURCE: " + name + " =====")
        # Print bounded source for comparing URL, headers, and parsing.
        print(text[:24000])
