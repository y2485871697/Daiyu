"""Transient archive-download failures are retried without weakening the pin."""
import importlib.util
import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import urllib.error

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location(
    "prepare_speech_runtime", ROOT / "scripts/prepare-speech-runtime.py")
prepare = importlib.util.module_from_spec(spec)
spec.loader.exec_module(prepare)


class Response:
    def __enter__(self):
        return self

    def __exit__(self, *_args):
        return False

    def read(self, _limit):
        return b"verified-by-caller"


class SpeechRuntimeDownloadTests(unittest.TestCase):
    def test_transient_504_retries_and_returns_response_bytes(self):
        unavailable = urllib.error.HTTPError(
            prepare.URL, 504, "Gateway Time-out", None, io.BytesIO())
        with patch.object(prepare.urllib.request, "urlopen",
                          side_effect=[unavailable, Response()]) as fetch, \
                patch.object(prepare.time, "sleep") as sleep:
            self.assertEqual(prepare.download_archive(), b"verified-by-caller")
        self.assertEqual(fetch.call_count, 2)
        sleep.assert_called_once_with(1)

    def test_expired_release_redirect_is_refetched_from_the_pinned_url(self):
        expired = urllib.error.HTTPError(
            prepare.URL, 618, "jwt:expired", None, io.BytesIO())
        with patch.object(prepare.urllib.request, "urlopen",
                          side_effect=[expired, Response()]) as fetch, \
                patch.object(prepare.time, "time_ns", return_value=1234), \
                patch.object(prepare.time, "sleep") as sleep:
            self.assertEqual(prepare.download_archive(), b"verified-by-caller")
        self.assertEqual([call.args[0] for call in fetch.call_args_list],
                         [prepare.URL, prepare.URL + "?cache_bust=1234"])
        self.assertTrue(all(call.kwargs == {"timeout": 120} for call in fetch.call_args_list))
        sleep.assert_called_once_with(1)

    def test_expired_redirects_stop_at_the_existing_retry_budget(self):
        errors = [urllib.error.HTTPError(
            prepare.URL, 618, "jwt:expired", None, io.BytesIO())
            for _ in range(prepare.DOWNLOAD_ATTEMPTS)]
        with patch.object(prepare.urllib.request, "urlopen", side_effect=errors) as fetch, \
                patch.object(prepare.time, "time_ns", side_effect=range(prepare.DOWNLOAD_ATTEMPTS)), \
                patch.object(prepare.time, "sleep") as sleep:
            with self.assertRaises(urllib.error.HTTPError):
                prepare.download_archive()
        urls = [call.args[0] for call in fetch.call_args_list]
        self.assertEqual(len(urls), prepare.DOWNLOAD_ATTEMPTS)
        self.assertEqual(urls[0], prepare.URL)
        self.assertEqual(len(set(urls)), prepare.DOWNLOAD_ATTEMPTS)
        self.assertTrue(all(url.startswith(prepare.URL + "?cache_bust=") for url in urls[1:]))
        self.assertEqual(sleep.call_count, prepare.DOWNLOAD_ATTEMPTS - 1)

    def test_expired_redirect_recovery_still_rejects_an_unpinned_archive(self):
        expired = urllib.error.HTTPError(
            prepare.URL, 618, "jwt:expired", None, io.BytesIO())
        with tempfile.TemporaryDirectory() as directory, \
                patch.object(prepare.urllib.request, "urlopen", side_effect=[expired, Response()]), \
                patch.object(prepare.time, "time_ns", return_value=1234), \
                patch.object(prepare.time, "sleep"):
            output = Path(directory)
            with self.assertRaisesRegex(RuntimeError, "SHA-256 mismatch"):
                prepare.prepare(output)
            self.assertEqual(list(output.rglob("*")), [])

    def test_non_transient_http_error_is_not_retried(self):
        missing = urllib.error.HTTPError(
            prepare.URL, 404, "Not Found", None, io.BytesIO())
        with patch.object(prepare.urllib.request, "urlopen", side_effect=missing) as fetch, \
                patch.object(prepare.time, "sleep") as sleep:
            with self.assertRaises(urllib.error.HTTPError):
                prepare.download_archive()
        fetch.assert_called_once()
        sleep.assert_not_called()

    def test_transient_http_errors_stop_after_the_bounded_attempt_count(self):
        errors = [urllib.error.HTTPError(
            prepare.URL, 504, "Gateway Time-out", None, io.BytesIO())
            for _ in range(prepare.DOWNLOAD_ATTEMPTS)]
        with patch.object(prepare.urllib.request, "urlopen", side_effect=errors) as fetch, \
                patch.object(prepare.time, "sleep") as sleep:
            with self.assertRaises(urllib.error.HTTPError):
                prepare.download_archive()
        self.assertEqual(fetch.call_count, prepare.DOWNLOAD_ATTEMPTS)
        self.assertEqual(sleep.call_count, prepare.DOWNLOAD_ATTEMPTS - 1)

    def test_downloaded_archive_still_requires_the_exact_checksum(self):
        with tempfile.TemporaryDirectory() as directory, \
                patch.object(prepare, "download_archive", return_value=b"not-the-pinned-tar"):
            with self.assertRaisesRegex(RuntimeError, "SHA-256 mismatch"):
                prepare.prepare(Path(directory))
        self.assertEqual(list(Path(directory).rglob("*")), [])


if __name__ == "__main__":
    unittest.main()
