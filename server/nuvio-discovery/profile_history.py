"""Reconcile immutable, checksum-verified export generations without seeding native playlists."""

from datetime import datetime, timezone
import hashlib
import json
import re

from discovery import DiscoveryError
from profile_state import IDENTIFIER, note_date, update_state
from profile_store import encoded, media_key, transaction

STAMP = re.compile(r'[0-9]{8}T[0-9]{6}\.[0-9]{6}Z')
# Matches the exporter's privacy filter. Export URLs, account IDs and credentials are excluded.
FIELDS = {
    'watched': {'content_type', 'content_id', 'title', 'season', 'episode', 'watched_at'},
    'progress': {
        'content_type',
        'content_id',
        'season',
        'episode',
        'position',
        'duration',
        'last_watched',
        'video_id',
    },
    'library': {'content_type', 'content_id', 'name', 'genres', 'added_at', 'release_info'},
}


def millis(value):
    if value is None:
        return 0
    if isinstance(value, str) and not value.isdigit():
        stamp = datetime.fromisoformat(value)
        value = (stamp if stamp.tzinfo else stamp.replace(tzinfo=timezone.utc)).timestamp() * 1000
    return max(0, int(value))


def checked_generation(folder, manifest):
    if manifest.get('format') != 'nuvio-backup-manifest-v1':
        raise DiscoveryError('HISTORY_MANIFEST_INVALID')
    records = manifest.get('profiles')
    if not isinstance(records, list) or not records:
        raise DiscoveryError('HISTORY_PROFILES_INVALID')
    docs = {}
    for entry in records:
        profile = entry['profile_id']
        if type(profile) is not int or profile not in range(1, 7) or profile in docs:
            raise DiscoveryError('HISTORY_PROFILES_INVALID')
        name = f'profile-{profile}.json'
        if entry.get('file', name) != name:
            raise DiscoveryError('HISTORY_PROFILE_INVALID')
        raw = (folder / name).read_bytes()
        digest = hashlib.sha256(raw).hexdigest()
        if digest != entry['sha256']:
            raise DiscoveryError('HISTORY_CHECKSUM_MISMATCH')
        doc = json.loads(raw)
        if (
            doc.get('format') != 'nuvio-profile-backup-v2'
            or type(doc.get('profile_id')) is not int
            or doc['profile_id'] != profile
        ):
            raise DiscoveryError('HISTORY_PROFILE_INVALID')
        if datetime.fromisoformat(doc['capture_finished_at']).tzinfo is None:
            raise DiscoveryError('HISTORY_TIME_INVALID')
        for field in FIELDS:
            rows = doc[field]
            if not isinstance(rows, list) or len(rows) != entry['counts'].get(field):
                raise DiscoveryError('HISTORY_COUNTS_INVALID')
            for row in rows:
                if (
                    not isinstance(row, dict)
                    or not isinstance(row.get('content_id'), str)
                    or not IDENTIFIER.fullmatch(row['content_id'])
                    or row.get('content_type') not in ('movie', 'series', 'tv', 'anime')
                    or row.get('profile_id', profile) != profile
                ):
                    raise DiscoveryError('HISTORY_ROWS_INVALID')
                if set(row) - (FIELDS[field] | {'profile_id'}):
                    raise DiscoveryError('HISTORY_FIELD_INVALID')
                for key, value in row.items():
                    if key == 'genres' and value is not None:
                        if not isinstance(value, list) or not all(isinstance(v, str) for v in value):
                            raise DiscoveryError('HISTORY_FIELD_INVALID')
                    elif value is not None and type(value) not in (int, float, str):
                        raise DiscoveryError('HISTORY_FIELD_INVALID')
                if row.get('video_id') is not None and (
                    not isinstance(row['video_id'], str) or not IDENTIFIER.fullmatch(row['video_id'])
                ):
                    raise DiscoveryError('HISTORY_FIELD_INVALID')
        docs[profile] = digest, doc
    return docs


def snapshot_at(db, profile, stamp):
    """Reconstruct a verified export. An empty array records removal in a later generation."""
    rows = db.execute(
        """SELECT media,field,payload,MAX(stamp) FROM export_observation WHERE profile=? AND stamp<=?
                         GROUP BY field,media""",
        (profile, stamp),
    )
    return {(r['media'], r['field']): r['payload'] for r in rows if r['payload'] != '[]'}


def record_snapshot(db, profile, stamp, values, previous_stamp):
    current = {key: '[' + ','.join(sorted(rows)) + ']' for key, rows in values.items()}
    following = None
    if not previous_stamp or previous_stamp < stamp:
        prior = {
            (r['media'], r['field']): r['payload']
            for r in db.execute('SELECT media,field,payload FROM export_head WHERE profile=?', (profile,))
        }
    else:
        prior = snapshot_at(db, profile, stamp)
        following = db.execute(
            'SELECT MIN(stamp) FROM generation WHERE profile=? AND stamp>?', (profile, stamp)
        ).fetchone()[0]
        successor = snapshot_at(db, profile, following)

    def difference(before, after):
        for key in before.keys() | after.keys():
            payload = after.get(key, '[]')
            if before.get(key, '[]') != payload:
                yield (*key, payload)

    changes = list(difference(prior, current))
    db.executemany(
        'INSERT INTO export_observation(profile,stamp,media,field,payload) VALUES (?,?,?,?,?)',
        ((profile, stamp, *change) for change in changes),
    )
    if following:
        # Keep the successor's exact contents while inserting a late, older generation.
        db.execute('DELETE FROM export_observation WHERE profile=? AND stamp=?', (profile, following))
        db.executemany(
            'INSERT INTO export_observation(profile,stamp,media,field,payload) VALUES (?,?,?,?,?)',
            ((profile, following, *change) for change in difference(current, successor)),
        )
    else:
        db.executemany(
            'DELETE FROM export_head WHERE profile=? AND media=? AND field=?',
            ((profile, media, field) for media, field, value in changes if value == '[]'),
        )
        db.executemany(
            'INSERT OR REPLACE INTO export_head(profile,media,field,payload) VALUES (?,?,?,?)',
            ((profile, media, field, value) for media, field, value in changes if value != '[]'),
        )


def project_cloud(db, profile, stamp, doc, previous_stamp):
    capture_start = millis(doc.get('capture_started_at', doc['capture_finished_at']))
    new = {}
    observed_rows = {}
    for field in FIELDS:
        for row in doc[field]:
            kind, uid = row['content_type'], row['content_id']
            season, episode = (int(row[k]) if row.get(k) is not None else -1 for k in ('season', 'episode'))
            media = media_key(db, 'series' if kind in ('anime', 'tv') else kind, uid, season, episode)
            observed_rows.setdefault((media, field), []).append(
                encoded({k: v for k, v in row.items() if k in FIELDS[field]})
            )
            if field == 'library':
                continue
            if field == 'watched':
                at, value = millis(row.get('watched_at')), True
            else:
                at = millis(row.get('last_watched'))
                value = {
                    'positionMs': int(row.get('position') or 0),
                    'durationMs': int(row.get('duration') or 0),
                }
                if row.get('video_id'):
                    value['videoId'] = row['video_id']
            note_date(db, profile, media, field, value, at, 'export')
            key = media, field
            if key not in new or at >= new[key][0]:
                new[key] = (at, value)
    record_snapshot(db, profile, stamp, observed_rows, previous_stamp)
    if previous_stamp and previous_stamp >= stamp:
        return  # Historical backfill never changes the current cloud state.
    # Only retract an acknowledged remote value. A newer unsent TV edit may not be
    # visible in an otherwise fresh account snapshot.
    baseline = {
        (r['media'], r['field']): r
        for r in db.execute('SELECT * FROM cloud_observed WHERE profile=?', (profile,))
    }
    for (media, field), observed in baseline.items():
        if (media, field) in new or observed['value'] in ('false', 'null'):
            continue
        key = (profile, media, field)
        local = db.execute(
            'SELECT * FROM current_state WHERE profile=? AND media=? AND field=?', key
        ).fetchone()
        deleted = False if field == 'watched' else None
        if (
            not local
            or local['origin'] not in ('manual', 'tv')
            or (local['at'] <= observed['at'] and local['value'] == observed['value'])
        ):
            update_state(db, profile, media, field, deleted, capture_start, 'export')
        db.execute(
            'INSERT OR REPLACE INTO cloud_observed VALUES (?,?,?,?,?)', (*key, encoded(deleted), capture_start)
        )
    for (media, field), (at, value) in new.items():
        observed = baseline.get((media, field))
        payload = encoded(value)
        if observed and observed['at'] == at and observed['value'] == payload:
            continue
        update_state(db, profile, media, field, value, at, 'export', replace_export=True)
        db.execute(
            'INSERT OR REPLACE INTO cloud_observed VALUES (?,?,?,?,?)', (profile, media, field, payload, at)
        )


def import_generation(root, stamp, docs):
    with transaction(root) as db:
        for profile, (digest, doc) in docs.items():
            db.execute('INSERT OR IGNORE INTO profile VALUES (?)', (profile,))
            saved = db.execute(
                'SELECT digest FROM generation WHERE profile=? AND stamp=?', (profile, stamp)
            ).fetchone()
            if saved:
                if saved[0] != digest:
                    raise DiscoveryError('HISTORY_GENERATION_CHANGED')
                continue
            latest = db.execute('SELECT MAX(stamp) FROM generation WHERE profile=?', (profile,)).fetchone()[0]
            db.execute(
                'INSERT INTO generation VALUES (?,?,?,?)', (profile, stamp, digest, doc['capture_finished_at'])
            )
            project_cloud(db, profile, stamp, doc, latest)


def synchronize(root, history):
    manifest = json.loads((history / 'manifest.json').read_text())
    current = manifest.get('generation')
    if not isinstance(current, str) or not STAMP.fullmatch(current):
        raise DiscoveryError('HISTORY_GENERATION_INVALID')
    generations = history / 'generations'
    # Verify the pointer before any mutation. The export directory may also contain an interrupted future generation.
    latest = checked_generation(generations / current, manifest)
    with transaction(root) as db:
        known = {r[0] for r in db.execute('SELECT DISTINCT stamp FROM generation')}
    for folder in sorted(generations.iterdir()):
        if (
            folder.name >= current
            or folder.name in known
            or not STAMP.fullmatch(folder.name)
            or folder.is_symlink()
        ):
            continue
        if not (folder / 'manifest.json').is_file():
            continue  # Incomplete and never published.
        historical = checked_generation(folder, json.loads((folder / 'manifest.json').read_text()))
        import_generation(root, folder.name, historical)
    import_generation(root, current, latest)
    return list(latest)


def recommendation_document(root, profile):
    with transaction(root, read_only=True) as db:
        gen = db.execute(
            'SELECT stamp,captured FROM generation WHERE profile=? ORDER BY stamp DESC LIMIT 1', (profile,)
        ).fetchone()
        if not gen:
            raise DiscoveryError('HISTORY_PROFILE_UNAVAILABLE')
        result = {
            'format': 'nuvio-profile-backup-v2',
            'profile_id': profile,
            'capture_finished_at': gen['captured'],
            'watched': [],
            'progress': [],
            'library': [],
        }
        for row in db.execute(
            'SELECT * FROM recommendation_state WHERE profile=? ORDER BY external_id,season,episode', (profile,)
        ):
            field = row['field']
            if field not in ('watched', 'progress'):
                continue
            entry = {'content_type': row['type'], 'content_id': row['external_id']}
            if row['season'] >= 0:
                entry['season'] = row['season']
            if row['episode'] >= 0:
                entry['episode'] = row['episode']
            if field == 'watched':
                entry['watched_at'] = row['at']
            else:
                value = json.loads(row['value'])
                entry.update(position=value['positionMs'], duration=value['durationMs'], last_watched=row['at'])
                if value.get('videoId'):
                    entry['video_id'] = value['videoId']
            result[field].append(entry)
        return result


def session_observations(root, profile, document, previous, session):
    """Keep the legacy TV's bounded, title-level observations across a catalog rebuild."""
    from discovery import live_history

    with transaction(root, profile) as db:
        data = db.execute('SELECT * FROM session_history WHERE profile=?', (profile,)).fetchone()
        prior = dict(previous)
        if data:
            prior.update(
                session=data['session'],
                live_watched=json.loads(data['live_watched']),
                client_snapshot=json.loads(data['client_snapshot']),
            )
        live, snapshot = live_history(document, prior, session)
        for row in live:
            media = media_key(db, row['type'], row['id'])
            note_date(db, profile, media, 'watched', True, row['at'], 'tv')
        db.execute(
            'INSERT OR REPLACE INTO session_history VALUES (?,?,?,?)',
            (
                profile,
                session['session'] if session else prior.get('session'),
                encoded(live),
                encoded(snapshot),
            ),
        )
        return live, snapshot
