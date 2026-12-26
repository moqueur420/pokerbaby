"""Check live checkpoint polling without depending on filesystem timing."""

import unittest
from unittest.mock import Mock, patch

from check_resume import read_live_checkpoint


class LiveCheckpointTest(unittest.TestCase):
    def test_not_published_yet(self):
        point = Mock()
        point.read_bytes.side_effect = FileNotFoundError()
        self.assertIsNone(read_live_checkpoint(point))
        point.read_bytes.assert_called_once()

    @patch("check_resume.os.name", "nt")
    @patch("check_resume.time.sleep")
    def test_windows_replacement(self, sleep):
        point = Mock()
        snapshot = b'{"nextBlock":2}'
        point.read_bytes.side_effect = [PermissionError(13, "Permission denied"), snapshot]
        self.assertEqual(read_live_checkpoint(point), snapshot)
        sleep.assert_called_once()

    @patch("check_resume.os.name", "nt")
    @patch("check_resume.time.sleep")
    def test_persistent_denial_is_reported(self, sleep):
        point = Mock()
        point.read_bytes.side_effect = PermissionError(13, "Permission denied")
        with self.assertRaises(PermissionError):
            read_live_checkpoint(point)
        self.assertEqual(point.read_bytes.call_count, 7)
        self.assertEqual(sleep.call_count, 6)

    @patch("check_resume.os.name", "posix")
    def test_non_windows_denial_is_immediate(self):
        point = Mock()
        point.read_bytes.side_effect = PermissionError()
        with self.assertRaises(PermissionError):
            read_live_checkpoint(point)
        point.read_bytes.assert_called_once()


if __name__ == "__main__":
    unittest.main()
