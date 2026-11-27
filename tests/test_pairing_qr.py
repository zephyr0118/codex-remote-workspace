import runpy
import tempfile
import unittest
from pathlib import Path


MODULE = runpy.run_path(str(Path(__file__).resolve().parents[1] / "scripts" / "Show-PairingQr.pyw"))


class PairingFileTests(unittest.TestCase):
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
