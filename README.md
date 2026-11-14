# fc-drm-server

DRM license service for fire_channel. It implements `fc-contracts/openapi/drm.yaml` and follows `docs/architecture.md` §3 in the hub.

**Today:** ClearKey (W3C EME JSON) license issuance with:
- HS256 entitlement tokens
- Per-title entitlement checks
- A security-level tier policy: software DRM gets SD keys only by default
- Concurrent-stream limits via 10-minute leases with renewal
- A hash-chained, append-only audit log of every decision
- A consumption ledger for view proof and royalties: clients report played seconds on renew and release, the server credits min(claimed, witnessed), and `./gradlew consumptionReport` produces per-title, per-territory credited hours, views and demand

**Not yet:** Widevine, PlayReady and FairPlay. They need provider credentials, and they'll slot in as more `/v1/license/{system}` routes sharing the same entitlement, policy, lease and audit code.

```sh
DRM_ENV=dev ./gradlew run                    # http://localhost:8090, dev secret + fixtures/test-keys.json
sh scripts/package-fixture.sh                # CENC-encrypted DASH of the fixture clip
bash scripts/e2e-decrypt.sh                  # decrypts with a server-issued key, checks every frame
npx newman run postman/fc-drm-server.postman_collection.json
k6 run load/license.js                       # PROFILE=smoke|stress|spike|soak|rate
python3 scripts/verify-audit.py drm.audit.jsonl
```

| Env var | Default | Notes |
|---|---|---|
| `DRM_TOKEN_SECRET` | dev secret only when `DRM_ENV=dev` | ≥ 32 bytes; required otherwise |
| `DRM_KEYS_FILE` | `fixtures/test-keys.json` in dev | Production: replaced by a KMS-backed store |
| `DRM_SOFTWARE_MAX_TIER` | `SD` | Highest key tier software DRM (ClearKey, Widevine L3) may receive |
| `DRM_MAX_STREAMS` | `2` | Concurrent streams per account |
| `DRM_LEASE_MINUTES` | `10` | Clients renew at half the lease (5 min) |
| `DRM_AUDIT_FILE` | `drm.audit.jsonl` | Append-only, hash-chained |
