"""Unit tests for the structural guard helpers (stdlib only)."""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import check_guards as guards


class GuardHelperTest(unittest.TestCase):
    def test_block_ranges_ignore_braces_in_strings_and_comments(self) -> None:
        source = '''
if (uiState.isBrowserVisible) {
    val x = "}" // } comment
    /* } */
    AgentBrowserOverlay()
}
AgentBrowserOverlay()
'''
        ranges = guards.block_ranges(source, r"if\s*\(\s*uiState\.isBrowserVisible\s*\)\s*\{")
        self.assertEqual(1, len(ranges))
        calls = guards.call_offsets(source, "AgentBrowserOverlay")
        self.assertEqual(2, len(calls))
        self.assertTrue(ranges[0][0] <= calls[0] <= ranges[0][1])
        self.assertFalse(ranges[0][0] <= calls[1] <= ranges[0][1])

    def test_require_calls_inside_rejects_unconditional_mount(self) -> None:
        source = "fun Screen() { AgentBrowserOverlay() }"
        with self.assertRaises(guards.GuardError):
            guards.require_calls_inside(
                source,
                "AgentBrowserOverlay",
                r"if\s*\(\s*uiState\.isBrowserVisible\s*\)\s*\{",
                "test",
            )


if __name__ == "__main__":
    unittest.main()
