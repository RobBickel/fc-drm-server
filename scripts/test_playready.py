"""PlayReady signalling for CENC DASH (python3 -m unittest discover -s scripts -p 'test_*.py')."""
import base64, struct, unittest
from playready import PLAYREADY_SYSTEM_ID, add_playready, kid_guid_b64, pro, pssh, wrm_header

KID = "0123456789abcdef0123456789abcdef"


class PlayReadyTest(unittest.TestCase):
    def test_kid_is_a_little_endian_guid(self):
        # PlayReady stores the KID as a GUID: the first three fields byte-swapped. Getting this wrong decrypts nothing.
        raw = base64.b64decode(kid_guid_b64(KID))
        self.assertEqual(raw.hex(), "67452301ab89efcd0123456789abcdef")

    def test_header_names_the_key_algorithm_and_license_url(self):
        h = wrm_header(KID, "https://lic.example/x?cfg=(a:b,c:d)&e=1")
        self.assertIn('version="4.0.0.0"', h)
        self.assertIn("<ALGID>AESCTR</ALGID>", h)
        self.assertIn(f"<KID>{kid_guid_b64(KID)}</KID>", h)
        self.assertIn("<LA_URL>https://lic.example/x?cfg=(a:b,c:d)&amp;e=1</LA_URL>", h)

    def test_pro_wraps_one_utf16_header_record(self):
        h = wrm_header(KID, "https://lic.example/")
        b = pro(h)
        total, count, rtype, rlen = struct.unpack_from("<IHHH", b)
        self.assertEqual((total, count, rtype), (len(b), 1, 1))
        self.assertEqual(rlen, len(h.encode("utf-16-le")))
        self.assertEqual(b[10:].decode("utf-16-le"), h)

    def test_pssh_box_layout(self):
        data = b"\x01\x02\x03"
        box = pssh(PLAYREADY_SYSTEM_ID, data)
        size, typ, verflags = struct.unpack_from(">I4sI", box)
        self.assertEqual((size, typ, verflags), (len(box), b"pssh", 0))
        self.assertEqual(box[12:28].hex(), "9a04f07998404286ab92e65be0885f95")
        self.assertEqual(struct.unpack_from(">I", box, 28)[0], 3)
        self.assertEqual(box[32:], data)

    def test_mpd_gets_cenc_and_playready_content_protection_on_every_adaptation_set(self):
        mpd = '<MPD xmlns="urn:mpeg:dash:schema:mpd:2011">\n<Period><AdaptationSet id="0"></AdaptationSet><AdaptationSet id="1"></AdaptationSet></Period></MPD>'
        out = add_playready(mpd, KID, "https://lic.example/")
        self.assertIn('xmlns:cenc="urn:mpeg:cenc:2013"', out)
        self.assertIn('xmlns:mspr="urn:microsoft:playready"', out)
        self.assertEqual(out.count('cenc:default_KID="01234567-89ab-cdef-0123-456789abcdef"'), 2)
        self.assertEqual(out.count('schemeIdUri="urn:uuid:9a04f079-9840-4286-ab92-e65be0885f95"'), 2)
        self.assertEqual(out.count("<mspr:pro>"), 2)
        self.assertEqual(out.count("<cenc:pssh>"), 2)


if __name__ == "__main__":
    unittest.main()
