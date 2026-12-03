"""Private profile storage. The disposable public media catalog has no references into this file."""

from contextlib import contextmanager
import json
import os
from pathlib import Path
import re
import sqlite3

DB_NAME = 'profiles.sqlite3'


def encoded(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':'), allow_nan=False)


# Every version is applied in the same writer transaction as the user_version change.
MIGRATIONS = [
    [
        'CREATE TABLE profile (id INTEGER PRIMARY KEY CHECK(id BETWEEN 1 AND 6))',
        """CREATE TABLE library (profile INTEGER PRIMARY KEY REFERENCES profile, revision TEXT NOT NULL,
                                 legacy_export TEXT)""",
        """CREATE TABLE library_list (profile INTEGER REFERENCES library, key TEXT, name TEXT, ordinal INTEGER,
                                      PRIMARY KEY(profile,key))""",
        """CREATE TABLE library_item (profile INTEGER REFERENCES library, ordinal INTEGER, item TEXT NOT NULL,
                                      flags TEXT NOT NULL, PRIMARY KEY(profile,ordinal))""",
        """CREATE TABLE membership (profile INTEGER, ordinal INTEGER, list_key TEXT, added_at INTEGER,
                                    removed INTEGER, PRIMARY KEY(profile,ordinal,list_key),
                                    FOREIGN KEY(profile,ordinal) REFERENCES library_item ON DELETE CASCADE)""",
        """CREATE TABLE retired_list (profile INTEGER REFERENCES library, key TEXT, ordinal INTEGER,
                                      PRIMARY KEY(profile,key))""",
        """CREATE TABLE library_ack (profile INTEGER REFERENCES library, id TEXT, ordinal INTEGER,
                                     PRIMARY KEY(profile,id))""",
        """CREATE TABLE media (id INTEGER PRIMARY KEY, type TEXT NOT NULL, external_id TEXT NOT NULL,
                               season INTEGER NOT NULL, episode INTEGER NOT NULL,
                               UNIQUE(type,external_id,season,episode))""",
        """CREATE TABLE generation (profile INTEGER REFERENCES profile, stamp TEXT, digest TEXT NOT NULL,
                                    captured TEXT NOT NULL, PRIMARY KEY(profile,stamp))""",
        """CREATE TABLE export_observation (profile INTEGER, stamp TEXT, field TEXT, media INTEGER REFERENCES media,
                                            payload TEXT NOT NULL, PRIMARY KEY(profile,stamp,field,media),
                                            FOREIGN KEY(profile,stamp) REFERENCES generation)""",
        'CREATE INDEX observation_media ON export_observation(profile,field,media,stamp)',
        """CREATE TABLE export_head (profile INTEGER REFERENCES profile, field TEXT, media INTEGER REFERENCES media,
                                     payload TEXT NOT NULL, PRIMARY KEY(profile,field,media))""",
        """CREATE TABLE current_state (profile INTEGER REFERENCES profile, media INTEGER REFERENCES media, field TEXT,
                                       value TEXT NOT NULL, at INTEGER NOT NULL, origin TEXT NOT NULL,
                                       PRIMARY KEY(profile,media,field))""",
        """CREATE VIEW recommendation_state AS SELECT s.profile,m.type,m.external_id,m.season,m.episode,s.field,s.at,s.value
             FROM current_state s JOIN media m ON m.id=s.media WHERE s.value NOT IN ('null','false')""",
    ],
    [
        """CREATE TABLE source_choice (profile INTEGER REFERENCES profile, media INTEGER REFERENCES media, role TEXT,
                                       at INTEGER NOT NULL, source TEXT NOT NULL, PRIMARY KEY(profile,media,role))""",
        """CREATE TABLE viewing (profile INTEGER REFERENCES profile, id TEXT, media INTEGER REFERENCES media,
                                 PRIMARY KEY(profile,id))""",
        """CREATE TABLE playback (profile INTEGER, id TEXT, viewing_id TEXT NOT NULL, device_id TEXT NOT NULL,
                                  sequence INTEGER NOT NULL, started_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,
                                  active_ms INTEGER NOT NULL, position_ms INTEGER NOT NULL, duration_ms INTEGER NOT NULL,
                                  ended INTEGER NOT NULL, completed INTEGER NOT NULL, PRIMARY KEY(profile,id),
                                  FOREIGN KEY(profile,viewing_id) REFERENCES viewing)""",
        """CREATE TABLE played_range (profile INTEGER, session_id TEXT, start_ms INTEGER, end_ms INTEGER NOT NULL,
                                      PRIMARY KEY(profile,session_id,start_ms),
                                      FOREIGN KEY(profile,session_id) REFERENCES playback)""",
        """CREATE TABLE recent_search (profile INTEGER PRIMARY KEY REFERENCES profile, at INTEGER NOT NULL,
                                       queries TEXT NOT NULL)""",
    ],
    [
        """CREATE TABLE state_event (revision INTEGER PRIMARY KEY AUTOINCREMENT, profile INTEGER REFERENCES profile,
                                     media INTEGER REFERENCES media, field TEXT NOT NULL, at INTEGER NOT NULL,
                                     origin TEXT NOT NULL, value TEXT NOT NULL)""",
        'CREATE TABLE title_alias (type TEXT, external_id TEXT, canonical TEXT NOT NULL, PRIMARY KEY(type,external_id))',
        'CREATE INDEX state_event_profile ON state_event(profile,revision)',
        """CREATE TABLE session_source (profile INTEGER REFERENCES profile, session_id TEXT, at INTEGER,
                                        media INTEGER REFERENCES media, source TEXT NOT NULL,
                                        PRIMARY KEY(profile,session_id,at))""",
        """CREATE TABLE cloud_observed (profile INTEGER REFERENCES profile, media INTEGER REFERENCES media,
                                        field TEXT, value TEXT NOT NULL, at INTEGER NOT NULL,
                                        PRIMARY KEY(profile,media,field))""",
        """CREATE TABLE session_history (profile INTEGER PRIMARY KEY REFERENCES profile, session TEXT,
                                         live_watched TEXT NOT NULL, client_snapshot TEXT NOT NULL)""",
        'ALTER TABLE current_state ADD COLUMN revision INTEGER REFERENCES state_event',
        """INSERT INTO state_event(profile,media,field,at,origin,value)
           SELECT profile,media,field,at,origin,value FROM current_state ORDER BY profile,media,field""",
        """UPDATE current_state SET revision=(SELECT e.revision FROM state_event e WHERE e.profile=current_state.profile
            AND e.media=current_state.media AND e.field=current_state.field)""",
        """INSERT INTO cloud_observed SELECT profile,media,field,value,at FROM current_state WHERE origin IN ('cloud','export')""",
        """CREATE TABLE cloud_cursor (profile INTEGER REFERENCES profile, media INTEGER REFERENCES media,
                                      field TEXT, event_id INTEGER NOT NULL, PRIMARY KEY(profile,media,field))""",
    ],
    [
        'ALTER TABLE viewing ADD COLUMN started INTEGER',
        """UPDATE viewing SET started=(SELECT MIN(started_at) FROM playback p
                                        WHERE p.profile=viewing.profile AND p.viewing_id=viewing.id)""",
        'CREATE INDEX viewing_history ON viewing(profile,media,started DESC,id DESC)',
        'CREATE INDEX viewing_sessions ON playback(profile,viewing_id,started_at,updated_at)',
        """CREATE TABLE observed_date (profile INTEGER REFERENCES profile, media INTEGER REFERENCES media,
                                       at INTEGER, origin TEXT NOT NULL, completed INTEGER NOT NULL,
                                       PRIMARY KEY(profile,media,at))""",
        """INSERT OR REPLACE INTO observed_date(profile, media, at, origin, completed)
           SELECT profile,media,at,origin,field='watched' FROM state_event
           WHERE at>0 AND ((field='watched' AND value='true') OR (field='progress' AND json_extract(value,'$.positionMs')>0))
           ORDER BY field,revision""",
    ],
    [
        """CREATE TABLE segment_override (
            media INTEGER NOT NULL REFERENCES media(id),
            segment TEXT NOT NULL CHECK(segment IN ('intro','recap','credits')),
            duration_ms INTEGER NOT NULL,
            start_ms INTEGER NOT NULL,
            end_ms INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            api_state TEXT NOT NULL,
            api_submission_id TEXT,
            api_started_at INTEGER,
            api_duration_ms INTEGER,
            api_start_ms INTEGER,
            api_end_ms INTEGER,
            PRIMARY KEY(media,segment)
        )""",
    ],
]


def ensure_schema(db):
    version = db.execute('PRAGMA user_version').fetchone()[0]
    if version > len(MIGRATIONS):
        raise sqlite3.DatabaseError('profile schema newer than application')
    for index in range(version, len(MIGRATIONS)):
        for statement in MIGRATIONS[index]:
            db.execute(statement)
        db.execute(f'PRAGMA user_version = {index + 1}')


def database_path(root):
    return root / 'data' / DB_NAME


@contextmanager
def transaction(root, profile=None, *, read_only=False):
    path = database_path(root)
    path.parent.mkdir(parents=True, mode=0o700, exist_ok=True)
    fd = os.open(path, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    os.close(fd)
    db = sqlite3.connect(path, timeout=15, isolation_level=None)
    db.row_factory = sqlite3.Row
    try:
        db.execute('PRAGMA foreign_keys = ON')
        if read_only and db.execute('PRAGMA user_version').fetchone()[0] != len(MIGRATIONS):
            db.execute('BEGIN IMMEDIATE')
            ensure_schema(db)
            db.commit()
        if read_only:
            db.execute('PRAGMA query_only = ON')
            db.execute('BEGIN')
        else:
            db.execute('BEGIN IMMEDIATE')
            ensure_schema(db)
            if profile is not None:
                db.execute('INSERT OR IGNORE INTO profile VALUES (?)', (profile,))
        yield db
        db.commit()
    finally:
        db.close()  # Rolls back an interrupted migration or request.


def canonical_title(db, kind, uid, *, remember):
    """Reuse a verified public mapping; keep it when the public catalog/cache is rebuilt."""
    alias = db.execute(
        'SELECT canonical FROM title_alias WHERE type=? AND external_id=?', (kind, uid)
    ).fetchone()
    if alias:
        return alias[0]
    if not re.fullmatch(r'tmdb:[0-9]{1,12}', uid):
        return uid
    from discovery import cached_discover_id

    database = Path(db.execute('PRAGMA database_list').fetchone()[2])
    imdb = cached_discover_id(database.parent.parent, kind, uid)
    if not imdb:
        return uid
    # Keep an already-issued private key when learning a new alias. Two existing
    # independent histories are preserved if the mapping arrived after both were used.
    existing = {
        r[0]
        for r in db.execute(
            'SELECT DISTINCT external_id FROM media WHERE type=? AND external_id IN (?,?)', (kind, uid, imdb)
        )
    }
    prior = db.execute(
        'SELECT canonical FROM title_alias WHERE type=? AND external_id=?', (kind, imdb)
    ).fetchone()
    if len(existing) > 1 or prior and uid in existing and prior[0] != uid:
        return uid
    canonical = prior[0] if prior else uid if uid in existing else imdb
    if remember:
        db.executemany(
            'INSERT OR IGNORE INTO title_alias VALUES (?,?,?)',
            ((kind, alias, canonical) for alias in (uid, imdb)),
        )
    return canonical


def media_key(db, kind, uid, season=-1, episode=-1, *, create=True):
    args = (kind, canonical_title(db, kind, uid, remember=create), season, episode)
    if create:
        db.execute('INSERT OR IGNORE INTO media(type,external_id,season,episode) VALUES (?,?,?,?)', args)
    row = db.execute(
        'SELECT id FROM media WHERE type=? AND external_id=? AND season=? AND episode=?', args
    ).fetchone()
    return row[0] if row else None


def load_library(db, profile):
    header = db.execute('SELECT * FROM library WHERE profile=?', (profile,)).fetchone()
    if not header:
        return None
    state = dict(format='native-library-v1', profile=profile, revision=header['revision'], rows=[])
    if header['legacy_export'] is not None:
        state['legacyExport'] = header['legacy_export']
    state['playlists'] = [
        dict(row)
        for row in db.execute('SELECT key,name FROM library_list WHERE profile=? ORDER BY ordinal', (profile,))
    ]
    state['retired'] = [
        r[0] for r in db.execute('SELECT key FROM retired_list WHERE profile=? ORDER BY ordinal', (profile,))
    ]
    state['applied'] = [
        r[0] for r in db.execute('SELECT id FROM library_ack WHERE profile=? ORDER BY ordinal', (profile,))
    ]
    for row in db.execute('SELECT item, flags FROM library_item WHERE profile=? ORDER BY ordinal', (profile,)):
        state['rows'].append(
            dict(item=json.loads(row['item']), members={}, removed=[], **json.loads(row['flags']))
        )
    for row in db.execute('SELECT * FROM membership WHERE profile=? ORDER BY ordinal,removed', (profile,)):
        item = state['rows'][row['ordinal']]
        if row['added_at'] is not None:
            item['members'][row['list_key']] = row['added_at']
        if row['removed'] is not None:
            item['removed'].append(row['list_key'])
    return state


def save_library(db, profile, state):
    db.execute(
        """INSERT INTO library VALUES (?,?,?) ON CONFLICT(profile)
                  DO UPDATE SET revision=excluded.revision,legacy_export=excluded.legacy_export""",
        (profile, state['revision'], state.get('legacyExport')),
    )
    for table in ('library_list', 'retired_list', 'library_item'):
        db.execute('DELETE FROM ' + table + ' WHERE profile=?', (profile,))
    db.executemany(
        'INSERT INTO library_list VALUES (?,?,?,?)',
        ((profile, row['key'], row['name'], n) for n, row in enumerate(state['playlists'])),
    )
    db.executemany(
        'INSERT INTO retired_list VALUES (?,?,?)', ((profile, key, n) for n, key in enumerate(state['retired']))
    )
    count = db.execute('SELECT COUNT(*) FROM library_ack WHERE profile=?', (profile,)).fetchone()[0]
    db.executemany(
        'INSERT INTO library_ack VALUES (?,?,?)',
        ((profile, uid, n) for n, uid in enumerate(state['applied'][count:], count)),
    )
    for n, row in enumerate(state['rows']):
        flags = {k: v for k, v in row.items() if k not in ('item', 'members', 'removed')}
        db.execute(
            'INSERT INTO library_item VALUES (?,?,?,?)', (profile, n, encoded(row['item']), encoded(flags))
        )
        removed = {key: i for i, key in enumerate(row['removed'])}
        db.executemany(
            'INSERT INTO membership VALUES (?,?,?,?,?)',
            (
                (profile, n, key, row['members'].get(key), removed.get(key))
                for key in row['members'].keys() | removed.keys()
            ),
        )
