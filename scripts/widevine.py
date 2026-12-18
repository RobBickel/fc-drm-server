"""Widevine packaging with Google's test key server (docs/architecture.md §3 in the hub).

Asks the Widevine key server for a content key and its Widevine PSSH data, encrypts a clip with it (ffmpeg CENC
AES-CTR), and adds Widevine signalling to the MPD. Licenses then come from Google's test proxy, behind fc-drm-server's
checks (fixtures/widevine-titles.json).

Test signer credentials (the "widevine_test" provider, published in Google's Shaka Packager docs) are read from a
git-ignored JSON file, never from the repo: {"signer": "widevine_test", "keyHex": "...", "ivHex": "..."}.

python3 scripts/widevine.py <source.mp4> <content_id> <out_dir> --signer-file widevine-test-signer.json
"""
import argparse, base64, hashlib, json, os, re, subprocess, urllib.request, uuid
from playready import pssh

WIDEVINE_SYSTEM_ID = bytes.fromhex("edef8ba979d64acea3c827dcd51d21ed")
WIDEVINE_URN = "urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"
KEY_SERVER = "https://license.uat.widevine.com/cenc/getcontentkey/widevine_test"


def aes_cbc_encrypt(data, key_hex, iv_hex):
    """AES-256-CBC with PKCS#7 padding, via the openssl CLI (no Python crypto dependency)."""
    return subprocess.run(["openssl", "enc", "-aes-256-cbc", "-K", key_hex, "-iv", iv_hex], input=data,
                          check=True, capture_output=True).stdout


def key_request(content_id):
    return {"content_id": base64.b64encode(content_id).decode(), "tracks": [{"type": "SD"}], "drm_types": ["WIDEVINE"], "policy": ""}


def signed_request(message, key_hex, iv_hex, signer, encrypt=aes_cbc_encrypt):
    raw = json.dumps(message).encode()
    return {"request": base64.b64encode(raw).decode(),
            "signature": base64.b64encode(encrypt(hashlib.sha1(raw).digest(), key_hex, iv_hex)).decode(), "signer": signer}


def parse_key_response(body):
    inner = json.loads(base64.b64decode(body["response"]))
    if inner.get("status") != "OK":
        raise RuntimeError(f"key server refused the request: {inner.get('status')}")
    t = next(t for t in inner["tracks"] if t["type"] == "SD")
    data = next(p for p in t["pssh"] if p["drm_type"] == "WIDEVINE")["data"]
    return base64.b64decode(t["key_id"]).hex(), base64.b64decode(t["key"]).hex(), base64.b64decode(data)


def add_widevine(mpd, kid_hex, pssh_data):
    box = base64.b64encode(pssh(WIDEVINE_SYSTEM_ID, pssh_data)).decode()
    if "xmlns:cenc=" not in mpd:
        mpd = mpd.replace("<MPD ", '<MPD xmlns:cenc="urn:mpeg:cenc:2013" ', 1)
    cp = (f'\n\t\t\t<ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc" cenc:default_KID="{uuid.UUID(hex=kid_hex)}"/>'
          f'\n\t\t\t<ContentProtection schemeIdUri="{WIDEVINE_URN}" value="Widevine"><cenc:pssh>{box}</cenc:pssh></ContentProtection>')
    return re.sub(r"(<AdaptationSet[^>]*>)", lambda m: m.group(1) + cp, mpd)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("source"); ap.add_argument("content_id"); ap.add_argument("out_dir")
    ap.add_argument("--signer-file", required=True)
    a = ap.parse_args()
    signer = json.load(open(a.signer_file))
    body = json.dumps(signed_request(key_request(a.content_id.encode()), signer["keyHex"], signer["ivHex"], signer["signer"])).encode()
    with urllib.request.urlopen(urllib.request.Request(KEY_SERVER, data=body, headers={"Content-Type": "application/json"}), timeout=15) as r:
        kid, key, data = parse_key_response(json.load(r))
    os.makedirs(a.out_dir, exist_ok=True)
    mpd = os.path.join(a.out_dir, "manifest.mpd")
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", a.source, "-map", "0:v", "-map", "0:a", "-c", "copy", "-f", "dash",
                    "-seg_duration", "4", "-use_template", "1", "-use_timeline", "0", "-adaptation_sets", "id=0,streams=v id=1,streams=a",
                    "-format_options", f"encryption_scheme=cenc-aes-ctr:encryption_key={key}:encryption_kid={kid}", mpd], check=True)
    with open(mpd) as f: s = f.read()
    with open(mpd, "w") as f: f.write(add_widevine(s, kid, data))
    # The key itself is never printed or written; only the KID, which is public in the MPD anyway.
    print(f"packaged {a.content_id} -> {mpd} (KID {kid})")


if __name__ == "__main__":
    main()
