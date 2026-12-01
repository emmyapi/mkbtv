"""Page from the published recommendations into matching films and series in the shared catalog."""
from collections import Counter, OrderedDict
from contextlib import closing
from datetime import date
from hashlib import blake2b
import json
import os
from pathlib import Path
import re
import sqlite3
from threading import Lock

import discovery as d
from discover_query import EXTRA_GENRES, GENRES, uri
from for_you_pool import Cache, Titles, key, load_cards, local_titles
from original_language import catalog_origins, original_languages
from origin_countries import origin_affinity

BLOCK = 60
# Consecutive requests seek from the last votes/id pair. A direct jump can recreate
# any missing checkpoint with OFFSET. These hints never determine membership.
_checkpoints = OrderedDict()
_lock = Lock()


def snapshot(directory, extra_genres, taste, aliases):
    try:
        index = (directory / 'catalog.sqlite3').stat()
        stamps = [index.st_ino, index.st_mtime_ns, index.st_size]
    except FileNotFoundError:
        stamps = [0]
    feeds = directory / 'feeds.sqlite3'
    if (taste or extra_genres) and feeds.is_file():
        with closing(sqlite3.connect(uri(feeds), uri=True)) as db:
            if taste and db.execute("SELECT 1 FROM sqlite_master WHERE name='origin_source'").fetchone():
                stamps.append(db.execute('SELECT updated_at FROM origin_source WHERE id=1').fetchone())
            if extra_genres and db.execute("SELECT 1 FROM sqlite_master WHERE name='feed'").fetchone():
                rows = db.execute('SELECT key,snapshot FROM feed WHERE key IN (SELECT value FROM json_each(?)) '
                                  'ORDER BY key', (json.dumps(extra_genres),))
                stamps.extend(rows.fetchall())
    # Chart/provider membership edits only matter when they resolve one of these titles differently.
    stamps.extend((date.today().year, sorted(aliases.items())))
    return blake2b(str(stamps).encode(), digest_size=12).hexdigest()


def typed_keys(meta):
    return {key(kind, uid) for kind, uid in d.title_keys(meta)}


def nudge(meta, preferences, traits, bulk):
    identifiers = typed_keys(meta)
    countries = set(meta.get('mkbtvOriginCountries', []))
    languages = set(original_languages(meta))
    for ident in identifiers:
        if ident in traits:
            origins, codes = traits[ident]
            countries.update(origins)
            languages.update(code for code in codes.split(',') if code)
        uid = ident.partition('/')[2]
        if uid in bulk:
            origins, codes = bulk[uid]
            countries.update(origins)
            languages.update(codes)
    country_score = origin_affinity(countries, preferences.get('origins', {})) if countries else max(
        (preferences.get('affinities', {}).get(uid, 0) for uid in identifiers), default=0)
    return 5 * country_score + 2 * origin_affinity(languages, preferences.get('languages', {}))


def ordered(root, cards, preferences, revision, genre_weights=None):
    """Provider/chart rank stays primary. Comparable candidates can move a few places."""
    traits, bulk = {}, {}
    if cards and (preferences.get('origins') or preferences.get('languages')):
        identifiers = {ident for meta in cards for ident in typed_keys(meta)}
        directory = Path(os.environ.get('MKBTV_CATALOG_DIR', root.parent / 'catalog'))
        bulk = catalog_origins(directory, {ident.split('/')[1] for ident in identifiers if '/tt' in ident})
        if preferences.get('trait_version'):
            with closing(Cache(root, False)) as cache:
                traits = cache.traits(identifiers, preferences['trait_version'])
    def score(entry):
        position, meta = entry
        jitter = 0
        if revision:
            seed = f"{revision}/{meta['type']}/{meta['id']}"
            jitter = int.from_bytes(blake2b(seed.encode(), digest_size=2).digest(), 'big') / 65535
        fit = sum(genre_weights.get(g, 0) for g in d.canonical_genres(meta)) if genre_weights else 0
        return position - nudge(meta, preferences, traits, bulk) - 4 * fit - 2.5 * jitter
    return [card for _, card in sorted(enumerate(cards), key=score)]


def local_block(db, genres, extras, excluded, year, scope, start, browse_all):
    query = "SELECT id,imdb_id,type,name,year,genres,rating,votes FROM title WHERE adult=0 AND year<=?"
    args = [year]
    # The index has full date-independent title identities. Playable evidence for a
    # current-year release comes from existing audience votes or a prepared card.
    query += ' AND (year<? OR votes>0)'
    args.append(year)
    choices = ["instr(','||genres||',',?)>0" for _ in genres]
    args.extend(',' + g + ',' for g in genres)
    if extras:
        choices.append('id IN (SELECT CAST(substr(imdb_id,3) AS INTEGER) FROM feeds.member '
                       'WHERE key IN (SELECT value FROM json_each(?)) AND imdb_id IS NOT NULL)')
        args.append(json.dumps(extras))
    if choices:
        query += ' AND (' + ' OR '.join(choices) + ')'
    elif not browse_all:
        return []
    if excluded:
        query += ' AND id NOT IN (SELECT value FROM json_each(?))'
        args.append(excluded)
    with _lock:
        checkpoint = _checkpoints.get((scope, start))
    if checkpoint:
        votes, ident = checkpoint
        # Split the tie group from lower ranks. The composite index can also
        # seek inside the large group of titles with zero recorded votes.
        query = ('WITH eligible AS NOT MATERIALIZED (' + query + ')'
                 ' SELECT * FROM eligible WHERE votes=? AND id>?'
                 ' UNION ALL SELECT * FROM eligible WHERE votes<?')
        args.extend((votes, ident, votes))
    query += ' ORDER BY votes DESC,id LIMIT ? OFFSET ?'
    args.extend((BLOCK + 1, 0 if checkpoint else start))
    rows = db.execute(query, args).fetchall()
    if len(rows) > BLOCK:
        marker = rows[BLOCK - 1]
        with _lock:
            next_key = (scope, start + BLOCK)
            _checkpoints[next_key] = (marker[-1], marker[0])
            _checkpoints.move_to_end(next_key)
            if len(_checkpoints) > 1024:
                _checkpoints.popitem(last=False)
    return rows


def catalog_tail(root, directory, stamp, weights, blocked, preferences, revision, offset, limit, *, browse_all=False):
    path = directory / 'catalog.sqlite3'
    genres = sorted({label for genre in weights for label in GENRES.get(genre.casefold(), ())})
    feed_keys = sorted({'genre:' + g.casefold() for g in weights if g.casefold() in EXTRA_GENRES})
    if not path.is_file() or not (genres or feed_keys or browse_all):
        return []
    excluded = json.dumps(sorted({int(uid.split('/tt')[1]) for uid in blocked if '/tt' in uid}))
    year = date.today().year
    with closing(sqlite3.connect(uri(path), uri=True)) as db:
        if feed_keys and (directory / 'feeds.sqlite3').is_file():
            db.execute('ATTACH ? AS feeds', (uri(directory / 'feeds.sqlite3'),))
            if not db.execute("SELECT 1 FROM feeds.sqlite_master WHERE name='member'").fetchone():
                feed_keys = []
        else:
            feed_keys = []
        scope = (stamp, tuple(genres), tuple(feed_keys), year, blake2b(excluded.encode(), digest_size=16).digest())
        remaining = []
        block_start = offset - offset % BLOCK
        while len(remaining) < limit:
            rows = local_block(db, genres, feed_keys, excluded, year, scope, block_start, browse_all)
            cards = []
            for _, imdb, kind, name, first_year, labels, rating, _ in rows[:BLOCK]:
                meta = {'id': imdb, 'type': kind, 'name': name, 'releaseInfo': str(first_year),
                        'genres': labels.split(',') if labels else []}
                if rating is not None:
                    meta['imdbRating'] = str(rating)
                cards.append(meta)
            cards = ordered(root, cards, preferences, revision, weights)
            remaining.extend(cards[max(0, offset - block_start):])
            if len(rows) <= BLOCK:
                break
            block_start += BLOCK
        return remaining[:limit]


def seed_genres(meta):
    genres = sorted(g for g in d.canonical_genres(meta) if GENRES.get(g.casefold()) or g.casefold() in EXTRA_GENRES)
    return {g: 1 / len(genres) for g in genres}


def page(root, profile, row, skip, *, seed=None):
    directory = Path(os.environ.get('MKBTV_CATALOG_DIR', root.parent / 'catalog'))
    prefs = profile.get('recommendations', {})
    revision = profile.get('revision', 0)
    blocked = set(prefs.get('blocked', profile.get('seasonal_history', {})))
    cards = row['metas']
    family = row['id']
    genres = {}
    if family == 'for-you':
        cards = cards + prefs.get('more', [])
        genres = prefs.get('genres', {})
        if genres:
            total = sum(genres.values())
            genres = {g: n / total for g, n in genres.items() if total > 0}
    elif family.startswith('genre-'):
        genres = {row['name']: 1.0}
    else:
        if seed is None:
            seed_key = tuple(row.get('seed', ()))
            seed = next((meta for meta in profile.get('recent_metas', []) if seed_key in d.title_keys(meta)), None)
            if not seed and len(seed_key) == 2 and key(*seed_key):
                seed = {'type': seed_key[0], 'id': seed_key[1], 'name': seed_key[1]}
        blocked.update(typed_keys(seed) if seed else ())
        genres = seed_genres(seed or {})

    # Complete typed aliases for old Stremio previews before crossing the provider/IMDb boundary.
    titles = Titles()
    ids = set()
    for meta in cards:
        aliases = typed_keys(meta)
        ids.update(aliases)
        imdb = next((uid for uid in aliases if '/tt' in uid), '')
        native = next((uid for uid in aliases if '/tmdb:' in uid), '')
        if imdb and native:
            titles.link(native, imdb)
    if seed:
        titles.add(seed)
        ids.update(typed_keys(seed))
    unresolved = {ident for ident in ids | blocked if '/tmdb:' in ident and ident not in titles.links}
    if unresolved:
        with closing(Cache(root, False)) as cache:
            load_cards(cache, titles, unresolved)
        local_titles(root, titles, unresolved)
    if seed and not genres:
        seed_key = key(seed['type'], seed['id'])
        local_titles(root, titles, {seed_key})
        genres = seed_genres(titles.card(seed_key) or {})
        if not genres:
            missing = {key(m['type'], m['id']) for m in cards if not seed_genres(m)}
            local_titles(root, titles, missing)
            votes = Counter()
            for meta in cards:
                votes.update(seed_genres(meta) or seed_genres(titles.card(key(meta['type'], meta['id'])) or {}))
            total = sum(votes.values())
            genres = {g: weight / total for g, weight in votes.most_common(3)}
    blocked.update(titles.resolve(ident) for ident in tuple(blocked))

    extra_genres = sorted('genre:' + g.casefold() for g in genres if g.casefold() in EXTRA_GENRES)
    taste = bool(prefs.get('origins') or prefs.get('languages'))
    stamp = snapshot(directory, extra_genres, taste, titles.links)
    if family.startswith('because-watched') or family == 'more-like-this':
        ranked = []
        for meta in cards:
            canonical = titles.resolve(key(meta['type'], meta['id']))
            if meta['id'].startswith('tmdb:') and '/tt' in canonical:
                meta = dict(meta, imdb_id=canonical.split('/')[1])
            ranked.append(meta)
        cards = ordered(root, ranked, prefs, revision)

    seen, display, prefix = set(), set(), []
    for meta in cards:
        aliases = typed_keys(meta)
        aliases.update(titles.resolve(ident) for ident in tuple(aliases))
        if (aliases.isdisjoint(seen) and meta['id'] not in display
                and (family == 'for-you' or aliases.isdisjoint(blocked))):
            prefix.append(meta)
            display.add(meta['id'])
        seen.update(aliases)
    size = d.CATALOG_PAGE_SIZE
    items = prefix[skip:skip + size + 1]
    if len(items) <= size:
        items.extend(catalog_tail(root, directory, stamp, genres, blocked | seen, prefs, revision,
                                  max(0, skip - len(prefix)), size + 1 - len(items),
                                  browse_all=family == 'for-you' and not genres))
    if stamp != snapshot(directory, extra_genres, taste, titles.links):
        raise d.DiscoveryError('CATALOG_REPLACED')
    return {'metas': items[:size], 'nextSkip': skip + min(size, len(items)), 'hasMore': len(items) > size,
            'catalogSnapshot': stamp, 'rowRevision': revision}


def detail_response(root, pid, body):
    if not isinstance(body, dict) or body.keys() - {'seed', 'candidates', 'skip', 'generation'}:
        return 400, {'error': 'invalid_query'}
    skip = body.get('skip', 0)
    batch = body.get('candidates', [])
    generation = body.get('generation')
    if (type(skip) is not int or not 0 <= skip <= 999999999 or not isinstance(batch, list)
            or len(batch) > 200 or (generation is not None and
            (not isinstance(generation, str) or not re.fullmatch(r'[\w-]{1,128}', generation)))):
        return 400, {'error': 'invalid_query'}
    def read(raw, seed=False):
        if not isinstance(raw, dict):
            return None
        genres = raw.get('genres', [])
        if not isinstance(genres, list) or any(not isinstance(g, str) for g in genres):
            return None
        # The client restores presentation from its original provider cards.
        # Only title facts participate here. No client URLs enter a provider lookup.
        card = {k: raw[k] for k in ('id', 'type', 'name', 'imdb_id', 'moviedb_id', 'genres',
                                      'origin_country', 'production_countries', 'original_language',
                                      'mkbtvOriginalLanguages') if k in raw}
        if seed:
            card.setdefault('name', card.get('id'))
        return d.safe_meta(card) if key(card.get('type'), card.get('id')) else None
    seed = read(body.get('seed'), seed=True)
    candidates = [read(item) for item in batch]
    if not seed or any(card is None for card in candidates):
        return 400, {'error': 'invalid_query'}
    profile = d.published_profile(root, pid)
    if profile is None:
        return 404, {'error': 'not_found'}
    return 200, page(root, profile, {'id': 'more-like-this', 'metas': candidates}, skip, seed=seed)
