import subprocess
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
ASSETS = REPO_ROOT / "app/src/main/assets/challenges"
GENERATED = REPO_ROOT / "app/src/main/java/de/pulselibre/gamification/MedalArtworkData.kt"

class ChallengeMedalAssetsTest(unittest.TestCase):
    def test_original_design_assets_are_preserved(self):
        for name in ("README.md", "medals.json", "gold.svg", "silver.svg", "bronze.svg"):
            self.assertTrue((ASSETS / name).is_file(), name)
        for tier in ("gold", "silver", "bronze"):
            svg = (ASSETS / f"{tier}.svg").read_text()
            self.assertTrue(svg.startswith("<svg "))
            self.assertIn(f"{tier} challenge medal", svg)
            self.assertIn("viewBox=\"0 0 352 352\"", svg)
            self.assertNotIn("<script", svg.lower())
            self.assertNotIn("http://", svg.replace("http://www.w3.org/2000/svg", ""))
            self.assertNotIn("https://", svg)
        readme = (ASSETS / "README.md").read_text()
        self.assertIn("never infer rank from arbitrary completion percentages", readme)
        self.assertIn("1080x1350", readme)

    def test_manifest_maps_stable_tiers_and_palette(self):
        import json
        manifest = json.loads((ASSETS / "medals.json").read_text())
        self.assertEqual(1, manifest["schemaVersion"])
        self.assertEqual([0, 0, 352, 352], manifest["viewBox"])
        self.assertEqual({
            "background": "#170D2B", "glow": "#40105E", "mint": "#65F5AC",
            "ink": "#F7F5FF", "orange": "#FF872D",
        }, manifest["palette"])
        self.assertEqual([
            {"id": "gold", "rank": 1, "asset": "gold.svg"},
            {"id": "silver", "rank": 2, "asset": "silver.svg"},
            {"id": "bronze", "rank": 3, "asset": "bronze.svg"},
        ], manifest["tiers"])
        for tier in manifest["tiers"]:
            self.assertTrue((ASSETS / tier["asset"]).is_file())

    def test_generated_android_artwork_is_up_to_date(self):
        tool = REPO_ROOT / "tools/svg_challenge_medals_to_android.py"
        result = subprocess.run(["python3", str(tool), "--check"], capture_output=True, text=True, cwd=REPO_ROOT)
        self.assertEqual(0, result.returncode, result.stderr + result.stdout)
        generated = GENERATED.read_text()
        self.assertIn("object MedalArtworkData", generated)
        for tier in ("GOLD", "SILVER", "BRONZE"):
            self.assertIn(f"val {tier}: MedalArtwork", generated)
        self.assertIn("MedalGradientStop", generated)
        self.assertIn("fillGradient = MedalGradient(", generated)

    def test_svgs_have_no_external_references(self):
        combined = "".join((ASSETS / f"{t}.svg").read_text() for t in ("gold", "silver", "bronze"))
        for token in ("href=", "xlink", "<image", "<script", "data:", "@import"):
            self.assertNotIn(token, combined)


if __name__ == "__main__":
    unittest.main()
