"""Raw AIO metadata -> known TorBox cache -> atomic cache-only HTTP playback."""
import base64
import hashlib
import hmac
from concurrent.futures import Future, ThreadPoolExecutor, as_completed
from fractions import Fraction
from functools import lru_cache
from http.client import HTTPException
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import sys
from pathlib import PurePosixPath
import re
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

from discovery import stream_rows, stream_resolution, visual_format, conflicting_movie_year, ProviderFeeds, binge_group, mediafusion_candidates, verified_pack_group

TB = 'https://api.torbox.app/v1/api/'
# TorBox Help Center, article 13181686 (official delivery domains).
DELIVERY_DOMAINS = ('torbox.app','tb-cdn.cx','tb-cdn.io','tb-cdn.pw','tb-cdn.sh','tb-cdn.st','tb-cdn.to','tb-cdn.earth')
HASH = re.compile(r'^[0-9a-fA-F]{40}$')
VIDEO = re.compile(r'\.(mkv|mp4|m4v|avi|mov|ts|m2ts|webm)$', re.I)
SAMPLE = re.compile(r'(^|[\W_])(sample|trailer|extras?|featurette)([\W_]|$)', re.I)
CACHE_CHECK_BATCH_SIZE = 100
CACHE_CHECK_CONCURRENCY = 4
# TorBox account CDN selection. `auto` lets TorBox choose; other values are the
# lowercase `region` codes from the public speedtest list (BunnyCDN is `hare`,
# Cloudflare is `erth`). The fallback set is used while that list is unreachable.
CDN_AUTO = 'auto'
CDN_REGION = re.compile(r'[a-z]{4}')
CDN_FALLBACK_REGIONS = frozenset((
    'wnam','enam','cnam','snam','ecan','latm','apac','soce','indi','japn',
    'weur','neur','ceur','seur','nord','slav','safr','meas','hare','erth'))
CDN_REGIONS_TTL = 600
# A complete source list is reused for a day; playback still checks the cache atomically, and
# the client's refresh (`?refresh=1`) replaces the entry. Links outlive the list by six hours.
STREAMS_TTL = 24 * 3600
STREAMS_MAX_ENTRIES = 128
TOKEN_TTL = STREAMS_TTL + 6 * 3600
CDN_BODY_LIMIT = 1024
# A TorBox delivery link is reused for reconnects within this window; it must stay well
# inside TorBox's own link lifetime, because a stale link would keep failing for its rest.
# A link still answered after 21 minutes on 15 December 2026.
LINK_TTL = 600
# A torrent and file that passed the cache-only creation and identity checks are reused for
# later links to the same file; a failing link request drops the entry and repeats the checks.
VERIFIED_TTL = 6 * 3600
VERIFIED_MAX_ENTRIES = 256
# TorBox asks clients to wait for Retry-After on 429/503. One short wait is retried in place;
# longer waits fail at once so the player can retry on its own schedule.
RETRY_STATUSES = (429, 502, 503, 504)
RETRY_MAX_WAIT = 3.0


LOG_STREAM = None  # stderr unless a test replaces it


def log_event(event, **fields):
    """One JSON line per event on stderr. Callers never pass URLs, tokens or keys."""
    stream = LOG_STREAM or sys.stderr
    try:
        stream.write(json.dumps({'t': time.strftime('%Y-%m-%dT%H:%M:%S'), 'event': event, **fields},
                                    separators=(',', ':')) + '\n')
        stream.flush()
    except (OSError, ValueError, TypeError):
        pass


def retry_after_seconds(error):
    value = (error.headers.get('Retry-After') if getattr(error, 'headers', None) else None) or ''
    try:
        return max(0.0, float(value.strip())) if value.strip() else 1.0
    except ValueError:
        return None

class Rejected(Exception):
    def __init__(self, status, reason, extra=None):
        self.status, self.reason, self.extra = status, reason, extra or {}
        self.upstream_status = None
        self.transient = False  # TorBox throttled or was unreachable; the request itself may be fine.

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None

def request(method, url, headers=None, body=None, timeout=35, sleep=time.sleep):
    for attempt in (0, 1):
        try:
            return request_once(method, url, headers, body, timeout)
        except urllib.error.HTTPError as error:
            if attempt == 0 and url.startswith(TB) and error.code in RETRY_STATUSES:
                wait = retry_after_seconds(error)
                if wait is not None and wait <= RETRY_MAX_WAIT:
                    log_event('torbox_retry', status=error.code, wait=wait)
                    error.close()
                    sleep(wait)
                    continue
            raise_rejected(url, error)
        except (OSError, HTTPException, ValueError):
            unavailable = Rejected(503, 'Upstream unavailable')
            unavailable.transient = True
            raise unavailable from None

def request_once(method, url, headers, body, timeout):
    req = urllib.request.Request(url, data=body, method=method,
        headers={'User-Agent':'TorBoxHome/1.0','Accept':'application/json',**(headers or {})})
    with urllib.request.build_opener(NoRedirect()).open(req, timeout=timeout) as response:
        data = response.read(16 * 1024 * 1024 + 1)
        if len(data) > 16 * 1024 * 1024:
            raise Rejected(502, 'Upstream response too large')
        return json.loads(data)

def raise_rejected(url, error):
    not_cached = error.code == 409
    if url.startswith(TB):
        try:
            not_cached = not_cached or json.loads(error.read(65536)).get('error') == 'DOWNLOAD_NOT_CACHED'
        except (ValueError,AttributeError):pass
    rejected = Rejected(409 if not_cached else 503,
        'The video is no longer cached' if not_cached else 'Upstream refused the request')
    rejected.upstream_status = error.code
    rejected.transient = not not_cached and error.code in RETRY_STATUSES
    raise rejected from None

def cdn_to_torbox(selection):
    """TorBox `cdn_selection` value written for an accepted selection."""
    return selection


def cdn_from_torbox(value):
    """Selection for a stored `cdn_selection`, or None when it is not recognised."""
    if value is None or value == '':
        return CDN_AUTO
    if isinstance(value, str) and (value.strip().lower() == CDN_AUTO or CDN_REGION.fullmatch(value.strip().lower())):
        return value.strip().lower()
    return None


def base_name(name):
    return PurePosixPath(str(name).replace('\\', '/')).name.casefold()

def episode_matches(name, season, episode):
    pairs = re.findall(r'(?i)s(\d{1,2})[ ._-]*e(\d{1,3})|\b(\d{1,2})x(\d{1,3})\b', name)
    return any((int(a or c), int(b or d)) == (season, episode) for a,b,c,d in pairs)

def playable(name):
    return bool(VIDEO.search(name)) and not SAMPLE.search(name)

def multiple_episodes(filename):
    markers = re.findall(r'(?i)s\d{1,2}[ ._-]*e\d{1,3}|\b\d{1,2}x\d{1,3}', filename)
    return len(markers) > 1 or bool(re.search(
        r'(?i)(?:e|\d{1,2}x)\d{1,3}(?:[ ._+-]*(?:e|x)\d{1,3}|\s*[-+]\s*\d{1,3}(?!\d|p))', filename))

def positive_integer(value):
    return type(value) is int and value > 0

def public_metadata(url):
    return request('GET', url, timeout=4)

@lru_cache(maxsize=128)
def movie_metadata(title_id, get_json, cache_period):
    if not isinstance(title_id, str) or not re.fullmatch(r'tt\d+', title_id):
        return {}
    try:
        movie = get_json('https://v3-cinemeta.strem.io/meta/movie/' + title_id + '.json')['meta']
        if movie.get('id') == title_id and movie.get('type') == 'movie':
            return movie
    except (Rejected, KeyError, AttributeError, TypeError):
        pass
    return {}


def movie_seconds(title_id, get_json):
    movie = movie_metadata(title_id, get_json, int(time.monotonic() // 300))
    runtime = re.fullmatch(r'(\d+)\s*min', str(movie.get('runtime')), re.I)
    if runtime and int(runtime[1]) > 0:
        return int(runtime[1]) * 60
    return None

@lru_cache(maxsize=128)
def catalog_record(kind, title_id, get_json, cache_period):
    """Return only an unambiguous Radarr movie or Skyhook series for this ID."""
    imdb = title_id.startswith('tt')
    identity = title_id if imdb else int(title_id.removeprefix('tmdb:'))
    if kind == 'movie':
        path = 'imdb/' + title_id if imdb else str(identity)
        records = get_json('https://api.radarr.video/v1/movie/' + path)
        if isinstance(records, dict):
            records = [records]
        field = 'ImdbId' if imdb else 'TmdbId'
        identifiers = ('ImdbId', 'TmdbId')
    else:
        term = 'imdb:' + title_id if imdb else title_id
        records = get_json('https://skyhook.sonarr.tv/v1/tvdb/search/en/?' + urllib.parse.urlencode({'term': term}))
        field = 'imdbId' if imdb else 'tmdbId'
        identifiers = ('imdbId', 'tmdbId', 'tvdbId')
    if not isinstance(records, list) or any(
        not isinstance(row, dict) or not any(key in row for key in identifiers) for row in records
    ):
        raise Rejected(503, 'Title catalog is unavailable')
    rows = [row for row in records if row.get(field) == identity]
    return rows[0] if len(rows) == 1 else {}


@lru_cache(maxsize=128)
def title_runtimes(kind, title_id, get_json, cache_period):
    """Return seconds keyed by (season, episode), or (None, None) for a movie."""
    imdb = title_id.startswith('tt')
    identity = title_id if imdb else int(title_id.removeprefix('tmdb:'))
    try:
        if kind == 'movie':
            if imdb:
                seconds = movie_seconds(title_id, get_json)
                if seconds:
                    return {(None, None): seconds}
            movie = catalog_record(kind, title_id, get_json, cache_period)
            if movie:
                if not imdb:
                    seconds = movie_seconds(movie.get('ImdbId'), get_json)
                    if seconds:
                        return {(None, None): seconds}
                if positive_integer(movie.get('Runtime')):
                    return {(None, None): movie['Runtime'] * 60}
            return {}

        field = 'imdbId' if imdb else 'tmdbId'
        base = 'https://skyhook.sonarr.tv/v1/tvdb/'
        series = catalog_record(kind, title_id, get_json, cache_period)
        tvdb_id = series.get('tvdbId')
        if not positive_integer(tvdb_id):
            return {}
        show = get_json(base + 'shows/en/' + str(tvdb_id))
        if show.get(field) != identity or show.get('tvdbId') != tvdb_id:
            return {}
        runtimes = {}
        for row in show.get('episodes') or []:
            if not isinstance(row, dict):
                continue
            key = row.get('seasonNumber'), row.get('episodeNumber')
            if any(type(n) is not int or n < 0 for n in key):
                continue
            minutes = row.get('runtime')
            # Duplicate episode numbers have ambiguous runtime.
            runtimes[key] = minutes * 60 if key not in runtimes and positive_integer(minutes) else None
        return runtimes
    except (Rejected, AttributeError, TypeError):
        return {}

@lru_cache(maxsize=128)
def provider_imdb(kind, tmdb_id, get_json, cache_period):
    record = catalog_record(kind, 'tmdb:' + str(tmdb_id), get_json, cache_period)
    imdb = record.get('ImdbId' if kind == 'movie' else 'imdbId')
    if isinstance(imdb, str) and re.fullmatch(r'tt\d+', imdb):
        return imdb
    return None


def quality_order(stream):
    hints = stream['behaviorHints']
    resolution = stream_resolution(hints['filename']) or stream_resolution(stream['name'])
    detail = ' '.join([stream['name'], hints['filename'], *[line for line in stream['description'].splitlines()
                      if line.startswith(('🎥','📹','⭐','🎨'))]]).casefold().replace('_', ' ')
    hdr = bool(visual_format(detail))
    if resolution == '2160p':
        tier = 0 if hdr else 1
    elif resolution in ('1080i', '1080p'):
        tier = 2 if hdr else 3
    else:
        tier = 4
    return (tier, -hints.get('videoSize', 0))


def card_description(source_text, size, seconds):
    # Prism mixes display-only estimates, individual bytes and pack totals.
    text = re.sub(r'⚠️[ \t]*P2P[ \t]*', '', source_text)
    text = re.sub(r'⏱️?[ \t]*(?:\d+[ \t]*(?:hours?|hrs?|minutes?|mins?|seconds?|secs?|[hms])[: \t]*)+', '', text, flags=re.I)
    text = re.sub(r'📊[ \t]*[\d.]+[ \t]*[KMG]?bps[ \t]*', '', text, flags=re.I)
    unit = r'[\d.,]+[ \t]*(?:[KMGT]i?)?B'
    text = re.sub(r'(?:📦|💾)[ \t]*' + unit, '', text, flags=re.I)
    text = re.sub(r'/[ \t]*' + unit, '', text, flags=re.I)
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    if positive_integer(size):
        label = f'📦 {size / 1_000_000_000:.2f} GB'
        if seconds:
            label += f'  ⏱️ {seconds // 60} min  📊 {size * 8 / seconds / 1_000_000:.1f} Mbit/s'
        lines.append(label)
    return '\n'.join(lines)

def stable_id(*parts):
    return hashlib.sha256('\0'.join(parts).encode()).hexdigest()


def torrent_id_for(title, info_hash):
    # Binding the inventory lookup to the title prevents reusing another show's pack.
    return stable_id('torrent', title, info_hash.lower())


def matching_files(files, wanted):
    matches = []
    for file in files:
        if not isinstance(file, dict):
            continue
        names = [str(file.get(k) or '') for k in ('name','short_name','absolute_path')]
        if not any(playable(n) for n in names) or any(SAMPLE.search(n) for n in names):
            continue
        if not any(base_name(n) == base_name(wanted['f']) for n in names):
            continue
        if wanted.get('s') is not None and not any(episode_matches(n,wanted['s'],wanted['e']) for n in names):
            continue
        matches.append(file)
    return matches

def choose_file(files, wanted):
    matches = [file for file in matching_files(files, wanted) if type(file.get('id')) is int]
    if len(matches) != 1:
        raise Rejected(409, 'The requested video file is unavailable or ambiguous')
    return matches[0]

class SingleFlight:
    """Concurrent callers for one key share its result or exception."""
    def __init__(self):
        self.lock = threading.Lock()
        self.pending = {}

    def run(self, key, operation, *args):
        flight = Future()
        with self.lock:
            shared = self.pending.setdefault(key, flight)
        if shared is not flight:
            return shared.result()
        try:
            result = operation(*args)
        except BaseException as error:
            flight.set_exception(error)
            raise
        else:
            flight.set_result(result)
            return result
        finally:
            with self.lock:
                del self.pending[key]


class Guard:
    def __init__(self, upstream, base, access, signing, torbox, requester=request, max_mbps=80, metadata_get=public_metadata,
                 provider_urls=None, provider_reader=None):
        self.upstream = upstream.rstrip('/')
        self.base = base.rstrip('/')
        self.access = access
        self.signing = signing.encode()
        self.torbox = torbox
        self.request = requester
        self.feeds = ProviderFeeds(provider_urls or {}, provider_reader or (lambda url: request('GET', url, timeout=12)))
        self.max_mbps = max_mbps
        self.metadata_get = metadata_get
        self.resolved = {}
        self.verified = {}
        self.resolve_lock = threading.Lock()
        self.cache_check_pool = ThreadPoolExecutor(max_workers=CACHE_CHECK_CONCURRENCY)
        self.file_flights = SingleFlight()
        self.torrent_flights = SingleFlight()
        self.pack_hashes = {}
        self.cdn_lock = threading.Lock()
        self.stream_results = {}
        self.stream_lock = threading.Lock()
        self.cdn_regions = (0.0, None)

    def tb(self, method, path, data=None, multipart=False, timeout=None):
        headers = {'Authorization':'Bearer '+self.torbox}
        body = None
        if data is not None and multipart:
            boundary = 'guard-' + uuid.uuid4().hex
            body = ''.join('--'+boundary+'\r\nContent-Disposition: form-data; name="'+k+'"\r\n\r\n'+v+'\r\n' for k,v in data.items()).encode()
            body += ('--'+boundary+'--\r\n').encode()
            headers['Content-Type'] = 'multipart/form-data; boundary='+boundary
        elif data is not None:
            body = json.dumps(data).encode()
            headers['Content-Type'] = 'application/json'
        started = time.monotonic()
        endpoint = path.split('?', 1)[0]
        try:
            value = self.request(method, TB+path, headers, body, **({'timeout': timeout} if timeout is not None else {}))
        except Rejected as error:
            log_event('torbox', endpoint=endpoint, ok=False, status=error.status,
                      upstream=error.upstream_status, ms=round((time.monotonic() - started) * 1000))
            raise
        log_event('torbox', endpoint=endpoint, ok=isinstance(value, dict) and value.get('success') is True,
                  ms=round((time.monotonic() - started) * 1000))
        if not isinstance(value,dict) or value.get('success') is not True:
            if isinstance(value, dict) and value.get('error') == 'DOWNLOAD_NOT_CACHED':
                raise Rejected(409, 'The video is no longer cached')
            raise Rejected(503, 'TorBox could not verify this request')
        return value.get('data')

    def sign(self, value):
        payload = base64.urlsafe_b64encode(json.dumps(value,separators=(',',':')).encode()).decode().rstrip('=')
        return payload+'.'+hmac.new(self.signing,payload.encode(),hashlib.sha256).hexdigest()

    def verify(self, token):
        try:
            if len(token)>4096:raise ValueError()
            payload, signature = token.rsplit('.',1)
            expected=hmac.new(self.signing,payload.encode(),hashlib.sha256).hexdigest()
            if not hmac.compare_digest(signature,expected):raise ValueError()
            value=json.loads(base64.urlsafe_b64decode(payload+'='*(-len(payload)%4)))
            if value['t'] < time.time():raise Rejected(410,'Refresh the source list')
            if not HASH.fullmatch(value['h']) or not playable(value['f']):raise ValueError()
            return value
        except (ValueError,KeyError,TypeError):
            raise Rejected(403,'Invalid playback link') from None

    def saved_pack_hash(self, title, pack_id):
        # The account already records successfully opened cached items. Read its
        # paginated inventory only when provider indexes omit a remembered pack.
        with self.resolve_lock:
            known = self.pack_hashes.get(pack_id)
            if known:
                return known if torrent_id_for(title, known) == pack_id else None
        deadline = time.monotonic() + 3
        offset = 0
        while (remaining := deadline - time.monotonic()) > 0:
            page = self.tb('GET', f'torrents/mylist?files=false&limit=100&offset={offset}', timeout=remaining)
            if not isinstance(page, list):
                raise Rejected(503, 'TorBox inventory is unavailable')
            for row in page:
                value = row.get('hash') if isinstance(row, dict) else None
                if isinstance(value, str) and HASH.fullmatch(value) and torrent_id_for(title, value) == pack_id:
                    return value.lower()
            if len(page) < 100:
                return None
            offset += len(page)
        raise Rejected(503, 'TorBox inventory lookup timed out')

    def cached_torrents(self, hashes):
        batch = {'hashes': hashes}
        try:
            result = self.tb('POST', 'torrents/checkcached?format=object&list_files=true', batch)
        except Rejected as error:
            # Large packs can exceed the response limit with a file listing.
            if error.status != 502:
                raise
            if len(hashes) > 1:
                midpoint = len(hashes) // 2
                result = self.cached_torrents(hashes[:midpoint])
                result.update(self.cached_torrents(hashes[midpoint:]))
                return result
            result = self.tb('POST', 'torrents/checkcached?format=object', batch)
        if not isinstance(result, dict):
            raise Rejected(503, 'TorBox cache state is unknown')
        return result

    def streams(self, kind, item, preferred_pack=None, refresh=False):
        """Source list for one title, served from a day-long cache unless the client refreshes."""
        key = (kind, item, preferred_pack)
        if not refresh:
            with self.stream_lock:
                hit = self.stream_results.get(key)
                if hit and hit[0] > time.monotonic():
                    return hit[1]
        result, complete = self.lookup_streams(kind, item, preferred_pack)
        with self.stream_lock:
            self.stream_results.pop(key, None)
            # A partial list would hide sources for a day, so only complete lists are kept.
            if complete and result['streams']:
                now = time.monotonic()
                self.stream_results = {k: v for k, v in self.stream_results.items() if v[0] > now}
                while len(self.stream_results) >= STREAMS_MAX_ENTRIES:
                    self.stream_results.pop(next(iter(self.stream_results)))
                self.stream_results[key] = (now + STREAMS_TTL, result)
        return result

    def lookup_streams(self, kind, item, preferred_pack=None):
        if kind not in ('movie','series') or not re.fullmatch(r'(tt\d+|tmdb:\d+)(:\d+:\d+)?',item):
            raise Rejected(400,'Unsupported title identifier')
        season=episode=None
        if kind=='series':
            match=re.search(r':(\d+):(\d+)$',item)
            if not match:raise Rejected(400,'Select a specific episode')
            season,episode=map(int,match.groups())
        elif not re.fullmatch(r'tt\d+|tmdb:\d+', item):
            raise Rejected(400, 'Select a specific movie')
        path='/stream/'+kind+'/'+urllib.parse.quote(item,safe=':')+'.json'
        deadline=time.monotonic()+12
        title_id = item if kind == 'movie' else item.rsplit(':', 2)[0]
        identity_title = title_id
        incomplete = False
        provider_item=item
        if title_id.startswith('tmdb:'):
            try:
                imdb = provider_imdb(kind, int(title_id[5:]), self.metadata_get, int(time.monotonic() // 300))
            except Rejected:
                imdb = None
                incomplete = bool(self.feeds.urls or preferred_pack)
            if imdb:
                identity_title = imdb
            provider_item = imdb + item[len(title_id):] if imdb else None
        pending=self.feeds.start('/stream/'+kind+'/'+provider_item+'.json') if provider_item else {}
        try:
            raw = stream_rows(self.request('GET', self.upstream + path))
        except (Rejected, ValueError):
            incomplete = True
            raw=[]
        providers=self.feeds.collect(pending, deadline)
        if provider_item and providers.keys() != self.feeds.urls.keys():
            incomplete = True
        streams = []
        for row in raw:
            if isinstance(row, dict) and isinstance(row.get('behaviorHints'), dict):
                streams.append(dict(row, source='Torrentio',
                                    name=row.get('name') if isinstance(row.get('name'), str) else '',
                                    description=row.get('description') if isinstance(row.get('description'), str) else ''))
        streams.extend(providers.get('Comet', []))
        catalog_movie = None
        if self.feeds.urls and kind == 'movie' and provider_item:
            movie = movie_metadata(provider_item,self.metadata_get,int(time.monotonic()//300))
            movie_year = str(movie.get('year') or movie.get('releaseInfo',''))
            if isinstance(movie.get('name'),str) and re.fullmatch(r'(?:19|20)\d{2}',movie_year):
                catalog_movie=(movie['name'],movie_year)
        candidates=[]
        for stream in streams:
            filename=stream.get('behaviorHints',{}).get('filename')
            hash_=stream.get('infoHash','')
            if stream.get('url') or not isinstance(hash_,str) or not HASH.fullmatch(hash_):continue
            if not isinstance(filename,str) or len(filename)>1024 or not playable(filename):continue
            if season is not None and not episode_matches(filename,season,episode):continue
            if kind=='movie' and conflicting_movie_year(filename,catalog_movie):continue
            candidates.append((stream,hash_.lower(),filename))
        hashes=list(dict.fromkeys(h for _,h,_ in candidates))
        recovered = None
        if season is not None and re.fullmatch(r'[a-f0-9]{64}', preferred_pack or ''):
            if all(torrent_id_for(identity_title, h) != preferred_pack for h in hashes):
                try:
                    recovered = self.saved_pack_hash(identity_title, preferred_pack)
                except Rejected:
                    incomplete = True
                if recovered:
                    hashes.append(recovered)
        cached={}
        batches = [hashes[offset:offset+CACHE_CHECK_BATCH_SIZE]
                   for offset in range(0, len(hashes), CACHE_CHECK_BATCH_SIZE)]
        cache_futures = [self.cache_check_pool.submit(self.cached_torrents, batch) for batch in batches]
        for future in as_completed(cache_futures):
            try:
                result = future.result()
            except Rejected as error:
                if error.status != 503:
                    raise
                incomplete = True
                continue
            for key, value in result.items():
                if (isinstance(key,str) and HASH.fullmatch(key) and isinstance(value,dict)
                        and str(value.get('hash','')).lower()==key.lower() and positive_integer(value.get('size'))):
                    cached[key.lower()]=value
        if recovered in cached:
            names = [entry['name'] for entry in cached[recovered].get('files') or []
                     if isinstance(entry, dict) and isinstance(entry.get('name'), str)
                     and playable(entry['name']) and episode_matches(base_name(entry['name']), season, episode)
                     and not multiple_episodes(base_name(entry['name']))]
            if len(names) == 1:
                candidates.append(({'source': 'Season pack', 'name': stream_resolution(names[0]) or '',
                                    'description': names[0]}, recovered, names[0]))
        seconds = None
        if any(entry.get('files') for entry in cached.values()):
            runtimes = title_runtimes(kind, title_id, self.metadata_get, int(time.monotonic() // 300))
            seconds = runtimes.get((season, episode))
        def requested_video(name):
            return playable(name) and not conflicting_movie_year(base_name(name),catalog_movie) and (season is None or episode_matches(name,season,episode))
        candidates.extend(mediafusion_candidates(providers.get('MediaFusion', []), cached, base_name, requested_video))
        ranked = []
        for stream, hash_, filename in candidates:
            if hash_ not in cached:
                continue
            key = (hash_, base_name(filename))
            wanted = {'f': filename, 's': season, 'e': episode}
            catalog_files = cached[hash_].get('files') or []
            files = matching_files(catalog_files, wanted)
            if catalog_files and len(files) != 1:
                continue
            size = files[0].get('size') if len(files) == 1 else None
            runtime = None if season is not None and multiple_episodes(filename) else seconds
            bitrate = 0  # Unknown rates sort after every positive measured rate.
            if runtime and positive_integer(size):
                bitrate = Fraction(size * 8, runtime)
                if bitrate > self.max_mbps * 1_000_000:
                    continue
            token=self.sign({'h':hash_,'f':filename,'s':season,'e':episode,'p':stream['source'],'t':int(time.time())+TOKEN_TTL})
            description = card_description(stream.get('description',''), size, runtime)
            source_id = hashlib.sha256(('\0'.join((stream['source'], *key))).encode()).hexdigest()
            hints = {'filename': filename, 'nuvioSourceId': source_id,
                     'nuvioTorrentId': torrent_id_for(identity_title, hash_),
                     'nuvioFileId': stable_id('file', hash_, base_name(filename))}
            if bitrate:
                hints['nuvioBitrateBps'] = round(bitrate)
            if positive_integer(size):
                hints['videoSize'] = size
            if season is not None:
                group=binge_group(stream['source'],stream,filename)
                pack = verified_pack_group(cached[hash_].get('files') or [], season, filename, base_name, playable)
                hints['nuvioSeasonPack'] = bool(pack)
                if pack:
                    with self.resolve_lock:
                        if len(self.pack_hashes) >= 512:
                            self.pack_hashes.pop(next(iter(self.pack_hashes)))
                        self.pack_hashes[hints['nuvioTorrentId']] = hash_
                if not group and pack:
                    group=binge_group(stream['source'],stream,filename,pack)
                if group:
                    hints['bingeGroup']=group
            row = {'name':stream['source']+' · '+stream.get('name','')+' · TorBox ✓','description':description,
                'url':self.base+'/'+self.access+'/play/'+token,
                'behaviorHints':hints}
            ranked.append((bitrate, row))
        if not ranked and incomplete:
            raise Rejected(503, 'Source lookup is temporarily unavailable')
        ranked.sort(key=lambda entry: (-entry[0], quality_order(entry[1])))
        return {'streams': [row for _, row in ranked]}, not incomplete

    def cached_torrent(self, info_hash):
        created=self.tb('POST','torrents/createtorrent',{
            'magnet':'magnet:?xt=urn:btih:'+info_hash,
            'add_only_if_cached':'true','allow_zip':'false'},multipart=True)
        torrent_id=(created.get('torrent_id') or created.get('id')) if isinstance(created,dict) else None
        if not isinstance(torrent_id,int) or isinstance(torrent_id,bool):raise Rejected(503,'TorBox did not return the cached item')
        path = 'torrents/mylist?' + urllib.parse.urlencode({'id': torrent_id, 'bypass_cache': 'true'})
        torrent = self.tb('GET', path)
        if torrent is None or torrent == []:
            # A newly registered cached item can briefly be absent from the account list.
            time.sleep(0.25)
            torrent = self.tb('GET', path, timeout=2)
            if torrent is None or torrent == []:
                raise Rejected(503, 'The cached item is not yet visible')
        if isinstance(torrent,list):
            torrent=next((x for x in torrent if isinstance(x,dict) and x.get('id')==torrent_id),None)
        if not isinstance(torrent,dict) or torrent.get('id')!=torrent_id or str(torrent.get('hash','')).lower()!=info_hash:
            raise Rejected(409,'Cached item identity changed')
        if torrent.get('download_finished') is not True or torrent.get('download_present') is not True:
            raise Rejected(409,'The video is no longer cached')
        return torrent_id, torrent

    def allowed_cdn_regions(self):
        expires, regions = self.cdn_regions
        if regions and expires > time.monotonic():
            return regions
        try:
            rows = self.request('GET', TB + 'speedtest?test_length=short', timeout=6)
            rows = rows.get('data') if isinstance(rows, dict) and rows.get('success') is True else None
            live = frozenset(row['region'] for row in rows or []
                             if isinstance(row, dict) and isinstance(row.get('region'), str)
                             and CDN_REGION.fullmatch(row['region']))
        except Rejected:
            live = frozenset()
        if not live:
            return CDN_FALLBACK_REGIONS
        self.cdn_regions = (time.monotonic() + CDN_REGIONS_TTL, live)
        return live

    def cdn_state(self):
        data = self.tb('GET', 'user/me?settings=true', timeout=10)
        settings = data.get('settings') if isinstance(data, dict) else None
        if not isinstance(settings, dict):
            raise Rejected(503, 'TorBox settings are unavailable')
        raw = settings.get('cdn_selection')
        return {'selection': cdn_from_torbox(raw), 'torbox_value': raw if raw is None or isinstance(raw, str) else None,
                'allowed': [CDN_AUTO, *sorted(self.allowed_cdn_regions())]}

    def set_cdn(self, selection):
        if not isinstance(selection, str) or not (selection == CDN_AUTO or selection in self.allowed_cdn_regions()):
            raise Rejected(400, 'Unsupported CDN selection')
        with self.cdn_lock:
            try:
                self.tb('PUT', 'user/settings/editsettings', {'cdn_selection': cdn_to_torbox(selection)}, timeout=10)
            except Rejected:
                raise Rejected(502, 'TorBox rejected the CDN change') from None
            with self.resolve_lock:
                # Links resolved before the change point at the previous CDN.
                self.resolved.clear()
            try:
                state = self.cdn_state()
            except Rejected:
                raise Rejected(502, 'TorBox did not confirm the CDN change') from None
            if state['selection'] != selection:
                raise Rejected(502, 'TorBox did not confirm the CDN change',
                               {'selection': state['selection'], 'torbox_value': state['torbox_value']})
            return state

    def resolve(self, token):
        wanted = self.verify(token)
        selection = (wanted['h'], base_name(wanted['f']), wanted.get('s'), wanted.get('e'))
        return self.file_flights.run(selection, self.resolve_file, wanted, selection)

    def resolve_file(self, wanted, selection):
        now = time.monotonic()
        with self.resolve_lock:
            self.resolved = {k: v for k, v in self.resolved.items() if v[0] > now}
            if selection in self.resolved:
                log_event('resolve', source='link', ms=round((time.monotonic() - now) * 1000))
                return self.resolved[selection][1]
            verified = self.verified.get(selection)
            if verified is not None and verified[0] <= now:
                del self.verified[selection]
                verified = None

        if verified is not None:
            try:
                link = self.download_link(verified[1], verified[2])
            except Rejected as error:
                log_event('verified_link_failed', status=error.status, upstream=error.upstream_status)
                # While TorBox throttles or is unreachable, the full checks would only add calls.
                if error.transient:
                    raise
                # The verified item may be gone or changed; repeat the full cache-only checks.
                with self.resolve_lock:
                    self.verified.pop(selection, None)
            else:
                self.remember_link(selection, link)
                log_event('resolve', source='verified', ms=round((time.monotonic() - now) * 1000))
                return link

        torrent_id, torrent = self.torrent_flights.run(wanted['h'], self.cached_torrent, wanted['h'])
        file=choose_file(torrent.get('files') or [],wanted)
        link = self.download_link(torrent_id, file['id'])
        with self.resolve_lock:
            if len(self.verified) >= VERIFIED_MAX_ENTRIES:
                self.verified.pop(next(iter(self.verified)))
            self.verified[selection] = (time.monotonic() + VERIFIED_TTL, torrent_id, file['id'])
        self.remember_link(selection, link)
        log_event('resolve', source='full', ms=round((time.monotonic() - now) * 1000))
        return link

    def download_link(self, torrent_id, file_id):
        link=self.tb('GET','torrents/requestdl?'+urllib.parse.urlencode({
            'token':self.torbox,'torrent_id':torrent_id,'file_id':file_id,
            'zip_link':'false','redirect':'false','append_name':'false'}))
        parsed=urllib.parse.urlsplit(link) if isinstance(link,str) else None
        host=parsed.hostname if parsed else ''
        if (not parsed or parsed.scheme!='https' or not host or parsed.username is not None or parsed.port not in (None,443)
                or not any(host==d or host.endswith('.'+d) for d in DELIVERY_DOMAINS)):
            raise Rejected(502,'Unexpected TorBox delivery address')
        return link

    def remember_link(self, selection, link):
        with self.resolve_lock:
            if len(self.resolved) >= 128:
                self.resolved.pop(next(iter(self.resolved)))
            self.resolved[selection] = (time.monotonic() + LINK_TTL, link)


def make_server(guard, host, port):
    class Handler(BaseHTTPRequestHandler):
        timeout=30  # A client cannot hold a worker by withholding a declared body.
        def log_message(self,*args):pass  # URL paths contain bearer capabilities.
        def do_HEAD(self):self.handle_request(head=True)
        def do_GET(self):self.handle_request(head=False)
        def do_POST(self):self.handle_request(head=False,post=True)
        def handle_request(self,head,post=False):
            self.route=None
            self.sent_status=None  # A kept-alive connection reuses this handler.
            started=time.monotonic()
            try:
                self.dispatch(head,post)
            finally:
                if self.route:
                    log_event('request', route=self.route, status=getattr(self,'sent_status',None),
                              ms=round((time.monotonic()-started)*1000))
        def send_response(self,code,message=None):
            self.sent_status=code
            super().send_response(code,message)
        def dispatch(self,head,post):
            try:
                path=urllib.parse.urlsplit(self.path).path
                if path=='/health' and not post:return self.send_json({'ok':True},head=head)
                prefix='/'+guard.access+'/'
                if not path.startswith(prefix):raise Rejected(404,'Not found')
                path=path[len(prefix):]
                if path=='cdn':
                    self.route='cdn'
                    if post:return self.send_json(guard.set_cdn(self.read_selection()))
                    return self.send_json(guard.cdn_state(),head=head)
                if post:raise Rejected(405,'Method not allowed')
                if path=='manifest.json':
                    return self.send_json({'id':'local.mkb.torboxhome','version':'1.1.0','name':'TorBox Home',
                        'description':'Torrentio, Comet and MediaFusion with verified TorBox cache.',
                        'types':['movie','series'],'catalogs':[],
                        'resources':[{'name':'stream','types':['movie','series'],'idPrefixes':['tt','tmdb:']}]},head=head)
                if path.startswith('play/'):
                    self.route='play'
                    link=guard.resolve(path[5:])
                    self.send_response(302);self.send_header('Location',link)
                    self.send_header('Cache-Control','no-store');self.send_header('Content-Length','0');self.end_headers();return
                match=re.fullmatch(r'stream/(movie|series)/(.+)\.json',path)
                if match:
                    self.route='stream'
                    query = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query, max_num_fields=12)
                    return self.send_json(guard.streams(match[1], urllib.parse.unquote(match[2]),
                                                       query.get('pack', [None])[0],
                                                       refresh=query.get('refresh', [None])[0] == '1'), head=head)
                raise Rejected(404,'Not found')
            except Rejected as error:self.send_json({**error.extra,'error':error.reason},error.status,head=head)
            except Exception:self.send_json({'error':'Playback unavailable'},503,head=head)
        def read_selection(self):
            if self.headers.get('Content-Type','').split(';')[0].strip().lower()!='application/json':
                raise Rejected(415,'Send a JSON body')
            try:length=int(self.headers.get('Content-Length',''))
            except ValueError:raise Rejected(411,'Content-Length is required') from None
            if length<0 or length>CDN_BODY_LIMIT:raise Rejected(413,'Request body too large')
            try:body=json.loads(self.rfile.read(length))
            except ValueError:raise Rejected(400,'Invalid JSON body') from None
            if not isinstance(body,dict) or set(body)!={'selection'}:
                raise Rejected(400,'Send exactly one selection')
            return body['selection']
        def send_json(self,value,status=200,head=False):
            body=json.dumps(value,ensure_ascii=False).encode()
            self.send_response(status);self.send_header('Content-Type','application/json; charset=utf-8')
            self.send_header('Cache-Control','no-store');self.send_header('Content-Length',str(len(body)))
            if status>=400 and self.command=='POST':self.send_header('Connection','close')
            self.end_headers()
            if not head:self.wfile.write(body)
    return ThreadingHTTPServer((host, port), Handler)


def serve(guard, host, port):
    with make_server(guard, host, port) as server:
        server.serve_forever()


def main():
    required = ('AIO_UPSTREAM', 'GUARD_BASE_URL', 'GUARD_ACCESS_KEY', 'GUARD_SIGNING_KEY', 'TORBOX_API_KEY')
    missing = [name for name in required if not os.environ.get(name, '').strip()]
    if missing:
        raise SystemExit('Set these environment variables: ' + ', '.join(missing))
    providers = {
        source: os.environ[name] for source, name in
        (('Comet', 'COMET_UPSTREAM'), ('MediaFusion', 'MEDIAFUSION_UPSTREAM'))
        if os.environ.get(name)
    }
    guard = Guard(
        *(os.environ[name] for name in required),
        max_mbps=int(os.environ.get('GUARD_MAX_MBIT', '80')),
        provider_urls=providers,
    )
    serve(guard, os.environ.get('GUARD_LISTEN_HOST', '127.0.0.1'), int(os.environ.get('GUARD_PORT', '4301')))


if __name__ == '__main__':
    main()
