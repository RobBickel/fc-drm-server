"""Widevine packaging against Google's test key server (python3 -m unittest discover -s scripts -p 'test_*.py')."""
import base64, hashlib, json, struct, unittest
from widevine import WIDEVINE_SYSTEM_ID, add_widevine, aes_cbc_encrypt, key_request, parse_key_response, signed_request

KID = "0123456789abcdef0123456789abcdef"


class SigningTest(unittest.TestCase):
    def test_aes_256_cbc_matches_the_nist_vector(self):
        # NIST SP 800-38A F.2.5, first block (PKCS#7 padding adds a second block).
        out = aes_cbc_encrypt(bytes.fromhex("6bc1bee22e409f96e93d7e117393172a"),
                              "603deb1015ca71be2b73aef0857d77811f352c073b6108d72d9810a30914dff4", "000102030405060708090a0b0c0d0e0f")
        self.assertEqual(out[:16].hex(), "f58c4c04d6e5f1ba779eabfb5f7bfbd6")
        self.assertEqual(len(out), 32)

    def test_signature_is_aes_cbc_over_the_sha1_of_the_exact_request_bytes(self):
        seen = []
        msg = key_request(b"fc-widevine-test")
        body = signed_request(msg, "k" * 64, "i" * 32, "widevine_test", encrypt=lambda data, k, iv: seen.append(data) or b"SIG")
        raw = base64.b64decode(body["request"])
        self.assertEqual(json.loads(raw), msg)
        self.assertEqual(seen, [hashlib.sha1(raw).digest()])
        self.assertEqual(body["signature"], base64.b64encode(b"SIG").decode())
        self.assertEqual(body["signer"], "widevine_test")

    def test_key_request_asks_for_one_widevine_key(self):
        self.assertEqual(key_request(b"abc"), {"content_id": "YWJj", "tracks": [{"type": "SD"}], "drm_types": ["WIDEVINE"], "policy": ""})


class ResponseTest(unittest.TestCase):
    def wrap(self, inner):
        return {"response": base64.b64encode(json.dumps(inner).encode()).decode()}

    def test_parses_the_key_id_key_and_widevine_pssh_data(self):
        inner = {"status": "OK", "tracks": [{"type": "SD", "key_id": base64.b64encode(bytes.fromhex(KID)).decode(),
                 "key": base64.b64encode(bytes(range(16))).decode(), "pssh": [{"drm_type": "WIDEVINE", "data": base64.b64encode(b"\x12\x10psshdata").decode()}]}]}
        kid, key, data = parse_key_response(self.wrap(inner))
        self.assertEqual((kid, key, data), (KID, bytes(range(16)).hex(), b"\x12\x10psshdata"))

    def test_a_refused_request_is_an_error_with_the_server_status(self):
        with self.assertRaisesRegex(RuntimeError, "SIGNATURE_FAILED"):
            parse_key_response(self.wrap({"status": "SIGNATURE_FAILED"}))


class ManifestTest(unittest.TestCase):
    def test_mpd_gets_cenc_and_widevine_content_protection_with_a_pssh_box(self):
        mpd = '<MPD xmlns="urn:mpeg:dash:schema:mpd:2011">\n<Period><AdaptationSet id="0"></AdaptationSet><AdaptationSet id="1"></AdaptationSet></Period></MPD>'
        out = add_widevine(mpd, KID, b"\x12\x10psshdata")
        self.assertEqual(out.count('cenc:default_KID="01234567-89ab-cdef-0123-456789abcdef"'), 2)
        self.assertEqual(out.count('schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"'), 2)
        box = base64.b64decode(out.split("<cenc:pssh>")[1].split("</cenc:pssh>")[0])
        self.assertEqual(box[4:8], b"pssh")
        self.assertEqual(box[12:28], WIDEVINE_SYSTEM_ID)
        self.assertEqual(box[32:], b"\x12\x10psshdata")


if __name__ == "__main__":
    unittest.main()
