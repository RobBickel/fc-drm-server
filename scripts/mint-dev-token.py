#!/usr/bin/env python3
"""Mint an HS256 entitlement token with the DEV secret. For local/CI testing only; production tokens come from the entitlement service."""
import base64, hashlib, hmac, json, sys, time
secret = (sys.argv[5] if len(sys.argv) > 5 else "dev-only-secret-change-me-0123456789abcdef").encode()
sub, tid, sid, ttl = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4])
b64 = lambda b: base64.urlsafe_b64encode(b).rstrip(b"=").decode()
h = b64(json.dumps({"alg": "HS256", "typ": "JWT"}, separators=(",", ":")).encode())
p = b64(json.dumps({"sub": sub, "dev": "dev-cli", "tid": tid, "sid": sid, "exp": int(time.time()) + ttl, "ter": "US"}, separators=(",", ":")).encode())
print(f"{h}.{p}.{b64(hmac.new(secret, f'{h}.{p}'.encode(), hashlib.sha256).digest())}")
