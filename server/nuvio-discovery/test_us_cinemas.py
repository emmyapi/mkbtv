from contextlib import closing
from datetime import datetime, timedelta, timezone
from io import BytesIO
import json
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import patch
from urllib.error import HTTPError

import us_cinemas as c


NOW = datetime(2026, 11, 29, 6, 30, tzinfo=timezone.utc)
REGION = 'la-central'
LOCAL = '2026-11-28'
VENUE = 'regal-la-live'
FILM = 'tt1234567'
LAST_START = int(datetime(2026, 11, 29, 7, 15, tzinfo=timezone.utc).timestamp())
EXPECTED = [(FILM, 'cinema', LOCAL, '2026-11-29', LAST_START)]
NEXT = '2026-11-29'
NEXT_START = int(datetime(2026, 11, 29, 17, tzinfo=timezone.utc).timestamp())


def board():
    return {
        'region': REGION, 'timezone': 'America/Los_Angeles', 'data_as_of': (NOW - timedelta(hours=2)).isoformat(),
        'counts': {'venues': 1, 'films': 1, 'screenings': 1},
        'venues': [{'id': VENUE, 'region': REGION, 'platform': 'regal', 'website': 'https://www.regmovies.com/test'}],
        'films': [{'imdbId': FILM, 'tmdbId': 123, 'key': 'tmdb-123', 'title': 'New Movie', 'year': 2026}],
        'screenings': [{'venueId': VENUE, 'filmKey': 'tmdb-123', 'nightOf': LOCAL,
                        'startsAt': LOCAL + 'T23:15:00-08:00', 'tags': ['imax'], 'confidence': 'single-source',
                        'source_tier': 'licensed-feed', 'verified_at': (NOW - timedelta(hours=3)).isoformat(),
                        'freshness': {'status': 'current', 'retained': False, 'source_status': 'ok',
                                      'stale_after_hours': 24}}],
    }


def next_board():
    result = board()
    result['screenings'][0].update(nightOf=NEXT, startsAt=NEXT + 'T09:00:00-08:00')
    return result


class Response(BytesIO):
    status = 200
    headers = {'ETag': '"my-etag"'}

    def __init__(self, request, data):
        super().__init__(data)
        self.url = request.full_url


class SceneFTests(unittest.TestCase):
    def setUp(self):
        clock = patch.object(c, '_now', return_value=NOW)
        clock.start()
        self.addCleanup(clock.stop)
        self.tmp = TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.provider = SimpleNamespace(root=self.root)
        with closing(sqlite3.connect(self.root / 'catalog.sqlite3')) as db, db:
            db.executescript("""
                CREATE TABLE title(id INTEGER PRIMARY KEY,imdb_id TEXT,type,subtype,name,original,year,adult);
                CREATE TABLE aka(title_id,name,PRIMARY KEY(title_id,name)) WITHOUT ROWID;
                INSERT INTO title VALUES(1234567,'tt1234567','movie','movie','New Movie','Titre',2026,0);
                INSERT INTO aka VALUES(1234567,'Alias');
            """)

    def rows(self, data, now=NOW, day=LOCAL):
        evidence = c._project(json.dumps(data).encode(), REGION, day)
        return c._signals(evidence, self.root, self.root, day, now)

    def test_current_local_day_only_with_a_future_start_and_correct_offset(self):
        data = board()
        self.assertEqual(EXPECTED, self.rows(data))
        data['films'][0]['title'] = 'Alias'
        self.assertEqual(EXPECTED, self.rows(data))
        for start in (LOCAL + 'T21:00:00-08:00', '2026-11-29T12:00:00-08:00', LOCAL + 'T23:15:00-07:00',
                      LOCAL + 'T23:15:00', 'invalid'):
            with self.subTest(start=start):
                data['screenings'][0]['startsAt'] = start
                self.assertEqual([], self.rows(data))

    def test_expiry_is_last_start_utc_date_capped_by_verification(self):
        early = datetime(2026, 11, 28, 16, tzinfo=timezone.utc)
        data = board()
        data['data_as_of'] = (early - timedelta(hours=1)).isoformat()
        data['screenings'][0]['verified_at'] = (early - timedelta(hours=22)).isoformat()
        cutoff = int((early + timedelta(hours=2)).timestamp())
        self.assertEqual([(FILM, 'cinema', LOCAL, LOCAL, cutoff)], self.rows(data, now=early))
        data['screenings'][0]['verified_at'] = (early - timedelta(hours=1)).isoformat()
        morning = dict(data['screenings'][0], startsAt=LOCAL + 'T09:00:00-08:00')
        data['screenings'].append(morning)
        data['counts']['screenings'] += 1
        self.assertEqual(EXPECTED, self.rows(data, now=early))

    def test_consecutive_days_bridge_last_show_but_never_start_a_presale(self):
        past = board()
        past['screenings'][0]['startsAt'] = LOCAL + 'T21:00:00-08:00'
        tomorrow = c._project(json.dumps(next_board()), REGION, NEXT)
        today = c._project(json.dumps(past), REGION, LOCAL)
        for current in (today, c._project(json.dumps(board()), REGION, LOCAL)):
            self.assertEqual([(FILM, 'cinema', LOCAL, NEXT, NEXT_START)],
                             c._signals(current, self.root, self.root, LOCAL, NOW, tomorrow))
        first_day_empty = dict(today, rows=[])
        self.assertEqual([], c._signals(first_day_empty, self.root, self.root, LOCAL, NOW, tomorrow))
        at_start = datetime.fromtimestamp(NEXT_START, timezone.utc)
        self.assertEqual([], c._signals(today, self.root, self.root, LOCAL, at_start, tomorrow))

    def test_continuation_requires_both_fresh_programs_and_matching_identity(self):
        today = c._project(json.dumps(board()), REGION, LOCAL)
        tomorrow = next_board()
        later = c._project(json.dumps(tomorrow), REGION, NEXT)
        for lost in (None, dict(later, rows=[]), dict(later, as_of=(NOW - timedelta(days=1)).isoformat())):
            self.assertEqual(EXPECTED, c._signals(today, self.root, self.root, LOCAL, NOW, lost))
        for flag in ('status', 'retained'):
            changed = next_board()
            changed['screenings'][0]['freshness'][flag] = 'stale' if flag == 'status' else True
            later = c._project(json.dumps(changed), REGION, NEXT)
            self.assertEqual(EXPECTED, c._signals(today, self.root, self.root, LOCAL, NOW, later))
        tomorrow['films'][0].update(tmdbId=456, key='tmdb-456')
        tomorrow['screenings'][0]['filmKey'] = 'tmdb-456'
        conflict = c._project(json.dumps(tomorrow), REGION, NEXT)
        self.assertEqual(EXPECTED, c._signals(today, self.root, self.root, LOCAL, NOW, conflict))
        for constrained in ('today', 'tomorrow'):
            days = {'today': board(), 'tomorrow': next_board()}
            days[constrained]['screenings'][0]['freshness']['stale_after_hours'] = 4
            cutoff = int((NOW + timedelta(hours=1)).timestamp())
            first = c._project(json.dumps(days['today']), REGION, LOCAL)
            second = c._project(json.dumps(days['tomorrow']), REGION, NEXT)
            self.assertEqual([(FILM, 'cinema', LOCAL, NEXT, cutoff)],
                             c._signals(first, self.root, self.root, LOCAL, NOW, second))

    def test_bad_venue_or_incomplete_board_is_not_an_authoritative_snapshot(self):
        for changes in ({'website': 'https://www.regmovies.com.example/'}, {'website': 'http://www.regmovies.com/'},
                        {'region': 'other'}, {'platform': 'cinemark'}, {'id': 'bad /id'}):
            with self.subTest(changes=changes):
                sample = board()
                sample['venues'][0].update(changes)
                with self.assertRaises(c.ProviderError):
                    self.rows(sample)
        for field, value in [('region', 'uk'), ('timezone', 'UTC'), ('counts', {}), ('films', {}), ('data_as_of', '')]:
            with self.subTest(field=field), self.assertRaises(c.ProviderError):
                self.rows(dict(board(), **{field: value}))

    def test_selects_all_verified_chain_venues_and_rejects_ambiguous_venue_ids(self):
        data = board()
        venue = dict(data['venues'][0], id='century-square', name='Century Movie House', platform='cinemark',
                     website='https://www.cinemark.com/theatres/century-square')
        data['venues'].append(venue)
        data['counts']['venues'] = 2
        data['screenings'][0]['venueId'] = venue['id']
        self.assertEqual(EXPECTED, self.rows(data))
        data['venues'].append(dict(venue, platform='amc'))
        data['counts']['venues'] = 3
        self.assertEqual([], self.rows(data))

    def test_stale_board_is_unavailable_and_individual_stale_or_disputed_shows_do_not_count(self):
        for offset in (timedelta(hours=-24), timedelta(hours=1)):
            with self.subTest(offset=offset), self.assertRaises(c.ProviderError):
                self.rows(dict(board(), data_as_of=(NOW + offset).isoformat()))
        for changes in [{'confidence': 'disputed'}, {'source_tier': 'unknown'}, {'nightOf': '2026-11-30'},
                        {'verified_at': (NOW - timedelta(hours=24)).isoformat()}, {'tags': ['repertory']},
                        {'verified_at': (NOW + timedelta(hours=1)).isoformat()}, {'venueId': 'regency-koreatown'}]:
            with self.subTest(changes=changes):
                data = board()
                data['screenings'][0].update(changes)
                self.assertEqual([], self.rows(data))
        for changes in ({'retained': True}, {'status': 'stale'}, {'source_status': 'down'}, {'stale_after_hours': None}):
            data = board()
            data['screenings'][0]['freshness'].update(changes)
            self.assertEqual([], self.rows(data))

    def test_explicit_movie_identity_and_original_feature_required(self):
        for changes in [{'imdbId': None}, {'imdbId': 'tt7654321'}, {'year': 2010}, {'year': 2025},
                        {'key': 'tmdb-987'}, {'title': 'New Movie Re-release'}, {'title': 'Wrong name'}]:
            with self.subTest(changes=changes):
                data = board()
                data['films'][0].update(changes)
                self.assertEqual([], self.rows(data))
        for subtype, adult in [('movie', 1), ('tvMovie', 0), ('short', 0), ('tvSeries', 0)]:
            with closing(sqlite3.connect(self.root / 'catalog.sqlite3')) as db, db:
                db.execute('UPDATE title SET subtype=?, adult=?', (subtype, adult))
            self.assertEqual([], self.rows(board()))

    def test_conflicting_mappings_within_or_outside_a_board(self):
        for changes in ({'imdbId': 'tt7654321'}, {'key': 'tmdb-777', 'tmdbId': 777}):
            data = board()
            data['films'].append(dict(data['films'][0], **changes))
            data['counts']['films'] += 1
            self.assertEqual([], self.rows(data))
        with closing(sqlite3.connect(self.root / 'feeds.sqlite3')) as feeds, feeds:
            feeds.executescript("""
              CREATE TABLE feed(key TEXT PRIMARY KEY);
              CREATE TABLE member(key TEXT,type TEXT,tmdb_type TEXT,tmdb_id INTEGER,imdb_id TEXT);
              INSERT INTO feed VALUES('chart');
            """)
            for number, imdb in ((123, 'tt7654321'), (777, FILM)):
                feeds.execute('DELETE FROM member')
                feeds.execute("INSERT INTO member VALUES('chart','movie','movie',?,?)", (number, imdb))
                feeds.commit()
                self.assertEqual([], self.rows(board()))
            feeds.execute('DELETE FROM member')
        with closing(sqlite3.connect(self.root / 'movie-releases.sqlite3')) as releases, releases:
            releases.execute('CREATE TABLE movie_release(tmdb_id TEXT PRIMARY KEY,imdb_id TEXT UNIQUE)')
            releases.execute("INSERT INTO movie_release VALUES('123','tt7654321')")
        self.assertEqual([], self.rows(board()))

    def test_conditional_read_revalidates_after_last_show_and_never_reuses_another_date(self):
        data = json.dumps(board()).encode()
        recorded = []

        def endpoint(request, timeout):
            recorded.append((request.full_url, request.get_header('If-none-match')))
            if len(recorded) != 1:
                raise HTTPError(request.full_url, 304, '', {}, None)
            return Response(request, data)

        with patch.object(c, 'OPEN', side_effect=endpoint):
            self.assertEqual(c._fetch(self.provider, REGION, LOCAL), c._fetch(self.provider, REGION, LOCAL))
            cached = c._fetch(self.provider, REGION, LOCAL)
            self.assertEqual([], c._signals(cached, self.root, self.root, LOCAL, datetime.fromtimestamp(LAST_START, timezone.utc)))
            with self.assertRaises(c.ProviderError):
                c._fetch(self.provider, REGION, '2026-11-29')
        self.assertEqual([None, '"my-etag"', '"my-etag"', None], [etag for _, etag in recorded])
        self.assertEqual(1, len(list((self.root / 'seasonal').iterdir())))

    def test_endpoint_is_bounded_and_redirects_are_rejected(self):
        with patch.object(c, 'OPEN') as endpoint, self.assertRaises(c.ProviderError):
            c._fetch(self.provider, '../unexpected', LOCAL)
        endpoint.assert_not_called()
        for status in (302, 500):
            def blocked(request, timeout):
                raise HTTPError(request.full_url, status, '', {}, None)
            with patch.object(c, 'OPEN', side_effect=blocked), self.assertRaises(c.ProviderError):
                c._fetch(self.provider, REGION, LOCAL)
        with patch.object(c, 'MAX_BYTES', 12), patch.object(c, 'OPEN', side_effect=lambda req, timeout: Response(req, b'x' * 13)):
            with self.assertRaises(c.ProviderError):
                c._fetch(self.provider, REGION, LOCAL)

    def test_deadline_or_temporary_error_preserves_last_good_board(self):
        def response(request, timeout):
            return Response(request, json.dumps(board()).encode())

        with patch.object(c, 'OPEN', side_effect=response):
            c._fetch(self.provider, REGION, LOCAL)
        cache, = (self.root / 'seasonal').iterdir()
        prior = cache.read_bytes()
        with patch.object(c, 'OPEN', side_effect=response), patch.object(c.time, 'monotonic', side_effect=[0, 11, 11]):
            with self.assertRaises(c.ProviderError):
                c._fetch(self.provider, REGION, LOCAL)
        self.assertEqual(prior, cache.read_bytes())
        with patch.object(c, 'OPEN', side_effect=HTTPError(c.ENDPOINT, 503, '', {}, None)):
            with self.assertRaises(c.ProviderError):
                c._fetch(self.provider, REGION, LOCAL)
        self.assertEqual(prior, cache.read_bytes())

    def test_regional_requests_use_their_own_civil_date_and_fail_independently(self):
        calls = []
        evidence = c._project(json.dumps(board()).encode(), REGION, LOCAL)

        def fetch(provider, region, day, *, retain_on_error=False):
            calls.append((region, day))
            if region == REGION and not retain_on_error:
                return evidence
            if region == 'newyork':
                return {'as_of': NOW.isoformat(), 'rows': []}
            raise c.ProviderError('network failure')

        with patch.object(c, '_now', return_value=NOW), patch.object(c, '_fetch', side_effect=fetch):
            with self.assertLogs(c.__name__, 'WARNING'):
                signals = dict(c.collect_us_cinemas(self.provider, self.root, NOW.date()))
        self.assertEqual({'scenef-la-central': EXPECTED, 'scenef-newyork': []}, signals)
        self.assertEqual([('la-central', LOCAL), ('la-central', NEXT), ('newyork', NEXT),
                          ('miami', NEXT), ('oahu', LOCAL)], calls)

    def test_two_etag_slots_and_transient_extension_do_not_resurrect_a_cancellation(self):
        def success(request, timeout):
            return Response(request, json.dumps(next_board() if NEXT in request.full_url else board()).encode())

        with patch.object(c, 'OPEN', side_effect=success):
            first = c._fetch(self.provider, REGION, LOCAL)
            second = c._fetch(self.provider, REGION, NEXT)
        cache = self.root / 'seasonal'
        self.assertEqual(2, len(list(cache.iterdir())))
        with patch.object(c, 'OPEN', side_effect=TimeoutError()):
            self.assertEqual(second, c._fetch(self.provider, REGION, NEXT, retain_on_error=True))
            with self.assertRaises(c.ProviderError):
                c._fetch(self.provider, REGION, LOCAL)
        expired = dict(second, as_of=(NOW - timedelta(days=1)).isoformat())
        self.assertEqual(EXPECTED, c._signals(first, self.root, self.root, LOCAL, NOW, expired))
        cancelled = next_board()
        cancelled['screenings'].clear()
        cancelled['counts']['screenings'] = 0

        def removal(request, timeout):
            response = Response(request, json.dumps(cancelled).encode())
            response.headers = {}
            return response

        with patch.object(c, 'OPEN', side_effect=removal):
            self.assertEqual([], c._fetch(self.provider, REGION, NEXT)['rows'])
        with patch.object(c, 'OPEN', side_effect=HTTPError(c.ENDPOINT, 503, '', {}, None)):
            self.assertEqual([], c._fetch(self.provider, REGION, NEXT, retain_on_error=True)['rows'])
        with patch.object(c, 'OPEN', side_effect=success):
            c._fetch(self.provider, REGION, '2026-11-30')
        self.assertEqual(2, len(list(cache.iterdir())))
