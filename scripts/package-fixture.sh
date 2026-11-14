#!/bin/sh
# Packages the source clip as CENC-encrypted DASH with ClearKey signalling.
# Two steps so the clear and encrypted samples are byte-identical: encode once (clear fMP4), then encrypt by remux.
set -e
cd "$(dirname "$0")/.."
SRC=fixtures/source/frog-prince-8s-360p.mp4
OUT=../fc-contracts/fixtures/streams/frog-prince-cenc   # shared test media (test keys only)
KID=0123456789abcdef0123456789abcdef
KEY=00112233445566778899aabbccddeeff
rm -rf "$OUT" && mkdir -p "$OUT/clear"
ffmpeg -loglevel error -y -i "$SRC" -map 0:v -c copy -movflags frag_keyframe+empty_moov+default_base_moof "$OUT/clear/video.mp4"
ffmpeg -loglevel error -y -i "$SRC" -map 0:v -map 0:a -c copy -f dash -seg_duration 4 -use_template 1 -use_timeline 0 \
  -format_options "encryption_scheme=cenc-aes-ctr:encryption_key=$KEY:encryption_kid=$KID" "$OUT/manifest.mpd"
# ffmpeg doesn't write ContentProtection; players need it to start the ClearKey flow.
python3 - "$OUT/manifest.mpd" "$KID" <<'PY'
import re, sys
path, kid = sys.argv[1], sys.argv[2]
uuid = f"{kid[0:8]}-{kid[8:12]}-{kid[12:16]}-{kid[16:20]}-{kid[20:]}"
s = open(path).read()
s = s.replace("<MPD ", '<MPD xmlns:cenc="urn:mpeg:cenc:2013" ', 1)
cp = (f'\n\t\t\t<ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc" cenc:default_KID="{uuid}"/>'
      '\n\t\t\t<ContentProtection schemeIdUri="urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e" value="ClearKey1.0"/>')
s = re.sub(r"(<AdaptationSet[^>]*>)", lambda m: m.group(1) + cp, s)
open(path, "w").write(s)
PY
echo "packaged: $OUT"
