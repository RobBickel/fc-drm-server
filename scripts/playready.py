"""PlayReady signalling for CENC-encrypted DASH (docs/architecture.md §3 in the hub).

ffmpeg encrypts (cenc-aes-ctr) but writes no DRM signalling. This adds, per AdaptationSet: the generic CENC
ContentProtection with default_KID, and a PlayReady one carrying the PlayReady Object (mspr:pro) and the same data
as a PSSH box (cenc:pssh). Players (Roku, Edge, Shaka) start license acquisition from these.

python3 scripts/playready.py <manifest.mpd> <kid_hex> <license_url>
"""
import base64, re, struct, sys, uuid
from xml.sax.saxutils import escape

PLAYREADY_SYSTEM_ID = bytes.fromhex("9a04f07998404286ab92e65be0885f95")
PLAYREADY_URN = "urn:uuid:9a04f079-9840-4286-ab92-e65be0885f95"


def kid_guid_b64(kid_hex):
    """PlayReady KIDs are GUIDs: the first three fields are little-endian."""
    return base64.b64encode(uuid.UUID(hex=kid_hex).bytes_le).decode()


def wrm_header(kid_hex, la_url):
    return ('<WRMHEADER xmlns="http://schemas.microsoft.com/DRM/2007/03/PlayReadyHeader" version="4.0.0.0"><DATA>'
            "<PROTECTINFO><KEYLEN>16</KEYLEN><ALGID>AESCTR</ALGID></PROTECTINFO>"
            f"<KID>{kid_guid_b64(kid_hex)}</KID><LA_URL>{escape(la_url)}</LA_URL></DATA></WRMHEADER>")


def pro(header):
    """PlayReady Object: total length, record count, then one record (type 1 = rights management header)."""
    rec = header.encode("utf-16-le")
    return struct.pack("<IHHH", 10 + len(rec), 1, 1, len(rec)) + rec


def pssh(system_id, data):
    body = struct.pack(">I", 0) + system_id + struct.pack(">I", len(data)) + data
    return struct.pack(">I4s", 8 + len(body), b"pssh") + body


def add_playready(mpd, kid_hex, la_url):
    p = pro(wrm_header(kid_hex, la_url))
    pro_b64 = base64.b64encode(p).decode()
    pssh_b64 = base64.b64encode(pssh(PLAYREADY_SYSTEM_ID, p)).decode()
    kid_uuid = str(uuid.UUID(hex=kid_hex))
    ns = ""
    if "xmlns:cenc=" not in mpd: ns += ' xmlns:cenc="urn:mpeg:cenc:2013"'
    if "xmlns:mspr=" not in mpd: ns += ' xmlns:mspr="urn:microsoft:playready"'
    mpd = mpd.replace("<MPD ", f"<MPD{ns} ", 1)
    cp = (f'\n\t\t\t<ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc" cenc:default_KID="{kid_uuid}"/>'
          f'\n\t\t\t<ContentProtection schemeIdUri="{PLAYREADY_URN}" value="MSPR 2.0">'
          f"<mspr:pro>{pro_b64}</mspr:pro><cenc:pssh>{pssh_b64}</cenc:pssh></ContentProtection>")
    return re.sub(r"(<AdaptationSet[^>]*>)", lambda m: m.group(1) + cp, mpd)


if __name__ == "__main__":
    path, kid, url = sys.argv[1:4]
    s = open(path).read()
    open(path, "w").write(add_playready(s, kid, url))
    print(f"PlayReady signalling added to {path}")
