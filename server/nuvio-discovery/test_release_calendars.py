from contextlib import closing
from datetime import date
from html import escape
import json
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import release_calendars as c


TODAY = date(2026, 11, 29)
UID = 'tt1234567'


class FixtureProvider:
    def __init__(self, pages):
        self.pages = pages
        self.urls = []

    def request(self, url, parse, ttl, *, cache_version):
        self.urls.append(url)
        if url not in self.pages:
            raise c.ProviderError('missing source')
        return parse(self.pages[url])


def program(uid=UID, name='Cinema Movie', premiere='2026-11-19', days=None, preview=False):
    if days is None:
        days = ['2026-11-29', '2026-11-30', '2026-12-04']
    values = {'nid': {'x-default': '17'}, 'type': {'x-default': 'movie'}, 'title': {'x-default': name}}
    for key, value in [('field_original_title', name), ('field_imdb_id', uid), ('field_premiere_date', premiere)]:
        values[key] = {'x-default': [{'value': value}]}
    listing = {'\x00*\x00values': values, 'in_preview': preview,
               'cinemas': {'111': {day: {'versions': {'2d': '2D'}} for day in days}}}
    data = json.dumps({'movie': {'moviesCurrent': {'17': listing}}})
    return f'<script type="application/json" data-drupal-selector="drupal-settings-json">{data}</script>'.encode()


def disc_item(title, year='2026', day='Nov 24, 2026', published='Tue, 24 Nov 2026', rating='Rated PG-13'):
    specs = escape(f'<b><font color="#666">Studio | {year} | 110 mins | {rating} | {day}</font></b><br>Review')
    return (f'<item><title>{title} (Blu-ray)</title><category>blu-ray</category><description>{specs}</description>'
            f'<pubDate>{published} 00:00:00 -0500</pubDate></item>')


def feed(items):
    return ('<rss><channel><title>Blu-ray.com - Movies - New Releases</title>'
            '<lastBuildDate>Fri, 27 Nov 2026 11:00:00 -0500</lastBuildDate>' + ''.join(items) + '</channel></rss>').encode()


def rating(uid):
    return f'<td class="imdblink"><a href="https://www.imdb.com/title/{uid}/">8</a></td>'


def calendar_day(day, cell):
    return f'<tr><td class="reldate">{day}</td></tr><tr><td class="dvdcell"><table>{cell}</table></td></tr>'


def calendar(heading, content):
    return (f'<h1>{heading}</h1><table class="fieldtable-inner">{content}</table>').encode()


class CalendarSignalsTest(unittest.TestCase):
    def setUp(self):
        scratch = TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.root = Path(scratch.name)
        with closing(sqlite3.connect(self.root / 'catalog.sqlite3')) as db, db:
            db.executescript("""
                CREATE TABLE title(id INTEGER PRIMARY KEY, imdb_id TEXT AS (printf('tt%07d',id)),
                                   name TEXT, year INTEGER, subtype TEXT, adult INTEGER);
                CREATE TABLE aka(title_id INTEGER, name TEXT);
                INSERT INTO title(id,name,year,subtype,adult) VALUES
                    (1234567,'Cinema Movie',2026,'movie',0), (1234568,'Cinema Movie',1978,'movie',0),
                    (1234569,'Sister Title',2026,'tvSeries',0), (1234570,'Second Movie',2026,'movie',0),
                    (1234571,'Adult Title',2026,'movie',1), (1234572,'Classic',1978,'movie',0);
                INSERT INTO aka VALUES (1234567,'Cinema Alias'),(1234567,'Collision'),(1234569,'Collision');
            """)

    def cinema(self, **fields):
        return c.cinema_signals(FixtureProvider({c.NFBIO: program(**fields)}), self.root, TODAY)

    def test_only_current_independently_identified_first_run_through_contiguous_bookings(self):
        self.assertEqual([(UID, 'cinema', '2026-11-19', '2026-11-30')], self.cinema(name='Cinema Alias'))
        for fields in [dict(name='Second Movie'), dict(name='Collision'), dict(uid='tt1234568'),
                       dict(uid='tt1234572', name='Classic'), dict(uid='tt1234571', name='Adult Title'),
                       dict(premiere='2026-07-11'), dict(premiere='2026-12-04'), dict(days=['2026-11-30']),
                       dict(days=['2026-11-27'])]:
            with self.subTest(fields=fields):
                self.assertEqual([], self.cinema(**fields))

    def test_prior_year_opening_requires_recent_verified_theatrical_date_for_this_movie(self):
        today = date(2027, 1, 15)
        provider = FixtureProvider({c.NFBIO: program(name='Cinema Alias', premiere='2027-01-14',
                                                     days=['2027-01-15', '2027-01-16'])})
        provider.root = self.root
        path = self.root / 'movie-releases.sqlite3'

        def collect():
            return c.cinema_signals(provider, self.root, today)

        self.assertEqual([], collect())
        self.assertFalse(path.exists())
        with closing(sqlite3.connect(path, isolation_level=None)) as releases:
            releases.execute('CREATE TABLE movie_release(imdb_id TEXT UNIQUE, theatrical_date TEXT)')
            for uid, day in [('tt1234570', '2026-12-24'), (UID, '2026-08-01'), (UID, '2027-01-16'), (UID, None)]:
                with self.subTest(uid=uid, day=day):
                    releases.execute('DELETE FROM movie_release')
                    releases.execute('INSERT INTO movie_release VALUES (?, ?)', (uid, day))
                    self.assertEqual([], collect())
            for day, until in [('2026-12-24', '2027-01-16'), ('2026-10-17', '2027-01-15')]:
                with self.subTest(day=day):
                    releases.execute('UPDATE movie_release SET theatrical_date=? WHERE imdb_id=?', (day, UID))
                    self.assertEqual([(UID, 'cinema', '2027-01-14', until)], collect())

    def test_source_changes_and_missing_fields_are_not_authoritative_empty_snapshots(self):
        for invalid in [b'<html>oops</html>', b'<script data-drupal-selector="drupal-settings-json">{}</script>',
                        program(days=[]), program(name='Cinema Movie (re-release)'), program(preview=True)]:
            with self.assertRaises(c.ProviderError):
                c.cinema_program(invalid)
        with self.assertRaises(c.ProviderError):
            c.disc_feed(b'<rss><channel><title>A different feed</title></channel></rss>')

    def test_disc_evidence_requires_unique_typed_identity_and_correlated_release_dates(self):
        items = [disc_item('Cinema Alias 4K'), disc_item('Cinema Movie'), disc_item('Cinema Movie', '1978'),
                 disc_item('Sister Title'), disc_item('Collision'), disc_item('Adult Title'),
                 disc_item('Second Movie', published='Mon, 23 Nov 2026'),
                 disc_item('Second Movie', rating='Rated TV-MA')]
        for suffix in [' Bonus Disc', ' Season 2', ' Collection', ' Box Set', ' / Cinema Movie']:
            items.append(disc_item('Cinema Movie' + suffix))
        p = FixtureProvider({c.BLURAY: feed(items)})
        self.assertEqual([(UID, 'home', '2026-11-24', None), ('tt1234568', 'home', '2026-11-24', None)],
                         c.disc_signals(p, self.root, TODAY))

    def test_elapsed_announcement_remains_a_hint_until_post_release_publication(self):
        p = FixtureProvider({c.BLURAY: feed([disc_item('Cinema Movie', day='Nov 30, 2026',
                                                     published='Mon, 30 Nov 2026')])})
        expected = [(UID, 'scheduled', '2026-11-30', None)]
        self.assertEqual(expected, c.disc_signals(p, self.root, TODAY))
        self.assertEqual(expected, c.disc_signals(p, self.root, date(2026, 12, 5)))

    def test_month_calendar_scopes_id_to_a_single_movie_cell_and_never_verifies_availability(self):
        heading = 'New Digital Releases November 2026'
        content = (calendar_day('Monday November 2, 2026', rating(UID)) +
                   calendar_day('Monday November 30, 2026', rating('tt1234570')) +
                   calendar_day('Monday November 30, 2026', rating('tt1234571')) +
                   calendar_day('Monday November 30, 2026', rating('tt1234569')) +
                   calendar_day('Monday November 30, 2026', rating(UID) + rating('tt1234568')) +
                   calendar_day('December 2026 (estimated)', rating('tt1234568')))
        page = calendar(heading, content) + rating('tt1234568').encode()
        url = c.DVD + 'digital-releases/2026/11/digital-hd-releases-november-2026'
        signals = c.dvd_signals(FixtureProvider({url: page}), self.root, TODAY.replace(day=1), True)
        self.assertEqual([(UID, 'scheduled', '2026-11-02', None), ('tt1234570', 'scheduled', '2026-11-30', None)], signals)
        with self.assertRaises(c.ProviderError):
            c.MonthPage(page, date(2026, 12, 1), 'New Digital Releases December 2026')

    def test_failed_source_does_not_clear_previous_data_or_skip_other_months(self):
        digital = c.DVD + 'digital-releases/2027/1/digital-hd-releases-january-2027'
        page = calendar('New Digital Releases January 2027', calendar_day('Tuesday January 5, 2027', rating(UID)))
        provider = FixtureProvider({c.BLURAY: feed([disc_item('Cinema Movie')]), digital: page})
        us = [('scenef-newyork', [('tt1234567', 'cinema', '2026-12-31', '2026-12-31', 1798754400)])]
        with self.assertLogs(c.__name__, 'WARNING'), patch.object(c, 'collect_us_cinemas', return_value=us) as collect:
            result = dict(c.collect_calendars(provider, self.root, '2026-12-31'))
        collect.assert_called_once_with(provider, self.root, date(2026, 12, 31))
        self.assertEqual({**dict(us), 'bluray-new-releases': [(UID, 'home', '2026-11-24', None)],
                          'dvd-digital-2027-01': [(UID, 'scheduled', '2027-01-05', None)]}, result)
        self.assertEqual(8, len(set(provider.urls)))
