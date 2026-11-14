# fc-drm-server testing

| Layer | Tool | What | Gate |
|---|---|---|---|
| Unit + integration | JUnit, Ktor test host (in-process, no network) | 34 tests: consumption reports on renew/release, slot release, claim bounds, royalty report (credit cap at witnessed time, abandoned policy, territory split, unmet demand, no identifiers, refuses tampered chain), plus token signing/expiry/tamper/`alg:none`, entitlement, tier policy, concurrency limit and expiry, renewal, 400/401/403/404/429 problem responses, audit (no key material, truncated IP, tamper/deletion detection, restart), lease sweeping | PR |
| Contract | Newman, `postman/` | 11 requests and 23 assertions against the running jar, matching `fc-contracts/openapi/drm.yaml` | PR |
| E2E | `scripts/e2e-decrypt.sh` | The server-issued key decrypts the CENC fixture and all 241 frames match the clear source byte for byte. A wrong key doesn't. HD keys are refused to software DRM; the third concurrent stream is refused. | PR |
| Load | k6, `load/license.js` | Smoke on every PR (correctness thresholds). Spike nightly. Soak and stress run manually on separate hosts (see CAPACITY.md). | PR (smoke), nightly |
| Audit integrity | `scripts/verify-audit.py` | Python re-implementation of the hash chain, run over the CI audit log, so the format is verifiable outside the JVM | PR |

**Gaps:**
- No static-analysis tool yet (detekt).
- No OpenTelemetry yet; logs are structured JSON.
- Player integration (Shaka and Media3 fetching licenses) belongs to the client repos.
