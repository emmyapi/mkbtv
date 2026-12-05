"""Household-local segment overrides, keyed by canonical title and segment category."""
import re
import time

from profile_store import media_key, transaction


MIN_DURATION_MS = 300_000
MAX_DURATION_MS = 21_600_000
LOCAL_DURATION_TOLERANCE_MS = 1_000
STALE_SUBMISSION_MS = 60_000


def _media_args(body):
    title_type = body.get('type')
    if title_type not in ('movie', 'tv'):
        raise ValueError('invalid_marker')
    imdb, tvdb, tmdb = (body.get(key) for key in ('imdb_id', 'tvdb_id', 'tmdb_id'))
    if sum(value is not None for value in (imdb, tvdb, tmdb)) != 1:
        raise ValueError('invalid_marker')
    if imdb is not None and (not isinstance(imdb, str) or not re.fullmatch(r'tt[0-9]{7,8}', imdb)):
        raise ValueError('invalid_marker')
    if tvdb is not None and (type(tvdb) is not int or not 1 <= tvdb <= 100_000_000):
        raise ValueError('invalid_marker')
    if tmdb is not None and (type(tmdb) is not int or not 1 <= tmdb <= 100_000_000):
        raise ValueError('invalid_marker')
    kind = 'movie' if title_type == 'movie' else 'series'
    uid = imdb if imdb is not None else f'tvdb:{tvdb}' if tvdb is not None else f'tmdb:{tmdb}'
    season, episode = body.get('season'), body.get('episode')
    if title_type == 'movie' and season is None and episode is None:
        season = episode = -1
    elif (title_type != 'tv' or type(season) is not int or not 0 <= season <= 9999
          or type(episode) is not int or not 0 <= episode <= 10_000):
        raise ValueError('invalid_marker')
    return kind, uid, season, episode


def _row(db, body, *, create):
    kind, uid, season, episode = _media_args(body)
    return media_key(db, kind, uid, season, episode, create=create)


def upsert_marker(root, body):
    """Keep one local marker per title and kind. A later recording replaces its times.

    A change after an accepted contribution is marked for one replacement contribution upstream.
    """
    with transaction(root) as db:
        media = _row(db, body, create=True)
        previous = db.execute(
            'SELECT * FROM segment_override WHERE media=? AND segment=?', (media, body['segment'])
        ).fetchone()
        now = time.time_ns() // 1_000_000
        changed = previous is None or any(
            previous[column] != body[field]
            for column, field in (('duration_ms', 'video_duration_ms'), ('start_ms', 'start_ms'), ('end_ms', 'end_ms'))
        )
        if previous is None:
            db.execute(
                """INSERT INTO segment_override
                   (media,segment,duration_ms,start_ms,end_ms,updated_at,api_state)
                   VALUES (?,?,?,?,?,?,'new')""",
                (media, body['segment'], body['video_duration_ms'], body['start_ms'], body['end_ms'], now),
            )
        elif changed:
            api_state = previous['api_state']
            if previous['api_submission_id'] and api_state != 'submitting':
                api_state = 'replacement_pending'
            db.execute(
                """UPDATE segment_override SET duration_ms=?,start_ms=?,end_ms=?,updated_at=?,api_state=?
                   WHERE media=? AND segment=?""",
                (body['video_duration_ms'], body['start_ms'], body['end_ms'], now, api_state, media, body['segment']),
            )
        current = db.execute(
            'SELECT * FROM segment_override WHERE media=? AND segment=?', (media, body['segment'])
        ).fetchone()
        return dict(created=previous is None, changed=changed, state=current['api_state'],
                    submission_id=current['api_submission_id'],
                    submitted_start_ms=current['api_start_ms'], submitted_end_ms=current['api_end_ms'])


def begin_api_submission(root, body, *, confirm_retry=False):
    """Claim one upstream send for the current local times.

    TheIntroDB cannot edit an earlier contribution, so a changed local marker is sent once as a new
    contribution. Identical times are never sent twice, and an unknown outcome needs confirmation.
    """
    with transaction(root) as db:
        media = _row(db, body, create=False)
        if media is None:
            return dict(claimed=False, state='missing', submission_id=None)
        row = db.execute(
            'SELECT * FROM segment_override WHERE media=? AND segment=?', (media, body['segment'])
        ).fetchone()
        if not row:
            return dict(claimed=False, state='missing', submission_id=None)
        state = row['api_state']
        if state == 'submitting':
            started_at = row['api_started_at']
            if started_at is not None and time.time_ns() // 1_000_000 - started_at < STALE_SUBMISSION_MS:
                return dict(claimed=False, state='submitting', submission_id=None)
            db.execute('UPDATE segment_override SET api_state=\'uncertain\',api_started_at=NULL WHERE media=? AND segment=?',
                       (media, body['segment']))
            state = 'uncertain'
        if state == 'uncertain' and not confirm_retry:
            return dict(claimed=False, state='uncertain', submission_id=None)
        current = (row['duration_ms'], row['start_ms'], row['end_ms'])
        submitted = (row['api_duration_ms'], row['api_start_ms'], row['api_end_ms'])
        if row['api_submission_id'] and current == submitted:
            db.execute('UPDATE segment_override SET api_state=\'sent\' WHERE media=? AND segment=?',
                       (media, body['segment']))
            return dict(claimed=False, state='sent', submission_id=row['api_submission_id'])
        db.execute(
            """UPDATE segment_override SET api_state='submitting',api_started_at=?
               WHERE media=? AND segment=?""",
            (time.time_ns() // 1_000_000, media, body['segment']),
        )
        return dict(claimed=True, state='submitting', submission_id=None,
                    correction=bool(row['api_submission_id']))


def record_api_result(root, body, *, state, submission_id=None):
    with transaction(root) as db:
        media = _row(db, body, create=False)
        if media is None:
            return
        row = db.execute(
            'SELECT * FROM segment_override WHERE media=? AND segment=?', (media, body['segment'])
        ).fetchone()
        if not row:
            return
        if submission_id:
            current = (row['duration_ms'], row['start_ms'], row['end_ms'])
            submitted = (body['video_duration_ms'], body['start_ms'], body['end_ms'])
            current_state = 'sent' if current == submitted else 'replacement_pending'
            db.execute(
                """UPDATE segment_override SET api_state=?,api_submission_id=?,api_started_at=NULL,
                   api_duration_ms=?,api_start_ms=?,api_end_ms=?
                   WHERE media=? AND segment=?""",
                (current_state, submission_id, body['video_duration_ms'], body['start_ms'], body['end_ms'], media, body['segment']),
            )
        elif row['api_state'] == 'submitting':
            db.execute('UPDATE segment_override SET api_state=?,api_started_at=NULL WHERE media=? AND segment=?',
                       (state, media, body['segment']))


def local_overrides(root, body):
    """Return local records only for the same title/episode and matching file duration."""
    fields = {'type', 'imdb_id', 'tvdb_id', 'tmdb_id', 'season', 'episode', 'video_duration_ms'}
    if not isinstance(body, dict) or body.keys() - fields or 'type' not in body:
        raise ValueError('invalid_query')
    duration = body.get('video_duration_ms')
    if type(duration) is not int or not MIN_DURATION_MS <= duration <= MAX_DURATION_MS:
        raise ValueError('invalid_query')
    with transaction(root, read_only=True) as db:
        media = _row(db, body, create=False)
        if media is None:
            return {'overrides': []}
        rows = db.execute(
            'SELECT segment,start_ms,end_ms,duration_ms FROM segment_override WHERE media=? ORDER BY segment',
            (media,),
        ).fetchall()
        overrides = [dict(segment=row['segment'], start_ms=row['start_ms'], end_ms=row['end_ms'],
                          video_duration_ms=row['duration_ms'])
                     for row in rows
                     if abs(row['duration_ms'] - duration) <= LOCAL_DURATION_TOLERANCE_MS]
        return {'overrides': overrides}
