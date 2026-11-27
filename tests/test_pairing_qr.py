import json
import runpy
import tempfile
import unittest
from pathlib import Path


MODULE = runpy.run_path(str(Path(__file__).resolve().parents[1] / "scripts" / "Show-PairingQr.pyw"))


class PairingFileTests(unittest.TestCase):
    def test_qr_includes_a_wss_backup_for_a_challenge_authenticated_lan_profile(self):
        with tempfile.TemporaryDirectory() as directory:
            phone = Path(directory) / "pairing-phone.json"
            stored = {
                "url": "ws://192.168.1.20:18765", "lanMode": True,
                "fallbackUrl": "wss://fallback.example.invalid", "name": "开发电脑",
                "token": "fixture-token-is-not-a-secret", "key": "fixture-key",
            }
            phone.write_text(json.dumps(stored), encoding="utf-8")
            payload, display = MODULE["pairing_payload"](phone)
            self.assertEqual(json.loads(payload.removeprefix(MODULE["QR_PREFIX"])), stored)
            self.assertEqual(display, stored["url"])
            for invalid in ("ws://10.0.0.1", "wss://user@backup.example", "wss://backup.example?token=private"):
                phone.write_text(json.dumps({**stored, "fallbackUrl": invalid}), encoding="utf-8")
                with self.assertRaises(ValueError):
                    MODULE["pairing_payload"](phone)

    def test_explorer_can_find_the_codex_package_pairing_file(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            relative = Path("CodexRemotePairing") / "pairing-phone.json"
            packaged = root / "Packages" / MODULE["CODEX_PACKAGE_FAMILY"] / "LocalCache" / "Local" / relative
            packaged.parent.mkdir(parents=True)
            packaged.touch()
            self.assertEqual(MODULE["pairing_file"](root), packaged)

            default = root / relative
            default.parent.mkdir()
            default.touch()
            self.assertEqual(MODULE["pairing_file"](root), default)


if __name__ == "__main__":
    unittest.main()
