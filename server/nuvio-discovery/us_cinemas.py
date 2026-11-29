"""Current feature-film performances from a fixed sample of US chain theaters."""

from contextlib import closing
from datetime import date, datetime, timedelta, timezone
from http.client import HTTPException
import json
import logging
from pathlib import Path
import re
import sqlite3
import time
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import Request, build_opener
from zoneinfo import ZoneInfo

import discovery as d
from release_providers import NoRedirect
from seasonal_provider import ProviderError


BOARDS = {'la-central': 'America/Los_Angeles', 'newyork': 'America/New_York',
          'miami': 'America/New_York', 'oahu': 'Pacific/Honolulu'}
VENUE_ID = re.compile(r'[a-z0-9]+(?:-[a-z0-9]+)*')
CHAIN_HOSTS = {'amc': 'www.amctheatres.com', 'regal': 'www.regmovies.com', 'cinemark': 'www.cinemark.com'}
ENDPOINT = 'https://scenef.com/api/listings?'
OPEN = build_opener(NoRedirect()).open
MAX_AGE = timedelta(hours=24)
MAX_BYTES = 5 * 1024 * 1024
MAX_CACHE = 512 * 1024
CACHE_VERSION = 2
ETAG = re.compile(r'(?:W/)?"[\x21\x23-\x7e]{1,128}"')
IMDB = re.compile(r'tt[0-9]{7,10}')
SPECIAL = re.compile(r'\b(re[- ]?release|re[- ]?issue|repertory|restor(?:ed|ation)|anniversary (?:screening|edition)|'
                     r'double feature|encore (?:screening|presentation)|live (?:broadcast|from)|'
                     r'(?:met|metropolitan) opera|national theatre live|royal (?:ballet|opera)|'
                     r'(?:season|series) (?:finale|premiere)|episodes? [0-9]+)\b', re.I)
FORMAT_TAGS = {'3d', '4dx', 'audio-description', 'box-office', 'closed-caption', 'dbox', 'dolby', 'imax', 'rpx',
               'screenx', 'sold-out', 'subtitled', '35mm', '70mm', 'open-caption', 'xd'}
UTC = timezone.utc
SOURCE_ERRORS = (ProviderError, HTTPException, OSError, ValueError, TypeError, KeyError, OverflowError,
                 RecursionError, sqlite3.Error)


def _now():
    return datetime.now(UTC)


def _instant(value):
    if not isinstance(value, str):
        return None
    try:
        stamp = datetime.fromisoformat(value.replace('Z', '+00:00'))
        return stamp if stamp.tzinfo else None
    except ValueError:
        return None


def _project(body, region, local_day):
    """Keep only the evidence we can use, including each verification timestamp for 304s."""
    board = json.loads(body)
    zone = BOARDS[region]
    if not isinstance(board, dict) or board.get('region') != region or board.get('timezone') != zone:
        raise ProviderError('unexpected SceneF board')
    as_of = board.get('data_as_of')
    if not _instant(as_of):
        raise ProviderError('undated SceneF board')
    counts = board.get('counts')
    for key in ('venues', 'films', 'screenings'):
        rows = board.get(key)
        if (not isinstance(counts, dict) or not isinstance(rows, list) or len(rows) != counts.get(key)
                or not all(isinstance(row, dict) for row in rows)):
            raise ProviderError('incomplete SceneF board')

    venues, seen, ambiguous = set(), set(), set()
    for row in board['venues']:
        venue, chain = row.get('id'), row.get('platform')
        if not isinstance(venue, str) or len(venue) > 120 or not VENUE_ID.fullmatch(venue):
            continue
        if venue in seen:
            ambiguous.add(venue)
        seen.add(venue)
        site = urlsplit(row['website']) if isinstance(row.get('website'), str) else None
        if (row.get('region') == region and chain in CHAIN_HOSTS and site and site.scheme == 'https'
                and site.netloc == CHAIN_HOSTS[chain]):
            venues.add(venue)
    venues.difference_update(ambiguous)
    if board['screenings'] and not venues:
        raise ProviderError('unrecognized SceneF venues')

    films, aliases, conflicts = {}, {}, set()
    for row in board['films']:
        key, imdb, number = row.get('key'), row.get('imdbId'), row.get('tmdbId')
        title, year = row.get('title'), row.get('year')
        if (type(number) is not int or not 0 < number < 10**12 or key != f'tmdb-{number}'
                or not isinstance(imdb, str) or not IMDB.fullmatch(imdb)):
            continue
        if imdb in aliases and aliases[imdb] != key:
            conflicts.update((key, aliases[imdb]))
        aliases[imdb] = key
        if key in films:
            conflicts.add(key)
        films[key] = (imdb, number, title, year)

    last_starts = {}
    tz = ZoneInfo(zone)
    for row in board['screenings']:
        key = row.get('filmKey')
        if key not in films or key in conflicts or row.get('venueId') not in venues or row.get('nightOf') != local_day:
            continue
        imdb, number, title, year = films[key]
        if (not isinstance(title, str) or not 0 < len(title) <= 300 or type(year) is not int or SPECIAL.search(title)
                or year not in (int(local_day[:4]) - 1, int(local_day[:4]))):
            continue
        tags, freshness = row.get('tags'), row.get('freshness')
        if (not isinstance(tags, list) or any(tag not in FORMAT_TAGS for tag in tags)
                or row.get('confidence') not in ('single-source', 'corroborated', 'venue-published')
                or row.get('source_tier') not in ('licensed-feed', 'public-feed', 'verified-scrape', 'venue-api')
                or not isinstance(freshness, dict) or freshness.get('status') != 'current'
                or freshness.get('source_status') != 'ok' or freshness.get('retained') is not False):
            continue
        starts, verified = _instant(row.get('startsAt')), _instant(row.get('verified_at'))
        hours = freshness.get('stale_after_hours')
        if not starts or not verified or type(hours) not in (int, float) or not 0 < hours <= 168:
            continue
        local = starts.astimezone(tz)
        if local.utcoffset() != starts.utcoffset() or local.date().isoformat() != local_day:
            continue
        # For the same movie and freshness deadline, the last start covers all earlier starts.
        identity = (imdb, number, title, year, verified.isoformat(), min(hours, 24))
        last_starts[identity] = max(last_starts.get(identity, starts), starts)
    rows = [[*identity, start.isoformat()] for identity, start in last_starts.items()]
    return {'as_of': as_of, 'rows': rows}


def _fetch(provider, region, local_day, *, retain_on_error=False):
    if region not in BOARDS or date.fromisoformat(local_day).isoformat() != local_day:
        raise ProviderError('invalid SceneF board request')
    url = ENDPOINT + urlencode({'region': region, 'night': local_day})
    # Tomorrow's cache becomes today's after midnight. Adjacent dates never share a slot.
    suffix = '-odd' if date.fromisoformat(local_day).toordinal() % 2 else ''
    path = Path(provider.root) / 'seasonal' / f'scenef-{region}{suffix}.json'
    headers = {'User-Agent': 'mkbtv-discovery/1', 'Accept': 'application/json'}
    cached = None
    try:
        with path.open('rb') as stream:
            raw = stream.read(MAX_CACHE + 1)
        if len(raw) <= MAX_CACHE:
            old = json.loads(raw)
            if (isinstance(old, dict) and old.get('version') == CACHE_VERSION and old.get('url') == url
                    and isinstance(old.get('etag'), str) and (old['etag'] == '' or ETAG.fullmatch(old['etag']))
                    and isinstance(old.get('data'), dict)
                    and _instant(old['data'].get('as_of')) and isinstance(old['data'].get('rows'), list)
                    and all(isinstance(row, list) and len(row) == 7 and type(row[5]) in (int, float)
                            and _instant(row[4]) and _instant(row[6]) for row in old['data']['rows'])):
                cached = old['data']
                if ETAG.fullmatch(old.get('etag') or ''):
                    headers['If-None-Match'] = old['etag']
    except (OSError, ValueError, TypeError):
        pass

    deadline = time.monotonic() + 10
    try:
        with OPEN(Request(url, headers=headers), timeout=5) as response:
            if response.status != 200 or response.url != url:
                raise ProviderError('unexpected SceneF response')
            body = bytearray()
            while len(body) <= MAX_BYTES and time.monotonic() < deadline:
                block = response.read1(min(65536, MAX_BYTES + 1 - len(body)))
                if not block:
                    break
                body.extend(block)
            if len(body) > MAX_BYTES:
                raise ProviderError('oversize SceneF response')
            if time.monotonic() >= deadline:
                raise TimeoutError('SceneF response deadline')
            etag = response.headers.get('ETag', '')
    except HTTPError as exc:
        exc.close()
        if exc.code == 304 and 'If-None-Match' in headers:
            return cached
        if retain_on_error and cached is not None and (exc.code == 429 or 500 <= exc.code <= 599):
            return cached
        raise ProviderError('unavailable SceneF endpoint') from None
    except (OSError, HTTPException):
        if retain_on_error and cached is not None:
            return cached
        raise ProviderError('unavailable SceneF endpoint') from None

    data = _project(body, region, local_day)
    if timedelta(0) <= _now() - _instant(data['as_of']) < MAX_AGE:
        entry = {'version': CACHE_VERSION, 'url': url, 'etag': etag if ETAG.fullmatch(etag) else '', 'data': data}
        # A successful removal must invalidate older evidence, even without an ETag
        # or when the replacement exceeds the cache limit.
        d.atomic_json(path, entry if len(json.dumps(entry, ensure_ascii=False).encode()) <= MAX_CACHE else {})
    return data


def _open_readonly(path):
    return closing(sqlite3.connect(path.resolve().as_uri() + '?mode=ro', uri=True, timeout=1))


def _showings(data, now):
    """Keep the last usable performance and verification expiry for each identity."""
    published = _instant(data['as_of'])
    if not published or not timedelta(0) <= now - published < MAX_AGE:
        raise ProviderError('stale SceneF board')
    eligible = {}
    for imdb, number, title, year, verified_text, hours, start_text in data['rows']:
        start, verified = _instant(start_text), _instant(verified_text)
        if not start or not verified or verified > published or not 0 < hours <= 24:
            continue
        expiry = min(published + MAX_AGE, verified + timedelta(hours=hours))
        if not verified <= now < expiry:
            continue
        movie = (imdb, number, title, year)
        cutoff, anchor = eligible.get(movie, (0, 0))
        eligible[movie] = (max(cutoff, int(min(start, expiry).timestamp())), max(anchor, int(expiry.timestamp())))
    return eligible


def _signals(data, catalog_dir, root, local_day, now, following=None):
    current = _showings(data, now)
    try:
        next_shows = _showings(following, now) if following else {}
    except SOURCE_ERRORS:
        next_shows = {}
    signals = []
    with _open_readonly(Path(catalog_dir) / 'catalog.sqlite3') as db:
        # Attach the optional alias indexes read-only. A known contradiction in either direction
        # outweighs the provider's title/ID pair. No per-film remote lookups occur here.
        feeds = Path(catalog_dir) / 'feeds.sqlite3'
        releases = Path(root) / 'movie-releases.sqlite3'
        for path, schema in ((feeds, 'feeds'), (releases, 'releases')):
            if path.is_file():
                db.execute(f'ATTACH DATABASE ? AS {schema}', (path.resolve().as_uri() + '?mode=ro',))
        attached = {row[1] for row in db.execute('PRAGMA database_list')}
        for movie, (expires, anchor) in sorted(current.items()):
            # Once today's last show starts, a fresh listing tomorrow can confirm the
            # run continues. Both programs must independently attest to the same movie.
            if movie in next_shows:
                expires = max(expires, min(anchor, next_shows[movie][0]))
            if expires <= now.timestamp():
                continue
            imdb, number, title, year = movie
            registered = db.execute("""
                SELECT 1 FROM title t WHERE id=? AND imdb_id=? AND type='movie' AND subtype='movie' AND adult=0
                  AND year=? AND (name=? COLLATE NOCASE OR original=? COLLATE NOCASE OR EXISTS
                  (SELECT 1 FROM aka WHERE title_id=t.id AND name=? COLLATE NOCASE))
            """, (int(imdb[2:]), imdb, year, title, title, title)).fetchone()
            if not registered:
                continue
            if 'releases' in attached and db.execute("""
                    SELECT 1 FROM releases.movie_release WHERE (imdb_id=? AND tmdb_id!=?)
                        OR (tmdb_id=? AND imdb_id!=?) LIMIT 1
                    """, (imdb, str(number), str(number), imdb)).fetchone():
                continue
            if 'feeds' in attached and db.execute("""
                    SELECT 1 FROM feeds.member WHERE type='movie' AND tmdb_id=? AND tmdb_type='movie'
                        AND imdb_id IS NOT NULL AND imdb_id!=?
                    UNION ALL
                    SELECT 1 FROM feeds.member WHERE key IN (SELECT key FROM feeds.feed) AND type='movie'
                        AND imdb_id=? AND tmdb_id IS NOT NULL AND (tmdb_type!='movie' OR tmdb_id!=?) LIMIT 1
                    """, (number, imdb, imdb, number)).fetchone():
                continue
            until = datetime.fromtimestamp(expires, UTC).date().isoformat()
            signals.append((imdb, 'cinema', local_day, until, expires))
    return signals


def collect_us_cinemas(provider, catalog_dir, today):
    """A failure is not an empty snapshot. Each successfully read board replaces only its own rows."""
    today = date.fromisoformat(today) if isinstance(today, str) else today
    for region, zone in BOARDS.items():
        now = _now()
        if now.date() != today or not hasattr(provider, 'root'):
            return
        local_date = now.astimezone(ZoneInfo(zone)).date()
        local_day = local_date.isoformat()
        try:
            data = _fetch(provider, region, local_day)
            following = None
            if data['rows']:
                try:
                    following = _fetch(provider, region, (local_date + timedelta(days=1)).isoformat(),
                                       retain_on_error=True)
                except SOURCE_ERRORS as exc:
                    logging.getLogger(__name__).warning('scenef-%s next day unavailable (%s)', region, type(exc).__name__)
            now = _now()
            if now.date() != today or now.astimezone(ZoneInfo(zone)).date().isoformat() != local_day:
                continue
            rows = _signals(data, catalog_dir, provider.root, local_day, now, following)
        except SOURCE_ERRORS as exc:
            logging.getLogger(__name__).warning('scenef-%s unavailable (%s)', region, type(exc).__name__)
            continue
        yield 'scenef-' + region, rows
