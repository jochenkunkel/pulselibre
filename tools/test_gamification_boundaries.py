import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
GAMIFICATION = REPO_ROOT / "gamification"


class GamificationModuleBoundaryTest(unittest.TestCase):
    def test_module_is_registered_and_tested_in_ci(self):
        settings = (REPO_ROOT / "settings.gradle.kts").read_text()
        self.assertIn('":gamification"', settings)
        build = (REPO_ROOT / "gamification/build.gradle.kts").read_text()
        self.assertIn('id("org.jetbrains.kotlin.jvm")', build)
        self.assertIn("allWarningsAsErrors.set(true)", build)
        self.assertNotIn("com.android.application", build)
        self.assertNotIn("com.android.library", build)
        self.assertNotIn('project(":app")', build)
        ci = (REPO_ROOT / "tools/ci/run-ci.sh").read_text()
        self.assertIn(":gamification:test", ci)

    def test_domain_sources_are_android_and_database_free(self):
        sources = sorted(GAMIFICATION.glob("src/main/**/*.kt"))
        self.assertTrue(sources)
        for path in sources:
            text = path.read_text()
            self.assertNotRegex(text, r"^\s*import\s+android\.", str(path))
            self.assertNotRegex(text, r"^\s*import\s+androidx\.", str(path))
            self.assertNotIn("SQLite", text, str(path))
            self.assertNotIn("CirqaDatabase", text, str(path))
            self.assertNotIn("org.json", text, str(path))
            self.assertNotIn("HttpURLConnection", text, str(path))
            self.assertNotIn("java.net", text, str(path))

    def test_no_direct_network_or_ai_dependency_in_module(self):
        build = (REPO_ROOT / "gamification/build.gradle.kts").read_text()
        self.assertNotRegex(build, re.compile(r"implementation\(.*(okhttp|retrofit|ktor|openai|tensorflow)", re.IGNORECASE))

    def test_challenge_and_streak_domains_are_separate_sources(self):
        domain = GAMIFICATION / "src/main/kotlin/de/pulselibre/gamification"
        challenge = (domain / "ChallengeEngine.kt").read_text()
        streak = (domain / "StreakDomain.kt").read_text()
        self.assertIn("object ChallengeEngine", challenge)
        self.assertIn("object StreakEngine", streak)
        self.assertNotIn("ChallengeEngine", streak)
        self.assertNotIn("StreakEngine", challenge)


if __name__ == "__main__":
    unittest.main()
