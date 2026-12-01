#!/usr/bin/env python3
"""Offline migration checks, online backup and isolated restore for Discovery profiles."""

import argparse
from contextlib import closing
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import sqlite3
import tempfile

from discovery import DiscoveryError, ROOT, HISTORY, atomic_json
from native_library import exchange
from profile_history import (
    checked_generation,
    millis,
    recommendation_document,
    session_observations,
    STAMP,
    synchronize,
)
from profile_store import database_path, encoded, load_library, media_key, MIGRATIONS, transaction


def migrate(root, history):
    exported = synchronize(root, history)
    profiles = set(exported)
    published = root / 'data/catalogs.json'
    if published.exists():
        catalogs = json.loads(published.read_text()).get('profiles', {})
        for profile in exported:
            previous = catalogs.get(str(profile), {})
            if previous:
                session_observations(root, profile, recommendation_document(root, profile), previous, None)
    legacy = root / 'data/native-library'
    for profile in range(1, 7):
        if (legacy / f'profile-{profile}.json').exists():
            profiles.add(profile)
    for profile in sorted(profiles):
        exchange(root, profile, {'profile': profile, 'includeSnapshot': False, 'operations': []}, history)
    with transaction(root) as db:
        integrity(db)
        return {
            'profiles': len(profiles),
            'generations': db.execute('SELECT COUNT(DISTINCT stamp) FROM generation').fetchone()[0],
            'playlists': db.execute('SELECT COUNT(*) FROM library_list').fetchone()[0],
            'current_fields': db.execute('SELECT COUNT(*) FROM current_state').fetchone()[0],
        }


def compare_cutover(root, history):
    """Compare every native field and the current exported watch/position state before admitting clients."""
    pointer = json.loads((history / 'manifest.json').read_text())
    stamp = pointer['generation']
    if not isinstance(stamp, str) or not STAMP.fullmatch(stamp):
        raise DiscoveryError('HISTORY_GENERATION_INVALID')
    docs = checked_generation(history / 'generations' / stamp, pointer)
    checked = 0
    with transaction(root, read_only=True) as db:
        integrity(db)
        for profile in range(1, 7):
            legacy = root / 'data/native-library' / f'profile-{profile}.json'
            if legacy.exists():
                source = json.loads(legacy.read_text())
                current = load_library(db, profile)
                if current is None:
                    raise DiscoveryError('NATIVE_CUTOVER_MISMATCH')
                if 'legacyExport' not in source and current.get('legacyExport') == 'native-cutover':
                    del current['legacyExport']
                if current != source:
                    raise DiscoveryError('NATIVE_CUTOVER_MISMATCH')
            if profile not in docs:
                continue
            digest, doc = docs[profile]
            generation = db.execute(
                'SELECT digest FROM generation WHERE profile=? AND stamp=?', (profile, stamp)
            ).fetchone()
            if not generation or generation[0] != digest:
                raise DiscoveryError('CLOUD_CUTOVER_GENERATION_MISMATCH')
            expected = {}
            for field in ('watched', 'progress'):
                for row in doc[field]:
                    kind = 'series' if row['content_type'] in ('tv', 'anime') else row['content_type']
                    season, episode = (
                        int(row[k]) if row.get(k) is not None else -1 for k in ('season', 'episode')
                    )
                    key = media_key(db, kind, row['content_id'], season, episode, create=False), field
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
                    if key not in expected or at >= expected[key][0]:
                        expected[key] = (at, encoded(value))
            actual = {
                (r['media'], r['field']): (r['at'], r['value'])
                for r in db.execute(
                    """SELECT media,field,at,value FROM current_state WHERE profile=? AND field IN ('watched','progress')
                          AND value NOT IN ('false','null')""",
                    (profile,),
                )
            }
            if expected != actual:
                raise DiscoveryError('CLOUD_CUTOVER_STATE_MISMATCH')
            checked += len(actual)
    return {'profiles': len(docs), 'verified_current_fields': checked}


def integrity(db, *, allow_previous=False):
    if [r[0] for r in db.execute('PRAGMA integrity_check')] != ['ok']:
        raise DiscoveryError('PROFILE_INTEGRITY_FAILED')
    if db.execute('PRAGMA foreign_key_check').fetchone():
        raise DiscoveryError('PROFILE_FOREIGN_KEY_FAILED')
    version = db.execute('PRAGMA user_version').fetchone()[0]
    minimum = 1 if allow_previous else len(MIGRATIONS)
    if not minimum <= version <= len(MIGRATIONS):
        raise DiscoveryError('PROFILE_SCHEMA_UNSUPPORTED')


def read_only(path):
    return sqlite3.connect(path.resolve(strict=True).as_uri() + '?mode=ro', uri=True, timeout=15)


def backup_date(db, max_age_hours):
    row = db.execute('SELECT created FROM profile_backup WHERE id=1').fetchone()
    if not row:
        raise DiscoveryError('PROFILE_BACKUP_UNDATED')
    stamp = datetime.fromisoformat(row[0])
    age_hours = (datetime.now(timezone.utc) - stamp).total_seconds() / 3600
    if max_age_hours is not None and not -1 / 6 <= age_hours <= max_age_hours:
        raise DiscoveryError('PROFILE_BACKUP_STALE_OR_FUTURE')
    return stamp.isoformat()


def verify(path, max_age_hours=None):
    with closing(read_only(path)) as db:
        integrity(db, allow_previous=True)
        return {
            'created': backup_date(db, max_age_hours),
            'profiles': db.execute('SELECT COUNT(*) FROM profile').fetchone()[0],
        }


def sync_dir(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def copy_database(source, destination, restore=False):
    if (
        source.resolve() == destination.resolve()
        or destination.exists()
        and os.path.samefile(source, destination)
    ):
        raise DiscoveryError('PROFILE_BACKUP_DESTINATION_IS_SOURCE')
    if restore and destination.exists():
        raise DiscoveryError('PROFILE_RESTORE_DESTINATION_EXISTS')
    destination.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    fd, name = tempfile.mkstemp(prefix='.profile-', dir=destination.parent)
    os.close(fd)
    temporary = Path(name)
    try:
        with closing(read_only(source)) as src, closing(sqlite3.connect(temporary)) as dst:
            if restore:
                integrity(src, allow_previous=True)
                backup_date(src, None)
            src.backup(dst, pages=256, sleep=0.05)
            integrity(dst, allow_previous=True)
            if not restore:
                dst.execute(
                    'CREATE TABLE IF NOT EXISTS profile_backup (id INTEGER PRIMARY KEY CHECK(id=1),created TEXT NOT NULL)'
                )
                dst.execute(
                    'INSERT OR REPLACE INTO profile_backup VALUES (1,?)',
                    (datetime.now(timezone.utc).isoformat(),),
                )
                dst.commit()
        result = verify(temporary, None if restore else 1)
        with temporary.open('rb') as stream:
            os.fsync(stream.fileno())
        if restore:
            os.link(temporary, destination)  # Atomic create-only even under concurrent restore.
        else:
            os.replace(temporary, destination)
        sync_dir(destination.parent)
        return result
    finally:
        temporary.unlink(missing_ok=True)


def rollback_libraries(root, destination):
    """Produce complete legacy documents, including edits and receipts made after cutover."""
    if destination.exists():
        raise DiscoveryError('ROLLBACK_DESTINATION_EXISTS')
    destination.parent.mkdir(parents=True, mode=0o700, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.rollback-', dir=destination.parent) as temp:
        staging = Path(temp) / 'native-library'
        staging.mkdir(mode=0o700)
        with transaction(root) as db:
            profiles = [row[0] for row in db.execute('SELECT profile FROM library')]
            for profile in profiles:
                state = load_library(db, profile)
                path = staging / f'profile-{profile}.json'
                atomic_json(path, state)
                if json.loads(path.read_text()) != state:
                    raise DiscoveryError('ROLLBACK_VERIFICATION_FAILED')
        sync_dir(staging)
        staging.rename(destination)
        sync_dir(destination.parent)
    return {'profiles': len(profiles)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        'action', choices=['migrate', 'compare-cutover', 'backup', 'verify', 'restore', 'rollback-libraries']
    )
    parser.add_argument('--root', type=Path, default=ROOT)
    parser.add_argument('--history', type=Path, default=HISTORY)
    parser.add_argument(
        '--file', type=Path, help='Online backup file, or new native-library directory for rollback-libraries'
    )
    parser.add_argument('--max-age-hours', type=float, help='Maximum age of an online backup at verify time')
    args = parser.parse_args()
    if args.action not in ('migrate', 'compare-cutover') and args.file is None:
        parser.error('--file is required')
    if args.max_age_hours is not None and (args.action != 'verify' or args.max_age_hours <= 0):
        parser.error('positive --max-age-hours is supported by verify')
    os.umask(0o077)
    try:
        if args.action == 'migrate':
            result = migrate(args.root, args.history)
        elif args.action == 'compare-cutover':
            result = compare_cutover(args.root, args.history)
        elif args.action == 'backup':
            result = copy_database(database_path(args.root), args.file)
        elif args.action == 'restore':
            result = copy_database(args.file, database_path(args.root), restore=True)
        elif args.action == 'verify':
            result = verify(args.file, args.max_age_hours)
        else:
            result = rollback_libraries(args.root, args.file)
    except DiscoveryError as error:
        print(json.dumps({'ok': False, 'error': str(error)}))
        return 1
    except (OSError, sqlite3.Error, ValueError, KeyError, TypeError):
        print(json.dumps({'ok': False, 'error': 'PRIVATE_PROFILE_OPERATION_FAILED'}))
        return 1
    print(json.dumps({'ok': True, **result}))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
