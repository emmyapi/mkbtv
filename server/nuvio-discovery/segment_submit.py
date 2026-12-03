"""Forward one confirmed player marker using the household's TheIntroDB credential."""
from contextlib import closing
from datetime import timezone
from email.utils import format_datetime, parsedate_to_datetime
from http.client import HTTPException, HTTPSConnection
import json
import re
import sqlite3

from segment_store import begin_api_submission, record_api_result, upsert_marker

FIELDS = {'type', 'segment', 'imdb_id', 'tvdb_id', 'tmdb_id', 'season', 'episode',
          'start_ms', 'end_ms', 'video_duration_ms'}
# Keep these limits aligned with SegmentMedia.submission in the player.
SEGMENT_MAX_MS = {'intro': 300_000, 'recap': 1_200_000, 'credits': 1_800_000}
MAX_RECEIPT_BYTES = 16_384
RECEIPT_ID = re.compile(r"[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}", re.IGNORECASE | re.ASCII)


def integer(value, low, high):
    return type(value) is int and low <= value <= high


def valid_marker(body):
    if not isinstance(body, dict) or body.keys() - FIELDS:
        return False
    title_type, kind = body.get('type'), body.get('segment')
    if title_type not in ('movie', 'tv') or not isinstance(kind, str) or kind not in SEGMENT_MAX_MS:
        return False
    imdb, tvdb, tmdb = (body.get(key) for key in ('imdb_id', 'tvdb_id', 'tmdb_id'))
    if sum(value is not None for value in (imdb, tvdb, tmdb)) != 1:
        return False
    if imdb is not None and not (isinstance(imdb, str) and re.fullmatch(r'tt[0-9]{7,8}', imdb)):
        return False
    if any(not integer(value, 1, 100_000_000) for value in (tvdb, tmdb) if value is not None):
        return False
    season, episode = body.get('season'), body.get('episode')
    if title_type == 'tv':
        if not (integer(season, 0, 9999) and integer(episode, 0, 10_000)):
            return False
    elif season is not None or episode is not None:
        return False
    start, end, duration = (body.get(key) for key in ('start_ms', 'end_ms', 'video_duration_ms'))
    return (integer(duration, 300_000, 21_600_000) and integer(end, 0, duration) and
            integer(start, 0, end) and 5000 <= end - start <= SEGMENT_MAX_MS[kind])


def retry_after(value):
    if not value:
        return None
    if re.fullmatch(r'[0-9]{1,10}', value):
        return value
    try:
        date = parsedate_to_datetime(value)
        if date.tzinfo is not None:
            return format_datetime(date.astimezone(timezone.utc), usegmt=True)
    except (ValueError, OverflowError):
        pass
    return None


def _api_state(status, value):
    if 200 <= status < 300 and isinstance(value, dict) and value.get('ok') is True:
        return 'sent'
    if status == 429:
        return 'rate_limited'
    if status == 403:
        return 'locked'
    if status == 409:
        return 'conflict'
    if status in (400, 422):
        return 'rejected'
    if status in (401, 404, 503):
        return 'unavailable'
    return 'uncertain'


def _key(root):
    try:
        with (root / 'theintrodb.key').open('rb') as stream:
            raw = stream.read(4097)
        key = raw.removesuffix(b'\n').removesuffix(b'\r')
        # Account keys are theintrodb:<account>:<secret>. Preserve each component
        # verbatim; allow printable HTTP header bytes within the provider's format.
        parts = key.split(b':')
        if (len(raw) > 4096 or len(parts) != 3 or parts[0] != b'theintrodb' or
                not all(re.fullmatch(rb'[!-~]+', part) for part in parts[1:])):
            raise ValueError()
        return key, parts
    except (OSError, ValueError):
        return None, None


def _submit_upstream(root, body, key, parts):
    unknown = (502, {'error': 'receipt_unknown'}, None)
    payload = {field: value for field, value in body.items() if value is not None}
    try:
        # A fresh direct HTTPS connection makes one attempt and never follows Location.
        with closing(HTTPSConnection('api.theintrodb.org', timeout=8)) as connection:
            connection.request('POST', '/v4/submit', json.dumps(payload).encode(),
                               {'Authorization': b'Bearer ' + key, 'Content-Type': 'application/json',
                                'Accept': 'application/json', 'Cache-Control': 'no-store',
                                'User-Agent': 'mkbtv-discovery/1'})
            with connection.getresponse() as response:
                status = response.status
                if status == 429:
                    return status, {'error': 'rate_limited'}, retry_after(response.getheader('Retry-After'))
                if status in (400, 401, 403, 409, 422):
                    return status, {'error': 'submission_rejected'}, None
                if not 200 <= status < 300:
                    return unknown
                raw = response.read(MAX_RECEIPT_BYTES + 1)
        if len(raw) > MAX_RECEIPT_BYTES:
            return unknown
        receipt = json.loads(raw)
    except (HTTPException, OSError, ValueError, RecursionError):
        return unknown

    if not isinstance(receipt, dict) or receipt.get('ok') is not True:
        return unknown
    rows = receipt.get('submissions')
    if not isinstance(rows, list):
        return unknown
    ids = [row['id'] for row in rows if isinstance(row, dict) and isinstance(row.get('id'), str)
           and RECEIPT_ID.fullmatch(row['id']) and parts[2].decode() not in row['id']]
    if not ids:
        return unknown
    return status, {'ok': True, 'submissions': [{'id': ident} for ident in ids]}, None


def submit_marker(root, body, *, confirm_retry=False):
    if not valid_marker(body):
        return 400, {'error': 'invalid_marker'}, None
    try:
        local = upsert_marker(root, body)
    except (OSError, sqlite3.Error, ValueError):
        return 503, {'error': 'local_store_unavailable', 'local_saved': False}, None

    try:
        claimed = begin_api_submission(root, body, confirm_retry=confirm_retry)
    except (OSError, sqlite3.Error, ValueError):
        return 503, {'error': 'local_store_unavailable', 'local_saved': True}, None
    if not claimed['claimed']:
        state = claimed['state']
        if state in ('sent', 'replacement_pending'):
            return 200, {
                'ok': True,
                'local_saved': True,
                'local_updated': bool(local['changed']),
                'api_status': state,
                'submissions': ([{'id': claimed['submission_id']}] if claimed['submission_id'] else []),
            }, None
        if state == 'submitting':
            return 503, {'error': 'submission_in_progress', 'local_saved': True}, None
        if state == 'uncertain':
            return 502, {'error': 'receipt_unknown', 'local_saved': True}, None
        return 503, {'error': 'local_store_unavailable', 'local_saved': True}, None

    key, parts = _key(root)
    if key is None:
        try:
            record_api_result(root, body, state='unavailable')
        except (OSError, sqlite3.Error, ValueError):
            return 503, {'error': 'local_store_unavailable', 'local_saved': True}, None
        return 503, {'error': 'household_key_unavailable', 'local_saved': True}, None

    status, value, retry = _submit_upstream(root, body, key, parts)
    ids = [row['id'] for row in value.get('submissions', []) if isinstance(row, dict)]
    remote_state = _api_state(status, value)
    try:
        record_api_result(root, body, state=remote_state, submission_id=ids[0] if ids else None)
    except (OSError, sqlite3.Error, ValueError):
        # The contribution may have been accepted upstream; do not imply that retrying is safe.
        return 503, {'error': 'local_store_unavailable', 'local_saved': True}, retry
    if value.get('error'):
        return status, {**value, 'local_saved': True}, retry
    return status, {**value, 'local_saved': True, 'local_updated': False, 'api_status': 'sent'}, retry
