"""Verified movie release dates and observations of home availability from public catalogs."""

from collections import OrderedDict
from contextlib import closing
from datetime import date, datetime, timedelta, timezone
from functools import lru_cache
from html.parser import HTMLParser
from http.client import HTTPException
from itertools import combinations
import json
import os
from pathlib import Path
import re
import shlex
import sqlite3
import time
from urllib.error import HTTPError
from urllib.parse import parse_qs, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

import discovery as d
from seasonal_provider import DAY, ProviderError

TMDB_API = 'https://api.themoviedb.org/3'
SF = 'https://www.sfanytime.com/da/movie/'
MOTN = 'https://api.movieofthenight.com/v4/shows/'
WATCHMODE = 'https://api.watchmode.com/v1'
IMDB = re.compile(r'tt[0-9]{1,12}')
NUMBER = re.compile(r'[1-9][0-9]{0,11}')
SLUG = re.compile(r'[a-z0-9]+(?:-[a-z0-9]+)*')
MARKETS = {'flatrate', 'free', 'ads', 'rent', 'buy'}
UNAVAILABLE = (ProviderError, d.DiscoveryError, OSError, HTTPException, ValueError, TypeError,
               KeyError, AttributeError, RecursionError, sqlite3.Error)


class IdentityConflict(ProviderError):
    """The source explicitly identifies a different movie."""


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class ReleaseHTTP:
    """Cache compact parsed results in memory. Credentials never enter keys or redirects."""

    def __init__(self):
        self.open = build_opener(NoRedirect()).open
        self.cache = OrderedDict()
        self.cache_day = None
        self.cooldowns = {}

    def get(self, url, headers, parse, *, ttl=6 * 3600, reserve=None, tmdb_key=None):
        host = urlsplit(url).hostname
        if urlsplit(url).scheme != 'https' or host not in {
                'api.themoviedb.org', 'api.movieofthenight.com', 'www.sfanytime.com', 'api.watchmode.com'}:
            raise ProviderError('unexpected release provider')
        now = time.monotonic()
        # A plan seen before midnight must be fetched again before it can be
        # counted as an elapsed release. Apply the same observation day to offers.
        day = int(time.time() // DAY)
        if day != self.cache_day:
            self.cache.clear()
            self.cache_day = day
        prior = self.cache.get(url)
        if prior and prior[0] > now:
            if prior[1] is None:
                raise ProviderError('temporarily unavailable title')
            return prior[1]
        if self.cooldowns.get(host, 0) > now:
            raise ProviderError('release provider cooling down')
        if reserve:
            reserve()
        # v3 hex keys require TMDB's HTTPS query transport. Keep the transport
        # URL local to this request; the base URL is used for all bookkeeping.
        if tmdb_key and (not url.startswith(TMDB_API + '/') or not re.fullmatch(r'[a-fA-F0-9]{32}', tmdb_key)):
            raise ProviderError('invalid TMDB transport')
        request = Request(url + ('&api_key=' + tmdb_key if tmdb_key else ''),
                          headers={'User-Agent': 'mkbtv-discovery/1', **headers})
        try:
            with self.open(request, timeout=5) as response:
                body = response.read(d.MAX_BYTES + 1)
            if len(body) > d.MAX_BYTES:
                raise ProviderError('oversize release response')
            value = parse(body)
        except HTTPError as error:
            if error.code in (401, 403, 429) or error.code >= 500:
                retry = error.headers.get('Retry-After', '')
                delay = min(DAY, max(60, int(retry))) if retry.isdigit() else 300
                self.cooldowns[host] = now + delay
            self.remember(url, now + min(ttl, 900 if error.code != 404 else 21600), None)
            error.close()
            raise ProviderError('unavailable release endpoint') from None
        except (OSError, HTTPException):
            self.cooldowns[host] = now + 60
            raise ProviderError('unavailable release endpoint') from None
        self.remember(url, now + ttl, value)
        return value

    def remember(self, url, expiry, value):
        self.cache[url] = expiry, value
        self.cache.move_to_end(url)
        if len(self.cache) > 256:
            self.cache.popitem(last=False)


@lru_cache(maxsize=4)
def _client(provider):
    return ReleaseHTTP()


def _setting(name, *directories):
    configured = os.environ.get(name)
    if configured:
        return configured.strip()
    for directory in dict.fromkeys(directories):
        try:
            with (Path(directory) / '.env.local').open(encoding='utf-8') as stream:
                for line in stream:
                    field, equal, value = line.partition('=')
                    if equal and field.strip() == name:
                        words = shlex.split(value.strip(), comments=True)
                        if len(words) > 1:
                            raise ProviderError('invalid private provider setting')
                        return words[0] if words else ''
        except FileNotFoundError:
            continue
        except (OSError, UnicodeError, ValueError):
            raise ProviderError('unreadable private provider setting') from None
    return ''


def _day(raw):
    return date.fromisoformat(raw) if isinstance(raw, str) else raw


def _api_dates(data):
    releases = []
    certificates = []
    seen = False
    for country in data['results']:
        for row in country['release_dates']:
            medium = row['type']
            if type(medium) is not int or medium not in range(1, 7):
                continue
            match = re.fullmatch(r'(\d{4}-\d\d-\d\d)(?:T[0-9:.]+Z)?', row['release_date'])
            if not match:
                raise ProviderError('invalid typed release date')
            day = date.fromisoformat(match[1]).isoformat()
            seen = True
            if medium not in (2, 3, 4, 5):
                continue
            theatrical = medium in (2, 3)
            releases.append((theatrical, day))
            rating = row.get('certification')
            if country.get('iso_3166_1') == 'US' and isinstance(rating, str) and 0 < len(rating.strip()) <= 16:
                certificates.append((not theatrical, day, rating.strip()))
    if not seen:
        raise ProviderError('no dated releases')
    cinema = min((day for theatrical, day in releases if theatrical), default=None)
    home = min((day for theatrical, day in releases if not theatrical), default=None)
    return cinema, home, min(certificates)[2] if certificates else None


def _api_offers(data):
    offers = set()
    if not isinstance(data['results'], dict):
        raise ProviderError('invalid watch providers')
    for country, section in data['results'].items():
        if not re.fullmatch(r'[A-Z]{2}', country) or not isinstance(section, dict):
            continue
        for medium in MARKETS:
            for row in section.get(medium, []):
                label = row.get('provider_name')
                if type(row.get('provider_id')) is int and row['provider_id'] > 0 and isinstance(label, str) and label.strip():
                    offers.add((medium, label.strip().casefold()))
    return sorted(offers)


def _tmdb_summary(body, number):
    movie = json.loads(body)
    if type(movie.get('id')) is not int or str(movie['id']) != number:
        raise IdentityConflict('unexpected TMDB movie')
    result = {'imdb': movie.get('imdb_id')}
    # An upstream change in one appended response must not discard the other.
    for field, parse in [('release_dates', _api_dates), ('watch/providers', _api_offers)]:
        try:
            part = movie[field]
            if 'id' in part and part['id'] != movie['id']:
                raise ProviderError('conflicting appended identity')
            result[field] = parse(part)
        except UNAVAILABLE:
            pass
    return result


def _tmdb_request(provider, url, parse):
    token = _setting('TMDB_READ_ACCESS_TOKEN', provider.root)
    legacy = '' if token else _setting('TMDB_API_KEY', provider.root)
    if not token and legacy.count('.') == 2:
        token = legacy
    key = None if token or not re.fullmatch(r'[a-fA-F0-9]{32}', legacy) else legacy
    if not token and not key:
        raise ProviderError('TMDB credentials unavailable')
    headers = {'Authorization': 'Bearer ' + token} if token else {}
    return _client(provider).get(url, headers, parse, tmdb_key=key)


def _tmdb(provider, number, imdb):
    if not NUMBER.fullmatch(str(number)):
        raise ProviderError('missing movie number')
    url = f'{TMDB_API}/movie/{number}?append_to_response=release_dates,watch/providers'
    result = _tmdb_request(provider, url, lambda body: _tmdb_summary(body, str(number)))
    if imdb and result.get('imdb') and result['imdb'] != imdb:
        raise IdentityConflict('conflicting IMDb identity')
    return result


def official_imdb(provider, number):
    """Return the IMDb alias from the exact TMDB movie detail response."""
    try:
        imdb = _tmdb(provider, number, None).get('imdb')
        return imdb if isinstance(imdb, str) and IMDB.fullmatch(imdb) else None
    except IdentityConflict:
        raise
    except UNAVAILABLE:
        return None


def _find_movie(body):
    data = json.loads(body)
    movies = data['movie_results']
    if any(data.get(k) for k in ('tv_results', 'tv_episode_results', 'tv_season_results', 'person_results')):
        raise IdentityConflict('external ID also identifies non-movie content')
    if not movies:
        return None
    if len(movies) != 1 or movies[0].get('media_type', 'movie') != 'movie':
        raise IdentityConflict('ambiguous external movie ID')
    number = movies[0].get('id')
    return str(number) if type(number) is int and NUMBER.fullmatch(str(number)) else None


def official_number(provider, imdb):
    """Resolve an IMDb movie in both directions before linking its IDs."""
    if not isinstance(imdb, str) or not IMDB.fullmatch(imdb):
        return None
    try:
        number = _tmdb_request(provider, f'{TMDB_API}/find/{imdb}?external_source=imdb_id', _find_movie)
        if number:
            alias = official_imdb(provider, number)
            if alias and alias != imdb:
                raise IdentityConflict('conflicting external movie ID')
            return number if alias == imdb else None
    except IdentityConflict:
        raise
    except UNAVAILABLE:
        return None


def official_dates(provider, number, imdb=None):
    try:
        return _tmdb(provider, number, imdb)['release_dates']
    except IdentityConflict:
        raise
    except UNAVAILABLE:
        raise ProviderError('typed API dates unavailable') from None


def _watchmode(catalog_dir, number, imdb, today):
    path = Path(catalog_dir) / 'feeds.sqlite3'
    if not path.is_file():
        return None
    with closing(sqlite3.connect(path.resolve().as_uri() + '?mode=ro', uri=True, timeout=0.3)) as db:
        # The membership producer checks pagination/completeness before publishing
        # these five subscription feeds atomically. Chart and sample rows are excluded.
        stamp, = db.execute("""
            SELECT max(f.updated_at) FROM feed f JOIN member m ON f.key=m.key
            WHERE f.key IN ('disney-plus','netflix','hbo','prime-video','hulu')
              AND f.source='watchmode-us-sub' AND m.type='movie'
              AND (m.imdb_id=:imdb OR (m.tmdb_type='movie' AND m.tmdb_id=:number))
              AND (:imdb IS NULL OR m.imdb_id IS NULL OR m.imdb_id=:imdb)
              AND (m.tmdb_id IS NULL OR (m.tmdb_type='movie' AND (:number IS NULL OR m.tmdb_id=:number)))
              AND f.updated_at <= :now
        """, {'imdb': imdb, 'number': int(number) if number else None, 'now': int(time.time())}).fetchone()
    if stamp is not None:
        observed = datetime.fromtimestamp(stamp, timezone.utc).date()
        if observed <= today < observed + timedelta(days=30):
            return observed


def _sf_slug(url):
    if isinstance(url, str) and url.startswith(SF):
        slug = url[len(SF):]
        if len(slug) <= 160 and SLUG.fullmatch(slug):
            return slug


class _WatchLinks(HTMLParser):
    def __init__(self, market):
        super().__init__()
        self.market = market.lower()
        self.links = set()
        self.canonicals = []

    def handle_starttag(self, tag, attrs):
        a = dict(attrs)
        if tag == 'link' and 'canonical' in (a.get('rel') or '').split():
            self.canonicals.append(a.get('href') or '')
        if tag != 'a':
            return
        link = urlsplit(a.get('href') or '')
        if link.scheme != 'https' or link.netloc != 'click.justwatch.com' or link.path != '/a':
            return
        params = parse_qs(link.query)
        if params.get('uct_country') != [self.market] or len(params.get('r', [])) != 1:
            return
        target = urlsplit(params['r'][0])
        if target.scheme == 'https' and target.hostname:
            self.links.add((target.hostname.removeprefix('www.'), _sf_slug(params['r'][0]) or ''))


def _origin_market(html, number):
    # TMDB publishes the movie's countryOfOrigin as names and its region
    # selector as ISO codes with English names. Match the same movie exactly.
    country_choices = re.search(r'var ott_country_datasource[^\n]*\n\s*data:\s*(\[[^\n]+?\])\s*[,\n]', html)
    if country_choices:
        countries = {row['native_name']: row['country_code'] for row in json.loads(country_choices[1])
                     if re.fullmatch(r'[A-Z]{2}', row.get('country_code', ''))}
        for raw in re.findall(r'<script type="application/ld\+json">(.*?)</script>', html, re.S):
            movie = json.loads(raw)
            if (isinstance(movie, dict) and movie.get('@type') == 'Movie' and
                    re.fullmatch(re.escape(d.TMDB) + '/movie/' + number + r'(?:-[^/?#]+)?/?', movie.get('url', ''))):
                for origin in movie.get('countryOfOrigin') or []:
                    if origin.get('@type') == 'Country' and origin.get('name') in countries:
                        return countries[origin['name']]


def _watch_page(body, number, market):
    html = body.decode()
    head = _WatchLinks(market)
    head.feed(html.partition('</head>')[0])
    canonical = re.escape(d.TMDB) + '/movie/' + re.escape(number) + r'(?:-[^/?#]+)?/watch/?'
    if len(head.canonicals) != 1 or not re.fullmatch(canonical, head.canonicals[0]):
        raise ProviderError('unverified JustWatch page identity')
    kinds = {'Stream': 'flatrate', 'Rent': 'rent', 'Buy': 'buy', 'Free': 'free', 'Ads': 'ads'}
    offers, slugs = set(), set()
    for label, listing in re.findall(r'<div class="ott_provider"><h3>([^<]+)</h3>.*?<ul class="providers">(.*?)</ul>', html, re.S):
        if label in kinds:
            links = _WatchLinks(market)
            links.feed(listing)
            for host, slug in links.links:
                offers.add((kinds[label], host))
                if slug:
                    slugs.add(slug)
    try:
        origin = _origin_market(html, number) if market == 'DK' else None
    except (ValueError, TypeError, KeyError, AttributeError):
        origin = None
    return [sorted(offers), sorted(slugs), origin]


def _public_watch(provider, number, theatrical, today):
    def market_page(market):
        url = f'{d.TMDB}/movie/{number}/watch?language=en-US&locale={market}'
        return provider.request(url, lambda body: _watch_page(body, number, market),
                                min(DAY // 4, time.time() % DAY), cache_version='regional-offers-v2')

    try:
        offers, slugs, origin = market_page('DK')
    except UNAVAILABLE:
        offers, slugs, origin = [], [], None
    offers = list(offers)
    for market in dict.fromkeys((origin, 'US')):
        if _playable(offers, theatrical, today):
            break
        if market and market != 'DK':
            try:
                extra, _, _ = market_page(market)
                offers.extend(extra)
            except UNAVAILABLE:
                continue
    return offers, slugs


def _merchant(name):
    # Cross-source names, domains and service IDs only corroborate each other
    # when the two storefront owners can actually be distinguished.
    name = name.strip().casefold()
    for merchant, labels, domains in (
            ('google', ('google', 'google play', 'google play movies', 'google play movies & tv', 'youtube'),
             ('google.com', 'youtube.com', 'youtu.be')),
            ('amazon', ('amazon', 'amazon video', 'amazon prime video', 'prime', 'prime video', 'primevideo'),
             ('primevideo.com', 'amazon.com', 'amazon.co.uk', 'amazon.de', 'amazon.fr', 'amazon.it', 'amazon.es',
              'amazon.co.jp', 'amazon.com.au', 'amazon.com.br', 'amazon.ca', 'amazon.in', 'amazon.com.mx')),
            ('apple', ('apple', 'apple tv', 'apple tv store', 'apple itunes', 'itunes'), ('apple.com',)),
            ('fandango', ('vudu', 'fandango', 'fandango at home'), ('fandango.com', 'vudu.com')),
            ('sfanytime', ('sf anytime', 'sfanytime'), ('sfanytime.com', 'blockbuster.dk')),
            ('rakuten', ('rakuten', 'rakuten tv', 'wuaki'), ('rakuten.tv', 'wuaki.tv')),
            ('microsoft', ('microsoft', 'microsoft store', 'xbox'), ('microsoft.com', 'xbox.com')),
            ('plex', ('plex',), ('plex.tv',)), ('sky', ('sky store', 'skystore'), ('skystore.com',))):
        if name in labels or any(name == domain or name.endswith('.' + domain) for domain in domains):
            return merchant
    return None


def _playable(offers, theatrical, today):
    # Buy listings can be preorders, even at several shops simultaneously. For
    # a fresh or undated film a single rent listing also needs corroboration.
    if any(kind in ('flatrate', 'free', 'ads') for kind, _ in offers):
        return True
    rentals = [shop for kind, shop in offers if kind == 'rent']
    if rentals and theatrical is not None and (today - theatrical).days >= 120:
        return True
    return len({_merchant(shop) for shop in rentals} - {None}) >= 2


def _pooled_rentals(by_source, uid, today):
    merchants = {source: {_merchant(shop) for kind, shop in offers if kind == 'rent'} - {None}
                 for source, offers in by_source.items()}
    for (a, stores_a), (b, stores_b) in combinations(merchants.items(), 2):
        if stores_a and stores_b and len(stores_a | stores_b) >= 2:
            # A paired observation always includes JustWatch or Watchmode.
            # Keep it no longer than the shortest permission of its sources.
            keep = 29 if 'watchmode' in (a, b) else 178
            return '+'.join(sorted((a, b))), [(uid, 'home', today.isoformat(), (today + timedelta(days=keep)).isoformat())]


def catalog_movie(catalog_dir, imdb):
    if not isinstance(imdb, str) or not IMDB.fullmatch(imdb):
        return None
    path = Path(catalog_dir) / 'catalog.sqlite3'
    try:
        if path.is_file():
            with closing(sqlite3.connect(path.resolve().as_uri() + '?mode=ro', uri=True, timeout=0.3)) as db:
                return db.execute("SELECT name, year FROM title WHERE id=? AND imdb_id=? AND type='movie'",
                                  (int(imdb[2:]), imdb)).fetchone()
    except (OSError, sqlite3.Error):
        pass


def _sf_movie(body, slug):
    match = re.search(rb'<script\s+id="__APOLLO_STATE__"\s+type="application/json"\s*>(.*?)</script>', body, re.S)
    if not match:
        raise ProviderError('missing SF movie data')
    cache = json.loads(match[1])['cache']
    # Recommendations and trailers share the cache with the page's movie.
    key = 'media({"locale":"da","slug":"' + slug + '"})@disableAuth'
    movie = cache[cache['ROOT_QUERY'][key]['__ref']]
    if movie.get('__typename') != 'Movie' or movie.get('slug') != slug or movie.get('url') != SF + slug:
        raise ProviderError('unverified SF movie')
    return {'imdb': movie.get('imdbId'), 'playable': movie.get('isComing') is False
            and movie.get('isPurchasable') is True and not movie.get('comingAt')}


def _reserve(root, source, today, imdb, limit):
    # Persist reservations before HTTP so restarts and failed requests cannot
    # exceed the source's daily budget or retry the same title that day.
    with closing(sqlite3.connect(Path(root) / 'release-provider-quota.sqlite3', timeout=0.5)) as db, db:
        db.execute('''CREATE TABLE IF NOT EXISTS title_request(
            source TEXT,day TEXT,imdb TEXT,PRIMARY KEY(source,day,imdb))''')
        db.execute('BEGIN IMMEDIATE')
        db.execute('DELETE FROM title_request WHERE day < ?', (today,))
        if db.execute('SELECT count(*) FROM title_request WHERE source=? AND day=?', (source, today)).fetchone()[0] >= limit:
            raise ProviderError('daily title budget spent')
        if not db.execute('INSERT OR IGNORE INTO title_request VALUES (?,?,?)', (source, today, imdb)).rowcount:
            raise ProviderError('title already checked today')


def _motn_offers(body, imdb, now):
    show = json.loads(body)
    tmdb = re.fullmatch(r'movie/([1-9][0-9]{0,11})', str(show.get('tmdbId')))
    if show.get('showType') != 'movie' or show.get('imdbId') != imdb or not tmdb:
        raise IdentityConflict('unverified streaming movie')
    kinds = {'subscription': 'flatrate', 'addon': 'flatrate', 'free': 'free', 'rent': 'rent', 'buy': 'buy'}
    offers = set()
    for country, options in show['streamingOptions'].items():
        if not re.fullmatch(r'[a-z]{2}', country):
            continue
        for option in options:
            shop = option.get('service', {}).get('id')
            start, end = option.get('availableSince'), option.get('expiresOn')
            kind = kinds.get(option.get('type'))
            link = urlsplit(option.get('link') or '')
            if (isinstance(shop, str) and shop and kind and link.scheme == 'https' and link.hostname
                    and type(start) is int and 0 < start <= now and (end is None or type(end) is int and end > now)):
                offers.add((kind, shop))
    return tmdb[1], sorted(offers)


def _watchmode_offers(body):
    kinds = {'sub': 'flatrate', 'free': 'free', 'tve': 'flatrate', 'rent': 'rent', 'buy': 'buy'}
    offers = set()
    for row in json.loads(body):
        kind = kinds.get(row.get('type'))
        name = row.get('name')
        link = urlsplit(row.get('web_url') or '')
        if (kind and isinstance(name, str) and name.strip() and type(row.get('source_id')) is int
                and re.fullmatch(r'[A-Z]{2}', row.get('region', '')) and link.scheme == 'https' and link.hostname):
            offers.add((kind, name.strip().casefold()))
    return sorted(offers)


def _live_watchmode(provider, key, imdb, today):
    client = _client(provider)
    headers = {'X-API-Key': key}

    def reserve():
        # The five complete membership imports have priority. An external-ID
        # title costs two credits. Keep a reserve for multiple import nights.
        _reserve(provider.root, 'watchmode', today.isoformat(), imdb, 1)
        def credits(body):
            status = json.loads(body)
            if type(status.get('quota')) is not int or type(status.get('quotaUsed')) is not int:
                raise ProviderError('unknown catalog allowance')
            return status['quota'] - status['quotaUsed']

        if client.get(WATCHMODE + '/status/', headers, credits, ttl=3600) < 152:
            raise ProviderError('credits reserved for catalog imports')

    return client.get(f'{WATCHMODE}/title/{imdb}/sources/', headers, _watchmode_offers, reserve=reserve)


def title_evidence(provider, catalog_dir, uid, number, imdb, today, theatrical=None):
    today, theatrical = _day(today), _day(theatrical)
    number = str(number) if NUMBER.fullmatch(str(number)) else None
    imdb = imdb if isinstance(imdb, str) and IMDB.fullmatch(imdb) else None
    if (not number or uid != 'tmdb:' + number) and (not imdb or uid != imdb):
        return
    recent = theatrical is not None and -30 <= (today - theatrical).days <= 180
    home = False
    try:
        observed = _watchmode(catalog_dir, number, imdb, today)
        if observed:
            yield 'watchmode', [(uid, 'home', observed.isoformat(), (observed + timedelta(days=29)).isoformat())]
            home = True
    except UNAVAILABLE:
        pass

    offers, slugs = None, []
    if number:
        try:
            offers = _tmdb(provider, number, imdb).get('watch/providers')
        except IdentityConflict:
            return
        except UNAVAILABLE:
            pass
        if offers is None and (recent or not home):
            try:
                offers, slugs = _public_watch(provider, number, theatrical, today)
            except UNAVAILABLE:
                pass
    if offers and _playable(offers, theatrical, today):
        yield 'justwatch', [(uid, 'home', today.isoformat(), (today + timedelta(days=178)).isoformat())]
        home = True
    if not imdb or (home and not recent):
        return

    # Public film names can locate a retailer's URL. Only a matching signed-out
    # movie record can confirm it. Limit speculative slug lookups to recent films.
    if not slugs:
        try:
            row = catalog_movie(catalog_dir, imdb)
            if row and (recent or theatrical is None and row[1] in (today.year, today.year - 1)):
                slug = re.sub('[^a-z0-9]+', '-', row[0].casefold()).strip('-')
                if _sf_slug(SF + slug):
                    slugs = [slug]
        except UNAVAILABLE:
            pass
    if len(slugs) == 1:
        try:
            slug = slugs[0]
            movie = _client(provider).get(SF + slug, {}, lambda body: _sf_movie(body, slug))
            if movie['imdb'] == imdb and movie['playable']:
                yield 'sf-anytime', [(uid, 'home', today.isoformat(), None)]
                return
        except UNAVAILABLE:
            pass

    if not recent:
        return
    by_source = {'justwatch': offers or []}
    try:
        key = _setting('MOVIE_OF_THE_NIGHT_API_KEY', provider.root)
        if key:
            native_id, data = _client(provider).get(
                MOTN + imdb, {'X-API-Key': key}, lambda body: _motn_offers(body, imdb, int(time.time())),
                reserve=lambda: _reserve(provider.root, 'movie-of-the-night', today.isoformat(), imdb, 8))
            if number and number != native_id:
                raise IdentityConflict('conflicting streaming movie identity')
            by_source['movie-of-the-night'] = data
            if _playable(data, theatrical, today):
                yield 'movie-of-the-night', [(uid, 'home', today.isoformat(), None)]
                return
    except UNAVAILABLE:
        pass

    corroboration = _pooled_rentals(by_source, uid, today)
    if corroboration:
        yield corroboration
        return
    if home:
        return
    try:
        key = _setting('WATCHMODE_API_KEY', provider.root, catalog_dir, Path(catalog_dir).parent)
        if key:
            data = _live_watchmode(provider, key, imdb, today)
            if _playable(data, theatrical, today):
                yield 'watchmode', [(uid, 'home', today.isoformat(), (today + timedelta(days=29)).isoformat())]
            else:
                by_source['watchmode'] = data
                corroboration = _pooled_rentals(by_source, uid, today)
                if corroboration:
                    yield corroboration
    except UNAVAILABLE:
        pass
