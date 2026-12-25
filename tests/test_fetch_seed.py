import importlib.util
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("fetch_seed", ROOT / "scripts" / "fetch-seed.py")
assert SPEC is not None and SPEC.loader is not None
fetch_seed = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(fetch_seed)


class FetchSeedSourceTests(unittest.TestCase):
    def test_source_parser_accepts_tier_zero_and_tier_one(self):
        core = '''
            Source("whitelist", 0, github("owner", "repo", "bypass/list.txt")),
            Source("general", 1, github("other", "servers", "all.txt")),
        '''
        self.assertEqual(
            fetch_seed.extract_sources(core),
            [
                ("whitelist", "owner/repo", "bypass/list.txt"),
                ("general", "other/servers", "all.txt"),
            ],
        )

    def test_real_art_core_declares_rjsxrd_feed(self):
        core = (ROOT / "upstream-overlay" / "ArtCore.kt").read_text(encoding="utf-8")
        sources = fetch_seed.extract_sources(core)
        self.assertIn(
            ("rjsxrd", "whoahaow/rjsxrd", "githubmirror/bypass/bypass-1.txt"),
            sources,
        )
        self.assertGreaterEqual(len(sources), 9)


if __name__ == "__main__":
    unittest.main()
