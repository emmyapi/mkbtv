import sqlite3
import unittest

from origins import WEEK, refresh_origins


class OriginsTest(unittest.TestCase):
    def test_partial_refresh_preserves_complete_co_production_and_original_languages(self):
        db = sqlite3.connect(':memory:')
        self.addCleanup(db.close)
        def load(prop, iso):
            if prop == 'P495':
                return [('tt001', 'SE,DK,SE'), ('tt002', 'DK')]
            return [('tt001', 'sv,da')]
        self.assertTrue(refresh_origins(db, load, now=1, minimum=1))
        self.assertEqual([(1, 'DK,SE', 'da,sv'), (2, 'DK', '')],
                         list(db.execute('SELECT * FROM origin_title ORDER BY id')))
        self.assertTrue(refresh_origins(db, lambda *_: self.fail('unexpected request'), now=WEEK, minimum=1))
        with self.assertRaises(ValueError):
            refresh_origins(db, lambda prop, iso: [('tt003', 'JP')] if prop == 'P495' else [],
                            now=2*WEEK, minimum=1)
        self.assertEqual((1, 2, 1), db.execute('SELECT updated_at,country_count,language_count FROM origin_source').fetchone())
        self.assertEqual((2,), db.execute('SELECT count(*) FROM origin_title').fetchone())
