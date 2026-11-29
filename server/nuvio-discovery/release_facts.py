"""Read the same release classification for badges, Library and indexed Discover filters."""

import json


FIRST_RUN_DAYS = 90


def facts_cte(*, attached=False, selected=False):
    prefix = "releases." if attached else ""
    dates = prefix + "movie_release"
    signals = prefix + "movie_signal"
    finished = prefix + "movie_release_final"
    # Keep lookups on a visible page proportional to its size. Calendar rows
    # can arrive before a title's IMDb/TMDB cross-reference has been resolved.
    wanted = ", wanted(uid) AS (SELECT value FROM json_each(?))" if selected else ""
    dated_filter = (" WHERE imdb_id IN wanted OR tmdb_id IN "
                    "(SELECT substr(uid,6) FROM wanted WHERE uid LIKE 'tmdb:%')") if selected else ""
    signal_filter = " AND content_id IN wanted" if selected else ""
    final_filter = " WHERE content_id IN wanted" if selected else ""
    return f"""WITH clock(day,instant) AS (SELECT date(ts,'unixepoch'),ts FROM (SELECT ? AS ts)){wanted},
        records AS (
            SELECT tmdb_id,imdb_id,theatrical_date,home_date,age_rating,home_checked_on,original_year
            FROM {dates}{dated_filter}
            UNION ALL
            SELECT CASE WHEN s.uid LIKE 'tmdb:%' THEN substr(s.uid,6) END,
                   CASE WHEN s.uid LIKE 'tt%' THEN s.uid END,NULL,NULL,NULL,NULL,NULL
            FROM (SELECT DISTINCT content_id AS uid FROM {signals}
                  WHERE kind IN ('home','cinema'){signal_filter}
                  UNION SELECT content_id FROM {finished}{final_filter}) s
            WHERE NOT EXISTS (SELECT 1 FROM {dates} r WHERE r.imdb_id=s.uid)
              AND NOT EXISTS (SELECT 1 FROM {dates} r WHERE s.uid LIKE 'tmdb:%' AND r.tmdb_id=substr(s.uid,6))
        ), evidence AS (
            SELECT r.*,clock.day,
                   (home_date<=clock.day AND home_checked_on>=home_date)
                       OR EXISTS (SELECT 1 FROM {signals}
                                  WHERE content_id IN (r.imdb_id,'tmdb:'||r.tmdb_id) AND kind='home'
                                    AND day<=clock.day AND (valid_until IS NULL OR valid_until>=clock.day))
                       AS home_confirmed,
                   EXISTS (SELECT 1 FROM {finished} WHERE content_id IN (r.imdb_id,'tmdb:'||r.tmdb_id))
                       AS release_final,
                   (SELECT max(coalesce(s.expires_at,unixepoch(s.valid_until,'+1 day'))) FROM {signals} s
                    WHERE content_id IN (r.imdb_id,'tmdb:'||r.tmdb_id) AND kind='cinema'
                      AND s.day<=clock.day AND s.valid_until>=clock.day
                      AND (s.expires_at IS NULL OR s.expires_at>clock.instant)
                      -- Unlike the Nordisk Film program, a US screening carries
                      -- no premiere date. Check the film's independent opening,
                      -- including at the local midnight boundary and for reissues.
                      AND (s.source NOT GLOB 'scenef-*' OR
                           r.theatrical_date BETWEEN date(s.day,'-{FIRST_RUN_DAYS} days') AND s.day)
                   ) AS cinema_end
            FROM records r CROSS JOIN clock
        ), classified AS (
            SELECT *, CASE WHEN home_confirmed OR release_final THEN 'home'
                           WHEN original_year<CAST(substr(day,1,4) AS INTEGER)-1 THEN 'home'
                           WHEN cinema_end IS NOT NULL AND
                                (theatrical_date IS NULL OR theatrical_date>=date(day,'-180 days'))
                                THEN 'cinema'
                           WHEN theatrical_date<=day OR home_date<=day THEN 'home'
                           WHEN theatrical_date>day OR home_date>day THEN 'upcoming'
                           ELSE 'unknown' END AS status
            FROM evidence
        ) """


def cached_releases(db, ids, instant, *, attached=False):
    if not ids:
        return {}
    query = facts_cte(attached=attached, selected=True) + """
        SELECT imdb_id,tmdb_id,theatrical_date,
               CASE WHEN (home_date>day AND NOT release_final AND NOT coalesce(home_confirmed,0)) OR
                         (home_date<=day AND home_checked_on>=home_date) THEN home_date END,
               age_rating,home_confirmed,date(cinema_end-1,'unixepoch'),
               CASE WHEN cinema_end%86400<>0 THEN strftime('%Y-%m-%dT%H:%M:%SZ',cinema_end,'unixepoch') END,
               status FROM classified
    """
    records = {}
    for imdb, tmdb, cinema, home, age, confirmed, until, expires_at, status in db.execute(query, (instant, json.dumps(list(ids)))):
        card = {'status': status}
        if status != 'unknown':
            card['homeConfirmed'] = bool(confirmed)
        if cinema:
            card['cinemaDate'] = cinema
        if home:
            card['homeDate'] = home
        if status == 'cinema':
            card['cinemaUntil'] = until
            if expires_at:
                card['cinemaExpiresAt'] = expires_at
        if age:
            card['ageRating'] = age
        if imdb:
            records[imdb] = (imdb, card)
        if tmdb:
            records['tmdb:' + tmdb] = (imdb, card)
    return records
