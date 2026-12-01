import json
from contextlib import closing
from http.client import HTTPConnection
from pathlib import Path
import sqlite3
import tempfile
import threading
import unittest
from unittest.mock import patch

import discovery as d
import for_you_pool as pool
from origin_countries import origin_preferences
from recommendation_pages import blend_page, detail_response, ordered, page as home_page


def card(number, **fields):
    return {'id': f'tt{number:07}', 'type': 'movie', 'name': f'Film {number}', **fields}


class RecommendationPageTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name) / 'discovery'
        directory = Path(temp.name) / 'catalog'
        directory.mkdir()
        self.enterContext(patch.dict('os.environ', MKBTV_CATALOG_DIR=str(directory)))
        self.enterContext(patch.object(d, 'fetch', side_effect=AssertionError('unexpected network request')))
        self.config = {'tokens': {'1': 'profile-one', '2': 'profile-two'}}
        d.atomic_json(self.root / 'config.json', self.config)
        with sqlite3.connect(directory / 'catalog.sqlite3') as db:
            db.executescript("""
                CREATE TABLE title(id INTEGER PRIMARY KEY,imdb_id,type,name,year,genres,rating,votes,adult);
                CREATE INDEX title_votes ON title(votes DESC,id);
            """)
            for number in range(1, 150):
                db.execute('INSERT INTO title VALUES(?,?,?,?,?,?,?,?,?)',
                           (number, card(number)['id'], 'series' if number % 3 == 0 else 'movie', f'Film {number}',
                            2090 if number == 147 else 2010, 'Comedy' if number == 148 else 'Drama',
                            7.5, (149 - number) // 3, int(number == 149)))
        with sqlite3.connect(directory / 'feeds.sqlite3') as db:
            db.executescript("""
                CREATE TABLE origin_title(id INTEGER PRIMARY KEY, countries TEXT,languages TEXT);
                INSERT INTO origin_title VALUES(20,'DK','da'),(21,'DK,US','da,en'),(22,'','da');
                CREATE TABLE feed(key,source,updated_at);
                CREATE TABLE member(key,tmdb_id,imdb_id,type,tmdb_type);
                INSERT INTO feed VALUES ('chart','nuvio-chart',0);
                INSERT INTO member VALUES ('chart',44,'tt0000004','movie','movie');
            """)
        native = {'id': 'tmdb:44', 'type': 'movie', 'name': 'Native four'}
        seed = card(1, genres=['Drama'])
        self.profile = {'profile_id': 1, 'revision': 7, 'recent_metas': [seed],
                        'recommendations': {'blocked': ['movie/tt0000001', 'movie/tt0000002', 'movie/tt9900001', 'movie/tt9900002'],
                                            'origins': {'Denmark': 1}, 'languages': {'da': 1},
                                            'genres': {'Drama': 10}, 'more': [card(5)]},
                        'rows': [{'id': 'for-you', 'name': 'For You', 'metas': [native]},
                                 {'id': 'because-watched', 'name': 'Because You Watched Film 1',
                                  'seed': ['movie', seed['id']], 'metas': [native]},
                                 {'id': 'genre-1', 'name': 'Drama', 'metas': [native]}]}
        d.atomic_json(self.root / 'data' / 'catalogs.json', {'profiles': {
            '1': self.profile,
            '2': {'profile_id': 2, 'revision': 9, 'rows': [], 'recommendations': {'blocked': []}}}})

    def test_home_and_detail_reach_exhaustion_across_prepared_aliases_and_multiple_blocks(self):
        request = {'seed': {'type': 'movie', 'id': card(1)['id']}, 'candidates': [card(4), card(5)]}
        def fetch(row, skip):
            if row == 'detail':
                return detail_response(self.root, 1, dict(request, skip=skip))
            return d.response_for(self.root, self.config, f'/profile-one/catalog/mixed/{row}/skip={skip}.json')
        for row in ['for-you', 'because-watched', 'genre-1', 'detail']:
            with self.subTest(row=row):
                skip, ids, snapshot = 0, [], None
                while True:
                    status, result = fetch(row, skip)
                    self.assertEqual(status, 200)
                    self.assertEqual(result['rowRevision'], 7)
                    self.assertEqual(result['catalogSnapshot'], snapshot or result['catalogSnapshot'])
                    snapshot = result['catalogSnapshot']
                    self.assertEqual(fetch(row, skip)[1], result)
                    ids += [m.get('imdb_id') or ('tt0000004' if m['id'] == 'tmdb:44' else m['id'])
                            for m in result['metas']]
                    self.assertEqual(result['nextSkip'], len(ids))
                    skip = result['nextSkip']
                    if not result['hasMore']:
                        break
                    self.assertEqual(len(result['metas']), d.CATALOG_PAGE_SIZE)
                self.assertEqual(len(ids), 144)
                self.assertEqual(set(ids), {card(i)['id'] for i in range(3, 147)})
                self.assertEqual(fetch(row, skip)[1]['metas'], [])
        # Older addon installations still receive the complete prepared row at its bare URL.
        _, old = d.response_for(self.root, self.config, '/profile-one/catalog/mixed/for-you.json')
        self.assertEqual([meta['id'] for meta in old['metas']], ['tmdb:44'])

    def test_cold_for_you_and_unknown_seed_can_continue_from_real_provider_genres(self):
        cold = {'revision': 1}
        row = {'id': 'for-you', 'metas': [card(1)]}
        page = home_page(self.root, cold, row, 120)
        self.assertTrue(page['hasMore'])
        end = home_page(self.root, cold, row, page['nextSkip'])
        self.assertFalse(end['hasMore'])
        self.assertIn(card(148)['id'], [m['id'] for m in end['metas']])
        body = {'seed': {'id': 'tt9988000', 'type': 'movie'}, 'candidates': [card(4)], 'skip': 60}
        status, page = detail_response(self.root, 1, body)
        self.assertEqual(status, 200)
        self.assertEqual(len(page['metas']), d.CATALOG_PAGE_SIZE)
        self.assertTrue(all('Drama' in m['genres'] for m in page['metas']))

    def test_detail_uses_the_open_title_across_providers_origins_languages_and_pages(self):
        directory = self.root.parent / 'catalog'
        with sqlite3.connect(directory / 'catalog.sqlite3') as db:
            db.execute("UPDATE title SET genres='Drama,Fantasy,Horror' WHERE id=3")
            db.execute("UPDATE title SET genres='Horror' WHERE id BETWEEN 6 AND 119")
        with sqlite3.connect(directory / 'feeds.sqlite3') as db:
            db.execute("INSERT INTO member VALUES ('chart',96648,'tt0000003','series','tv')")
            db.execute("INSERT INTO origin_title VALUES(3,'KR','ko'),(4,'KR','ko')")
            db.executemany("INSERT INTO origin_title VALUES(?,?,?)",
                           [(n, 'KR,US' if n % 2 else '', 'ko' if n % 2 == 0 else '')
                            for n in range(90, 120)])
        # A cold profile supplies no household affinity. Global provider picks have no
        # shared origin. Both language-only and co-production matches must enter the row.
        profile = {'revision': 0, 'recommendations': {'blocked': ['movie/tt0000091']}}
        d.atomic_json(self.root / 'data' / 'catalogs.json', {'profiles': {'2': profile}})
        seed = card(3, type='series', genres=['Action & Adventure'])
        direct = [card(9, type='series'), card(13)]
        def detail(source, candidates, skip=0):
            status, result = detail_response(self.root, 2, {'seed': source, 'candidates': candidates, 'skip': skip})
            self.assertEqual(status, 200)
            return [item['id'] for item in result['metas']]
        regional = {card(n)['id'] for n in range(90, 120)}
        first = detail(seed, direct)
        self.assertEqual(first[0], direct[0]['id'])
        self.assertIn(first[1], regional)
        self.assertGreaterEqual(len(regional.intersection(first)), 6)
        self.assertTrue(any(int(uid[2:]) % 2 == 0 for uid in regional.intersection(first)))
        self.assertTrue(any(int(uid[2:]) % 2 == 1 for uid in regional.intersection(first)))
        full = sum((detail(seed, direct, offset) for offset in range(0, 160, 20)), [])
        self.assertEqual(len(full), len(set(full)))
        self.assertTrue({seed['id'], card(91)['id'], card(4)['id']}.isdisjoint(full))
        self.assertEqual(detail(seed, direct, 53), full[53:73])
        self.assertEqual(detail(dict(seed, id='tmdb:96648'), direct), first)
        self.assertEqual(detail(seed, [card(93, type='series'), *direct])[0], card(93)['id'])
        self.assertIn(detail(seed, [])[0], regional)
        self.assertNotIn(card(93)['id'], detail(card(4, name=seed['name']), [])[:5])

    def test_interleaving_handles_short_providers_and_direct_jumps_to_exhaustion(self):
        for regional_count in (0, 1, 4, 20):
            for ordinary_count in (0, 1, 3, 10, 52):
                for nearby_first in (True, False):
                    nearby = list(range(1, regional_count + 1))
                    ordinary = list(range(100, 100 + ordinary_count))
                    def read(offset, count):
                        return ordinary[offset:offset + count]
                    expected = []
                    for index, title in enumerate(nearby):
                        group = ordinary[2 * index:2 * index + 2]
                        group.insert(0 if nearby_first else 1, title)
                        expected.extend(group)
                    expected.extend(ordinary[2 * len(nearby):])
                    for skip in range(len(expected) + 2):
                        self.assertEqual(blend_page(nearby, read, skip, 21, nearby_first), expected[skip:skip + 21])

    def test_fractional_title_votes_and_origin_language_ordering_from_public_facts(self):
        # Shared IMDb evidence applies even to provider picks that have no country fields.
        prefs = self.profile['recommendations']
        values = [card(i) for i in (19, 21, 22, 20)]
        ranked = ordered(self.root, values, prefs, 0)
        self.assertEqual([m['id'] for m in ranked], [card(i)['id'] for i in (20, 21, 19, 22)])
        self.assertEqual(ordered(self.root, values, {}, 0), values)
        self.assertEqual(origin_preferences([['Denmark', 'Sweden'], ['Denmark'], []]),
                         {'Denmark': .75, 'Sweden': .25})
        history = {'profile_id': 1, 'format': 'nuvio-profile-backup-v2', 'watched': [
            {'content_type': 'movie', 'content_id': card(20)['id'], 'watched_at': 7},
            {'content_type': 'series', 'content_id': card(21)['id'], 'watched_at': 9}]}
        result = pool.prepare_pool(self.root, history, fallback=values)
        self.assertEqual(result['origin_weights'], {'Denmark': .75, 'United States': .25})
        self.assertEqual(result['language_weights'], {'da': .75, 'en': .25})
        strength = {r['meta']['id']: r['strength'] for r in result['candidates']}
        self.assertGreater(strength[card(22)['id']], strength[card(19)['id']])

    def test_seed_with_no_provider_links_still_opens_relevant_because_shelf(self):
        seed = card(1, genres=['Drama'])
        document = {'profile_id': 1, 'format': 'nuvio-profile-backup-v2', 'capture_finished_at': '2026-01-01',
                    'watched': [{'content_type': 'movie', 'content_id': seed['id'], 'watched_at': 7}]}
        with patch.object(d, 'metadata', return_value=seed), patch.object(d, 'tmdb_related', return_value=[]), \
                patch.object(d, 'related', return_value=[]), patch.object(d, 'catalog', return_value=[card(6, genres=['Drama'])]):
            profile = d.build_profile(self.root, document)
        because = next(row for row in profile['rows'] if row['id'] == 'because-watched')
        self.assertEqual(because['basis'], 'Local catalog genre matches')
        self.assertEqual(len(because['metas']), d.CATALOG_PAGE_SIZE)
        self.assertTrue(all('Drama' in m['genres'] and m['id'] != seed['id'] for m in because['metas']))

    def test_unrelated_chart_refresh_preserves_page_snapshot_and_facts_update_changes_it(self):
        row = self.profile['rows'][1]
        def revision():
            return home_page(self.root, self.profile, row, 40)['catalogSnapshot']
        original = revision()
        feeds = self.root.parent / 'catalog' / 'feeds.sqlite3'
        with sqlite3.connect(feeds) as db:
            db.execute("INSERT INTO feed VALUES('chart-two','chart',123)")
        self.assertEqual(revision(), original)
        with sqlite3.connect(feeds) as db:
            db.execute('CREATE TABLE origin_source(id INTEGER PRIMARY KEY, updated_at INTEGER)')
            db.execute('INSERT INTO origin_source VALUES(1,123)')
        self.assertNotEqual(revision(), original)

    def test_typed_public_traits_migrate_and_later_changes_preserve_an_open_generation(self):
        folder = self.root / 'for-you'
        folder.mkdir(parents=True)
        uid = 'movie/tt0000019'
        with sqlite3.connect(folder / 'public.sqlite3') as db:
            db.execute('CREATE TABLE lookup(basis,lookup,value,due,PRIMARY KEY(basis,lookup))')
            db.execute('INSERT INTO lookup VALUES(?,?,?,?)', ('card', uid, json.dumps([card(19), ['Denmark']]), 0))
        with closing(pool.Cache(self.root, True)) as cache:
            version = cache.trait_version()
            self.assertEqual(cache.traits({uid}, version)[uid][0], ['Denmark'])
            cache.refresh('card', uid, lambda: [card(19, mkbtvOriginalLanguage='sv'), ['Sweden']])
            self.assertEqual(cache.traits({uid}, version)[uid], (['Denmark'], ''))
            self.assertEqual(cache.traits({uid}, cache.trait_version())[uid], (['Sweden'], 'sv'))

    def test_detail_http_auth_profile_revision_and_unknown_source_fallback(self):
        server = d.ThreadingHTTPServer(('127.0.0.1', 0), d.handler_for(self.root, self.root))
        worker = threading.Thread(target=server.serve_forever)
        worker.start()
        self.addCleanup(server.server_close)
        self.addCleanup(worker.join)
        self.addCleanup(server.shutdown)
        def post(token, body):
            with closing(HTTPConnection(*server.server_address, timeout=3)) as client:
                client.request('POST', f'/{token}/more-like-this.json', json.dumps(body),
                               {'Content-Type': 'application/json'})
                response = client.getresponse()
                return response.status, json.loads(response.read())
        body = {'seed': {'type': 'movie', 'id': 'tt9900000'}, 'candidates': [card(9900001), card(9900002)], 'generation': '1'}
        self.assertEqual(post('wrong', body)[0], 404)
        self.assertEqual(post('profile-one', body)[1]['metas'], [])
        status, page = post('profile-two', body)
        self.assertEqual((status, page['rowRevision'], page['hasMore']), (200, 9, False))
        self.assertEqual({m['id'] for m in page['metas']}, {card(9900001)['id'], card(9900002)['id']})
        self.assertTrue(all(m['poster'].endswith(m['id'] + '.jpg') for m in page['metas']))
        self.assertEqual(post('profile-one', dict(body, skip=-1))[0], 400)


if __name__ == '__main__':
    unittest.main()
