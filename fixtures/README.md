# Test fixtures. TEST KEYS ONLY.

- `source/frog-prince-8s-360p.mp4`: an 8 s clip from Storyforge's *The Frog Prince* render (our own content), 360p H.264/AAC.
- `test-keys.json`: published test keys. **Never put real content keys here or anywhere in this repo.**
- `packaged/` (gitignored): produced by `scripts/package-fixture.sh`: CENC (cenc-aes-ctr) DASH with ClearKey signalling, encrypted with the SD key.
