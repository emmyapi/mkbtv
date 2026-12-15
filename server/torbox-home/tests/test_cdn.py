import io
import http.client
import json
import threading
import time
import unittest
from unittest.mock import patch

import guard
guard.LOG_STREAM = io.StringIO()  # keep test output readable

SPEEDTEST = {'success': True, 'data': [
    {'region': 'weur', 'name': 'store-068', 'url': 'https://store-068.weur.tb-cdn.st/dld/100MB.bin', 'closest': True},
    {'region': 'hare', 'name': 'bunnycdn', 'url': 'https://nexus.hare.tb-cdn.earth/dld/100MB.bin', 'closest': False},
    {'region': 'erth', 'name': 'cloudflare', 'url': 'https://nexus.erth.tb-cdn.earth/dld/100MB.bin', 'closest': False},
    {'region': 'NOT A CODE', 'name': 'junk'},
]}


class FakeTorBox:
    """Synthetic TorBox account settings; never touches the network."""

    def __init__(self):
        self.calls = []
        self.stored = None
        self.other = {'stremio_quality': [0, 1], 'seed_torrents': 1}
        self.put_result = {'success': True, 'data': None}
        self.ignore_put = False
        self.speedtest = SPEEDTEST
        self.read_failure = None

    def __call__(self, method, url, headers=None, body=None, timeout=None):
        self.calls.append((method, url, headers, body))
        if url.startswith(guard.TB + 'speedtest'):
            if isinstance(self.speedtest, Exception):
                raise self.speedtest
            return self.speedtest
        assert headers['Authorization'] == 'Bearer fake-key'
        if method == 'GET' and url == guard.TB + 'user/me?settings=true':
            if self.read_failure:
                raise self.read_failure
            return {'success': True, 'data': {'id': 1, 'settings': {**self.other, 'cdn_selection': self.stored}}}
        if method == 'PUT' and url == guard.TB + 'user/settings/editsettings':
            if isinstance(self.put_result, Exception):
                raise self.put_result
            if not self.ignore_put:
                self.stored = json.loads(body)['cdn_selection']
            return self.put_result
        raise AssertionError('Unexpected request ' + method + ' ' + url)

    def puts(self):
        return [json.loads(body) for method, _, _, body in self.calls if method == 'PUT']


class CdnTests(unittest.TestCase):
    def setUp(self):
        self.fake = FakeTorBox()
        self.g = guard.Guard('http://aio/private', 'http://guard', 'access', 'signing', 'fake-key', self.fake,
                             metadata_get=lambda _: {})

    def test_value_mapping_is_isolated_and_tolerant(self):
        self.assertEqual(guard.cdn_to_torbox('weur'), 'weur')
        self.assertEqual(guard.cdn_to_torbox('auto'), 'auto')
        for stored in (None, '', 'auto', 'AUTO'):
            self.assertEqual(guard.cdn_from_torbox(stored), 'auto')
        self.assertEqual(guard.cdn_from_torbox('WEUR'), 'weur')
        for stored in ('us-east-1', 7, ['weur']):
            self.assertIsNone(guard.cdn_from_torbox(stored))

    def test_state_reports_selection_raw_value_and_live_allowlist(self):
        self.fake.stored = 'hare'
        state = self.g.cdn_state()
        self.assertEqual(state, {'selection': 'hare', 'torbox_value': 'hare', 'allowed': ['auto', 'erth', 'hare', 'weur']})
        self.fake.stored = 'mystery-cdn'
        state = self.g.cdn_state()
        self.assertIsNone(state['selection'])
        self.assertEqual(state['torbox_value'], 'mystery-cdn')

    def test_change_sends_only_cdn_selection_and_returns_read_back(self):
        state = self.g.set_cdn('erth')
        self.assertEqual(self.fake.puts(), [{'cdn_selection': 'erth'}])
        self.assertEqual(state['selection'], 'erth')
        self.assertEqual(self.fake.other, {'stremio_quality': [0, 1], 'seed_torrents': 1})
        self.assertEqual(self.g.set_cdn('auto')['selection'], 'auto')
        self.assertEqual(self.fake.puts()[-1], {'cdn_selection': 'auto'})

    def test_values_outside_the_allowlist_never_reach_torbox(self):
        for value in ('ceur', 'WEUR', '', None, 1, 'weur ', '../x'):
            with self.assertRaises(guard.Rejected) as rejected:
                self.g.set_cdn(value)
            self.assertEqual(rejected.exception.status, 400)
        self.assertEqual(self.fake.puts(), [])

    def test_unreachable_speedtest_falls_back_to_documented_regions(self):
        self.fake.speedtest = guard.Rejected(503, 'Upstream unavailable')
        self.assertEqual(self.g.set_cdn('ceur')['selection'], 'ceur')
        with self.assertRaises(guard.Rejected):
            self.g.set_cdn('zzzz')

    def test_live_allowlist_is_cached(self):
        self.g.set_cdn('weur')
        self.g.set_cdn('hare')
        self.assertEqual(sum(1 for _, url, _, _ in self.fake.calls if 'speedtest' in url), 1)

    def test_unconfirmed_change_reports_read_back(self):
        self.fake.stored = 'weur'
        self.fake.ignore_put = True
        with self.assertRaises(guard.Rejected) as rejected:
            self.g.set_cdn('hare')
        self.assertEqual(rejected.exception.status, 502)
        self.assertEqual(rejected.exception.extra, {'selection': 'weur', 'torbox_value': 'weur'})

    def test_refused_or_unverifiable_change_is_a_stable_error(self):
        self.fake.put_result = {'success': False, 'error': 'BAD_REQUEST'}
        with self.assertRaises(guard.Rejected) as refused:
            self.g.set_cdn('hare')
        self.assertEqual((refused.exception.status, refused.exception.reason), (502, 'TorBox rejected the CDN change'))
        self.fake.put_result = {'success': True}
        self.fake.read_failure = guard.Rejected(503, 'Upstream unavailable')
        with self.assertRaises(guard.Rejected) as unverified:
            self.g.set_cdn('hare')
        self.assertEqual((unverified.exception.status, unverified.exception.reason),
                         (502, 'TorBox did not confirm the CDN change'))

    def test_successful_change_drops_resolved_links_only_after_torbox_accepts(self):
        selection = ('a' * 40, 'x.mkv', None, None)
        self.g.resolved[selection] = (time.monotonic() + 30, 'https://old.weur.tb-cdn.st/x')
        self.fake.put_result = guard.Rejected(503, 'Upstream refused the request')
        with self.assertRaises(guard.Rejected):
            self.g.set_cdn('hare')
        self.assertIn(selection, self.g.resolved)
        self.fake.put_result = {'success': True}
        self.g.set_cdn('hare')
        self.assertEqual(self.g.resolved, {})


class CdnHttpTests(unittest.TestCase):
    def setUp(self):
        self.fake = FakeTorBox()
        self.fake.stored = 'weur'
        self.g = guard.Guard('http://aio/private', 'http://guard', 'access', 'signing', 'fake-key', self.fake,
                             metadata_get=lambda _: {})
        self.server = guard.make_server(self.g, '127.0.0.1', 0)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.addCleanup(self.thread.join)
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)

    def call(self, method, path, body=None, headers=None):
        connection = http.client.HTTPConnection('127.0.0.1', self.server.server_port, timeout=5)
        try:
            connection.request(method, path, body=body, headers=headers or {})
            response = connection.getresponse()
            return response.status, json.loads(response.read() or b'null')
        finally:
            connection.close()

    def post(self, value, content_type='application/json'):
        body = value if isinstance(value, bytes) else json.dumps(value).encode()
        return self.call('POST', '/access/cdn', body, {'Content-Type': content_type})

    def test_get_and_post_under_the_access_prefix(self):
        self.assertEqual(self.call('GET', '/access/cdn'),
                         (200, {'selection': 'weur', 'torbox_value': 'weur', 'allowed': ['auto', 'erth', 'hare', 'weur']}))
        status, state = self.post({'selection': 'erth'})
        self.assertEqual((status, state['selection']), (200, 'erth'))
        self.assertEqual(self.fake.puts(), [{'cdn_selection': 'erth'}])

    def test_wrong_access_key_and_methods_never_reach_torbox(self):
        self.assertEqual(self.call('GET', '/wrong/cdn')[0], 404)
        self.assertEqual(self.call('POST', '/wrong/cdn', b'{}', {'Content-Type': 'application/json'})[0], 404)
        self.assertEqual(self.call('POST', '/access/manifest.json', b'{}', {'Content-Type': 'application/json'})[0], 405)
        self.assertEqual(self.fake.calls, [])

    def test_malformed_bodies_are_stable_json_errors(self):
        cases = [
            (self.post({'selection': 'erth'}, 'text/plain'), 415),
            (self.post(b'{not json'), 400),
            (self.post(b'\xff\xfe'), 400),
            (self.post(['erth']), 400),
            (self.post({'selection': 'erth', 'extra': 1}), 400),
            (self.post({'selection': 'zzzz'}), 400),
            (self.post({'selection': 'x' * 2000}), 413),
        ]
        for (status, body), expected in cases:
            self.assertEqual(status, expected)
            self.assertIsInstance(body['error'], str)
        self.assertEqual(self.fake.puts(), [])

    def test_request_log_names_route_and_status_without_secrets(self):
        stream = io.StringIO()
        with patch.object(guard, 'LOG_STREAM', stream):
            token = self.g.sign({'h': 'a' * 40, 'f': 'Show.S01E01.mkv', 's': 1, 'e': 1, 't': int(time.time()) + 60})
            self.call('GET', '/access/play/' + token)
            self.call('GET', '/access/cdn')
            # The handler logs after its response has reached the client.
            deadline = time.monotonic() + 2
            while stream.getvalue().count('"request"') < 2 and time.monotonic() < deadline:
                time.sleep(0.01)
        lines = [json.loads(line) for line in stream.getvalue().splitlines()]
        requests = [line for line in lines if line['event'] == 'request']
        self.assertEqual([(line['route'], type(line['status'])) for line in requests], [('play', int), ('cdn', int)])
        text = stream.getvalue()
        for secret in ('access', token, 'fake-key', 'a' * 40):
            self.assertNotIn(secret, text)

    def test_unconfirmed_change_returns_read_back_in_error(self):
        self.fake.ignore_put = True
        status, body = self.post({'selection': 'hare'})
        self.assertEqual(status, 502)
        self.assertEqual(body, {'selection': 'weur', 'torbox_value': 'weur', 'error': 'TorBox did not confirm the CDN change'})


if __name__ == '__main__':
    unittest.main()
