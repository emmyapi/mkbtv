"""Language of the original work and public Wikidata facts keyed by IMDb title."""
from contextlib import closing
from pathlib import Path
import re
import sqlite3

from origin_countries import countries

CODE = re.compile('[a-z]{2}')
IMDB = re.compile(r'tt([0-9]{1,12})')


def original_languages(meta):
    """Only explicit original-language fields. Addon display and audio languages are ambiguous."""
    raw = meta.get('mkbtvOriginalLanguages')
    values = list(raw) if isinstance(raw, list) else []
    values.extend(meta.get(key) for key in ('original_language', 'mkbtvOriginalLanguage'))
    return sorted({v.lower() for v in values if isinstance(v, str) and CODE.fullmatch(v.lower())
                   and v.lower() not in ('xx', 'zz')})


def catalog_origins(directory, imdb_ids):
    ids = {int(match[1]): uid for uid in imdb_ids if isinstance(uid, str) and (match := IMDB.fullmatch(uid))}
    if not ids:
        return {}
    uri = (Path(directory) / 'feeds.sqlite3').resolve().as_uri() + '?mode=ro'
    result = {}
    try:
        with closing(sqlite3.connect(uri, uri=True, timeout=1)) as db:
            numbers = list(ids)
            for position in range(0, len(numbers), 500):
                batch = numbers[position:position + 500]
                params = ','.join('?' for _ in batch)
                rows = db.execute(f'SELECT id,countries,languages FROM origin_title WHERE id IN ({params})', batch)
                for ident, origins, languages in rows:
                    result[ids[ident]] = (countries(origins.split(',')), list(filter(None, languages.split(','))))
    except sqlite3.OperationalError:
        # The optional shared feed may be absent on a standalone installation or during startup.
        return {}
    return result
