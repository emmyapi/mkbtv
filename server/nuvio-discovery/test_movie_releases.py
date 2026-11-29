from contextlib import closing
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import threading
import time
import unittest
from unittest.mock import Mock, patch

from movie_releases import MovieReleases, ProviderError, fetch_dates, typed_dates, write_signals


def page(number='12', entries=()):
    body = f'<head><link rel="canonical" href="https://www.themoviedb.org/movie/{number}-name/releases"></head>'
    for country, medium, day, *rating in entries:
        body += (f'<table class="card releases"><h2 id="{country}"></h2>'
                 f'<tr><td>{day}</td><td>{rating[0] if rating else ""}</td><td>{medium}</td><td></td></tr></table>')
    return body.encode()


def utc(day):
    return datetime.fromisoformat(day).replace(tzinfo=timezone.utc).timestamp()


class OfficialDates(unittest.TestCase):
    def test_worldwide_minimum_per_type_and_exact_title(self):
        entries = [('US', 'Premiere', '01/01/2025'), ('GB', 'TV', '02/01/2025'),
                   ('FI', 'Digital', '12/30/2026'), ('FR', 'Theatrical', '11/04/2026'),
                   ('DK', 'Physical', '12/20/2026'), ('DE', 'Theatrical (limited)', '11/01/2026')]
        self.assertEqual(['2026-11-01', '2026-12-20', None], typed_dates(page(entries=entries), '12'))
        self.assertEqual([None, None, None], typed_dates(page(entries=entries[:2]), '12'))
        with self.assertRaises(ProviderError):
            typed_dates(page('123', entries), '12')
        with self.assertRaises(ProviderError):
            typed_dates(page('12'), '12')
        with self.assertRaises(ProviderError):
            typed_dates(page(entries=[*entries, ('GB', 'Digital', 'broken')]), '12')

    def test_public_dates_are_fetched_again_after_utc_midnight(self):
        provider = Mock()
        provider.request.return_value = [None, '2026-12-03', None]
        with patch('movie_releases.movie_identity', return_value=('12', 'tt1')), \
                patch('movie_releases.official_dates', side_effect=ProviderError('unavailable')), \
                patch('movie_releases.time.time', return_value=utc('2026-12-03') + 30):
            fetch_dates(provider, 'tt1')
        self.assertEqual(30, provider.request.call_args.args[2])

    def test_original_us_theatrical_certificate_uses_the_same_page_as_worldwide_dates(self):
        entries = [('DK', 'Theatrical', '06/01/2024', '15'), ('US', 'Digital', '08/29/2024', 'R'),
                   ('US', 'Theatrical', '06/14/2024', 'PG-13')]
        self.assertEqual(['2024-06-01', '2024-08-29', 'PG-13'], typed_dates(page(entries=entries), '12'))
        self.assertEqual(['2024-06-01', None, None], typed_dates(page(entries=entries[:1]), '12'))

    def test_exact_imdb_crosswalk_and_native_ids(self):
        provider = Mock()
        provider.request.return_value = ['2026-01-02', None, None]
        card = {'type': 'movie', 'id': 'tt1', 'moviedb_id': '12'}
        provider.card.return_value = card
        self.assertEqual(('12', 'tt1', '2026-01-02', None, None), fetch_dates(provider, 'tt1'))
        self.assertIn('/movie/12/releases?', provider.request.call_args.args[0])
        for invalid in (None, dict(card, type='series'), dict(card, id='tt2'),
                        dict(card, id='tmdb:13', imdb_id='tt1'), dict(card, moviedb_id='01')):
            provider.card.return_value = invalid
            with self.assertRaises(ProviderError):
                fetch_dates(provider, 'tt1')
        provider.card.reset_mock()
        self.assertEqual(('12', None, '2026-01-02', None, None), fetch_dates(provider, 'tmdb:12'))
        provider.card.assert_not_called()

    def test_native_first_links_only_an_explicit_matching_tmdb_movie(self):
        provider = Mock()
        provider.request.return_value = [None, '2000-01-01', None]
        card = {'id': 'tt1', 'name': 'Movie', 'type': 'movie'}
        links = [{'category': 'source', 'url': 'https://www.themoviedb.org/movie/12'},
                 {'category': 'source', 'url': 'https://www.imdb.com/title/tt1/'}]
        for meta, expected in [(dict(card, links=links), 'tt1'), (card, None),
                               (dict(card, links=links, moviedb_id='13'), None),
                               (dict(card, links=links, imdb_id='tt2'), None),
                               (dict(card, links=links, type='series'), None)]:
            provider.load.return_value = {'meta': meta}
            self.assertEqual(('12', expected, None, '2000-01-01', None), fetch_dates(provider, 'tmdb:12'))
        provider.load.side_effect = ProviderError('offline')
        self.assertEqual(('12', None, None, '2000-01-01', None), fetch_dates(provider, 'tmdb:12'))


class ReleaseCache(unittest.TestCase):
    def setUp(self):
        self.temp = TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        providers = patch('movie_releases.title_evidence', return_value=[])
        providers.start()
        self.addCleanup(providers.stop)
        self.cache = MovieReleases(self.root, catalog_dir=self.root)
        self.addCleanup(self.cache.stop)

    def test_us_showing_requires_an_independent_recent_first_opening_and_accepts_either_market(self):
        day = date(2026, 11, 29)
        stamp = day.isoformat()
        evening = int(utc(stamp)) + 23*3600
        with closing(sqlite3.connect(self.cache.path)) as db, db:
            for number, opening in enumerate((None, stamp, '2026-12-18', '1998-01-01',
                                               (day - timedelta(days=90)).isoformat(),
                                               (day - timedelta(days=91)).isoformat()), 1):
                db.execute('INSERT INTO movie_release(tmdb_id,imdb_id,theatrical_date) VALUES(?,?,?)',
                           (str(number), 'tt' + str(number), opening))
            write_signals(db, 'scenef-la-central',
                          [('tt'+str(i),'cinema',stamp,stamp,evening) for i in range(1,7)], stamp)
            # UTC Sunday is still Saturday night in Honolulu.
            write_signals(db, 'scenef-oahu', [('tt2','cinema','2026-11-28',stamp,evening)], stamp)
            write_signals(db, 'nfbio-current', [('tt7','cinema',stamp,stamp)], stamp)
        with patch('movie_releases.time.time', return_value=utc(stamp)):
            ids = ['tt'+str(i) for i in range(1,8)]
            cards = self.cache.lookup(ids, enqueue=False)['releases']
            self.assertEqual(['unknown','cinema','upcoming','home','cinema','home','cinema'],
                             [cards[i]['status'] for i in ids])
            with closing(sqlite3.connect(self.cache.path)) as db, db:
                # Removing one board cannot release a presale on a different local date.
                write_signals(db, 'scenef-la-central', [], stamp, snapshot=True)
                write_signals(db, 'nfbio-current', [('tt1','cinema',stamp,stamp)], stamp, snapshot=True)
            self.assertEqual('home', self.cache.lookup(['tt2'], enqueue=False)['releases']['tt2']['status'])
            self.assertEqual('cinema', self.cache.lookup(['tt1'], enqueue=False)['releases']['tt1']['status'])
            with closing(sqlite3.connect(self.cache.path)) as db, db:
                write_signals(db, 'store', [('tt1','home',stamp,None)], stamp)
            self.assertEqual('home', self.cache.lookup(['tmdb:1'], enqueue=False)['releases']['tmdb:1']['status'])

    def test_new_us_program_wakes_the_metadata_worker_without_a_search(self):
        day = datetime.now(timezone.utc).date()
        stamp = day.isoformat()
        idle, refreshed = threading.Event(), threading.Event()
        scan = self.cache._seeds

        def seeds():
            result = scan()
            idle.set()
            return result

        def refresh(uid):
            self.assertEqual('tt22', uid)
            refreshed.set()

        with patch.object(self.cache, '_seeds', side_effect=seeds), patch.object(self.cache, '_refresh', side_effect=refresh):
            self.cache.start()
            self.assertTrue(idle.wait(2))
            with patch('movie_releases.collect_calendars', return_value=[
                    ('scenef-newyork', [('tt22','cinema',stamp,stamp,int(utc(stamp))+86399)])]):
                self.cache.refresh_calendars(None, day)
            self.assertTrue(refreshed.wait(2))
            self.cache.stop()

    def test_migration_keeps_existing_dates_and_schedules_certification_refresh(self):
        with TemporaryDirectory() as other:
            root = Path(other)
            with closing(sqlite3.connect(root / 'movie-releases.sqlite3')) as db:
                db.executescript("""
                    CREATE TABLE movie_release(tmdb_id TEXT PRIMARY KEY,imdb_id TEXT UNIQUE,theatrical_date TEXT,home_date TEXT);
                    CREATE TABLE movie_release_check(content_id TEXT PRIMARY KEY,next_check INTEGER NOT NULL);
                    INSERT INTO movie_release VALUES ('12','tt1','2020-01-01',NULL);
                    INSERT INTO movie_release_check VALUES ('tt1',9999999999);
                """)
            migrated = MovieReleases(root)
            self.assertEqual({'cinemaDate': '2020-01-01', 'status': 'home', 'homeConfirmed': False},
                             migrated.lookup(['tt1'], enqueue=False)['releases']['tt1'])
            with patch('movie_releases.fetch_dates', return_value=('12', 'tt1', '2020-01-01', None, 'PG')):
                migrated._refresh('tt1')
            self.assertEqual('PG', migrated.lookup(['tt1'])['releases']['tt1']['ageRating'])

    def test_upgrade_preserves_existing_date_only_cinema_evidence(self):
        with TemporaryDirectory() as other:
            root = Path(other)
            with closing(sqlite3.connect(root / 'movie-releases.sqlite3')) as db, db:
                db.execute("""CREATE TABLE movie_signal(content_id TEXT,source TEXT,kind TEXT,day TEXT,valid_until TEXT,
                              PRIMARY KEY(content_id,source,kind)) WITHOUT ROWID""")
                db.execute("INSERT INTO movie_signal VALUES ('tt123','nfbio-current','cinema','2026-11-27','2026-11-30')")
            upgraded = MovieReleases(root)
            with patch('movie_releases.time.time', return_value=utc('2026-11-30') + 86399):
                self.assertEqual({'status':'cinema','homeConfirmed':False,'cinemaUntil':'2026-11-30'},
                                 upgraded.lookup(['tt123'], enqueue=False)['releases']['tt123'])
            with patch('movie_releases.time.time', return_value=utc('2026-12-01')):
                self.assertEqual({'status':'unknown'}, upgraded.lookup(['tt123'], enqueue=False)['releases']['tt123'])

    def test_preupgrade_home_date_cannot_end_a_current_run_without_a_fresh_observation(self):
        with TemporaryDirectory() as other:
            root = Path(other)
            with closing(sqlite3.connect(root / 'movie-releases.sqlite3')) as db:
                db.executescript("""
                    CREATE TABLE movie_release(tmdb_id TEXT PRIMARY KEY,imdb_id TEXT UNIQUE,
                                               theatrical_date TEXT,home_date TEXT);
                    INSERT INTO movie_release VALUES ('12','tt1','2026-11-20','2026-11-27');
                """)
            cache = MovieReleases(root)
            with sqlite3.connect(cache.path) as db:
                write_signals(db, 'showings', [('tt1', 'cinema', '2026-11-20', '2026-12-04')], '2026-11-29')
            with patch('movie_releases.time.time', return_value=utc('2026-11-29')):
                card = cache.lookup(['tt1'], enqueue=False)['releases']['tt1']
                self.assertEqual(('cinema', False), (card['status'], card['homeConfirmed']))
                self.assertNotIn('homeDate', card)
                with patch('movie_releases.fetch_dates', return_value=('12','tt1','2026-11-20','2026-11-27',None)):
                    cache._refresh('tt1')
                self.assertTrue(cache.lookup(['tt1'], enqueue=False)['releases']['tt1']['homeConfirmed'])

    def test_day_boundaries_use_showings_until_home_is_confirmed_after_the_scheduled_date(self):
        facts = ('12', 'tt1', '2026-11-20', '2026-12-03', 'PG-13')
        with patch('movie_releases.fetch_dates', return_value=facts) as fetch:
            with patch('movie_releases.time.time', return_value=utc('2026-11-01')):
                self.cache._refresh('tt1')
                self.cache._refresh('tmdb:12')
                self.assertEqual(1, fetch.call_count)
            with sqlite3.connect(self.cache.path) as db:
                write_signals(db, 'bookings', [('tt1', 'cinema', '2026-11-20', '2026-12-04')],
                              '2026-11-20')
            cache = MovieReleases(self.root)
            for day, status in [('2026-11-19', 'upcoming'), ('2026-11-20', 'cinema'), ('2026-12-03', 'cinema'),
                                ('2026-12-05', 'home')]:
                with patch('movie_releases.time.time', return_value=utc(day)):
                    cards = cache.lookup(['tt1', 'tmdb:12', 'tt2'])['releases']
                    self.assertEqual(cards['tt1'], cards['tmdb:12'])
                    self.assertEqual((status, False), (cards['tt1']['status'], cards['tt1']['homeConfirmed']))
                    self.assertEqual('PG-13', cards['tt1']['ageRating'])
                    self.assertEqual({'status': 'unknown'}, cards['tt2'])
            with patch('movie_releases.time.time', return_value=utc('2026-12-03')):
                self.cache._refresh('tt1')
                self.assertEqual({'status':'home','homeConfirmed':True,'cinemaDate':facts[2],
                                  'homeDate':facts[3],'ageRating':'PG-13'},
                                 self.cache.lookup(['tt1'])['releases']['tt1'])

    def test_offer_overrides_first_run_across_aliases_without_inventing_first_home_date(self):
        with sqlite3.connect(self.cache.path) as db:
            db.execute("INSERT INTO movie_release(tmdb_id,imdb_id,theatrical_date) VALUES('12','tt1','2026-11-20')")
            write_signals(db, 'showings', [('tt1','cinema','2026-11-20','2026-12-04')], '2026-11-29')
            write_signals(db, 'store', [('tmdb:12','home','2026-11-28',None)], '2026-11-29')
            write_signals(db, 'calendar', [('tt2','scheduled','2026-11-25',None)], '2026-11-29')
        with patch('movie_releases.time.time', return_value=utc('2026-11-29')):
            cards = self.cache.lookup(['tt1','tmdb:12','tt2'])['releases']
        self.assertEqual(cards['tt1'], cards['tmdb:12'])
        self.assertEqual({'status':'home','cinemaDate':'2026-11-20','homeConfirmed':True}, cards['tt1'])
        self.assertEqual({'status':'unknown'}, cards['tt2'])

    def test_expired_offer_cannot_reopen_the_same_or_later_theatrical_run(self):
        opening = '2026-11-20'
        with sqlite3.connect(self.cache.path) as db:
            db.execute("INSERT INTO movie_release(tmdb_id,imdb_id,theatrical_date) VALUES('12','tt1',?)", (opening,))
            write_signals(db, 'showings', [('tt1', 'cinema', opening, '2026-12-04')], '2026-11-29')
            write_signals(db, 'subscription', [(uid, 'home', '2026-11-05', '2026-12-04')
                                               for uid in ('tmdb:12','tt2','tt3')], '2026-11-29')
            write_signals(db, 'showings', [('tt3', 'cinema', opening, '2026-12-04')], '2026-11-29')
        with patch('movie_releases.collect_calendars', return_value=[
                ('showings', [('tt1', 'cinema', opening, '2026-12-12'), ('tt2', 'cinema', '2026-12-05','2026-12-12'),
                              ('tt3', 'cinema', opening, '2026-12-12')])]):
            self.cache.refresh_calendars(None, date(2026,12,5))
        with patch('movie_releases.time.time', return_value=utc('2026-12-05')):
            cards = self.cache.lookup(['tt1','tmdb:12','tt2','tt3'], enqueue=False)['releases']
            self.assertEqual(cards['tt1'], cards['tmdb:12'])
            for uid in ('tt2', 'tt3'):
                self.assertEqual({'status':'home', 'homeConfirmed':False}, cards[uid])
            self.assertEqual({'status':'home', 'homeConfirmed':False, 'cinemaDate':opening}, cards['tt1'])
        with sqlite3.connect(self.cache.path) as db:
            self.assertEqual([], db.execute("SELECT * FROM movie_signal WHERE source='subscription'").fetchall())

    def test_failure_retains_evidence_and_successful_correction_replaces_it(self):
        facts = ('12', 'tt1', '2020-01-01', None, None)
        with patch('movie_releases.fetch_dates', side_effect=[facts, ProviderError('down'),
                                                             facts, ('12', 'tt1', None, '2019-11-01', None)]) as fetch:
            for day, expected in [('2026-11-01', 'home'), ('2026-11-02', 'home'),
                                  ('2026-11-03', 'home'), ('2026-11-04', 'home')]:
                with patch('movie_releases.time.time', return_value=utc(day)):
                    self.cache._refresh('tt1')
                    self.cache._refresh('tt1')
                    self.assertEqual(expected, self.cache.lookup(['tt1'])['releases']['tt1']['status'])
            self.assertEqual(4, fetch.call_count)

    def test_native_record_can_gain_an_alias_without_transferring_conflicting_facts(self):
        with patch('movie_releases.fetch_dates', side_effect=[
                ('12', None, None, '2000-01-01', None), ('12', 'tt1', None, '2000-01-01', None),
                ('12', 'tt2', '2020-11-01', None, None)]):
            for uid in ('tmdb:12', 'tt1', 'tt2'):
                self.cache._refresh(uid)
        result = self.cache.lookup(['tt1', 'tmdb:12', 'tt2'])
        self.assertEqual('home', result['releases']['tt1']['status'])
        self.assertEqual(result['releases']['tt1'], result['releases']['tmdb:12'])
        self.assertEqual({'status': 'unknown'}, result['releases']['tt2'])

    def test_cache_only_read_does_not_enqueue_watch_filtered_ids(self):
        self.cache.start()
        with patch('movie_releases.fetch_dates') as fetch:
            result = self.cache.lookup(['tt1234'], enqueue=False)
            self.assertEqual({'releases': {'tt1234': {'status': 'unknown'}}, 'pending': False}, result)
            self.assertFalse(self.cache.pending)
            fetch.assert_not_called()

    def test_background_request_returns_immediately_coalesces_and_bounds_work(self):
        entered, allow = threading.Event(), threading.Event()
        self.addCleanup(allow.set)

        def delayed(_provider, uid):
            entered.set()
            if not allow.wait(timeout=2):
                raise RuntimeError('lookup should return before the provider')
            return uid[2:], uid, None, '2000-01-01', None

        with patch('movie_releases.fetch_dates', side_effect=delayed) as fetch, patch('movie_releases.MAX_PENDING', 2):
            self.cache.start()
            self.assertTrue(self.cache.lookup(['tt1', 'tt1', 'tt2', 'tt3'])['pending'])
            self.assertTrue(entered.wait(timeout=1))
            self.assertTrue(self.cache.lookup(['tt3'])['pending'])
            for _ in range(3):
                cached = self.cache.lookup(['tt1', 'tt2', 'tt3'])
                self.assertEqual({'status': 'unknown'}, cached['releases']['tt1'])
                self.assertTrue(cached['pending'])
            self.assertEqual({'tt1', 'tt2'}, self.cache.pending)
            allow.set()
            deadline = time.monotonic() + 2
            while self.cache.lookup(['tt1', 'tt2'])['pending'] and time.monotonic() < deadline:
                time.sleep(0.005)
            self.assertEqual('home', self.cache.lookup(['tt2'])['releases']['tt2']['status'])
            self.cache.stop()
            self.assertEqual(2, fetch.call_count)

    def test_malformed_title_does_not_stop_other_queued_titles(self):
        observed = threading.Event()
        def refresh(uid):
            if uid == 'tt1':
                raise AttributeError('unexpected upstream field')
            with sqlite3.connect(self.cache.path) as db:
                db.execute('INSERT INTO movie_release_check VALUES (?,?)', (uid, int(time.time())+900))
            observed.set()
        with patch.object(self.cache, '_refresh', side_effect=refresh), patch('sys.stderr'):
            self.cache.start()
            self.cache.lookup(['tt1','tt2'])
            self.assertTrue(observed.wait(2))
            self.assertFalse(self.cache.lookup(['tt1','tt2'])['pending'])
            self.assertTrue(self.cache.thread.is_alive())
            self.cache.stop()

    def test_prewarms_only_public_movie_chart_ids_and_catalog_leaders(self):
        with closing(sqlite3.connect(self.root / 'feeds.sqlite3')) as db:
            db.executescript("""
                CREATE TABLE member(key,type,tmdb_type,imdb_id,tmdb_id,source_id,rank);
                INSERT INTO member VALUES ('popular','movie','movie',NULL,123,'x',1),
                  ('popular','series','tv','tt11',11,'tt11',1), ('trending','movie',NULL,'tt10',NULL,'tt10',1);
            """)
        with closing(sqlite3.connect(self.root / 'catalog.sqlite3')) as db:
            db.executescript("""
                CREATE TABLE title(id,type,adult,imdb_id,votes);
                INSERT INTO title VALUES (4,'movie',0,'tt4',500),(3,'movie',1,'tt3',600);
            """)
        self.assertEqual(['tt10', 'tmdb:123', 'tt4'], list(self.cache._seeds()))


if __name__ == '__main__':
    unittest.main()
