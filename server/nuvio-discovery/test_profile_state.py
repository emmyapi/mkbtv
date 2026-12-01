import concurrent.futures
from datetime import datetime, timezone
import hashlib
from http.client import HTTPConnection
import json
from pathlib import Path
import sqlite3
import tempfile
import threading
import unittest
from unittest.mock import patch
from uuid import uuid4

import discovery
from native_library import exchange as library_exchange
from profile_admin import compare_cutover, copy_database, migrate, rollback_libraries, verify
from profile_history import recommendation_document, synchronize
from profile_state import response
from profile_store import database_path, MIGRATIONS, transaction

MOVIE = {'id': 'tt17', 'type': 'movie'}
E1 = {'id': 'tt77', 'type': 'series', 'season': 1, 'episode': 1}
E2 = dict(E1, episode=2)


def library_request(*ops):
    return {'profile': 1, 'operations': list(ops), 'includeSnapshot': True}


def now_ms(year):
    return int(datetime(year, 12, 15, 23, 59, tzinfo=timezone.utc).timestamp() * 1000)


def source(at, explicit=True, pack=True):
    return {
        'torrentId': 't0',
        'fileId': 'f0',
        'offerId': 'o0',
        'label': 'Test edition',
        'seasonPack': pack,
        'explicit': explicit,
        'at': at,
    }


def playback(start, **fields):
    checkpoint = {
        'sessionId': str(uuid4()),
        'viewingId': str(uuid4()),
        'deviceId': str(uuid4()),
        'startedAt': start,
        'updatedAt': start + 1000,
        'activeMs': 1000,
        'sequence': 1,
        'positionMs': 1000,
        'durationMs': 120000,
        'ranges': [[0, 1000]],
        'ended': False,
        'completed': False,
    }
    return dict(checkpoint, **fields)


class ProfileTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name) / 'discovery'
        self.history = Path(temp.name) / 'history'
        self.root.mkdir()

    def post(self, profile=1, **fields):
        status, body = response(self.root, profile, dict(profile=profile, **fields))
        self.assertEqual(status, 200, body)
        return body

    def change(self, field, value, at, origin='manual', **rest):
        return self.post(changes=[dict(media=MOVIE, field=field, value=value, at=at, origin=origin, **rest)])[
            'applied'
        ]

    def generation(self, day, watched=(), progress=(), library=(), second=False):
        stamp = f'202612{day:02d}T010000.000000Z'
        folder = self.history / 'generations' / stamp
        capture = f'2026-12-{day:02d}T01:00:00+00:00'
        document = {
            'format': 'nuvio-profile-backup-v2',
            'profile_id': 1,
            'capture_started_at': capture,
            'capture_finished_at': capture,
            'library': list(library),
            'watched': list(watched),
            'progress': list(progress),
        }
        records = []
        for profile in range(1, 3 if second else 2):
            name = f'profile-{profile}.json'
            data = dict(document, profile_id=profile)
            path = folder / name
            discovery.atomic_json(path, data)
            records.append(
                {
                    'profile_id': profile,
                    'file': name,
                    'sha256': hashlib.sha256(path.read_bytes()).hexdigest(),
                    'counts': {f: len(data[f]) for f in ('watched', 'library', 'progress')},
                }
            )
        manifest = {'format': 'nuvio-backup-manifest-v1', 'profiles': records, 'completed_at': capture}
        discovery.atomic_json(folder / 'manifest.json', manifest)
        discovery.atomic_json(self.history / 'manifest.json', dict(manifest, generation=stamp))
        return folder

    def test_chronological_verified_import_and_native_rollback(self):
        account = {'content_type': 'movie', 'content_id': 'tt33', 'name': 'Cloud only', 'added_at': 10}
        seen = {'content_type': 'movie', 'content_id': 'tt17', 'watched_at': 10}
        progress = {
            'content_type': 'series',
            'content_id': 'tt77',
            'season': 1,
            'episode': 1,
            'position': 1200,
            'duration': 5500,
            'last_watched': 25,
        }
        self.generation(1, watched=[seen], library=[account])
        self.generation(2, progress=[progress], library=[account])
        key = 'local:playlist:' + str(uuid4())
        item = {
            'id': 'tt10',
            'type': 'movie',
            'name': 'A',
            'posterShape': 'POSTER',
            'addedAt': 12,
            'genres': [],
        }
        prior_op = str(uuid4())
        stored = {
            'format': 'native-library-v1',
            'profile': 1,
            'playlists': [{'key': key, 'name': 'B'}],
            'rows': [{'item': item, 'members': {key: 99}, 'removed': ['local']}],
            'retired': ['local:playlist:' + str(uuid4())],
            'revision': str(uuid4()),
            'applied': [prior_op],
        }
        old_path = self.root / 'data/native-library/profile-1.json'
        discovery.atomic_json(old_path, stored)
        old_bytes = old_path.read_bytes()
        first = migrate(self.root, self.history)
        self.assertEqual(first, migrate(self.root, self.history))
        self.assertEqual(1, compare_cutover(self.root, self.history)['verified_current_fields'])
        self.assertEqual((1, 2, 1), (first['profiles'], first['generations'], first['playlists']))
        self.assertFalse(self.post(media=MOVIE)['watched'])
        self.assertEqual(1200, self.post(media=E1)['progress']['positionMs'])
        self.assertEqual([], recommendation_document(self.root, 1)['watched'])
        result = library_exchange(
            self.root, 1, library_request({'id': prior_op, 'kind': 'delete', 'key': key}), self.history
        )
        self.assertEqual(stored['revision'], result['revision'])
        self.assertEqual([item['id']], [i['id'] for i in result['snapshot']['items']])
        renamed = library_exchange(
            self.root,
            1,
            library_request({'id': str(uuid4()), 'kind': 'rename', 'key': key, 'name': 'New'}),
            self.history,
        )
        rollback = self.root / 'rollback'
        rollback_libraries(self.root, rollback)
        compatible = json.loads((rollback / 'profile-1.json').read_text())
        self.assertEqual(renamed['revision'], compatible['revision'])
        self.assertEqual('New', compatible['playlists'][0]['name'])
        self.assertEqual(stored['retired'], compatible['retired'])
        self.assertEqual(['local'], compatible['rows'][0]['removed'])
        self.assertEqual(old_bytes, old_path.read_bytes())
        with transaction(self.root) as db:
            self.assertEqual(
                2, db.execute("SELECT COUNT(*) FROM export_observation WHERE field='watched'").fetchone()[0]
            )
        # A reappearance with a historical watched_at restores the observed source date.
        self.generation(3, watched=[seen])
        synchronize(self.root, self.history)
        self.assertEqual(10, recommendation_document(self.root, 1)['watched'][0]['watched_at'])

    def test_unchanged_generations_cost_only_metadata_and_late_backfill_preserves_successor(self):
        from profile_history import snapshot_at

        rows = [dict(content_type='movie', content_id=f'tt{i}', watched_at=i + 1) for i in range(75)]
        for day in (1, 3, 4, 5, 6):
            self.generation(day, watched=rows)
            synchronize(self.root, self.history)
        with transaction(self.root) as db:
            self.assertEqual(5, db.execute('SELECT COUNT(*) FROM generation').fetchone()[0])
            self.assertEqual(75, db.execute('SELECT COUNT(*) FROM export_observation').fetchone()[0])
        committed = (self.history / 'manifest.json').read_bytes()
        self.generation(2, watched=[dict(rows[0], watched_at=93), *rows[2:]])
        (self.history / 'manifest.json').write_bytes(committed)
        synchronize(self.root, self.history)
        with transaction(self.root) as db:
            self.assertEqual(79, db.execute('SELECT COUNT(*) FROM export_observation').fetchone()[0])
            self.assertEqual(74, len(snapshot_at(db, 1, '20261202T010000.000000Z')))
            self.assertEqual(75, len(snapshot_at(db, 1, '20261203T010000.000000Z')))
            self.assertEqual(75, len(snapshot_at(db, 1, '20261206T010000.000000Z')))
        self.assertEqual(75, len(recommendation_document(self.root, 1)['watched']))

    def test_failed_or_interrupted_import_is_retryable(self):
        seen = {'content_type': 'movie', 'content_id': 'tt17', 'watched_at': 10}
        folder = self.generation(1, watched=[seen], second=True)
        path = folder / 'profile-2.json'
        original = path.read_bytes()
        path.write_text('{}')
        with self.assertRaises(discovery.DiscoveryError):
            synchronize(self.root, self.history)
        self.assertFalse(database_path(self.root).exists())
        path.write_bytes(original)
        from profile_history import project_cloud

        def fail_second(db, profile, *args):
            if profile == 2:
                raise RuntimeError('interrupted')
            return project_cloud(db, profile, *args)

        with patch('profile_history.project_cloud', side_effect=fail_second), self.assertRaises(RuntimeError):
            synchronize(self.root, self.history)
        with transaction(self.root) as db:
            self.assertEqual(0, db.execute('SELECT COUNT(*) FROM generation').fetchone()[0])
        self.assertEqual([1, 2], synchronize(self.root, self.history))
        self.assertTrue(self.post(profile=2, media=MOVIE)['watched'])

    def test_stream_ack_snapshot_deletion_and_paged_cursor(self):
        seen = {'content_type': 'movie', 'content_id': 'tt17', 'watched_at': 10}
        self.generation(1, watched=[seen])
        synchronize(self.root, self.history)
        self.assertEqual(1, self.change('watched', True, 20, 'tv'))
        self.generation(2)
        synchronize(self.root, self.history)
        self.assertTrue(self.post(media=MOVIE)['watched'])  # unsent later TV play
        self.assertEqual(0, self.change('watched', True, 20, 'cloud', cloudEventId=4))
        self.assertEqual(1, self.change('watched', False, 21, 'cloud', cloudEventId=5))
        self.assertEqual(0, self.change('watched', True, 20, 'cloud', cloudEventId=4))
        self.generation(3, watched=[seen])
        synchronize(self.root, self.history)
        self.assertFalse(self.post(media=MOVIE)['watched'])
        self.change('hidden', True, 100)
        self.change('progress', {'positionMs': 300, 'durationMs': 500, 'videoId': 'tt17'}, 101)
        self.post(recentSearches={'at': 100, 'queries': ['First', 'Second']})
        self.post(recentSearches={'at': 99, 'queries': ['Stale']})
        data = self.post(privateValues=True)
        self.assertEqual(['First', 'Second'], data['recentSearches']['queries'])
        self.assertEqual([{'media': MOVIE, 'at': 100, 'value': True}], data['hidden'])
        first = self.post(readState={'after': 0, 'limit': 2})
        self.assertTrue(first['hasMore'])
        second = self.post(readState={'after': first['cursor'], 'limit': 2})
        self.assertFalse(second['hasMore'])
        self.assertEqual(
            ['watched', 'hidden', 'progress'], [r['field'] for r in first['changes'] + second['changes']]
        )
        self.assertEqual([], self.post(profile=2, readState={})['changes'])
        self.assertIsNone(self.post(profile=2, privateValues=True)['recentSearches'])

    def test_source_is_bound_to_profile_episode_and_confirmed_role(self):
        chosen = source(15)
        self.assertEqual(chosen, self.post(media=E1, source=chosen)['chosen'])
        fallback = dict(source(30, False), torrentId='other', fileId='other-file', offerId='alt')
        result = self.post(media=E1, source=fallback)
        self.assertEqual((chosen, fallback, chosen), (result['chosen'], result['played'], result['seasonPack']))
        self.assertEqual(fallback, self.post(media=E1, source=dict(chosen, at=1))['played'])
        self.assertEqual(chosen, self.post(media=E2)['seasonPack'])
        self.assertIsNone(self.post(media=E2)['played'])
        self.assertIsNone(self.post(profile=2, media=E2)['seasonPack'])
        self.assertEqual(
            400, response(self.root, 1, {'profile': 1, 'media': E1, 'source': dict(chosen, url='test')})[0]
        )

    def test_late_legacy_source_promotion_only_fills_unclaimed_preferences(self):
        manual = source(15)
        self.post(media=E1, source=manual)
        older = dict(source(30), torrentId='legacy', fileId='previous')
        replay = self.post(media=E1, source=dict(older, migrate=True))
        self.assertEqual((older,manual,manual),(replay['played'],replay['chosen'],replay['seasonPack']))
        fresh = self.post(media=E2, source=dict(older, migrate=True))
        self.assertEqual((older,manual),(fresh['chosen'],fresh['seasonPack']))
        self.assertEqual(older,self.post(profile=2,media=E2,source=dict(older,migrate=True))['seasonPack'])

    def test_first_auto_pack_is_sticky_and_real_manual_choice_takes_precedence(self):
        pack = source(15, explicit=False)
        self.post(media=E1, source=pack)
        self.assertEqual(pack, self.post(media=E2)['seasonPack'])
        fallback = dict(source(30, explicit=False), torrentId='backup')
        self.assertEqual(pack, self.post(media=E2, source=fallback)['seasonPack'])
        preferred = dict(source(10), torrentId='manual')
        self.assertEqual(preferred, self.post(media=E1, source=preferred)['seasonPack'])
        self.assertEqual(preferred, self.post(media=E2, source=dict(pack, at=2))['seasonPack'])
        self.assertEqual(preferred, self.post(media=E2, source=dict(preferred, at=1))['seasonPack'])

    def test_measured_viewings_intervals_duplicate_and_rollback(self):
        start = now_ms(2025)
        first = playback(start)
        self.post(media=E1, playback=first, source=source(start))
        # Delayed retry after a seek, pause and source switch across midnight.
        second = dict(
            first,
            sequence=2,
            updatedAt=start + 80000,
            activeMs=4000,
            ranges=[[0, 1500], [6000, 8000], [1400, 2000]],
            positionMs=8000,
            ended=True,
        )
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as workers:
            list(workers.map(lambda r: self.post(media=E1, playback=r), [second, first]))
        self.assertEqual(2, self.post(media=E1, playback=first)['acknowledgedSequence'])
        wrong = self.post(media=E2)
        self.assertIsNone(wrong['resumableViewingId'])
        self.assertEqual(400, response(self.root, 1, {'profile': 1, 'media': E2, 'playback': first})[0])
        resumed = playback(start + 100000, viewingId=first['viewingId'], ended=True, completed=True)
        self.assertEqual(first['viewingId'], self.post(media=E1)['resumableViewingId'])
        self.assertIsNone(self.post(media=E1, playback=resumed)['resumableViewingId'])
        rewatch = playback(now_ms(2026), ended=True, completed=True)
        self.post(media=E1, playback=rewatch)
        self.post(
            changes=[
                dict(
                    media=E1,
                    field='watched',
                    value=True,
                    at=rewatch['updatedAt'],
                    origin='cloud',
                    cloudEventId=9,
                )
            ]
        )
        self.change('watched', True, rewatch['updatedAt'])
        with transaction(self.root) as db:
            self.assertEqual(2, db.execute('SELECT COUNT(*) FROM viewing').fetchone()[0])
            self.assertEqual(6000, db.execute('SELECT SUM(active_ms) FROM playback').fetchone()[0])
            self.assertEqual(
                [(0, 2000), (6000, 8000)],
                [
                    tuple(r)
                    for r in db.execute(
                        'SELECT start_ms,end_ms FROM played_range WHERE session_id=? ORDER BY start_ms',
                        (first['sessionId'],),
                    )
                ],
            )
            self.assertEqual(1, db.execute('SELECT COUNT(*) FROM session_source').fetchone()[0])
        invalid = dict(first, sequence=3, ranges=[[100, 10]])
        self.assertEqual(
            400,
            response(
                self.root, 1, {'profile': 1, 'media': E1, 'playback': invalid, 'source': source(start + 1)}
            )[0],
        )
        self.assertEqual(start, self.post(media=E1)['chosen']['at'])

    def test_history_pages_measure_union_and_keep_unknown_minutes_unknown(self):
        older = now_ms(2023)
        self.generation(
            1,
            watched=[
                {'content_type': 'series', 'content_id': 'tt77', 'season': 1, 'episode': 1, 'watched_at': older}
            ],
        )
        synchronize(self.root, self.history)
        first = playback(now_ms(2025), ranges=[[0, 1000], [6000, 7000]], activeMs=1000, ended=True)
        self.post(media=E1, playback=first)
        resumed = playback(
            first['updatedAt'] + 5000,
            viewingId=first['viewingId'],
            ranges=[[500, 2000]],
            activeMs=1500,
            ended=True,
            completed=True,
        )
        self.post(media=E1, playback=resumed)
        rewatch = playback(now_ms(2026), ended=True, completed=True)
        self.post(media=E1, playback=rewatch)
        self.post(
            changes=[
                dict(
                    media=E1,
                    field='watched',
                    origin='cloud',
                    at=rewatch['updatedAt'],
                    value=True,
                    cloudEventId=21,
                )
            ]
        )
        self.post(changes=[dict(media=E1, field='watched', origin='manual', at=now_ms(2027), value=True)])
        one = self.post(media=E1, readHistory={'limit': 2})
        two = self.post(media=E1, readHistory={'limit': 2, 'before': one['nextHistoryCursor']})
        self.assertIsNone(two['nextHistoryCursor'])
        history = one['history'] + two['history']
        self.assertEqual(['manual', 'measured', 'measured', 'export'], [row['origin'] for row in history])
        self.assertIsNone(history[0]['activeMs'])
        self.assertIsNone(history[-1]['uniqueMs'])
        self.assertEqual(older, history[-1]['startedAt'])
        self.assertEqual(
            (2500, 3000, first['viewingId']),
            (history[2]['activeMs'], history[2]['uniqueMs'], history[2]['viewingId']),
        )
        self.assertEqual([], self.post(media=E2, readHistory={})['history'])
        self.assertEqual([], self.post(profile=2, media=E1, readHistory={})['history'])
        self.assertEqual(
            400, response(self.root, 1, dict(profile=1, media=E1, readHistory={'before': 'bad'}))[0]
        )

    def test_private_backup_and_normal_api_restore_with_order_and_resume(self):
        self.generation(1)
        migrate(self.root, self.history)
        key = 'local:playlist:' + str(uuid4())

        def boundary(uid):
            return {
                'id': uid,
                'type': 'movie',
                'name': uid,
                'addedAt': 10,
                'genres': [],
                'posterShape': 'POSTER',
            }

        actions = [
            {'kind': 'create', 'key': key, 'name': 'Ordered'},
            *[{'kind': 'editItem', 'item': boundary(uid), 'add': {key: 10}} for uid in ('tt1', 'tt2')],
            {'kind': 'orderPair', 'key': key, 'before': boundary('tt2'), 'after': boundary('tt1')},
        ]
        for op in actions:
            op['id'] = str(uuid4())
        original = library_exchange(self.root, 1, library_request(*actions), self.history)
        self.post(media=E1, playback=playback(now_ms(2025)))
        backup = self.root / 'backup.sqlite3'
        snapshot = copy_database(database_path(self.root), backup)
        self.assertEqual(snapshot, verify(backup, max_age_hours=1))
        self.assertEqual(0o600, backup.stat().st_mode & 0o777)
        restore = self.root / 'restore'
        copy_database(backup, database_path(restore), restore=True)
        with self.assertRaises(discovery.DiscoveryError):
            copy_database(backup, database_path(restore), restore=True)
        with sqlite3.connect(backup) as old:
            old.execute("UPDATE profile_backup SET created='2000-01-01T00:00:00+00:00'")
        with self.assertRaises(discovery.DiscoveryError):
            verify(backup, max_age_hours=12)
        token = 's' * 43
        discovery.atomic_json(restore / 'config.json', {'tokens': {'1': token}})
        server = discovery.ThreadingHTTPServer(('127.0.0.1', 0), discovery.handler_for(restore, self.history))
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(thread.join, 2)
        self.addCleanup(server.shutdown)

        def http(route, payload, credential=token):
            conn = HTTPConnection(*server.server_address, timeout=3)
            try:
                conn.request(
                    'POST',
                    f'/{credential}/{route}.json',
                    json.dumps(payload),
                    headers={'Content-Type': 'application/json'},
                )
                res = conn.getresponse()
                self.assertIn('no-store', res.getheader('Cache-Control'))
                return res.status, json.loads(res.read())
            finally:
                conn.close()

        self.assertEqual(404, http('profile-state', {'profile': 1, 'media': E1}, 'bad')[0])
        self.assertEqual(400, http('profile-state', {'profile': 2, 'media': E1})[0])
        status, data = http('native-library', library_request(*actions))
        self.assertEqual(200, status)
        self.assertEqual(original, data)
        order = sorted(data['snapshot']['items'], key=lambda item: item['playlistRanks'][key])
        self.assertEqual(['tt2', 'tt1'], [item['id'] for item in order])
        status, episode = http('profile-state', {'profile': 1, 'media': E1})
        self.assertEqual((200, 1000), (status, episode['progress']['positionMs']))

    def test_migrations_preserve_previous_version_and_mapped_id(self):
        path = database_path(self.root)
        path.parent.mkdir()
        with sqlite3.connect(path) as old:
            for version in MIGRATIONS[:2]:
                for statement in version:
                    old.execute(statement)
            old.execute('PRAGMA user_version=2')
            old.execute('INSERT INTO profile VALUES (1)')
            old.execute("INSERT INTO media VALUES (1,'movie','tt17',-1,-1)")
            old.execute("INSERT INTO current_state VALUES (1,1,'watched','true',10,'export')")
        self.assertTrue(self.post(readState={})['changes'][0]['value'])
        url = discovery.metadata_url(discovery.CATALOG, 'movie', 'tmdb:17')
        path = discovery.cache_path(self.root, url)
        discovery.atomic_json(path, {'meta': {'id': 'tt17', 'type': 'movie'}})
        self.assertTrue(self.post(media={'type': 'movie', 'id': 'tmdb:17'})['watched'])
        self.post(media={'type': 'movie', 'id': 'tmdb:17'}, source=source(20))
        path.unlink()
        self.assertTrue(self.post(media={'type': 'movie', 'id': 'tmdb:17'})['watched'])


if __name__ == '__main__':
    unittest.main()
