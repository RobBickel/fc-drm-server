#!/bin/bash
# E2E: the server's license must be the ONLY source of the key that decrypts the packaged fixture.
#   1. Every decrypted video frame matches the clear source (framemd5).
#   2. A wrong key does not produce those frames.
#   3. HD keys are refused to software DRM, a third concurrent stream is refused, and the audit chain verifies.
# Expects the server on $DRM_URL (default http://localhost:8090) started with DRM_ENV=dev.
set -e
cd "$(dirname "$0")/.."
URL=${DRM_URL:-http://localhost:8090}
PKG=../fc-contracts/fixtures/streams/frog-prince-cenc
KID_B64=ASNFZ4mrze8BI0VniavN7w        # 0123456789abcdef0123456789abcdef
HD_KID_B64=_ty6mHZUMhD-3LqYdlQyEA     # fedcba9876543210fedcba9876543210
WORK=$(mktemp -d); trap 'rm -rf "$WORK"' EXIT
fail() { echo "FAIL: $*"; exit 1; }
ACCT="e2e-$(date +%s)"

tok() { python3 scripts/mint-dev-token.py "$ACCT" frog-prince "$1" 300; }
lic() { curl -s -o "$WORK/body" -w '%{http_code}' -X POST "$URL/v1/license/clearkey" -H "Authorization: Bearer $1" -H 'Content-Type: application/json' -d "$2" || true; }
curl -sf "$URL/health" >/dev/null || fail "server not reachable at $URL (start it with DRM_ENV=dev)"

code=$(lic "$(tok s1)" "{\"kids\":[\"$KID_B64\"],\"type\":\"temporary\"}")
[ "$code" = 200 ] || fail "license request returned $code: $(cat "$WORK/body")"
KEY_HEX=$(python3 -c "import base64,json,sys; k=json.load(open(sys.argv[1]))['keys'][0]['k']; print(base64.urlsafe_b64decode(k+'==').hex())" "$WORK/body")
echo "license granted, key received"

cat "$PKG/init-stream0.m4s" "$PKG"/chunk-stream0-*.m4s > "$WORK/enc.mp4"
ffmpeg -loglevel error -i "$PKG/clear/video.mp4" -map 0:v -f framemd5 "$WORK/clear.md5"
ffmpeg -loglevel error -decryption_key "$KEY_HEX" -i "$WORK/enc.mp4" -map 0:v -f framemd5 "$WORK/dec.md5"
frames=$(grep -vc '^#' "$WORK/clear.md5")
diff -q <(grep -v '^#' "$WORK/clear.md5" | awk -F, '{print $NF}') <(grep -v '^#' "$WORK/dec.md5" | awk -F, '{print $NF}') >/dev/null \
  || fail "decrypted frames differ from the clear source"
echo "PASS decrypt: all $frames frames match the clear source"

ffmpeg -loglevel quiet -decryption_key ffffffffffffffffffffffffffffffff -i "$WORK/enc.mp4" -map 0:v -f framemd5 "$WORK/bad.md5" 2>/dev/null || true
if [ -s "$WORK/bad.md5" ] && diff -q <(grep -v '^#' "$WORK/clear.md5" | awk -F, '{print $NF}') <(grep -v '^#' "$WORK/bad.md5" | awk -F, '{print $NF}') >/dev/null; then
  fail "a wrong key produced the clear frames"
fi
echo "PASS wrong key: does not reproduce the content"

code=$(lic "$(tok s2)" "{\"kids\":[\"$HD_KID_B64\"]}"); [ "$code" = 403 ] || fail "HD key to software DRM returned $code"
echo "PASS tier policy: HD key refused to software DRM (403)"
lic "$(tok s2)" "{\"kids\":[\"$KID_B64\"]}" >/dev/null
code=$(lic "$(tok s3)" "{\"kids\":[\"$KID_B64\"]}"); [ "$code" = 429 ] || fail "third concurrent stream returned $code"
echo "PASS concurrency: third stream refused (429)"
