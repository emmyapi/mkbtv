from contextlib import closing
from datetime import date, datetime, timezone
from io import BytesIO
import json
import os
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, patch
from urllib.error import HTTPError
from urllib.parse import urlencode

import release_providers as p


TODAY = date(2026, 11, 29)
STAMP = int(datetime(2026, 11, 29, 12, tzinfo=timezone.utc).timestamp())
IMDB = 'tt0133093'


def tmdb():
    return {'id': 603, 'imdb_id': IMDB,
            'release_dates': {'results': [
                {'iso_3166_1': 'US', 'release_dates': [
                    {'type': 1, 'release_date': '1999-02-20T00:00:00.000Z'},
                    {'type': 3, 'release_date': '1999-03-31T00:00:00.000Z', 'certification': 'R'},
                    {'type': 4, 'release_date': '2000-08-02T00:00:00.000Z', 'certification': 'PG'}]},
                {'iso_3166_1': 'DK', 'release_dates': [
                    {'type': 2, 'release_date': '1999-03-26T00:00:00.000Z'},
                    {'type': 5, 'release_date': '1999-11-20T00:00:00.000Z'}]}]},
            'watch/providers': {'results': {'NZ': {'flatrate': [{'provider_id': 1, 'provider_name': 'Stream'}]}}}}


def watch_page(rows, number=603):
    html = f'<html><head><link rel="canonical" href="{p.d.TMDB}/movie/{number}-the-matrix/watch"></head>'
    for label, country, url in rows:
        link = 'https://click.justwatch.com/a?' + urlencode({'r': url, 'uct_country': country})
        html += f'<div class="ott_provider"><h3>{label}</h3><div><ul class="providers"><li><a href="{link}">offer</a></li></ul></div></div>'
    return (html + '</html>').encode()


def sf(imdb=IMDB, coming=False, purchase=True, coming_at=None):
    movie = {'__typename': 'Movie', 'slug': 'the-matrix', 'url': p.SF + 'the-matrix', 'imdbId': imdb,
             'isComing': coming, 'isPurchasable': purchase, 'comingAt': coming_at}
    cache = {'ROOT_QUERY': {'media({"locale":"da","slug":"the-matrix"})@disableAuth': {'__ref': 'Movie:12'}},
             'Movie:12': movie, 'Movie:99': dict(movie, imdbId=IMDB, isComing=False, isPurchasable=True)}
    return ('<script id="__APOLLO_STATE__" type="application/json">' + json.dumps({'cache': cache}) + '</script>').encode()


class ReleaseProviderTests(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.provider = Mock(root=Path(temp.name))
        self.env = patch.dict(os.environ, {'TMDB_READ_ACCESS_TOKEN': '', 'TMDB_API_KEY': '', 'MOVIE_OF_THE_NIGHT_API_KEY': '', 'WATCHMODE_API_KEY': ''})
        self.env.start()
        self.addCleanup(self.env.stop)
        clock = patch.object(p.time, 'time', return_value=STAMP)
        self.wall_clock = clock.start()
        self.addCleanup(clock.stop)
        self.client = p._client(self.provider)
        self.client.open = Mock(side_effect=AssertionError('unexpected HTTP'))
        self.provider.request.side_effect = p.ProviderError('public page unavailable')

    def evidence(self, **kwargs):
        facts = {'uid': IMDB, 'number': '603', 'imdb': IMDB, 'today': TODAY, 'theatrical': '2026-11-01'}
        facts.update(kwargs)
        with patch.object(p.time, 'time', return_value=STAMP):
            return dict(p.title_evidence(self.provider, self.provider.root, **facts))

    def full_feed(self, key='hulu', kind='movie', source='watchmode-us-sub', stamp=STAMP, imdb=IMDB, number=603):
        with closing(sqlite3.connect(self.provider.root / 'feeds.sqlite3')) as db, db:
            db.execute('CREATE TABLE IF NOT EXISTS feed(key TEXT,source TEXT,updated_at INTEGER)')
            db.execute('CREATE TABLE IF NOT EXISTS member(key TEXT,type TEXT,imdb_id TEXT,tmdb_id INTEGER,tmdb_type TEXT)')
            db.execute('INSERT INTO feed VALUES (?,?,?)', (key, source, stamp))
            db.execute('INSERT INTO member VALUES (?,?,?,?,?)', (key, kind, imdb, number, 'movie'))

    def api(self, data):
        os.environ['TMDB_READ_ACCESS_TOKEN'] = 'owned-read-token'
        self.client.open.side_effect = lambda *args, **kw: BytesIO(json.dumps(data).encode())

    def test_one_authenticated_request_supplies_worldwide_typed_dates_certificate_and_separate_observations(self):
        self.api(tmdb())
        self.assertEqual(('1999-03-26', '1999-11-20', 'R'), p.official_dates(self.provider, '603', IMDB))
        sources = self.evidence()
        self.assertEqual([(IMDB, 'home', '2026-11-29', '2027-05-26')], sources['justwatch'])
        self.client.open.assert_called_once()
        request = self.client.open.call_args.args[0]
        self.assertEqual('Bearer owned-read-token', request.get_header('Authorization'))
        self.assertNotIn('owned-read-token', request.full_url)
        self.assertNotIn('owned-read-token', str(self.client.cache))
        self.assertFalse(p.NoRedirect().redirect_request(request, None, 302, None, {}, 'https://other.invalid'))

    def test_public_fallback_filters_country_and_media(self):
        body = watch_page([('Stream', 'dk', 'https://example.org/play/123'), ('Buy', 'dk', p.SF + 'the-matrix'),
                           ('Rent', 'gb', 'https://another.org/movie'), ('Trailer', 'dk', 'https://another.org/play')])
        self.provider.request.side_effect = lambda url, parse, *args, **kw: parse(body)
        self.full_feed()
        self.client.open.side_effect = lambda request, **kw: BytesIO(sf())
        sources = self.evidence()
        self.assertEqual({'watchmode', 'justwatch', 'sf-anytime'}, sources.keys())
        self.assertEqual([(IMDB, 'home', TODAY.isoformat(), None)], sources['sf-anytime'])
        self.assertEqual(p.SF + 'the-matrix', self.client.open.call_args.args[0].full_url)
        with self.assertRaises(p.ProviderError):
            p._watch_page(body, '604', 'DK')

    def test_bounded_public_fallback_matches_actual_movie_origin_and_stops_on_playable_market(self):
        meta = {'@type': 'Movie', 'url': p.d.TMDB + '/movie/603-the-matrix',
                'countryOfOrigin': [{'@type': 'Country', 'name': 'India'}]}
        body = (watch_page([]) + b'<script type="application/ld+json">' + json.dumps(meta).encode()
                + b'</script><script>var ott_country_datasource = new kendo.data.DataSource({\n'
                  b'data: [{"country_code":"IN","native_name":"India"}],\n})</script>')
        calls = []
        def load(url, parse, *args, **kwargs):
            market = url.split('locale=')[1]
            calls.append(market)
            return parse(body if market == 'DK' else watch_page([('Stream', 'in', 'https://in.example/watch')]))

        self.provider.request.side_effect = load
        self.assertIn('justwatch', self.evidence())
        self.assertEqual(['DK', 'IN'], calls)
        calls.clear()
        self.provider.request.side_effect = lambda url, parse, *args, **kw: (
            calls.append(url.split('locale=')[1]) or parse(body))
        self.assertEqual({}, self.evidence())
        self.assertEqual(['DK', 'IN', 'US'], calls)

    def test_unavailable_or_malformed_danish_page_still_checks_us(self):
        for failure in (p.d.DiscoveryError('UPSTREAM_HTTP_404'), b'<html>invalid</html>'):
            with self.subTest(failure=failure):
                markets = []

                def load(url, parse, *args, **kw):
                    market = url.split('locale=')[1]
                    markets.append(market)
                    if market == 'DK':
                        if isinstance(failure, Exception):
                            raise failure
                        return parse(failure)
                    return parse(watch_page([('Stream', 'us', 'https://us.example/watch')]))

                self.provider.request.side_effect = load
                self.assertIn('justwatch', self.evidence())
                self.assertEqual(['DK', 'US'], markets)

    def test_scoped_private_setting_lookup_and_catalog_fallback(self):
        state = self.provider.root
        catalog = state / 'household' / 'catalog'
        catalog.mkdir(parents=True)
        (catalog.parent / '.env.local').write_text('WATCHMODE_API_KEY="household" # comment\nTMDB_API_KEY=wrong-scope\n')
        (state / '.env.local').write_text('TMDB_READ_ACCESS_TOKEN=local-token\nUNUSED_KEY="malformed\n')
        self.assertEqual('local-token', p._setting('TMDB_READ_ACCESS_TOKEN', state))
        self.assertEqual('', p._setting('TMDB_API_KEY', state))
        self.assertEqual('household', p._setting('WATCHMODE_API_KEY', state, catalog, catalog.parent))
        os.environ['WATCHMODE_API_KEY'] = 'environment'
        self.assertEqual('environment', p._setting('WATCHMODE_API_KEY', state, catalog, catalog.parent))
        (state / '.env.local').write_text('TMDB_API_KEY="malformed\n')
        with self.assertRaisesRegex(p.ProviderError, 'unreadable private provider setting'):
            p._setting('TMDB_API_KEY', state)
        self.assertIsNone(p.catalog_movie(catalog, None))
        (catalog / 'catalog.sqlite3').write_bytes(b'not a database')
        self.assertIsNone(p.catalog_movie(catalog, IMDB))

    def test_v3_key_reaches_only_the_tmdb_transport_and_never_cache_or_failures(self):
        key = 'a' * 32
        os.environ['TMDB_API_KEY'] = key
        seen = []

        def api_get(request, timeout):
            seen.append(request.full_url)
            raise HTTPError(request.full_url, 401, 'denied', {}, None)

        self.client.open.side_effect = api_get
        with self.assertRaises(p.ProviderError) as error:
            p.official_dates(self.provider, '603')
        self.assertEqual(1, len(seen))
        self.assertTrue(seen[0].startswith(p.TMDB_API + '/movie/603?'))
        self.assertIn('api_key=' + key, seen[0])
        self.assertNotIn(key, str(error.exception))
        self.assertNotIn(key, str(self.client.cache))
        self.evidence()
        self.assertNotIn(key, str(self.provider.request.call_args))
        self.assertEqual(1, len(seen))

    def test_premiere_day_refetches_official_dates_and_offers_despite_unexpired_hourly_cache(self):
        movie = tmdb()
        release = {'type': 4, 'release_date': '2026-11-30T00:00:00.000Z'}
        movie['release_dates'] = {'results': [{'iso_3166_1': 'US', 'release_dates': [release]}]}
        self.api(movie)
        self.wall_clock.return_value = STAMP + 12 * 3600 - 1
        self.assertEqual('2026-11-30', p.official_dates(self.provider, '603', IMDB)[1])
        release['release_date'] = '2026-12-10T00:00:00.000Z'
        movie['watch/providers']['results'] = {}
        self.wall_clock.return_value += 2
        self.assertEqual('2026-12-10', p.official_dates(self.provider, '603', IMDB)[1])
        self.assertEqual([], p._tmdb(self.provider, '603', IMDB)['watch/providers'])
        self.assertEqual(2, self.client.open.call_count)

    def test_official_aliases_validate_both_directions_and_reuse_typed_movie_response(self):
        self.api(tmdb())
        find = {'movie_results': [{'media_type': 'movie', 'id': 603}], 'tv_results': []}
        movie = tmdb()
        self.client.open.side_effect = lambda req, **kw: BytesIO(
            json.dumps(find if '/find/' in req.full_url else movie).encode())
        self.assertEqual('603', p.official_number(self.provider, IMDB))
        self.assertEqual(IMDB, p.official_imdb(self.provider, '603'))
        self.assertEqual('1999-11-20', p.official_dates(self.provider, '603', IMDB)[1])
        self.assertEqual(2, self.client.open.call_count)
        self.assertIn('/find/' + IMDB + '?external_source=imdb_id', self.client.open.call_args_list[0].args[0].full_url)
        self.client.cache.clear()
        movie['imdb_id'] = 'tt9876543'
        with self.assertRaises(p.IdentityConflict):
            p.official_number(self.provider, IMDB)
        self.client.cache.clear()
        movie['imdb_id'] = 'tt1/wrong'
        self.assertIsNone(p.official_imdb(self.provider, '603'))
        self.assertIsNone(p.official_number(self.provider, IMDB))
        self.client.cache.clear()
        find['tv_results'] = [{'id': 127}]
        with self.assertRaises(p.IdentityConflict):
            p.official_number(self.provider, IMDB)
        self.assertIsNone(p.official_number(self.provider, 'unsafe/id'))

    def test_live_rentals_combine_distinct_known_merchants_with_shortest_retention(self):
        self.provider.request.side_effect = lambda url, parse, *args, **kw: parse(
            watch_page([('Rent', 'dk', 'https://www.amazon.de/movie/1')]))
        os.environ['WATCHMODE_API_KEY'] = 'test-key'
        store = {'web_url': 'https://tv.apple.com/dk/item', 'region': 'DK', 'type': 'rent',
                 'name': 'Apple TV Store', 'source_id': 45}
        self.client.open.side_effect = [BytesIO(b'{"quota":2500,"quotaUsed":800}'), BytesIO(json.dumps([store]).encode())]
        self.assertEqual({'justwatch+watchmode': [(IMDB, 'home', TODAY.isoformat(), '2026-12-28')]}, self.evidence())
        for other in [[('rent', 'prime')], [('buy', 'apple')], [('rent', 'another unknown marketplace')]]:
            self.assertIsNone(p._pooled_rentals({'justwatch': [('rent', 'amazon.de')], 'movie-of-the-night': other}, IMDB, TODAY))
        self.assertEqual('2027-05-26', p._pooled_rentals({'justwatch': [('rent', 'youtube.com')],
                          'movie-of-the-night': [('rent', 'apple')]}, IMDB, TODAY)[1][0][3])

    def test_malformed_dates_do_not_erase_offers_or_turn_into_dates(self):
        movie = tmdb()
        movie['release_dates']['results'][0]['release_dates'][0]['release_date'] = 'broken'
        self.api(movie)
        with self.assertRaises(p.ProviderError):
            p.official_dates(self.provider, '603')
        self.assertIn('justwatch', self.evidence())
        self.assertEqual(1, self.client.open.call_count)

    def test_identifier_conflict_rejects_lookalike_even_when_cache_already_contains_it(self):
        self.api(tmdb())
        p.official_dates(self.provider, '603', IMDB)
        with self.assertRaises(p.IdentityConflict):
            p.official_dates(self.provider, '603', 'tt9999999')
        self.assertEqual({}, self.evidence(uid='tt9999999', imdb='tt9999999'))
        self.provider.request.assert_not_called()

    def test_recent_buy_or_single_rental_is_not_playability_even_many_regions_or_duplicates(self):
        recent = date(2026, 11, 1)
        for offers in [[('buy', 'a'), ('buy', 'b')], [('buy', 'a'), ('rent', 'a')],
                       [('rent', 'a'), ('rent', 'a'), ('buy', 'b')], [('rent', 'google play movies'), ('rent', 'youtube.com')]]:
            self.assertFalse(p._playable(offers, recent, TODAY))
            self.assertFalse(p._playable(offers, None, TODAY))
        self.assertFalse(p._playable([('rent', 'a'), ('rent', 'b')], recent, TODAY))
        self.assertFalse(p._playable([('rent', 'cineplex'), ('rent', 'pineapple')], None, TODAY))
        self.assertFalse(p._playable([('rent', 'apple tv store'), ('rent', 'unknown store')], recent, TODAY))
        self.assertTrue(p._playable([('rent', 'tv.apple.com'), ('rent', 'amazon video')], recent, TODAY))
        self.assertTrue(p._playable([('rent', 'a')], date(1999, 1, 1), TODAY))

    def test_source_outages_leave_verified_watchmode_and_official_403_is_throttled(self):
        self.full_feed()
        os.environ['TMDB_READ_ACCESS_TOKEN'] = 'test-token'
        self.client.open.side_effect = HTTPError('https://api.themoviedb.org', 403, 'denied', {}, None)
        self.assertEqual({'watchmode': [(IMDB, 'home', '2026-11-29', '2026-12-28')]}, self.evidence())
        self.assertEqual({}, self.evidence(uid='tmdb:604', number='604', imdb=None))
        self.client.open.assert_called_once()

    def test_watchmode_chart_stale_sample_series_conflicting_and_future_rows_are_excluded(self):
        self.full_feed('trending')
        self.full_feed('netflix', source='justwatch-nuvio-us-sample')
        self.full_feed('prime-video', stamp=STAMP - 30 * p.DAY)
        self.full_feed('hulu', kind='series')
        self.full_feed('disney-plus', imdb='tt9999999', number=603)
        self.full_feed('hbo', stamp=STAMP + p.DAY)
        self.assertEqual({}, self.evidence())

    def test_signed_out_sf_actual_offer_rejects_coming_unknown_and_related_movie(self):
        self.provider.request.side_effect = lambda url, parse, *args, **kw: parse(watch_page([('Buy', 'dk', p.SF + 'the-matrix')]))
        for content, wanted in [(sf(), True), (sf(imdb='tt9999999'), False), (sf(coming=True), False),
                                (sf(purchase=False), False), (sf(coming=None), False),
                                (sf(coming_at='2027-01-01'), False)]:
            self.client.cache.clear()
            self.client.open.side_effect = lambda *args, **kw: BytesIO(content)
            self.assertEqual(wanted, 'sf-anytime' in self.evidence())

    def test_catalog_slug_is_only_a_locator_when_other_sources_fail(self):
        with closing(sqlite3.connect(self.provider.root / 'catalog.sqlite3')) as db, db:
            db.execute('CREATE TABLE title(id INTEGER, imdb_id TEXT, type TEXT, name TEXT, year INTEGER)')
            db.execute('INSERT INTO title VALUES (133093,?,"movie","The Matrix",1999)', (IMDB,))
        self.client.open.side_effect = lambda *args, **kw: BytesIO(sf(imdb='tt9999999'))
        self.assertEqual({}, self.evidence(number=None))
        self.client.cache.clear()
        self.client.open.side_effect = lambda *args, **kw: BytesIO(sf())
        self.assertIn('sf-anytime', self.evidence(number=None))

    def test_movie_of_the_night_uses_exact_live_global_options_and_local_budget(self):
        os.environ['MOVIE_OF_THE_NIGHT_API_KEY'] = 'private-direct-service-key'
        option = {'service': {'id': 'plex'}, 'type': 'free', 'link': 'https://plex.tv/watch', 'availableSince': STAMP - p.DAY}
        show = {'showType': 'movie', 'imdbId': IMDB, 'tmdbId': 'movie/603', 'streamingOptions': {'jp': [option]}}
        self.client.open.side_effect = lambda *args, **kw: BytesIO(json.dumps(show).encode())
        self.full_feed()
        sources = self.evidence()
        self.assertIn('watchmode', sources)
        self.assertEqual([(IMDB, 'home', TODAY.isoformat(), None)], sources['movie-of-the-night'])
        request = self.client.open.call_args.args[0]
        self.assertEqual(p.MOTN + IMDB, request.full_url)
        self.assertEqual('private-direct-service-key', request.get_header('X-api-key'))
        for change in [{'expiresOn': STAMP}, {'availableSince': STAMP + 1}]:
            show['streamingOptions'] = {'jp': [dict(option, **change)]}
            self.assertEqual(('603', []), p._motn_offers(json.dumps(show).encode(), IMDB, STAMP))
        with self.assertRaises(p.ProviderError):
            p._motn_offers(json.dumps(show).encode(), 'tt9999999', STAMP)
        day = TODAY.isoformat()
        with self.assertRaises(p.ProviderError):
            p._reserve(self.provider.root, 'movie-of-the-night', day, IMDB, 8)
        for i in range(7):
            p._reserve(self.provider.root, 'movie-of-the-night', day, 'tt' + str(i), 8)
        with self.assertRaises(p.ProviderError):
            p._reserve(self.provider.root, 'movie-of-the-night', day, 'tt99', 8)
        p._reserve(self.provider.root, 'movie-of-the-night', '2026-11-30', 'tt99', 8)
        self.client.cache.clear()
        self.assertEqual({'watchmode'}, self.evidence(theatrical='2020-01-01').keys())
        self.assertEqual(1, self.client.open.call_count)

    def test_watchmode_spot_lookup_checks_all_plan_regions_and_reserves_monthly_and_daily_capacity(self):
        os.environ['WATCHMODE_API_KEY'] = 'watchmode-test'
        offer = {'web_url': 'https://watch.example/title/42', 'region': 'DK', 'type': 'sub',
                 'name': 'DK Movie Service', 'source_id': 45}
        responses = [BytesIO(b'{"quota":2500,"quotaUsed":800}'), BytesIO(json.dumps([offer]).encode())]
        self.client.open.side_effect = responses
        self.assertIn('watchmode', self.evidence())
        self.assertEqual([p.WATCHMODE + '/status/', p.WATCHMODE + '/title/' + IMDB + '/sources/'],
                         [call.args[0].full_url for call in self.client.open.call_args_list])
        self.assertEqual({}, self.evidence(uid='tt9999999', imdb='tt9999999'))
        self.assertEqual(2, self.client.open.call_count)
        self.client.cache.clear()
        self.client.open.side_effect = [BytesIO(b'{"quota":2500,"quotaUsed":2350}')]
        with self.assertRaises(p.ProviderError):
            p._live_watchmode(self.provider, 'watchmode-test', 'tt9999999', date(2026, 11, 30))
        self.assertEqual(3, self.client.open.call_count)


if __name__ == '__main__':
    unittest.main()
