import concurrent.futures
from http.client import HTTPConnection
import hashlib
import json
from pathlib import Path
import tempfile
import threading
import unittest
from uuid import uuid4

from discovery import ThreadingHTTPServer, handler_for
from native_library import WATCH_LATER, native_library_response
from profile_admin import copy_database
from profile_store import database_path


def playlist():
    return f'local:playlist:{uuid4()}'


def op(kind, **fields):
    return dict(id=str(uuid4()), kind=kind, **fields)


def request(*ops, profile=1, revision=None):
    return dict(profile=profile, operations=list(ops), includeSnapshot=True, revision=revision)


class NativeLibraryTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.history = self.root / 'history'
        self.item = dict(id='tmdb:12', type='movie', imdbId='tt0012', name='Original film', posterShape='LANDSCAPE',
                         addedAt=15, genres=['Comedy'], poster='original-poster', logo='original-logo',
                         ageRating='PG', status='Released', addonBaseUrl='original-addon',
                         movieDistributionDates={'cinemaDate': '2025-01-02'})

    def post(self, *ops, **kwargs):
        body = request(*ops, **kwargs)
        status, result = native_library_response(self.root, body['profile'], body, self.history)
        self.assertEqual(200, status, result)
        return result

    def publish_export(self, profiles):
        stamp = '20261129T070000.000000Z'
        folder = self.history / 'generations' / stamp
        folder.mkdir(parents=True, exist_ok=True)
        records = []
        for profile, rows in profiles.items():
            name = f'profile-{profile}.json'
            body = json.dumps(dict(format='nuvio-profile-backup-v2', profile_id=profile, library=rows)).encode()
            (folder / name).write_bytes(body)
            records.append(dict(file=name, profile_id=profile, counts={'library': len(rows)}, sha256=hashlib.sha256(body).hexdigest()))
        manifest = dict(format='nuvio-backup-manifest-v1', generation=stamp, profiles=records)
        (self.history / 'manifest.json').write_text(json.dumps(manifest))

    def test_round_trip_retry_additive_import_and_earliest_dates(self):
        key = playlist()
        batch = [op('seedList', key=key, name='Family'),
                 op('seedItem', item=self.item, add={WATCH_LATER: 16, key: 23})]
        first = self.post(*batch)
        self.assertEqual(first, self.post(*batch))
        self.assertNotIn('snapshot', self.post(revision=first['revision']))
        self.assertEqual({'playlists': [{'key': key, 'name': 'Family'}],
                          'items': [dict(self.item, playlistAddedAt={WATCH_LATER: 16, key: 23})]}, first['snapshot'])

        alias = dict(self.item, id='tt0012', tmdbId=12, addedAt=9, name='Other name', poster='other-poster',
                     movieDistributionDates={'homeDate': '2025-02-28', 'plannedHomeDate': '2025-02-28'})
        self.post(op('seedList', key=key, name='Old name'), op('seedItem', item=alias, add={WATCH_LATER: 10}))
        update = dict(alias, movieDistributionDates={'confirmedHomeDate': '2025-03-03', 'plannedHomeDate': '2999-01-01'})
        item, = self.post(op('editItem', item=update))['snapshot']['items']
        self.assertEqual({'cinemaDate': '2025-01-02', 'homeDate': '2025-02-28', 'confirmedHomeDate': '2025-03-03',
                          'plannedHomeDate': '2999-01-01'}, item['movieDistributionDates'])
        self.assertEqual((self.item['id'], self.item['name'], self.item['poster'], 9),
                         (item['id'], item['name'], item['poster'], item['addedAt']))
        self.assertEqual({WATCH_LATER: 10, key: 23}, item['playlistAddedAt'])
        self.assertEqual({'items': [], 'playlists': []}, self.post(profile=2)['snapshot'])

    def test_late_import_and_stale_offline_device_do_not_resurrect_deletions(self):
        key, other, new = playlist(), playlist(), playlist()
        self.post(op('create', key=key, name='A'), op('create', key=other, name='B'),
                  op('editItem', item=self.item, add={key: 1, WATCH_LATER: 2, other: 3}))
        self.post(op('rename', key=other, name='New B'), op('delete', key=key),
                  op('editItem', item=self.item, remove=[WATCH_LATER]), op('create', key=new, name='C'))
        stale = self.post(op('seedList', key=key, name='A'), op('seedList', key=other, name='B'),
                          op('seedItem', item=self.item, add={key: 1, WATCH_LATER: 2}),
                          op('rename', key=key, name='new A'), op('reorder', order=[other, key]))['snapshot']
        self.assertEqual([{'key': other, 'name': 'New B'}, {'key': new, 'name': 'C'}], stale['playlists'])
        self.assertEqual({other: 3}, stale['items'][0]['playlistAddedAt'])
        self.post(op('editItem', item=self.item, remove=[other]))
        self.assertEqual([], self.post(op('seedItem', item=self.item, add={other: 3}))['snapshot']['items'])
        fresh = dict(self.item, name='New save', addedAt=50)
        item, = self.post(op('editItem', item=fresh, add={WATCH_LATER: 50}))['snapshot']['items']
        self.assertEqual(('New save', 50), (item['name'], item['addedAt']))

    def test_concurrent_memberships_survive_backup_restore_and_lost_acknowledgement(self):
        a, b = playlist(), playlist()
        self.post(op('create', key=a, name='A'), op('create', key=b, name='B'))
        edits = [op('editItem', item=self.item, add={key: at}) for key, at in [(a, 20), (b, 30)]]
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as workers:
            list(workers.map(self.post, edits))
        before = self.post()
        self.assertEqual({a: 20, b: 30}, before['snapshot']['items'][0]['playlistAddedAt'])
        path = database_path(self.root)
        backup = self.root / 'backup.sqlite3'
        copy_database(path, backup)
        self.post(op('delete', key=b))
        self.root /= 'restored'
        copy_database(backup, database_path(self.root), restore=True)
        self.assertEqual(before['snapshot'], self.post(*edits)['snapshot'])
        self.assertEqual(before['revision'], self.post()['revision'])
        self.assertEqual(0o600, path.stat().st_mode & 0o777)

    def test_server_copies_and_media_types_are_separate(self):
        items = [dict(self.item, id=uid, type=media) for uid, media in
                 [('srv1:home:1', 'movie'), ('srv1:other:1', 'movie'), ('tt0012', 'movie'), ('tt0012', 'series')]]
        snapshot = self.post(*(op('editItem', item=i, add={WATCH_LATER: 1}) for i in items))['snapshot']
        self.assertEqual(items, [{k: v for k, v in i.items() if k != 'playlistAddedAt'} for i in snapshot['items']])
        other = playlist()
        self.post(op('create', key=other, name='Also saved'), op('editItem', item=items[0], add={other: 4}))
        move = op('orderPair', key=WATCH_LATER, before=items[3], after=items[0])
        edited = self.post(move)
        self.assertEqual(edited, self.post(move))
        ranked = sorted(edited['snapshot']['items'], key=lambda i: i['playlistRanks'][WATCH_LATER])
        self.assertEqual([items[3]['id'], items[1]['id'], items[2]['id'], items[0]['id']], [i['id'] for i in ranked])
        self.assertEqual('series', ranked[0]['type'])
        self.assertEqual({WATCH_LATER: 1, other: 4}, ranked[-1]['playlistAddedAt'])
        self.assertEqual({WATCH_LATER}, ranked[-1]['playlistRanks'].keys())
        removed = self.post(op('editItem', item=items[0], remove=[WATCH_LATER]),
                            op('orderPair', key=WATCH_LATER, before=items[0], after=items[3]))['snapshot']
        self.assertNotIn('playlistRanks', next(i for i in removed['items'] if i['id'] == items[0]['id']))
        restored = self.post(op('editItem', item=items[0], add={WATCH_LATER: 10}),
                             op('seedItem', item=ranked[-1], add={WATCH_LATER: 1}))['snapshot']['items']
        self.assertNotIn('playlistRanks', next(i for i in restored if i['id'] == items[0]['id']))

    def test_verified_local_export_seeds_once_and_prefers_original_tv_metadata(self):
        row = {'content_id': self.item['id'], 'content_type': 'movie', 'name': 'Export title', 'added_at': 7,
               'genres': ['Comedy'], 'release_info': '2024'}
        removed = dict(row, content_id='tt0009')
        profiles = {1: [row, removed], 2: [dict(row, content_id='tt2222')]}
        self.publish_export(profiles)
        first = self.post(op('editItem', contentId='tt0009', contentType='movie', remove=[WATCH_LATER]))['snapshot']
        self.assertEqual([self.item['id']], [r['id'] for r in first['items']])
        self.assertEqual({WATCH_LATER: 7}, first['items'][0]['playlistAddedAt'])
        item, = self.post(op('seedItem', item=self.item, add={WATCH_LATER: 15}))['snapshot']['items']
        self.assertEqual((7, 7, 'Original film', 'original-poster', 'LANDSCAPE'),
                         (item['addedAt'], item['playlistAddedAt'][WATCH_LATER], item['name'], item['poster'], item['posterShape']))
        self.assertEqual('2024', item['releaseInfo'])
        self.assertEqual(['tt2222'], [r['id'] for r in self.post(profile=2)['snapshot']['items']])
        self.assertFalse(self.post(op('editItem', item=self.item, remove=[WATCH_LATER]))['snapshot']['items'])
        profiles[1] = [row, dict(row, content_id='tt0005')]
        self.publish_export(profiles)
        self.assertFalse(self.post()['snapshot']['items'])  # Subsequent account exports are never another upstream source.

    def test_custom_only_device_seed_beats_stale_export_without_deleting_another_tvs_real_watch_later(self):
        rows = [dict(content_id='tmdb:12', content_type='movie', name='Export', added_at=11)]
        self.publish_export({profile: rows for profile in (1, 2, 3)})

        def memberships(profile, *ops):
            return self.post(*ops, profile=profile)['snapshot']['items'][0]['playlistAddedAt']

        key = playlist()
        create = op('seedList', key=key, name='Family')
        custom = op('seedItem', item=dict(self.item, playlistAddedAt={key: 21}), add={key: 21})
        self.assertEqual({key: 21}, memberships(1, create, custom))
        self.assertEqual({WATCH_LATER: 11}, memberships(2))
        self.assertEqual({key: 21}, memberships(2, create, custom))
        memberships(3)
        memberships(3, op('editItem', item=self.item, add={WATCH_LATER: 20}))
        self.assertEqual({WATCH_LATER: 11, key: 21}, memberships(3, create, custom))

    def test_corrupt_or_misfiled_export_never_enters_library(self):
        stamp = '20261129T070000.000000Z'
        history = self.root / 'history'
        folder = history / 'generations' / stamp
        folder.mkdir(parents=True)
        raw = json.dumps({'format': 'nuvio-profile-backup-v2', 'profile_id': 2, 'library': []}).encode()
        (folder / 'profile-1.json').write_bytes(raw)
        record = dict(profile_id=1, file='profile-1.json', counts={'library': 0}, sha256='bad')
        for digest in ('bad', hashlib.sha256(raw).hexdigest()):
            record['sha256'] = digest
            (history / 'manifest.json').write_text(json.dumps(dict(format='nuvio-backup-manifest-v1',
                                                                  generation=stamp, profiles=[record])))
            self.assertEqual(503, native_library_response(self.root, 1, request(), history)[0])
            self.assertFalse((self.root / 'data/native-library/profile-1.json').exists())

    def test_create_with_first_item_is_one_atomic_retryable_edit(self):
        key = playlist()
        create = op('createWithItem', key=key, name='Family', item=self.item, add={key: 99})
        first = self.post(create)
        self.assertEqual([{'key': key, 'name': 'Family'}], first['snapshot']['playlists'])
        self.assertEqual({key: 99}, first['snapshot']['items'][0]['playlistAddedAt'])
        self.assertEqual(first, self.post(create))
        other = playlist()
        invalid = op('createWithItem', key=other, name='Invalid', item=self.item, add={other: -1})
        self.assertEqual(400, native_library_response(self.root, 1, request(invalid))[0])
        self.assertEqual(first['snapshot'], self.post()['snapshot'])

    def test_token_owns_profile_and_invalid_batch_is_atomic(self):
        (self.root / 'config.json').write_text(json.dumps({'tokens': {'1': 'x'*43, '2': 'y'*43}}))
        server = ThreadingHTTPServer(('127.0.0.1', 0), handler_for(self.root, self.root))
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(thread.join, 2)
        self.addCleanup(server.shutdown)

        def send(token, body):
            conn = HTTPConnection(*server.server_address, timeout=3)
            try:
                conn.request('POST', f'/{token}/native-library.json', json.dumps(body),
                             headers={'Content-Type': 'application/json'})
                response = conn.getresponse()
                return response.status, json.loads(response.read())
            finally:
                conn.close()

        create = op('create', key=playlist(), name='Empty customs persist')
        self.assertEqual(404, send('z'*43, request(create))[0])
        self.assertEqual(400, send('x'*43, request(create, profile=2))[0])
        self.assertEqual(400, send('x'*43, request(create, op('delete', key=WATCH_LATER)))[0])
        self.assertEqual([], send('x'*43, request())[1]['snapshot']['playlists'])
        self.assertEqual(1, len(send('x'*43, request(create))[1]['snapshot']['playlists']))
        self.assertEqual([], send('y'*43, request(profile=2))[1]['snapshot']['playlists'])


if __name__ == '__main__':
    unittest.main()
