import json
from http.client import HTTPConnection
from http.server import ThreadingHTTPServer
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch

from discovery import handler_for
import segment_submit as segments


TOKEN = 'P' * 43
FIXTURE_KEY = 'theintrodb:user_synthetic:random-synthetic-secret'
MOVIE = {'type': 'movie', 'segment': 'intro', 'imdb_id': 'tt0123456',
         'start_ms': 0, 'end_ms': 90000, 'video_duration_ms': 7200000}
TV = {'type': 'tv', 'segment': 'credits', 'tvdb_id': 123, 'season': 0, 'episode': 0,
      'start_ms': 1400000, 'end_ms': 1500000, 'video_duration_ms': 1500000}
RECEIPT_ID = '12345678-9abc-4def-8123-456789abcdef'


class MarkerTests(unittest.TestCase):
    def test_player_limits_and_media_identity(self):
        for sample in (MOVIE, TV, dict(MOVIE, imdb_id=None, tmdb_id=1),
                       dict(TV, segment='recap', start_ms=300000),
                       dict(MOVIE, end_ms=300000, video_duration_ms=300000),
                       dict(TV, season=9999, episode=10000, tvdb_id=100000000)):
            with self.subTest(sample=sample):
                self.assertTrue(segments.valid_marker(sample))
        invalid = [[], None, {}, dict(MOVIE, segment=[]), dict(MOVIE, type='series'),
                   dict(MOVIE, segment='preview'), dict(MOVIE, mapping='absolute'),
                   dict(MOVIE, season=0), dict(MOVIE, imdb_id='bad'), dict(MOVIE, tmdb_id=1),
                   dict(MOVIE, imdb_id=None), dict(MOVIE, start_ms=False), dict(MOVIE, end_ms=10000.0),
                   dict(MOVIE, end_ms=4999), dict(MOVIE, end_ms=300001), dict(MOVIE, start_ms=-1),
                   dict(MOVIE, video_duration_ms=299999), dict(MOVIE, video_duration_ms=21600001),
                   dict(TV, season=None), dict(TV, episode=[1, 2]), dict(TV, episode=10001),
                   dict(TV, tvdb_id=True), dict(TV, tvdb_id=100000001), dict(TV, end_ms=1500001)]
        for sample in invalid:
            with self.subTest(sample=sample):
                self.assertFalse(segments.valid_marker(sample))


class SubmissionHTTPTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        (self.root / 'config.json').write_text(json.dumps({'tokens': {'1': TOKEN}}))
        self.key = self.root / 'theintrodb.key'
        self.key.write_text(FIXTURE_KEY + '\n')
        self.key.chmod(0o600)
        server = ThreadingHTTPServer(('127.0.0.1', 0), handler_for(self.root, self.root))
        self.addCleanup(server.server_close)
        thread = threading.Thread(target=server.serve_forever, kwargs={'poll_interval': 0.01})
        thread.start()
        self.addCleanup(thread.join)
        self.addCleanup(server.shutdown)
        self.address = server.server_address
        transport = patch.object(segments, 'HTTPSConnection')
        self.https = transport.start()
        self.addCleanup(transport.stop)
        self.connection = self.https.return_value
        self.upstream = self.connection.getresponse.return_value.__enter__.return_value

    def request(self, data=MOVIE, path=None, method='POST', headers=None):
        connection = HTTPConnection(*self.address, timeout=2)
        try:
            connection.request(method, path or f'/{TOKEN}/segment-submit.json',
                               body=json.dumps(data).encode(), headers=headers or {'Content-Type': 'application/json'})
            with connection.getresponse() as response:
                return response.status, json.load(response), dict(response.getheaders())
        finally:
            connection.close()

    def test_confirmed_receipt_and_key_rotation(self):
        self.upstream.status = 201
        self.upstream.read.return_value = json.dumps({
            'ok': True, 'submissions': [{'id': RECEIPT_ID, 'account': 'private'}], 'private': 'opaque',
        }).encode()
        for key, body in [(FIXTURE_KEY, MOVIE), ('theintrodb:user_second:rotated.synthetic+demo=', TV)]:
            self.key.write_text(key + '\n')
            status, value, headers = self.request(dict(body, tmdb_id=None),
                                                  headers={'Content-Type': 'application/json',
                                                           'Authorization': 'Bearer inbound'})
            self.assertEqual((status, value), (201, {'ok': True, 'submissions': [{'id': RECEIPT_ID}]}))
            self.assertEqual(headers['Cache-Control'], 'private, no-store')
            self.https.assert_called_once_with('api.theintrodb.org', timeout=8)
            self.connection.request.assert_called_once()
            method, path, raw, sent_headers = self.connection.request.call_args.args
            self.assertEqual((method, path, json.loads(raw)), ('POST', '/v4/submit', body))
            self.assertEqual(sent_headers['Authorization'], b'Bearer ' + key.encode())
            self.assertNotIn(TOKEN, str(self.connection.request.call_args))
            self.https.reset_mock()
        self.assertEqual({p.name for p in self.root.iterdir()}, {'config.json', 'theintrodb.key'})

    def test_no_outbound_request_without_profile_marker_and_key(self):
        self.assertEqual(self.request(path='/unknown/segment-submit.json')[0], 404)
        self.assertEqual(self.request(method='GET')[0], 404)
        self.assertEqual(self.request(dict(MOVIE, key='inbound'))[0], 400)
        self.assertEqual(self.request(dict(MOVIE, extra='a' * 2048))[0], 400)
        self.assertEqual(self.request(headers={'Content-Type': 'text/plain'})[0], 400)
        self.key.unlink()
        self.assertEqual(self.request()[:2], (503, {'error': 'household_key_unavailable'}))
        for invalid in ('unconfigured', 'theintrodb::placeholder', 'theintrodb:user_synthetic:',
                        'theintrodb:user_synthetic:two\nlines', 'theintrodb:user_synthetic:has space'):
            with self.subTest(invalid=invalid):
                self.key.write_text(invalid)
                self.assertEqual(self.request()[:2], (503, {'error': 'household_key_unavailable'}))
        self.https.assert_not_called()

    def test_account_rejections_and_rate_limit_forward_only_expected_headers(self):
        for status in (400, 401, 403, 409, 422, 429):
            with self.subTest(status=status):
                self.upstream.status = status
                self.upstream.getheader.return_value = '120'
                result, value, headers = self.request()
                self.assertEqual(result, status)
                self.assertEqual(headers.get('Retry-After'), '120' if status == 429 else None)
                self.assertEqual(value['error'], 'rate_limited' if status == 429 else 'submission_rejected')
                self.upstream.read.assert_not_called()
        self.assertEqual(self.connection.request.call_count, 6)
        self.assertEqual(segments.retry_after('Thu, 31 Dec 2026 16:00:00 GMT'), 'Thu, 31 Dec 2026 16:00:00 GMT')
        self.assertIsNone(segments.retry_after('not a retry value'))

    def test_redirects_ambiguous_responses_and_disconnect_are_never_retried(self):
        for status, response in [(307, b''), (503, b''), (200, b'<html>'),
                                 (200, b'{"ok":true,"submissions":[{"id":"pending"}]}'), (202, b'{}'),
                                 (200, b'{"ok":true,"submissions":[]}'),
                                 (200, json.dumps({'ok': True, 'submissions': [{'id': FIXTURE_KEY}]}).encode()),
                                 (200, b' ' * (segments.MAX_RECEIPT_BYTES + 1))]:
            with self.subTest(status=status):
                self.upstream.status = status
                self.upstream.read.return_value = response
                self.upstream.getheader.return_value = 'https://other.invalid/location'
                result, value, headers = self.request()
                self.assertEqual((result, value), (502, {'error': 'receipt_unknown'}))
                self.assertNotIn('Location', headers)
                self.https.assert_called_once_with('api.theintrodb.org', timeout=8)
                self.connection.request.assert_called_once()
                self.https.reset_mock()
        self.connection.getresponse.side_effect = TimeoutError()
        self.assertEqual(self.request()[:2], (502, {'error': 'receipt_unknown'}))
        self.connection.request.assert_called_once()


if __name__ == '__main__':
    unittest.main()
