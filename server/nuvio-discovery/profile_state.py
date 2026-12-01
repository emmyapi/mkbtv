"""Profile-token scoped watch state, cumulative measured playback and confirmed source choices."""

import json
import re
import sqlite3

from profile_store import encoded, media_key, transaction

IDENTIFIER = re.compile(r'[A-Za-z0-9_:.-]{1,512}')
UUID = re.compile(r'[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}')


class InvalidState(ValueError):
    pass


def require(condition):
    if not condition:
        raise InvalidState()


def integer(value, maximum=2**63 - 1):
    require(type(value) is int and 0 <= value <= maximum)
    return value


def identifier(value, size=512):
    require(isinstance(value, str) and len(value) <= size and IDENTIFIER.fullmatch(value))
    return value


def plain(value, limit):
    require(isinstance(value, str) and 0 < len(value) <= limit and value.isprintable())
    return value


def media_id(db, item, *, create=True):
    require(isinstance(item, dict) and set(item) <= {'type', 'id', 'season', 'episode'})
    kind, uid = item.get('type'), identifier(item.get('id'))
    require(kind in ('movie', 'series'))
    season, episode = item.get('season'), item.get('episode')
    if season is None and episode is None:
        return media_key(db, kind, uid, create=create)
    require(kind == 'series')
    return media_key(db, kind, uid, integer(season, 10**6), integer(episode, 10**6), create=create)


def media_wire(row):
    result = {'type': row['type'], 'id': row['external_id']}
    if row['season'] >= 0:
        result.update(season=row['season'], episode=row['episode'])
    return result


def note_date(db, profile, media, field, value, at, origin):
    if not at or not (
        field == 'watched' and value is True or field == 'progress' and value and value['positionMs'] > 0
    ):
        return
    db.execute(
        """INSERT INTO observed_date VALUES (?,?,?,?,?) ON CONFLICT(profile,media,at) DO UPDATE SET
                  completed=MAX(completed,excluded.completed),
                  origin=CASE WHEN excluded.origin='manual' OR origin='export' THEN excluded.origin ELSE origin END
                  WHERE excluded.completed>completed OR (origin<>excluded.origin AND (origin='export' OR excluded.origin='manual'))""",
        (profile, media, at, origin, field == 'watched'),
    )


def update_state(
    db, profile, media, field, value, at, origin, event_id=None, replace_export=False, measured=False
):
    """Apply one observation. Source time remains intact when a cloud change stream replays."""
    args = (profile, media, field)
    previous = db.execute(
        'SELECT * FROM current_state WHERE profile=? AND media=? AND field=?', args
    ).fetchone()
    if event_id is not None:
        prior_event = db.execute(
            'SELECT event_id FROM cloud_cursor WHERE profile=? AND media=? AND field=?', args
        ).fetchone()
        if prior_event and prior_event[0] >= event_id:
            return False
        db.execute('INSERT OR REPLACE INTO cloud_cursor VALUES (?,?,?,?)', (*args, event_id))
    payload = encoded(value)
    if origin == 'cloud':
        db.execute('INSERT OR REPLACE INTO cloud_observed VALUES (?,?,?,?,?)', (*args, payload, at))
    if previous:
        # A newer event in the ordered cloud stream may carry a historical watched_at.
        ordered = (
            event_id is not None
            and previous['origin'] in ('cloud', 'export')
            or replace_export
            and previous['origin'] == 'export'
        )
        if not ordered and at < previous['at']:
            return False
        if at == previous['at']:
            if payload == previous['value']:
                return False
            if not ordered:
                # A delete wins equal-time collisions, explicit local corrections precede snapshots.
                rank = {'export': 0, 'cloud': 1, 'tv': 2, 'manual': 3}

                def priority(source, text):
                    return (text in ('false', 'null'), rank[source], text)

                if priority(origin, payload) <= priority(previous['origin'], previous['value']):
                    return False
    if not measured and origin != 'export':
        note_date(db, profile, media, field, value, at, origin)
    revision = db.execute(
        'INSERT INTO state_event(profile,media,field,at,origin,value) VALUES (?,?,?,?,?,?)',
        (*args, at, origin, payload),
    ).lastrowid
    db.execute(
        'INSERT OR REPLACE INTO current_state(profile,media,field,value,at,origin,revision) VALUES (?,?,?,?,?,?,?)',
        (*args, payload, at, origin, revision),
    )
    if previous and field == 'progress' and previous['origin'] == 'tv':
        # The session retains measured totals and merged ranges. A consumer reads the
        # newest progress revision even if it missed several checkpoints during playback.
        db.execute('DELETE FROM state_event WHERE revision=?', (previous['revision'],))
    return True


def change(db, profile, item):
    require(isinstance(item, dict) and set(item) <= {'media', 'field', 'at', 'origin', 'value', 'cloudEventId'})
    media, field, value = media_id(db, item.get('media')), item.get('field'), item['value']
    at, origin = integer(item['at']), item.get('origin')
    require(origin in ('cloud', 'manual', 'tv'))
    event_id = item.get('cloudEventId')
    if event_id is not None:
        require(origin == 'cloud' and integer(event_id) > 0)
    if field in ('watched', 'hidden'):
        require(type(value) is bool or value is None)
        value = bool(value)
    else:
        require(field == 'progress')
        if value is not None:
            require(isinstance(value, dict) and set(value) <= {'positionMs', 'durationMs', 'videoId'})
            integer(value['positionMs'])
            integer(value['durationMs'])
            if value.get('videoId') is not None:
                identifier(value['videoId'])
    return update_state(db, profile, media, field, value, at, origin, event_id)


def put_source(db, profile, media, item, source, session=None):
    require(
        isinstance(source, dict)
        and set(source)
        <= {'torrentId', 'fileId', 'offerId', 'label', 'seasonPack', 'explicit', 'at', 'sessionId', 'migrate'}
    )
    identifier(source['torrentId'], 256)
    identifier(source['fileId'], 256)
    if source.get('offerId') is not None:
        identifier(source['offerId'], 256)
    label = plain(source['label'], 160)
    require('://' not in label and not label.startswith('magnet:'))
    require(type(source['seasonPack']) is bool and type(source['explicit']) is bool)
    at = integer(source['at'])
    if source.get('sessionId') is not None:
        require(session is None or session == source['sessionId'])
        session = source['sessionId']
    migrate = source.get('migrate', False)
    require(type(migrate) is bool and (not migrate or source['explicit']))
    source = {k: v for k, v in source.items() if k not in ('sessionId', 'migrate')}
    if session is not None:
        require(isinstance(session, str) and UUID.fullmatch(session))
        bound = db.execute(
            """SELECT v.media FROM playback p JOIN viewing v ON p.profile=v.profile AND p.viewing_id=v.id
                              WHERE p.profile=? AND p.id=?""",
            (profile, session),
        ).fetchone()
        require(not bound or bound[0] == media)
        require(
            not db.execute(
                'SELECT 1 FROM session_source WHERE profile=? AND session_id=? AND media<>?',
                (profile, session, media),
            ).fetchone()
        )
        db.execute(
            'INSERT OR IGNORE INTO session_source VALUES (?,?,?,?,?)',
            (profile, session, at, media, encoded(source)),
        )
    roles = ['played']
    has_chosen = migrate and db.execute(
        "SELECT 1 FROM source_choice WHERE profile=? AND media=? AND role='chosen'", (profile, media)
    ).fetchone()
    if source['explicit'] and not has_chosen:
        roles.append('chosen')
    payload = encoded(source)
    db.executemany(
        """INSERT INTO source_choice VALUES (?,?,?,?,?) ON CONFLICT(profile,media,role)
           DO UPDATE SET at=excluded.at,source=excluded.source WHERE excluded.at>source_choice.at""",
        ((profile, media, role, at, payload) for role in roles),
    )
    if source['seasonPack'] and item.get('season') is not None and not has_chosen:
        season = media_key(db, item['type'], item['id'], item['season'], -1)
        # Keep the first confirmed automatic pack until the user expressly chooses another.
        # Delayed automatic seeds compete by earliest start, explicit choices by latest start.
        db.execute("""INSERT INTO source_choice VALUES (?,?,'seasonPack',?,?) ON CONFLICT(profile,media,role)
                   DO UPDATE SET at=excluded.at,source=excluded.source WHERE NOT ? AND CASE
                   WHEN json_extract(source_choice.source,'$.explicit') THEN ? AND excluded.at>source_choice.at
                   ELSE ? OR excluded.at<source_choice.at END""",
                   (profile,season,at,payload,migrate,source['explicit'],source['explicit']))



def merged_ranges(ranges):
    merged = []
    for start, end in sorted(ranges):
        if merged and start <= merged[-1][1]:
            merged[-1][1] = max(merged[-1][1], end)
        else:
            merged.append([start, end])
    return merged


def checkpoint(db, profile, media, payload):
    fields = (
        'sessionId',
        'viewingId',
        'deviceId',
        'sequence',
        'startedAt',
        'updatedAt',
        'activeMs',
        'positionMs',
        'durationMs',
        'ranges',
        'ended',
        'completed',
    )
    require(isinstance(payload, dict) and set(payload) == set(fields))
    session, viewing, device = (payload[k] for k in fields[:3])
    require(all(isinstance(uid, str) and UUID.fullmatch(uid) for uid in (session, viewing, device)))
    seq, start, end, active, pos, duration = (integer(payload[k]) for k in fields[3:9])
    require(seq > 0 and end >= start)
    # activeMs uses a monotonic clock. Wall-clock corrections can change elapsed UTC time.
    ended, completed = payload['ended'], payload['completed']
    require(type(ended) is bool and type(completed) is bool)
    ranges = payload['ranges']
    require(isinstance(ranges, list) and len(ranges) <= 4096)
    for pair in ranges:
        require(
            isinstance(pair, list)
            and len(pair) == 2
            and integer(pair[0]) < integer(pair[1])
            and (not duration or pair[1] <= duration)
        )
    prior = db.execute('SELECT * FROM playback WHERE profile=? AND id=?', (profile, session)).fetchone()
    if prior:
        require((prior['viewing_id'], prior['device_id'], prior['started_at']) == (viewing, device, start))
    db.execute(
        'INSERT INTO viewing VALUES (?,?,?,?) ON CONFLICT(profile,id) DO UPDATE SET started=MIN(started,excluded.started) WHERE started>excluded.started',
        (profile, viewing, media, start),
    )
    require(
        db.execute('SELECT media FROM viewing WHERE profile=? AND id=?', (profile, viewing)).fetchone()[0]
        == media
    )
    require(
        not db.execute(
            'SELECT 1 FROM session_source WHERE profile=? AND session_id=? AND media<>?',
            (profile, session, media),
        ).fetchone()
    )
    if prior and seq <= prior['sequence']:
        return prior['sequence']
    if prior:
        require(not prior['ended'] and active >= prior['active_ms'])
    db.execute(
        """INSERT INTO playback VALUES (?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(profile,id) DO UPDATE SET
                  sequence=excluded.sequence, updated_at=excluded.updated_at, active_ms=excluded.active_ms,
                  position_ms=excluded.position_ms, duration_ms=excluded.duration_ms, ended=excluded.ended,
                  completed=MAX(playback.completed,excluded.completed)""",
        (profile, session, viewing, device, seq, start, end, active, pos, duration, ended, completed),
    )
    old = db.execute(
        'SELECT start_ms,end_ms FROM played_range WHERE profile=? AND session_id=?', (profile, session)
    ).fetchall()
    united = merged_ranges([*map(tuple, old), *map(tuple, ranges)])
    if {tuple(r) for r in united} != {tuple(r) for r in old}:
        db.execute('DELETE FROM played_range WHERE profile=? AND session_id=?', (profile, session))
        db.executemany(
            'INSERT INTO played_range VALUES (?,?,?,?)', ((profile, session, a, b) for a, b in united)
        )
    update_state(
        db, profile, media, 'progress', {'positionMs': pos, 'durationMs': duration}, end, 'tv', measured=True
    )
    if completed:
        update_state(db, profile, media, 'watched', True, end, 'tv', measured=True)
    return seq


def media_state(db, profile, media, item):
    result = dict(
        chosen=None, played=None, seasonPack=None, watched=False, progress=None, resumableViewingId=None
    )
    keys = [media]
    if item.get('season') is not None:
        keys.append(media_key(db, item['type'], item['id'], item['season'], -1, create=False))
    for row in db.execute(
        'SELECT role,source FROM source_choice WHERE profile=? AND media IN (?,?)', (profile, media, keys[-1])
    ):
        result[row['role']] = json.loads(row['source'])
    for row in db.execute('SELECT * FROM current_state WHERE profile=? AND media=?', (profile, media)):
        value = json.loads(row['value'])
        if row['field'] == 'progress' and value is not None:
            value['at'] = row['at']
        result[row['field']] = value
    latest = db.execute(
        """SELECT v.id, MAX(p.completed) completed, MAX(p.updated_at) last_at FROM viewing v
                           JOIN playback p ON p.profile=v.profile AND p.viewing_id=v.id WHERE v.profile=? AND v.media=?
                           GROUP BY v.id ORDER BY last_at DESC,v.id DESC LIMIT 1""",
        (profile, media),
    ).fetchone()
    if latest and not latest['completed']:
        result['resumableViewingId'] = latest['id']
    return result


def private_values(db, profile):
    row = db.execute('SELECT at,queries FROM recent_search WHERE profile=?', (profile,)).fetchone()
    hidden = db.execute(
        """SELECT m.*,s.at,s.value FROM current_state s JOIN media m ON m.id=s.media
                           WHERE profile=? AND field='hidden' ORDER BY m.id""",
        (profile,),
    )
    return {
        'recentSearches': {'at': row['at'], 'queries': json.loads(row['queries'])} if row else None,
        'hidden': [{'media': media_wire(r), 'at': r['at'], 'value': json.loads(r['value'])} for r in hidden],
    }


def read_state(db, profile, query):
    require(isinstance(query, dict) and set(query) <= {'after', 'limit'})
    after = integer(query.get('after', 0))
    limit = integer(query.get('limit', 200), 500)
    require(limit > 0)
    rows = db.execute(
        """SELECT s.*,m.type,m.external_id,m.season,m.episode FROM current_state s JOIN media m ON m.id=s.media
                         WHERE profile=? AND revision>? ORDER BY revision LIMIT ?""",
        (profile, after, limit + 1),
    ).fetchall()
    return {
        'changes': [
            {
                'media': media_wire(r),
                'field': r['field'],
                'at': r['at'],
                'origin': r['origin'],
                'value': json.loads(r['value']),
                'revision': r['revision'],
            }
            for r in rows[:limit]
        ],
        'cursor': rows[min(len(rows), limit) - 1]['revision'] if rows else after,
        'hasMore': len(rows) > limit,
    }


def read_history(db, profile, media, query):
    require(isinstance(query, dict) and set(query) <= {'limit', 'before'})
    limit = integer(query.get('limit', 20), 100)
    require(limit > 0)
    stamp, tie = 2**63 - 1, '~'
    if query.get('before') is not None:
        cursor = query['before']
        require(isinstance(cursor, str) and len(cursor) <= 64)
        raw, separator, tie = cursor.partition('.')
        require(separator and raw.isascii() and raw.isdecimal() and (not tie or UUID.fullmatch(tie)))
        stamp = integer(int(raw))
    # Both sides seek by media and UTC time. Read range details only for the returned page.
    rows = db.execute(
        """SELECT started,id,'measured' origin,0 completed FROM viewing
                         WHERE profile=? AND media=? AND (started,id)<(?,?)
                         UNION ALL
                         SELECT o.at,'' id,o.origin,o.completed FROM observed_date o WHERE o.profile=?
                         AND o.media=? AND (o.at,'')<(?,?) AND (o.origin='manual' OR NOT EXISTS (
                           SELECT 1 FROM viewing v JOIN playback p ON p.profile=v.profile AND p.viewing_id=v.id
                           WHERE v.profile=o.profile AND v.media=o.media AND v.started<=o.at
                           AND o.at BETWEEN p.started_at AND p.updated_at))
                         ORDER BY 1 DESC,2 DESC LIMIT ?""",
        (profile, media, stamp, tie, profile, media, stamp, tie, limit + 1),
    ).fetchall()
    page = rows[:limit]
    measured = [r['id'] for r in page if r['id']]
    totals = {
        r['viewing_id']: r
        for r in db.execute(
            """SELECT viewing_id,max(updated_at) last,sum(active_ms) active,
                   max(completed) completed FROM playback WHERE profile=? AND viewing_id IN (SELECT value FROM json_each(?))
                   GROUP BY viewing_id""",
            (profile, encoded(measured)),
        )
    }
    ranges = {}
    for r in db.execute(
        """SELECT p.viewing_id,r.start_ms,r.end_ms FROM playback p JOIN played_range r
                    ON r.profile=p.profile AND r.session_id=p.id WHERE p.profile=?
                    AND p.viewing_id IN (SELECT value FROM json_each(?))""",
        (profile, encoded(measured)),
    ):
        ranges.setdefault(r['viewing_id'], []).append((r['start_ms'], r['end_ms']))
    entries = []
    for row in page:
        uid, start = row['id'], row['started']
        entry = {
            'viewingId': uid or None,
            'startedAt': start,
            'updatedAt': start,
            'origin': row['origin'],
            'activeMs': None,
            'uniqueMs': None,
            'completed': bool(row['completed']),
        }
        if uid:
            total = totals[uid]
            unique = sum(b - a for a, b in merged_ranges(ranges.get(uid, [])))
            entry.update(
                updatedAt=total['last'],
                activeMs=total['active'],
                uniqueMs=unique,
                completed=bool(total['completed']),
            )
        entries.append(entry)
    next_cursor = f'{page[-1]["started"]}.{page[-1]["id"]}' if len(rows) > limit else None
    return {'history': entries, 'nextHistoryCursor': next_cursor}


def exchange(root, profile, request):
    require(isinstance(request, dict) and type(request.get('profile')) is int and request['profile'] == profile)
    require(
        set(request)
        <= {
            'profile',
            'media',
            'changes',
            'recentSearches',
            'source',
            'playback',
            'privateValues',
            'readState',
            'readHistory',
        }
    )
    result = {'profile': profile}
    writes = {'changes', 'recentSearches', 'source', 'playback'}.intersection(request)
    with transaction(root, profile, read_only=not writes) as db:
        if 'changes' in request:
            changes = request['changes']
            require(isinstance(changes, list) and len(changes) <= 500)
            result['applied'] = sum(change(db, profile, row) for row in changes)
        if 'recentSearches' in request:
            search = request['recentSearches']
            require(isinstance(search, dict) and set(search) == {'at', 'queries'})
            at = integer(search['at'])
            queries = search['queries']
            require(isinstance(queries, list) and len(queries) <= 50)
            for query in queries:
                plain(query, 256)
            db.execute(
                """INSERT INTO recent_search VALUES (?,?,?) ON CONFLICT(profile) DO UPDATE SET
                          at=excluded.at,queries=excluded.queries WHERE excluded.at>recent_search.at""",
                (profile, at, encoded(queries)),
            )
        require('media' in request or not {'source', 'playback', 'readHistory'}.intersection(request))
        if 'playback' in request:
            require(isinstance(request['playback'], dict))
        if 'media' in request:
            item = request['media']
            media = media_id(db, item, create=bool({'source', 'playback'}.intersection(request)))
            if 'source' in request:
                put_source(
                    db,
                    profile,
                    media,
                    item,
                    request['source'],
                    (request.get('playback') or {}).get('sessionId'),
                )
            if 'playback' in request:
                result['acknowledgedSequence'] = checkpoint(db, profile, media, request['playback'])
            result.update(media_state(db, profile, media, item))
            if 'readHistory' in request:
                result.update(read_history(db, profile, media, request['readHistory']))
        if 'privateValues' in request:
            require(request['privateValues'] is True)
            result.update(private_values(db, profile))
        if 'readState' in request:
            result.update(read_state(db, profile, request['readState']))
    return result


def response(root, profile, body):
    try:
        return 200, exchange(root, profile, body)
    except (InvalidState, KeyError, TypeError):
        return 400, {'error': 'invalid_profile_state'}
    except (sqlite3.Error, OSError):
        return 503, {'error': 'profile_unavailable'}
