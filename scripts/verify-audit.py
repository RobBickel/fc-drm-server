#!/usr/bin/env python3
"""Verify the audit log hash chain (mirrors AuditLog.verify). Exit 1 on any edited, reordered or deleted record."""
import hashlib, json, sys
import glob, os
def files(base):
    if os.path.exists(base): return [base]
    stem = base[:-6] if base.endswith(".jsonl") else base
    return sorted(glob.glob(stem + ".p*.jsonl"), key=lambda f: int(f.rsplit(".p", 1)[1].split(".")[0]))
total = 0
for path in files(sys.argv[1]):
  prev = "0" * 64
  n = 0
  for line in open(path):
    if not line.strip(): continue
    r = json.loads(line); h = r["hash"]; r["hash"] = ""
    # Kotlin encodes fields in declaration order with compact separators; json.dumps keeps insertion order.
    if r["prevHash"] != prev or hashlib.sha256(json.dumps(r, separators=(",", ":"), ensure_ascii=False).encode()).hexdigest() != h:
        print(f"FAIL: {os.path.basename(path)}: chain broken at record {n + 1}"); sys.exit(1)
    prev, n = h, n + 1
  total += n
if total == 0 and not files(sys.argv[1]): print("FAIL: no audit files"); sys.exit(1)
print(f"OK: {total} records in {len(files(sys.argv[1]))} chain(s), all intact")
