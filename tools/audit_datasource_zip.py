#!/usr/bin/env python3
"""Inspect the user-supplied SFC14 datasource archive without trusting its contents."""
import csv
import json
import zipfile
from pathlib import Path

archive = Path("sfc14_datasources.zip")
out = Path("build/datasource-audit")
out.mkdir(parents=True, exist_ok=True)
lines = [f"archive_bytes={archive.stat().st_size}"]
with zipfile.ZipFile(archive) as z:
    names = [n for n in z.namelist() if not n.endswith("/")]
    lines.append(f"file_count={len(names)}")
    for name in names:
        info = z.getinfo(name)
        lines.append(f"FILE {name} bytes={info.file_size}")
        if name.endswith(".json"):
            try:
                obj = json.loads(z.read(name))
                if isinstance(obj, dict):
                    lines.append("  root_keys=" + ",".join(list(obj.keys())[:40]))
                    value = obj.get("value")
                    if isinstance(value, dict):
                        lines.append("  value_keys=" + ",".join(list(value.keys())[:40]))
                        for k, v in value.items():
                            if isinstance(v, list) and v:
                                lines.append(f"  value.{k}_count={len(v)} first_keys=" + ",".join(list(v[0].keys())[:30]) if isinstance(v[0], dict) else f"  value.{k}_count={len(v)} first_type={type(v[0]).__name__}")
                elif isinstance(obj, list):
                    lines.append(f"  array_count={len(obj)} first_type={type(obj[0]).__name__ if obj else 'empty'}")
            except Exception as e:
                lines.append(f"  JSON_PARSE_ERROR={e}")
        elif name.endswith(".jsonl"):
            with z.open(name) as f:
                first = f.readline().decode("utf-8-sig", "replace").strip()
            if first:
                try:
                    row = json.loads(first)
                    lines.append("  jsonl_first_keys=" + ",".join(list(row.keys())[:50]) if isinstance(row, dict) else f"  jsonl_first_type={type(row).__name__}")
                    lines.append("  jsonl_first_sample=" + json.dumps(row, ensure_ascii=False)[:1200])
                except Exception as e:
                    lines.append(f"  JSONL_PARSE_ERROR={e}")
        elif name.endswith(".csv"):
            with z.open(name) as f:
                sample = f.read(8192).decode("utf-8-sig", "replace").splitlines()
            if sample:
                try:
                    rows = list(csv.reader(sample[:3]))
                    lines.append("  csv_header=" + "|".join(rows[0]))
                    if len(rows) > 1:
                        lines.append("  csv_sample=" + "|".join(rows[1])[:600])
                except Exception as e:
                    lines.append(f"  CSV_PARSE_ERROR={e}")
report = "\n".join(lines) + "\n"
(out / "report.txt").write_text(report, encoding="utf-8")
print(report)
