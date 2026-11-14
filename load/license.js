// k6 load profiles for fc-drm-server (CLAUDE.md §6). PROFILE = smoke | stress | spike | soak | rate (RATE=n)
// Each iteration is one playback start: a new account+session requests a license, then renews once.
import http from "k6/http";
import { check } from "k6";
import crypto from "k6/crypto";
import encoding from "k6/encoding";
import exec from "k6/execution";

const BASE = __ENV.DRM_URL || "http://localhost:8090";
const SECRET = __ENV.DRM_TOKEN_SECRET || "dev-only-secret-change-me-0123456789abcdef";
const SD_KID = "ASNFZ4mrze8BI0VniavN7w";
const PROFILE = __ENV.PROFILE || "smoke";

const profiles = {
  smoke: { executor: "constant-vus", vus: 10, duration: "1m" },
  // Ramp until it breaks; the breaking point goes in CAPACITY.md.
  stress: { executor: "ramping-arrival-rate", startRate: 100, timeUnit: "1s", preAllocatedVUs: 200, maxVUs: 2000,
            stages: [{ target: 500, duration: "30s" }, { target: 2000, duration: "30s" }, { target: 5000, duration: "30s" }, { target: 8000, duration: "30s" }] },
  // Live-event thundering herd: baseline, then 50x within 60 s at event start.
  spike: { executor: "ramping-arrival-rate", startRate: 20, timeUnit: "1s", preAllocatedVUs: 200, maxVUs: 3000,
           stages: [{ target: 20, duration: "30s" }, { target: 1000, duration: "60s" }, { target: 1000, duration: "60s" }, { target: 20, duration: "30s" }] },
  // Fixed rate for capacity curves: RATE playback starts/s (2 requests each) for 20 s.
  rate: { executor: "constant-arrival-rate", rate: Number(__ENV.RATE || 1000), timeUnit: "1s", duration: "20s", preAllocatedVUs: 300, maxVUs: 3000 },
  soak: { executor: "constant-arrival-rate", rate: 200, timeUnit: "1s", duration: "1h", preAllocatedVUs: 200, maxVUs: 1000 },
};

// Correctness thresholds only. Latency thresholds are added from measured baselines in CAPACITY.md (never invented).
const latency = __ENV.P95_MS ? { "http_req_duration{name:license}": [`p(95)<${__ENV.P95_MS}`] } : {};
export const options = {
  scenarios: { [PROFILE]: profiles[PROFILE] },
  thresholds: { http_req_failed: ["rate<0.01"], checks: ["rate>0.99"], ...latency },
  summaryTrendStats: ["avg", "med", "p(95)", "p(99)", "max"],
};

function token(sub, sid) {
  const b64 = (s) => encoding.b64encode(s, "rawurl");
  const h = b64(JSON.stringify({ alg: "HS256", typ: "JWT" }));
  const p = b64(JSON.stringify({ sub, dev: "k6", tid: "frog-prince", sid, exp: Math.floor(Date.now() / 1000) + 300 }));
  return `${h}.${p}.${crypto.hmac("sha256", SECRET, `${h}.${p}`, "base64rawurl")}`;
}

export default function () {
  const id = `${exec.vu.idInTest}-${exec.scenario.iterationInTest}`;
  const auth = { Authorization: `Bearer ${token(`k6-acct-${id}`, `k6-sess-${id}`)}` };
  const lic = http.post(`${BASE}/v1/license/clearkey`, JSON.stringify({ kids: [SD_KID], type: "temporary" }),
    { headers: { ...auth, "Content-Type": "application/json" }, tags: { name: "license" } });
  check(lic, { "license 200": (r) => r.status === 200, "has key": (r) => r.status === 200 && r.json("keys.0.k") !== undefined });
  const renew = http.post(`${BASE}/v1/license/renew`, null, { headers: auth, tags: { name: "renew" } });
  check(renew, { "renew 200": (r) => r.status === 200 });
}
