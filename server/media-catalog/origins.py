"""Import compact Wikidata country-of-origin and original-language facts into the shared feed database."""
import csv
import re
import time

import requests

ENDPOINT = 'https://qlever.dev/api/wikidata'
WEEK = 7 * 86400
SERIES = (('countries', 'P495', 'P297', r'[A-Z]{2}'), ('languages', 'P364', 'P218', r'[a-z]{2}'))
TITLE = re.compile(r'tt([0-9]{1,12})')


def public_rows(prop, iso):
    # No household data is sent. P345 is a public IMDb ID. Group multilingual works and co-productions.
    query = ('PREFIX wdt: <http://www.wikidata.org/prop/direct/> '
             'SELECT ?imdb (GROUP_CONCAT(DISTINCT ?code; SEPARATOR=",") AS ?codes) WHERE { '
             f'?work wdt:P345 ?imdb ; wdt:{prop}/wdt:{iso} ?code . '
             'FILTER(STRSTARTS(?imdb,"tt")) } GROUP BY ?imdb')
    headers = {'Accept': 'text/tab-separated-values', 'User-Agent': 'mkbtv-catalog/1 (https://github.com/emmyapi/mkbtv)'}
    try:
        with requests.get(ENDPOINT, params={'query': query}, headers=headers, stream=True, timeout=(10, 90)) as reply:
            reply.raise_for_status()
            if 'text/tab-separated-values' not in reply.headers.get('Content-Type', ''):
                raise ValueError('invalid origin feed content type')
            records = csv.reader((line.decode('utf-8') for line in reply.iter_lines(chunk_size=65536)), delimiter='\t')
            if next(records, None) != ['?imdb', '?codes']:
                raise ValueError('invalid origin feed header')
            yield from records
    except requests.RequestException as exc:
        raise ValueError('country and original-language feed unavailable') from exc


def refresh_origins(db, load=public_rows, now=None, minimum=10000):
    now = int(time.time()) if now is None else now
    db.execute('CREATE TABLE IF NOT EXISTS origin_source (id INTEGER PRIMARY KEY, updated_at INTEGER NOT NULL, '
               'country_count INTEGER NOT NULL, language_count INTEGER NOT NULL)')
    last = db.execute('SELECT updated_at,country_count,language_count FROM origin_source WHERE id=1').fetchone()
    if last and now - last[0] < WEEK:
        return True
    # Stage both complete projections in a connection-private table. A failed transfer preserves the published data.
    db.execute('DROP TABLE IF EXISTS temp.origin_input')
    db.execute("CREATE TEMP TABLE origin_input(id INTEGER PRIMARY KEY,countries TEXT NOT NULL DEFAULT '',"
               "languages TEXT NOT NULL DEFAULT '')")
    with db:
        totals = []
        for field, prop, iso, pattern in SERIES:
            def facts():
                for raw_id, value in load(prop, iso):
                    match = TITLE.fullmatch(raw_id)
                    if not match:
                        # Some Wikidata statements link to a season URL instead of a title ID.
                        continue
                    codes = sorted({part for part in value.split(',') if re.fullmatch(pattern, part)})
                    if codes:
                        yield int(match[1]), ','.join(codes)
            db.executemany(f'INSERT INTO origin_input(id,{field}) VALUES (?,?) '
                           f'ON CONFLICT(id) DO UPDATE SET {field}=excluded.{field}', facts())
            total = db.execute(f"SELECT count(*) FROM origin_input WHERE {field}<>''").fetchone()[0]
            if total < minimum or last and total < last[len(totals) + 1] * 0.9:
                raise ValueError('incomplete origin feed')
            totals.append(total)
        db.execute('CREATE TABLE IF NOT EXISTS origin_title(id INTEGER PRIMARY KEY,countries TEXT NOT NULL,'
                   'languages TEXT NOT NULL)')
        db.execute('DELETE FROM origin_title')
        db.execute('INSERT INTO origin_title SELECT * FROM origin_input ORDER BY id')
        db.execute('INSERT OR REPLACE INTO origin_source VALUES(1,?,?,?)', (now, *totals))
        db.execute('DROP TABLE origin_input')
    return True
