"""Cached worldwide theatrical and home release dates for movie search."""

from collections import deque
from contextlib import closing
from datetime import date, datetime, timedelta, timezone
from html.parser import HTMLParser
from http.client import HTTPException
from itertools import islice
import json
import os
from pathlib import Path
import re
import sqlite3
import sys
from threading import Condition, Thread
import time

import discovery as d
from seasonal_provider import DAY, ProviderError, PublicProvider, worldwide_release_rows
from release_calendars import collect_calendars
from release_facts import cached_releases
from release_providers import IdentityConflict, catalog_movie, official_dates, official_imdb, official_number, title_evidence


MOVIE_ID = re.compile(r'tt[0-9]{1,12}|tmdb:[1-9][0-9]{0,11}')
MAX_BATCH = 200
MAX_PENDING = 256
SCHEMA = """
CREATE TABLE IF NOT EXISTS movie_release (
    tmdb_id TEXT PRIMARY KEY, imdb_id TEXT UNIQUE, theatrical_date TEXT, home_date TEXT, age_rating TEXT
);
CREATE INDEX IF NOT EXISTS release_theatrical ON movie_release(theatrical_date, home_date);
CREATE INDEX IF NOT EXISTS release_home ON movie_release(home_date);
CREATE TABLE IF NOT EXISTS movie_release_check (content_id TEXT PRIMARY KEY, next_check INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS movie_signal (
    content_id TEXT NOT NULL, source TEXT NOT NULL, kind TEXT NOT NULL, day TEXT NOT NULL, valid_until TEXT, expires_at INTEGER,
    PRIMARY KEY(content_id, source, kind)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS signal_dates ON movie_signal(kind,day);
CREATE TABLE IF NOT EXISTS movie_release_final (content_id TEXT PRIMARY KEY) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS movie_release_revision (id INTEGER PRIMARY KEY CHECK(id=1), revision TEXT NOT NULL);
INSERT OR IGNORE INTO movie_release_revision VALUES (1, hex(randomblob(16)));
"""


class CanonicalPage(HTMLParser):
    def __init__(self, body):
        super().__init__()
        self.links = []
        self.feed(body.partition(b'</head>')[0].decode())
        self.close()

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if tag == 'link' and 'canonical' in (attrs.get('rel') or '').split():
            self.links.append(attrs.get('href') or '')


def typed_dates(body, number):
    page = CanonicalPage(body)
    canonical = re.escape(d.TMDB) + '/movie/' + re.escape(number) + r'(?:-[^/?#]+)?/releases/?'
    if len(page.links) != 1 or not re.fullmatch(canonical, page.links[0]):
        raise ProviderError('unverified release page identity')
    rows = list(worldwide_release_rows(body, strict_dates=True))
    if not rows:
        raise ProviderError('no recognized dated release rows')
    theatrical = min((row['date'] for row in rows if row['type'] in ('Theatrical', 'Theatrical (limited)')),
                     default=None)
    home = min((row['date'] for row in rows if row['type'] in ('Digital', 'Physical')), default=None)
    # Prefer the original US theatrical cut when home editions have a different certificate.
    certificates = [row for row in rows if row['country'] == 'US' and row['certification'] and
                    len(row['certification']) <= 16 and row['type'] in ('Theatrical', 'Theatrical (limited)', 'Digital', 'Physical')]
    preferred = min(certificates, key=lambda row: (not row['type'].startswith('Theatrical'), row['date']),
                    default=None)
    return [theatrical, home, preferred['certification'] if preferred else None]


def native_imdb_id(provider, uid):
    """The public catalog can name the same movie in both identifier namespaces."""
    try:
        doc = provider.load(provider.root, d.metadata_url(d.CATALOG, 'movie', uid))
    except (ProviderError, d.DiscoveryError, HTTPException, OSError, ValueError, TypeError, KeyError, AttributeError):
        return None
    raw = doc.get('meta') if isinstance(doc, dict) else None
    if not isinstance(raw, dict) or raw.get('type') != 'movie':
        return None
    card = d.safe_meta(raw)
    links = raw.get('links', [])
    if not card or not isinstance(links, list):
        return None
    keys = {key for _, key in d.title_keys(card)}
    for link in links:
        if isinstance(link, dict) and link.get('category') == 'source':
            url = str(link.get('url'))
            source = re.fullmatch(re.escape(d.TMDB) + r'/(movie|tv)/([1-9][0-9]{0,11})/?', url)
            if source:
                if source[1] != 'movie':
                    return None
                keys.add('tmdb:' + source[2])
            imdb_link = re.fullmatch(r'https://www\.imdb\.com/title/(tt[0-9]{1,12})/?', url)
            if imdb_link:
                keys.add(imdb_link[1])
    imdb = {key for key in keys if key.startswith('tt')}
    if len(imdb) == 1 and keys == imdb | {uid}:
        value = imdb.pop()
        return value if MOVIE_ID.fullmatch(value) else None
    return None


def movie_identity(provider, uid):
    imdb = None
    if uid.startswith('tmdb:'):
        number = uid[5:]
        imdb = native_imdb_id(provider, uid) or official_imdb(provider, number)
    else:
        try:
            meta = provider.card('movie', uid)
        except (ProviderError, d.DiscoveryError, HTTPException, OSError, ValueError, TypeError, AttributeError):
            meta = None
        if not meta:
            number = official_number(provider, uid)
            if number:
                return number, uid
        # A typed title card must independently identify this IMDb movie and its TMDB movie.
        if not isinstance(meta, dict) or meta.get('type') != 'movie':
            raise ProviderError('unverified movie identity')
        identities = d.title_keys(meta)
        imdb_ids = {value for _, value in identities if value.startswith('tt')}
        native_ids = {value[5:] for _, value in identities if value.startswith('tmdb:')}
        if imdb_ids == {uid} and not native_ids:
            number = official_number(provider, uid)
            if number:
                return number, uid
        if imdb_ids != {uid} or len(native_ids) != 1:
            raise ProviderError('unverified movie identity')
        imdb, number = uid, native_ids.pop()
        if not re.fullmatch('[1-9][0-9]{0,11}', number):
            raise ProviderError('invalid TMDB movie identity')
    return number, imdb


def fetch_dates(provider, uid):
    number, imdb = movie_identity(provider, uid)
    try:
        theatrical, home, age_rating = official_dates(provider, number, imdb)
    except IdentityConflict:
        raise
    except ProviderError:
        url = f'{d.TMDB}/movie/{number}/releases?language=en-US'
        ttl = min(DAY // 4, time.time() % DAY)
        theatrical, home, age_rating = provider.request(url, lambda body: typed_dates(body, number), ttl,
                                            cache_version='typed-worldwide-v2')
    return number, imdb, theatrical, home, age_rating


def write_signals(db, source, signals, today, *, snapshot=False):
    """Publish one parsed source atomically. A failed fetch never replaces other evidence."""
    entries = {}
    for signal in signals:
        uid, kind, day, until = signal[:4]
        expires_at = signal[4] if len(signal) == 5 else None
        if (len(signal) not in (4, 5) or (source.startswith('scenef-') and expires_at is None)
                or (expires_at is not None and (kind != 'cinema' or type(expires_at) is not int
                    or datetime.fromtimestamp(expires_at, timezone.utc).date().isoformat() != until))):
            raise ValueError('invalid release signal expiry')
        if not MOVIE_ID.fullmatch(uid) or kind not in ('scheduled', 'home', 'cinema'):
            raise ValueError('invalid release signal')
        if (date.fromisoformat(day).isoformat() != day
                or (until and date.fromisoformat(until).isoformat() != until)
                or (kind == 'cinema' and not until) or (kind != 'scheduled' and day > today)):
            raise ValueError('invalid release signal dates')
        entries[(uid, kind)] = (uid, source, kind, day, until, expires_at)
    before = db.total_changes
    if snapshot:
        # Calendar dates can move and bookings can be cancelled. A new edition
        # going off the RSS feed cannot retract an actual physical release.
        db.execute("""DELETE FROM movie_signal WHERE source=? AND kind IN ('cinema','scheduled')
                      AND content_id NOT IN (SELECT value FROM json_each(?))""",
                   (source, json.dumps([uid for uid, _ in entries])))
    db.executemany("""INSERT INTO movie_signal(content_id,source,kind,day,valid_until,expires_at)
                      VALUES (?,?,?,?,?,?) ON CONFLICT(content_id,source,kind)
                      DO UPDATE SET day=excluded.day,valid_until=excluded.valid_until,expires_at=excluded.expires_at
                      WHERE day<>excluded.day OR valid_until IS NOT excluded.valid_until OR expires_at IS NOT excluded.expires_at""", entries.values())
    # Released is the last stage of the movie's own lifecycle. Remember the
    # transition even when the storefront vanishes before a later theatrical run.
    # Keep only our title identifier. Current availability, dates and source
    # records have their own retention and are never reconstructed from this flag.
    db.executemany('INSERT OR IGNORE INTO movie_release_final VALUES (?)',
                   [(uid,) for uid, _, kind, day, until, _ in entries.values()
                    if kind == 'home' and (not until or until >= today)])
    return before != db.total_changes


def bump_revision(db):
    db.execute('UPDATE movie_release_revision SET revision=hex(randomblob(16)) WHERE id=1')


class MovieReleases:
    def __init__(self, root, *, catalog_dir=None):
        root = Path(root)
        root.mkdir(parents=True, exist_ok=True, mode=0o700)
        self.path = root / 'movie-releases.sqlite3'
        self.catalog_dir = Path(catalog_dir or os.environ.get('MKBTV_CATALOG_DIR', root.parent / 'catalog'))
        self.provider = PublicProvider(root)
        self.condition = Condition()
        self.queue = deque()
        self.pending = set()
        self.running = False
        self.refresh_seeds = False
        self.thread = None
        with closing(sqlite3.connect(self.path)) as db:
            db.execute('PRAGMA journal_mode=WAL')
            db.executescript(SCHEMA)
            with db:
                db.execute('BEGIN IMMEDIATE')
                if 'expires_at' not in {col[1] for col in db.execute('PRAGMA table_info(movie_signal)')}:
                    db.execute('ALTER TABLE movie_signal ADD COLUMN expires_at INTEGER')
                db.execute('CREATE INDEX IF NOT EXISTS signal_expiry ON movie_signal(expires_at) WHERE expires_at IS NOT NULL')
                columns = {row[1] for row in db.execute('PRAGMA table_info(movie_release)')}
                if 'age_rating' not in columns:
                    db.execute('ALTER TABLE movie_release ADD COLUMN age_rating TEXT')
                    db.execute('UPDATE movie_release_check SET next_check=0')
                if 'home_checked_on' not in columns:
                    # The old cache did not record whether it saw a date before or
                    # after release. Recheck before treating one as positive proof.
                    db.execute('ALTER TABLE movie_release ADD COLUMN home_checked_on TEXT')
                    db.execute('UPDATE movie_release_check SET next_check=0')
                    bump_revision(db)
                if 'original_year' not in columns:
                    db.execute('ALTER TABLE movie_release ADD COLUMN original_year INTEGER')

    def start(self):
        with self.condition:
            if self.thread and self.thread.is_alive():
                return
            self.running = True
            self.thread = Thread(target=self._worker, name='movie-releases', daemon=True)
            self.thread.start()

    def stop(self):
        with self.condition:
            self.running = False
            self.pending.difference_update(self.queue)
            self.queue.clear()
            self.condition.notify_all()
            thread = self.thread
        if thread:
            thread.join(timeout=2)

    def lookup(self, ids, *, enqueue=True):
        wanted = list(dict.fromkeys(uid for uid in islice(ids, MAX_BATCH)
                                    if isinstance(uid, str) and MOVIE_ID.fullmatch(uid)))
        now = time.time()
        with closing(sqlite3.connect(self.path, timeout=0.15)) as db:
            db.execute('BEGIN')
            known = cached_releases(db, wanted, now)
            fresh = {row[0] for row in db.execute("""SELECT content_id FROM movie_release_check
                WHERE content_id IN (SELECT value FROM json_each(?)) AND next_check>?""", (json.dumps(wanted), now))}
        releases = {uid: known[uid][1] if uid in known else {'status': 'unknown'} for uid in wanted}
        due = [uid for uid in wanted if uid not in fresh]
        if not enqueue:
            return {'releases': releases, 'pending': False}
        with self.condition:
            if self.running:
                for uid in due:
                    if uid not in self.pending and len(self.pending) < MAX_PENDING:
                        self.pending.add(uid)
                        self.queue.append(uid)
                if due:
                    self.condition.notify()
            # A poll can admit more visible titles after a full queue drains.
            pending = self.running and bool(due)
        return {'releases': releases, 'pending': pending}

    def _save_dates(self, db, number, imdb, theatrical, home, age_rating, today):
        old = db.execute("""SELECT imdb_id,theatrical_date,home_date,age_rating,home_checked_on,original_year
                            FROM movie_release WHERE tmdb_id=?""", (number,)).fetchone()
        if old and imdb and old[0] and old[0] != imdb:
            raise IdentityConflict('conflicting IMDb identity')
        imdb = imdb or (old[0] if old else None)
        movie = catalog_movie(self.catalog_dir, imdb)
        year = movie[1] if movie else (old[5] if old else None)
        checked = today if home else None
        if old:
            # A new edition or an incomplete source refresh cannot erase an
            # already documented home release. Preserve a verified correction
            # to an earlier date. Planned dates remain freely replaceable.
            previous = old[2]
            if previous and previous <= today and old[4] and old[4] >= previous:
                if not home or previous <= home:
                    home, checked = previous, old[4]
            if old[1] and old[1] <= today:
                theatrical = min(theatrical or old[1], old[1])
            age_rating = age_rating or old[3]
        values = (imdb, theatrical, home, age_rating, checked, year)
        if old != values:
            db.execute("""INSERT INTO movie_release(tmdb_id,imdb_id,theatrical_date,home_date,age_rating,home_checked_on,original_year)
                          VALUES (?,?,?,?,?,?,?) ON CONFLICT(tmdb_id) DO UPDATE SET imdb_id=excluded.imdb_id,
                          theatrical_date=excluded.theatrical_date, home_date=excluded.home_date,
                          age_rating=excluded.age_rating, home_checked_on=excluded.home_checked_on,
                          original_year=excluded.original_year""", (number, *values))
            if home and checked and home <= checked and home <= today:
                db.execute('INSERT OR IGNORE INTO movie_release_final VALUES (?)', (imdb or 'tmdb:' + number,))
            bump_revision(db)
        return imdb, theatrical, home

    def _refresh(self, uid):
        now = int(time.time())
        today = datetime.fromtimestamp(now, timezone.utc).date().isoformat()
        with closing(sqlite3.connect(self.path)) as db:
            check = db.execute('SELECT next_check FROM movie_release_check WHERE content_id=?', (uid,)).fetchone()
            if check and check[0] > now:
                return
            known = db.execute("""SELECT tmdb_id,imdb_id,theatrical_date,home_date FROM movie_release
                               WHERE imdb_id=? OR (substr(?,1,5)='tmdb:' AND tmdb_id=substr(?,6))""",
                               (uid, uid, uid)).fetchone()
            number, imdb, theatrical, home = known or (
                uid[5:] if uid.startswith('tmdb:') else None, uid if uid.startswith('tt') else None, None, None)
            aliases = [uid]
            ttl = 900
            verified_home = False
            try:
                try:
                    number, identified, theatrical, home, rating = fetch_dates(self.provider, uid)
                    with db:
                        db.execute('BEGIN IMMEDIATE')
                        imdb, theatrical, home = self._save_dates(db, number, identified, theatrical, home, rating, today)
                    aliases = ['tmdb:' + number] + ([imdb] if imdb else [])
                    ttl = 30 * DAY if home and home <= today else DAY // 4
                    verified_home = bool(home and home <= today)
                except IdentityConflict:
                    raise
                except (ProviderError, d.DiscoveryError, HTTPException, OSError, ValueError):
                    # Exact-ID store, subscription and calendar evidence still works
                    # when the release-date service is down or has never seen a film.
                    if not known:
                        try:
                            number, imdb = movie_identity(self.provider, uid)
                            with db:
                                db.execute('BEGIN IMMEDIATE')
                                imdb, theatrical, home = self._save_dates(db, number, imdb, None, None, None, today)
                        except IdentityConflict:
                            raise
                        except (ProviderError, d.DiscoveryError, HTTPException, OSError, ValueError):
                            pass
                observations = () if verified_home else title_evidence(
                    self.provider, self.catalog_dir, uid, number, imdb, today, theatrical)
                for source, signals in observations:
                    if any(row[0] not in {uid, imdb, 'tmdb:' + number if number else None} for row in signals):
                        raise IdentityConflict('mismatched evidence')
                    with db:
                        if write_signals(db, source, signals, today):
                            bump_revision(db)
                    if signals:
                        ttl = max(ttl, DAY // 4)
            except (IdentityConflict, sqlite3.IntegrityError):
                aliases, ttl = [uid], DAY // 4
            except (ProviderError, d.DiscoveryError, HTTPException, OSError, ValueError):
                pass
            # Wake around the promised day even if today's data remains scheduled.
            if home and home > today:
                midnight = datetime.fromisoformat(home).replace(tzinfo=timezone.utc).timestamp()
                ttl = min(ttl, max(60, int(midnight - now)))
            with db:
                db.executemany('INSERT OR REPLACE INTO movie_release_check VALUES (?,?)',
                               [(key, now + ttl) for key in aliases])

    def refresh_calendars(self, provider, today):
        screenings_changed = False
        with closing(sqlite3.connect(self.path)) as db:
            for source, signals in collect_calendars(provider, self.catalog_dir, today):
                with db:
                    db.execute('BEGIN IMMEDIATE')
                    if write_signals(db, source, signals, today.isoformat(), snapshot=True):
                        bump_revision(db)
                        if any(signal[1] == 'cinema' for signal in signals):
                            screenings_changed = True
            with db:
                count = db.execute("""DELETE FROM movie_signal WHERE valid_until<? OR
                                      (kind='scheduled' AND day<?)""",
                                   (today.isoformat(), (today - timedelta(days=35)).isoformat())).rowcount
                if count:
                    bump_revision(db)

        if screenings_changed:
            # Check the new program even if the hourly seed scan ran before the
            # first listings arrived. All network calls stay on the title worker.
            with self.condition:
                self.refresh_seeds = True
                self.condition.notify()

    def calendar_worker(self, stop):
        # A slow publisher must never block a visible title's enrichment queue.
        provider = PublicProvider(self.path.parent)
        while not stop.is_set():
            try:
                self.refresh_calendars(provider, datetime.now(timezone.utc).date())
            except (ProviderError, d.DiscoveryError, HTTPException, OSError, sqlite3.Error, ValueError) as error:
                print(f'Release calendar refresh failed ({type(error).__name__})', file=sys.stderr)
            stop.wait(6 * 3600)

    def _seeds(self):
        """Warm a few public chart leaders even before the first filtered search."""
        seeds = []
        path = self.catalog_dir / 'feeds.sqlite3'
        if path.is_file():
            with closing(sqlite3.connect(path.resolve().as_uri() + '?mode=ro', uri=True, timeout=1)) as db:
                for key in ('trending', 'popular'):
                    rows = db.execute("""
                        SELECT coalesce(imdb_id, CASE WHEN tmdb_type='movie' THEN 'tmdb:'||tmdb_id END, source_id)
                        FROM member WHERE key=? AND type='movie' ORDER BY rank LIMIT 40
                    """, (key,))
                    seeds.extend(uid for uid, in rows if isinstance(uid, str) and MOVIE_ID.fullmatch(uid))
        path = self.catalog_dir / 'catalog.sqlite3'
        if path.is_file():
            with closing(sqlite3.connect(path.resolve().as_uri() + '?mode=ro', uri=True, timeout=1)) as db:
                rows = db.execute("""SELECT imdb_id FROM title WHERE type='movie' AND adult=0
                                     ORDER BY votes DESC,id LIMIT 20""")
                seeds.extend(uid for uid, in rows if isinstance(uid, str) and MOVIE_ID.fullmatch(uid))
        with closing(sqlite3.connect(self.path)) as db:
            # A publisher's planned date triggers a fresh availability check.
            # Include currently playing films even if they disappear from the charts.
            due = db.execute("""SELECT DISTINCT s.content_id FROM movie_signal s
                LEFT JOIN movie_release_check c ON c.content_id=s.content_id
                WHERE (s.kind='cinema' AND s.valid_until>=date('now')
                    OR s.kind='scheduled' AND s.day BETWEEN date('now','-7 days') AND date('now'))
                AND coalesce(c.next_check,0)<=unixepoch() ORDER BY coalesce(c.next_check,0),s.content_id LIMIT 100""")
            priorities = [row[0] for row in due]
            due_dates = db.execute("""SELECT coalesce(imdb_id,'tmdb:'||tmdb_id) AS uid FROM movie_release
                LEFT JOIN movie_release_check ON content_id=coalesce(imdb_id,'tmdb:'||tmdb_id)
                WHERE coalesce(home_checked_on,'')<home_date AND home_date BETWEEN date('now','-7 days') AND date('now')
                  AND coalesce(next_check,0)<=unixepoch() ORDER BY home_date LIMIT 100""")
            priorities.extend(row[0] for row in due_dates)
        return deque(dict.fromkeys(priorities + seeds))

    def _worker(self):
        seeds = deque()
        next_seed = 0
        served = 0
        while True:
            with self.condition:
                if not self.running:
                    return
                if self.refresh_seeds or time.monotonic() >= next_seed:
                    self.refresh_seeds = False
                    uid = None
                elif self.queue and (not seeds or served % 4 != 3):
                    uid = self.queue.popleft()
                elif seeds:
                    uid = seeds.popleft()
                    if uid in self.pending:
                        continue
                    self.pending.add(uid)
                elif time.monotonic() < next_seed:
                    self.condition.wait(timeout=max(0, next_seed - time.monotonic()))
                    continue
                else:
                    uid = None
            try:
                if uid is None:
                    next_seed = time.monotonic() + 3600
                    seeds = self._seeds()
                else:
                    self._refresh(uid)
                    served += 1
            except (sqlite3.Error, OSError, HTTPException, ProviderError, d.DiscoveryError,
                    ValueError, TypeError, KeyError, AttributeError, RecursionError) as error:
                print(f'Movie release refresh failed ({type(error).__name__})', file=sys.stderr)
                if uid is not None:
                    try:
                        with closing(sqlite3.connect(self.path)) as db, db:
                            db.execute('INSERT OR REPLACE INTO movie_release_check VALUES (?,?)', (uid, int(time.time())+900))
                    except sqlite3.Error:
                        pass
            finally:
                if uid is not None:
                    with self.condition:
                        self.pending.discard(uid)
