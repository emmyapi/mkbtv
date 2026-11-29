"""Bulk public release calendars and dated evidence for the discovery worker."""

from contextlib import closing
from datetime import date, datetime, timedelta
from email.utils import parsedate_to_datetime
from html import unescape
from html.parser import HTMLParser
from http.client import HTTPException
import json
import logging
from pathlib import Path
import re
import sqlite3
from xml.etree import ElementTree

import discovery as d
from release_facts import FIRST_RUN_DAYS
from seasonal_provider import DAY, ProviderError
from us_cinemas import collect_us_cinemas


NFBIO = 'https://www.nfbio.dk/?city=storkobenhavn'
BLURAY = 'https://www.blu-ray.com/rss/newreleasesfeed.xml'
DVD = 'https://www.dvdsreleasedates.com/'
IMDB = re.compile(r'tt[0-9]{7,10}')
REISSUE = re.compile(r'\b(?:re-?release|repremiere|re-issue|reissue|restored|restaureret|klassiker)\b', re.I)
MULTI_DISC_TITLE = re.compile(
    r'\b(?:seasons?|series|box(?:ed)?\s*sets?|collection|trilogy|double feature|bonus|discs? [0-9]+|'
    r'episodes?|special features|anthology|complete saga)\b|\s/\s', re.I
)
SOURCE_ERRORS = (ProviderError, d.DiscoveryError, HTTPException, OSError, ValueError, TypeError,
                 RecursionError, sqlite3.Error)


def iso_day(value):
    try:
        result = date.fromisoformat(value)
        return result if value == result.isoformat() else None
    except (TypeError, ValueError):
        return None


def catalog(catalog_dir):
    path = (Path(catalog_dir) / 'catalog.sqlite3').resolve()
    return closing(sqlite3.connect(path.as_uri() + '?mode=ro', uri=True, timeout=1))


def match_movie(db, name, year):
    # Both lookups have NOCASE indexes. Keep same-year series, shorts and adults
    # in the ambiguity check even though they cannot be the returned identity.
    rows = db.execute("""
        SELECT imdb_id, subtype, adult FROM title WHERE year=? AND id IN (
            SELECT id FROM title WHERE name=? COLLATE NOCASE
            UNION SELECT title_id FROM aka WHERE name=? COLLATE NOCASE
        ) LIMIT 2
    """, (year, name, name)).fetchall()
    if len(rows) == 1 and rows[0][1:] == ('movie', 0):
        return rows[0][0]
    return None


def drupal_field(values, name):
    field = values.get(name)
    value = field.get('x-default') if isinstance(field, dict) else None
    if isinstance(value, list) and len(value) == 1 and isinstance(value[0], dict):
        value = value[0].get('value')
    return value if isinstance(value, str) else ''


def cinema_program(body):
    scripts = re.findall(rb'<script\b[^>]*\bdata-drupal-selector="drupal-settings-json"[^>]*>(.*?)</script>',
                         body, re.S | re.I)
    if len(scripts) != 1:
        raise ProviderError('missing cinema program')
    data = json.loads(scripts[0])
    movie_data = data.get('movie') if isinstance(data, dict) else None
    movies = movie_data.get('moviesCurrent') if isinstance(movie_data, dict) else None
    if not isinstance(movies, dict) or not movies:
        raise ProviderError('invalid cinema program')
    rows = []
    for key, item in movies.items():
        if not isinstance(item, dict) or item.get('in_preview'):
            continue
        values = item.get('\x00*\x00values')
        if (not isinstance(values, dict) or drupal_field(values, 'nid') != key
                or drupal_field(values, 'type') != 'movie'):
            continue
        uid = drupal_field(values, 'field_imdb_id')
        premiere = drupal_field(values, 'field_premiere_date')
        names = [drupal_field(values, 'field_original_title'), drupal_field(values, 'title')]
        if not IMDB.fullmatch(uid) or not iso_day(premiere) or not any(names) or any(REISSUE.search(n) for n in names):
            continue
        cinemas = item.get('cinemas')
        if not isinstance(cinemas, dict):
            continue
        days = sorted({day for venue, shows in cinemas.items() if venue.isdigit() and isinstance(shows, dict)
                       for day, formats in shows.items() if iso_day(day) and isinstance(formats, dict)
                       and isinstance(formats.get('versions'), dict) and formats['versions']})
        if days:
            rows.append((uid, names, premiere, days))
    if not rows:
        raise ProviderError('no identifiable dated cinema listings')
    return rows


def first_run_start(provider, db, uid, names, opening):
    names = {name for name in names if name}
    if any(match_movie(db, name, opening.year) == uid for name in names):
        return opening
    if not any(match_movie(db, name, opening.year - 1) == uid for name in names):
        return None
    # A film can open abroad in December and reach Denmark in January. In that
    # case anchor the first-run window to its earliest verified theatrical date.
    root = getattr(provider, 'root', None)
    if root is None:
        return None
    path = (Path(root) / 'movie-releases.sqlite3').resolve()
    try:
        with closing(sqlite3.connect(path.as_uri() + '?mode=ro', uri=True, timeout=1)) as releases:
            row = releases.execute('SELECT theatrical_date FROM movie_release WHERE imdb_id=?', (uid,)).fetchone()
    except sqlite3.Error:
        return None
    first = iso_day(row[0]) if row else None
    return first if first and first <= opening else None


def cinema_signals(provider, catalog_dir, today):
    program = provider.request(NFBIO, cinema_program, DAY // 4, cache_version='cinema-program-v1')
    signals = []
    with catalog(catalog_dir) as db:
        for uid, names, premiere, days in program:
            opening = date.fromisoformat(premiere)
            if not opening <= today <= opening + timedelta(days=FIRST_RUN_DAYS) or today.isoformat() not in days:
                continue
            first = first_run_start(provider, db, uid, names, opening)
            if first is None or today > first + timedelta(days=FIRST_RUN_DAYS):
                continue
            limit = first + timedelta(days=FIRST_RUN_DAYS)
            # A single repertory showing next month must not prolong this run.
            until = today
            for day in sorted(date.fromisoformat(v) for v in days if v > today.isoformat()):
                if day != until + timedelta(days=1) or day > limit:
                    break
                until = day
            signals.append((uid, 'cinema', premiere, until.isoformat()))
    return signals


def disc_feed(body):
    try:
        channel = ElementTree.fromstring(body).find('channel')
    except ElementTree.ParseError as exc:
        raise ProviderError('invalid Blu-ray RSS') from exc
    if channel is None or channel.findtext('title') != 'Blu-ray.com - Movies - New Releases':
        raise ProviderError('unrecognized Blu-ray RSS')
    try:
        issued = parsedate_to_datetime(channel.findtext('lastBuildDate') or '').date()
    except (TypeError, ValueError, OverflowError) as exc:
        raise ProviderError('undated Blu-ray RSS') from exc
    rows = []
    for item in channel.findall('item'):
        label = item.findtext('title') or ''
        title = re.fullmatch(r'(.+?)(?: 4K)? \(Blu-ray\)', label)
        description = item.findtext('description') or ''
        specs = re.match(r'\s*<b>\s*<font\b[^>]*>([^<>]+)</font>\s*</b>', description, re.I)
        if not title or not specs or item.findtext('category') != 'blu-ray' or MULTI_DISC_TITLE.search(label):
            continue
        fields = [unescape(v).strip() for v in specs[1].split('|')]
        if len(fields) != 5 or not re.fullmatch(r'[0-9]{4}', fields[1]) or 'TV-' in fields[3]:
            continue
        try:
            released = datetime.strptime(fields[4], '%b %d, %Y').date()
            item_day = parsedate_to_datetime(item.findtext('pubDate') or '').date()
        except (TypeError, ValueError, OverflowError):
            continue
        if item_day == released:
            rows.append((unescape(title[1]), int(fields[1]), released.isoformat()))
    return issued.isoformat(), rows


def disc_signals(provider, catalog_dir, today):
    issued, entries = provider.request(BLURAY, disc_feed, DAY // 2, cache_version='physical-feed-v1')
    if issued > today.isoformat():
        raise ProviderError('future Blu-ray RSS publication')
    signals = set()
    with catalog(catalog_dir) as db:
        for title, year, released in entries:
            uid = match_movie(db, title, year)
            if uid:
                # A cached, pre-announced disc needs a post-release publication.
                kind = 'home' if released <= issued else 'scheduled'
                signals.add((uid, kind, released, None))
    return sorted(signals)


class MonthPage(HTMLParser):
    """Only associate IMDb rating links inside a movie cell with its date heading."""

    def __init__(self, body, month, heading):
        super().__init__()
        self.month = month
        self.heading = heading
        self.heading_seen = self.in_heading = False
        self.calendar_depth = 0
        self.cells = []
        self.day = None
        self.ids = set()
        self.rows = set()
        self.feed(body.decode())
        self.close()
        if not self.heading_seen or not self.rows:
            raise ProviderError('unrecognized DVD release calendar')

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        classes = (attrs.get('class') or '').split()
        if tag == 'h1':
            self.in_heading = True
        if tag == 'table' and (self.calendar_depth or 'fieldtable-inner' in classes):
            if not self.calendar_depth:
                self.day = None
            self.calendar_depth += 1
        if not self.calendar_depth:
            return
        if tag == 'td':
            self.cells.append(classes)
            if 'reldate' in classes:
                self.day = None
            if 'dvdcell' in classes:
                self.ids = set()
        if (tag == 'a' and self.cells and 'imdblink' in self.cells[-1]
                and any('dvdcell' in cell for cell in self.cells)):
            match = re.fullmatch(r'https?://(?:www\.)?imdb\.com/title/(tt[0-9]{7,10})/?', attrs.get('href') or '')
            if match:
                self.ids.add(match[1])

    def handle_endtag(self, tag):
        if tag == 'h1':
            self.in_heading = False
        if not self.calendar_depth:
            return
        if tag == 'td' and self.cells:
            if 'dvdcell' in self.cells.pop() and self.day and len(self.ids) == 1:
                self.rows.add((next(iter(self.ids)), self.day.isoformat()))
        if tag == 'table':
            self.calendar_depth -= 1
            if not self.calendar_depth:
                self.cells.clear()

    def handle_data(self, text):
        if self.in_heading and text.strip() == self.heading:
            self.heading_seen = True
        if self.cells and 'reldate' in self.cells[-1]:
            try:
                day = datetime.strptime(text.strip(), '%A %B %d, %Y').date()
            except ValueError:
                return
            if day.replace(day=1) == self.month:
                self.day = day


def dvd_signals(provider, catalog_dir, month, digital):
    label, path = ('Digital', 'digital-releases/{year}/{m}/digital-hd-releases-') if digital else (
        'DVD', 'releases/{year}/{m}/new-dvd-releases-')
    name = month.strftime('%B')
    url = DVD + path.format(year=month.year, m=month.month) + f'{name.lower()}-{month.year}'
    heading = f'New {label} Releases {name} {month.year}'
    entries = provider.request(url, lambda body: sorted(MonthPage(body, month, heading).rows),
                               DAY // 2, cache_version='dated-imdb-cells-v1')
    signals = []
    with catalog(catalog_dir) as db:
        for uid, day in entries:
            row = db.execute('SELECT subtype, adult FROM title WHERE id=?', (int(uid[2:]),)).fetchone()
            if row == ('movie', 0):
                signals.append((uid, 'scheduled', day, None))
    return signals


def collect_calendars(provider, catalog_dir, today):
    """Yield independent successful sources. Dates are ISO and expiry is inclusive."""
    today = date.fromisoformat(today) if isinstance(today, str) else today
    for source, collect in [('nfbio-current', cinema_signals), ('bluray-new-releases', disc_signals)]:
        try:
            signals = collect(provider, catalog_dir, today)
        except SOURCE_ERRORS as exc:
            logging.getLogger(__name__).warning('%s unavailable (%s)', source, type(exc).__name__)
            continue
        yield source, signals
    yield from collect_us_cinemas(provider, catalog_dir, today)
    current = today.replace(day=1)
    previous = (current - timedelta(days=1)).replace(day=1)
    following = (current + timedelta(days=32)).replace(day=1)
    for month in (current, following, previous):
        for kind in ('digital', 'physical'):
            source = f'dvd-{kind}-{month:%Y-%m}'
            try:
                signals = dvd_signals(provider, catalog_dir, month, kind == 'digital')
            except SOURCE_ERRORS as exc:
                logging.getLogger(__name__).warning('%s unavailable (%s)', source, type(exc).__name__)
                continue
            yield source, signals
