"""Profile-token-owned native playlists. SQLite owns writes after importing the legacy state under its per-profile lock."""

from datetime import datetime, timezone
import fcntl
import hashlib
import json
import sqlite3
import re
from uuid import uuid4

from profile_store import load_library, save_library, transaction

WATCH_LATER = 'local'
UUID = re.compile(r'[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}')
PREFIX = 'local:playlist:'


class InvalidEdit(ValueError):
    pass


def require(valid):
    if not valid:
        raise InvalidEdit()


def list_key(key):
    return isinstance(key, str) and key.startswith(PREFIX) and bool(UUID.fullmatch(key[len(PREFIX):]))


def timestamp(value):
    return type(value) is int and 0 <= value < 2**63


def first_date(a, b):
    return min(a, b) if a and b else a or b


def kind(raw):
    if raw.lower() in ('movie', 'film'):
        return 'movie'
    if raw.lower() in ('series', 'tv', 'show', 'anime'):
        return 'series'
    return None


def public_ids(item):
    uid = item['id'].lower()
    imdb = re.fullmatch(r'(?:imdb:)?(tt[0-9]+)', uid)
    tmdb = re.fullmatch(r'tmdb:([0-9]+)', uid)
    return (imdb[1] if imdb else (item.get('imdbId') or '').lower().removeprefix('imdb:'),
            int(tmdb[1]) if tmdb else item.get('tmdbId'))


def match_row(rows, item):
    uid, media = item['id'], item['type'].lower()
    exact = (r for r in rows if r['item']['type'].lower() == media and r['item']['id'] == uid)
    if (row := next(exact, None)) is not None:
        return row
    family = kind(media)
    if not family:
        return None
    candidates = [r for r in rows if kind(r['item']['type']) == family]
    same_id = [r for r in candidates if r['item']['id'] == uid]
    if same_id:
        return same_id[0] if len(same_id) == 1 else None
    if uid.startswith('srv1:'):
        return None
    imdb, tmdb = public_ids(item)
    matches = []
    for r in candidates:
        if r['item']['id'].startswith('srv1:'):
            continue
        other_imdb, other_tmdb = public_ids(r['item'])
        if imdb and other_imdb and imdb != other_imdb or tmdb and other_tmdb and tmdb != other_tmdb:
            continue
        if imdb and imdb == other_imdb or tmdb and tmdb == other_tmdb:
            matches.append(r)
    return matches[0] if len(matches) == 1 else None


def validate_identity(item):
    require(isinstance(item, dict))
    require(all(isinstance(item.get(k), str) and item[k].strip() for k in ('id', 'type')))
    require(item.get('imdbId') is None or isinstance(item['imdbId'], str))
    require(item.get('tmdbId') is None or type(item['tmdbId']) is int)


def validate_item(item):
    validate_identity(item)
    require(isinstance(item.get('name'), str) and item.get('posterShape') in ('POSTER', 'LANDSCAPE', 'SQUARE'))
    require(isinstance(item.get('genres'), list) and all(isinstance(g, str) for g in item['genres']))
    require(timestamp(item.get('addedAt')))
    strings = ('description', 'poster', 'background', 'releaseInfo', 'logo', 'addonBaseUrl', 'ageRating', 'status')
    require(all(item.get(k) is None or isinstance(item[k], str) for k in strings))
    ranks = item.get('playlistRanks')
    require(ranks is None or isinstance(ranks, dict) and all((k == WATCH_LATER or list_key(k)) and
            type(v) is int and 0 <= v < 2**31-1 for k, v in ranks.items()))
    require(item.get('imdbRating') is None or type(item['imdbRating']) in (int, float))
    dates = item.get('movieDistributionDates')
    require(dates is None or isinstance(dates, dict) and
            all(dates.get(k) is None or isinstance(dates[k], str) for k in
                ('cinemaDate', 'homeDate', 'confirmedHomeDate', 'plannedHomeDate')))


def merge_metadata(saved, incoming):
    # Keep original source identity/artwork. A second TV may know additional identifiers and card facts.
    for key, value in incoming.items():
        if key not in ('playlistAddedAt', 'playlistRanks', 'movieDistributionDates') and saved.get(key) in (None, '', []):
            saved[key] = value
    dates = dict(saved.get('movieDistributionDates') or {})
    for key, value in (incoming.get('movieDistributionDates') or {}).items():
        if key not in ('cinemaDate', 'homeDate', 'confirmedHomeDate', 'plannedHomeDate') or not value:
            continue
        prior = dates.get(key)
        if key == 'plannedHomeDate' and prior:
            today = datetime.now(timezone.utc).date().isoformat()
            future = [day for day in (prior, value) if day > today]
            dates[key] = min(future) if future else max(prior, value)
        else:
            dates[key] = min(prior or value, value)
    if dates:
        saved['movieDistributionDates'] = dates
    saved['addedAt'] = first_date(saved.get('addedAt', 0), incoming.get('addedAt', 0))


def prune_row(row):
    if not row['members']:
        # Deletion retains only alias identity and tombstones for late imports.
        row['item'] = {k: v for k, v in row['item'].items() if k in ('id', 'type', 'imdbId', 'tmdbId')}
    elif 'playlistRanks' in row['item']:
        ranks = {k: v for k, v in (row['item'].pop('playlistRanks') or {}).items() if k in row['members']}
        if ranks:
            row['item']['playlistRanks'] = ranks


def edit_item(state, op, *, from_export=False):
    seed = op['kind'] == 'seedItem'
    item = op.get('item')
    if item is not None:
        validate_item(item)
    else:
        require(not seed and not op.get('add') and op.get('remove') == [WATCH_LATER])
        item = {'id': op.get('contentId'), 'type': op.get('contentType')}
        require(all(isinstance(v, str) and v.strip() for v in item.values()))
    additions, removals = op.get('add', {}), op.get('remove', [])
    require(isinstance(additions, dict) and isinstance(removals, list))
    require(all(key == WATCH_LATER or list_key(key) for key in [*additions, *removals]))
    require(all(timestamp(at) for at in additions.values()) and not set(additions).intersection(removals))

    row = match_row(state['rows'], item)
    if row is None:
        row = {'item': {'id': item['id'], 'type': item['type']}, 'members': {}, 'removed': []}
        if from_export:
            row['exportOnly'] = True
        state['rows'].append(row)
    members = row['members']
    # A modern TV's explicitly custom-only saved row supersedes an older flat export. It
    # does not deselect Watch Later added by another TV's import or by an actual user edit.
    explicit = item.get('playlistAddedAt')
    if seed and not from_export and isinstance(explicit, dict) and WATCH_LATER not in explicit:
        row['excludeExportWatch'] = True
        if row.pop('exportWatch', False):
            members.pop(WATCH_LATER, None)
    if not from_export and (WATCH_LATER in removals or WATCH_LATER in additions):
        row.pop('exportWatch', None)
    for key in removals:
        members.pop(key, None)
        if key not in row['removed']:
            row['removed'].append(key)
    lists = {p['key'] for p in state['playlists']} | {WATCH_LATER}
    for key, at in additions.items():
        if key not in lists or seed and key in row['removed']:
            continue
        if from_export and key == WATCH_LATER:
            if row.get('excludeExportWatch'):
                continue
            if key not in members:
                row['exportWatch'] = True
        if seed and key in members:
            members[key] = first_date(members[key], at)
        else:
            members.setdefault(key, at)
    if members:
        if row.get('exportOnly') and not from_export and op.get('item') is not None:
            # The privacy-filtered export omits artwork, source and poster shape. Prefer the TV's
            # original card when it arrives, retaining the older saved time and missing export facts.
            original = {k: v for k, v in item.items() if k not in ('playlistAddedAt', 'playlistRanks')}
            if 'playlistRanks' in row['item']:
                original['playlistRanks'] = row['item']['playlistRanks']
            merge_metadata(original, row['item'])
            row['item'] = original
            del row['exportOnly']
        else:
            merge_metadata(row['item'], item)
        if seed:
            for key, rank in (item.get('playlistRanks') or {}).items():
                if key in additions and key in members and key not in row['removed']:
                    ranks = row['item'].get('playlistRanks') or {}
                    ranks.setdefault(key, rank)
                    row['item']['playlistRanks'] = ranks
    prune_row(row)


def order_pair(state, op):
    key = op.get('key')
    require(key == WATCH_LATER or list_key(key))
    before, after = op.get('before'), op.get('after')
    validate_identity(before)
    validate_identity(after)
    require((before['type'], before['id']) != (after['type'], after['id']))
    first, second = match_row(state['rows'], before), match_row(state['rows'], after)
    if first is None or second is None or first is second or key not in first['members'] or key not in second['members']:
        return  # Concurrent membership removals win.

    def sort_key(row):
        item = row['item']
        return ((item.get('playlistRanks') or {}).get(key, 2**31-1), row['members'][key],
                item['type'].encode('utf-16-be', 'surrogatepass'), item['id'].encode('utf-16-be', 'surrogatepass'))
    members = sorted((r for r in state['rows'] if key in r['members']), key=sort_key)
    a, b = members.index(first), members.index(second)
    if a > b:
        members[a], members[b] = members[b], members[a]
    # An import can put the pair in the requested order before its first offline edit arrives.
    # Persist that manual order too, so reopening this playlist on another TV restores it.
    for rank, row in enumerate(members):
        ranks = row['item'].get('playlistRanks') or {}
        ranks[key] = rank
        row['item']['playlistRanks'] = ranks


def apply_operation(state, op):
    action = op['kind']
    if action == 'createWithItem':
        require(op.get('item') is not None and isinstance(op.get('add'), dict) and list(op['add']) == [op.get('key')])
        apply_operation(state, dict(op, kind='create'))
        return edit_item(state, dict(op, kind='editItem'))
    if action in ('seedItem', 'editItem'):
        return edit_item(state, op)
    if action == 'orderPair':
        return order_pair(state, op)
    lists = state['playlists']
    if action == 'reorder':
        keys = op.get('order')
        require(isinstance(keys, list) and all(list_key(k) for k in keys) and len(keys) == len(set(keys)))
        by_key = {p['key']: p for p in lists}
        # Only reorder the slots this device knew. Concurrent additions keep their positions.
        ordered = iter(by_key[key] for key in keys if key in by_key)
        selected = set(keys)
        state['playlists'] = [next(ordered) if p['key'] in selected else p for p in lists]
        return
    key = op.get('key')
    require(list_key(key))
    playlist = next((p for p in lists if p['key'] == key), None)
    if action == 'delete':
        if key not in state['retired']:
            state['retired'].append(key)
        if playlist is not None:
            lists.remove(playlist)
            for row in state['rows']:
                row['members'].pop(key, None)
                prune_row(row)
        return
    require(action in ('create', 'seedList', 'rename'))
    name = op.get('name')
    require(isinstance(name, str) and name.strip())
    if key in state['retired']:
        return
    if playlist is None and action in ('create', 'seedList'):
        lists.append({'key': key, 'name': name})
    if playlist is not None and action == 'rename':
        playlist['name'] = name


def exported_timestamp(raw):
    if raw is None:
        return 0
    if isinstance(raw, str) and not raw.isdigit():
        date = datetime.fromisoformat(raw)
        raw = int((date if date.tzinfo else date.replace(tzinfo=timezone.utc)).timestamp() * 1000)
    if isinstance(raw, str) and raw.isdigit():
        raw = int(raw)
    if not timestamp(raw):
        raise ValueError('invalid exported library timestamp')
    return raw


def seed_export(history, profile, state):
    if history is None or 'legacyExport' in state:
        return False
    try:
        manifest = json.loads((history / 'manifest.json').read_text())
    except FileNotFoundError:
        return False  # No export is required for local-only deployments.
    generation = manifest.get('generation')
    if (manifest.get('format') != 'nuvio-backup-manifest-v1' or not isinstance(generation, str)
            or not re.fullmatch(r'[0-9]{8}T[0-9]{6}\.[0-9]{6}Z', generation)):
        raise ValueError('invalid export manifest')
    records = [entry for entry in manifest['profiles'] if entry.get('profile_id') == profile]
    if not records:
        return False
    filename = f'profile-{profile}.json'
    if len(records) != 1 or records[0].get('file') != filename:
        raise ValueError('invalid export profile')
    raw = (history / 'generations' / generation / filename).read_bytes()
    record = records[0]
    if hashlib.sha256(raw).hexdigest() != record['sha256']:
        raise ValueError('invalid export checksum')
    doc = json.loads(raw)
    if doc.get('format') != 'nuvio-profile-backup-v2' or type(doc.get('profile_id')) is not int or doc['profile_id'] != profile:
        raise ValueError('invalid export document')
    rows = doc['library']
    if not isinstance(rows, list) or len(rows) != record['counts']['library']:
        raise ValueError('invalid export count')
    for row in rows:
        if not isinstance(row, dict) or row.get('profile_id', profile) != profile:
            raise ValueError('invalid export row')
        at = exported_timestamp(row.get('added_at'))
        item = {'id': row['content_id'], 'type': row['content_type'], 'name': row.get('name') or row['content_id'],
                'genres': row.get('genres') or [], 'posterShape': 'POSTER', 'addedAt': at}
        if row.get('release_info') is not None:
            item['releaseInfo'] = str(row['release_info'])
        edit_item(state, {'kind': 'seedItem', 'item': item, 'add': {WATCH_LATER: at}}, from_export=True)
    state['legacyExport'] = generation
    return True


def exchange(root, profile, request, history):
    require(isinstance(request, dict) and type(request.get('profile')) is int and request['profile'] == profile)
    ops = request.get('operations')
    require(isinstance(ops, list) and len(ops) <= 50 and type(request.get('includeSnapshot')) is bool)
    require(request.get('revision') is None or isinstance(request['revision'], str))
    require(all(isinstance(op, dict) and isinstance(op.get('id'), str) and UUID.fullmatch(op['id']) and
                isinstance(op.get('kind'), str) for op in ops))
    directory = root / 'data' / 'native-library'
    directory.mkdir(parents=True, exist_ok=True, mode=0o700)
    path = directory / f'profile-{profile}.json'
    with (directory / f'profile-{profile}.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        with transaction(root, profile) as db:
            state = load_library(db, profile)
            changed = False
            if state is None:
                if path.exists():
                    state = json.loads(path.read_text())
                    if state['format'] != 'native-library-v1' or state['profile'] != profile:
                        raise OSError('invalid library file')
                    save_library(db, profile, state)
                    if state != load_library(db, profile):
                        raise OSError('native migration mismatch')
                    # The existing native snapshot is the authority on cutover. A cloud-only Watch
                    # Later import remains available to a brand-new profile.
                    if 'legacyExport' not in state:
                        state['legacyExport'] = 'native-cutover'
                        save_library(db, profile, state)
                else:
                    if request.get('revision') is not None:
                        raise OSError('missing library file')
                    state = {'format': 'native-library-v1', 'profile': profile, 'rows': [], 'playlists': [],
                             'retired': [], 'applied': []}
                    changed = True
            applied = set(state['applied'])
            for op in ops:
                if op['id'] not in applied:
                    apply_operation(state, op)
                    applied.add(op['id'])
                    state['applied'].append(op['id'])
                    changed = True
            # Apply TV mutations first, so deletions win even on the very first request.
            if seed_export(history, profile, state):
                changed = True
            if changed:
                state['revision'] = str(uuid4())
                save_library(db, profile, state)
        result = {'profile': profile, 'revision': state['revision'], 'acknowledged': [op['id'] for op in ops]}
        if request['includeSnapshot'] and request.get('revision') != state['revision']:
            result['snapshot'] = {'playlists': state['playlists'],
                                  'items': [dict(r['item'], playlistAddedAt=r['members']) for r in state['rows'] if r['members']]}
        return result


def native_library_response(root, profile, request, history=None):
    try:
        return 200, exchange(root, profile, request, history)
    except InvalidEdit:
        return 400, {'error': 'invalid_library_edit'}
    except (OSError, sqlite3.Error, ValueError, TypeError, KeyError):
        return 503, {'error': 'library_unavailable'}
