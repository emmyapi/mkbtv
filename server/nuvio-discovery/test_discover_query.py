"""Discover must use the full result set for counts, sort and page boundaries."""

import json
from http.client import HTTPConnection
from http.server import ThreadingHTTPServer
from threading import Thread
from datetime import datetime, timezone

import discovery
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import time
import unittest
from unittest.mock import patch

import discover_query as dq
from movie_releases import MovieReleases, write_signals
from library_facts import library_facts


class DiscoverQueries(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.data = Path(temp.name)
        db = sqlite3.connect(self.data / "catalog.sqlite3")
        db.executescript("""
          CREATE TABLE meta(key,value);
          INSERT INTO meta VALUES ('snapshot','day-one');
          CREATE TABLE title(id INTEGER PRIMARY KEY,imdb_id,type,subtype,name,original,year,genres,rating,votes,adult);
          CREATE TABLE acting(person_id,title_id);
          CREATE VIRTUAL TABLE title_search USING fts5(surface,tokenize='trigram');
          CREATE VIRTUAL TABLE person_search USING fts5(surface,tokenize='trigram');
          INSERT INTO title VALUES (1,'tt0000001','movie','movie','Up',NULL,1999,'Adventure',8.0,900,0),
            (2,'tt0000002','movie','movie','Spider-Man 2',NULL,2014,'Action,Sci-Fi',8.9,11,0),
            (3,'tt0000003','movie','movie','Spider-Man 3',NULL,2017,'Drama',9.1,4,0),
            (4,'tt0000004','series','tvSeries','Series',NULL,2017,'Drama',NULL,0,0),
            (5,'tt0000005','movie','movie','Unreleased',NULL,2080,'Drama',NULL,0,0);
          INSERT INTO title_search(rowid,surface) VALUES (1,'up'),(2,'spiderman2'),(3,'spiderman3'),(4,'series'),(5,'unreleased');
          INSERT INTO person_search(rowid,surface) VALUES(42,'reneetest'),(43,'notreneetest');
          INSERT INTO acting VALUES(42,3),(42,4),(43,1);
        """)
        db.commit()
        db.close()
        db = sqlite3.connect(self.data / "feeds.sqlite3")
        db.executescript("""
          CREATE TABLE chart_gap(key,type,skip);
          CREATE TABLE feed(key TEXT PRIMARY KEY,snapshot,updated_at,source);
          CREATE TABLE member(key,type,imdb_id,rank,source_id,name,year,tmdb_id,tmdb_type);
          INSERT INTO member VALUES
           ('hulu','movie','tt0000003',1,'watchmode:13','alt name',2016,880,'movie'),
           ('hulu','series',NULL,2,'watchmode:77','Renée Test Show',2015,77,'tv'),
           ('trending','series','tt0000004',0,'n4','s',2017,NULL,'tv'),
           ('trending','movie','tt0000003',1,'n3','m',2017,NULL,'movie'),
           ('genre:soap','series','tt0000004',1,'n4','s',2017,NULL,'tv');
        """)
        for k in ("hulu", "trending", "genre:soap"):
            db.execute(
                "INSERT INTO feed VALUES(?,?,?,?)",
                (k, "v1", int(time.time()), "watchmode-us-sub" if k == "hulu" else "nuvio-chart"),
            )
        db.commit()
        db.close()

    def call(self, profile=1, resolve=None, releases=None, **params):
        return dq.query_page(params, profile=profile, directory=self.data, resolve=resolve, releases=releases)

    def test_saved_library_only_returns_requested_typed_titles_with_discover_evidence(self):
        releases = MovieReleases(self.data)
        with sqlite3.connect(releases.path) as db:
            db.execute("INSERT INTO movie_release(tmdb_id,imdb_id,home_date,home_checked_on) VALUES ('880','tt0000003','2019-02-01','2020-01-01')")
        with sqlite3.connect(self.data / "catalog.sqlite3") as db:
            db.execute("UPDATE title_search SET surface='spiderman2' || char(10) || 'edderkoppen' WHERE rowid=2")
            db.execute("INSERT INTO title(id,imdb_id,type,year,rating,votes) VALUES(6,'tt0000006','movie',2020,7,12)")
        with sqlite3.connect(self.data / "feeds.sqlite3") as db:
            db.execute("INSERT INTO feed VALUES ('popular','v1',?,'nuvio-chart')", (int(time.time()),))
            db.execute("INSERT INTO member VALUES ('popular','movie',NULL,2,'tmdb:880','Native film',2018,880,'movie')")
            db.execute("INSERT INTO member VALUES ('popular','movie',NULL,5,'tmdb:77','Another film',2020,77,'movie')")
        movie, series = "movie", "series"
        titles = [{"type": kind, "id": uid} for kind, uid in [
            (movie, "tmdb:880"), (series, "tmdb:77"), (movie, "tt0000002"), (series, "tt0000004"),
            (movie, "tt0000006"), (movie, "watchmode:13"), (series, "tt0000003")]]
        def call(keyword=""):
            reply = library_facts({"titles": titles, "keyword": keyword}, self.data, releases)
            self.assertEqual({"hulu", "trending", "popular", "genre:soap"}, set(reply["availableCatalogs"]))
            self.assertTrue(reply["releaseAvailable"])
            facts = {(f["identity"]["type"], f["identity"]["id"]): f for f in reply["facts"]}
            self.assertEqual({(t["type"], t["id"]) for t in titles}, set(facts))
            return facts

        with patch.object(releases, "lookup", wraps=releases.lookup) as lookup:
            facts = call("Renée Test")
            lookup.assert_not_called()
        film = facts[movie, "tmdb:880"]
        self.assertEqual(("tt0000003", 2017, 9.1, 4), (film["imdbId"], film["year"], film["rating"], film["votes"]))
        self.assertEqual({"hulu": 1, "popular": 2, "trending": 1}, film["ranks"])
        self.assertEqual({"status": "home", "homeConfirmed": True, "homeDate": "2019-02-01"}, film["release"])
        self.assertEqual(film["ranks"], facts[movie, "watchmode:13"]["ranks"])
        self.assertEqual({"hulu": 2}, facts[series, "tmdb:77"]["ranks"])
        self.assertNotIn("release", facts[series, "tmdb:77"])
        self.assertEqual(["Drama", "Soap"], facts[series, "tt0000004"]["genres"])
        self.assertEqual({}, facts[series, "tt0000003"]["ranks"])
        self.assertTrue(film["keywordMatch"])  # exact credited cast name
        self.assertTrue(facts[series, "tmdb:77"]["keywordMatch"])  # native title
        self.assertFalse(call("Renée")[movie, "tmdb:880"]["keywordMatch"])
        self.assertTrue(call("EDDER-KOP")[movie, "tt0000002"]["keywordMatch"])  # normalized alias substring
        self.assertTrue(call("ed")[movie, "tt0000002"]["keywordMatch"])
        self.assertFalse(facts[movie, "tt0000006"]["keywordMatch"])
        self.assertGreater(film["weightedRating"], 0.0)

    def test_saved_library_preserves_a_certificate_without_a_known_release_stage(self):
        releases = MovieReleases(self.data)
        with sqlite3.connect(releases.path) as db:
            db.execute("INSERT INTO movie_release(tmdb_id,imdb_id,age_rating) VALUES ('1','tt0000001','PG')")
        reply = library_facts({"titles": [{"type": "movie", "id": "tt0000001"}]}, self.data, releases)
        self.assertEqual({"status": "unknown", "ageRating": "PG"}, reply["facts"][0]["release"])

    def test_saved_library_release_aliases_and_publication_change_only_with_facts(self):
        releases = MovieReleases(self.data)
        request = {"titles": [{"type": "movie", "id": "tt0000003", "tmdbId": 42},
                              {"type": "movie", "id": "tmdb:42"}]}
        with sqlite3.connect(self.data / "feeds.sqlite3") as db:
            db.execute("INSERT INTO feed VALUES ('popular','v1',?,'nuvio-chart')", (int(time.time()),))
            db.execute("INSERT INTO member VALUES ('popular','movie',NULL,2,'tmdb:42','Native film',2014,42,'movie')")
        baseline = library_facts(request, self.data, releases)
        with patch("movie_releases.fetch_dates", return_value=("42", "tt0000002", None, "2014-01-01", None)):
            releases._refresh("tt0000002")
            with sqlite3.connect(releases.path) as db:
                db.execute("DELETE FROM movie_release_check")
            reread = library_facts(request, self.data, releases)
            releases._refresh("tt0000002")
        self.assertNotEqual(baseline["snapshot"], reread["snapshot"])
        self.assertEqual(reread, library_facts(request, self.data, releases))
        self.assertNotIn("release", reread["facts"][0])
        self.assertNotIn("popular", reread["facts"][0]["ranks"])
        self.assertEqual(2, reread["facts"][1]["ranks"]["popular"])
        self.assertEqual(("tt0000002", 8.9, "home"), (
            reread["facts"][1]["imdbId"], reread["facts"][1]["rating"], reread["facts"][1]["release"]["status"]))

    def test_saved_library_excludes_stale_feeds_and_ambiguous_native_links(self):
        with sqlite3.connect(self.data / "feeds.sqlite3") as db:
            db.execute("INSERT INTO member VALUES ('trending','movie','tt0000002',5,'tt0000002','Spider-Man 2',2014,880,'movie')")
            db.execute("INSERT INTO member VALUES ('trending','movie',NULL,1,'tmdb:100','Native film',2014,100,'movie')")
        titles = [{"type": "movie", "id": "tmdb:880"}, {"type": "movie", "id": "tt0000003", "tmdbId": 100}]
        facts = library_facts({"titles": titles}, self.data)["facts"]
        self.assertIsNone(facts[0]["imdbId"])
        self.assertEqual({}, facts[0]["ranks"])
        self.assertEqual({"hulu": 1, "trending": 1}, facts[1]["ranks"])
        with sqlite3.connect(self.data / "feeds.sqlite3") as db:
            db.execute("UPDATE feed SET updated_at=0 WHERE key='hulu'")
        refreshed = library_facts({"titles": titles}, self.data)
        self.assertNotIn("hulu", refreshed["availableCatalogs"])
        self.assertEqual("tt0000002", refreshed["facts"][0]["imdbId"])

    def test_saved_watched_aliases_are_typed_verified_and_skip_conflicts(self):
        with sqlite3.connect(self.data / "feeds.sqlite3") as db:
            db.execute("INSERT INTO member VALUES ('trending','series','tt0000004',3,'tmdb:880','TV',2017,880,'tv')")
            db.execute("INSERT INTO member VALUES ('trending','movie',NULL,4,'tmdb:123','Other',2017,123,'movie')")
        releases = MovieReleases(self.data)
        with sqlite3.connect(releases.path) as db:
            db.execute("INSERT INTO movie_release(tmdb_id,imdb_id) VALUES ('444','tt0000002')")
        request = {"titles": [{"type": "movie", "id": "tt0000003", "tmdbId": 123},
                              {"type": "series", "id": "tt0000004"}, {"type": "movie", "id": "tt0000002"},
                              {"type": "series", "id": "tt0000002"}, {"type": "movie", "id": "tmdb:880"}]}
        def read_aliases():
            return {(f["identity"]["type"], f["identity"]["id"]): f["aliases"]
                    for f in library_facts(request, self.data, releases)["facts"]}

        aliases = read_aliases()
        self.assertEqual(["tmdb:880", "watchmode:13"], aliases["movie", "tt0000003"])
        self.assertEqual(["tmdb:880"], aliases["series", "tt0000004"])
        self.assertEqual(["tmdb:444"], aliases["movie", "tt0000002"])
        self.assertEqual([], aliases["series", "tt0000002"])
        self.assertEqual(["tt0000003", "watchmode:13"], aliases["movie", "tmdb:880"])
        with sqlite3.connect(self.data / "feeds.sqlite3") as db:
            db.execute("INSERT INTO member VALUES ('trending','movie','tt0000001',8,'watchmode:13','Conflict',1999,880,'movie')")
        aliases = read_aliases()
        self.assertEqual([], aliases["movie", "tt0000003"])
        self.assertEqual(["tmdb:880"], aliases["series", "tt0000004"])
        self.assertEqual([], aliases["movie", "tmdb:880"])

    def test_watched_tmdb_alias_can_resolve_from_typed_metadata_cache(self):
        request = {"titles": [{"type": kind, "id": "tmdb:321"} for kind in ("movie", "series")]}
        cache = {("movie", "tmdb:321"): "tt0000001"}
        reply = library_facts(request, self.data, cached_imdb=lambda kind, uid: cache.get((kind, uid)))
        aliases = {f["identity"]["type"]: f["aliases"] for f in reply["facts"]}
        self.assertEqual({"movie": ["tt0000001"], "series": []}, aliases)

    def test_known_release_filter_precedes_counts_sort_and_paging(self):
        releases = MovieReleases(self.data)
        today = datetime.now(timezone.utc).date().isoformat()
        with sqlite3.connect(releases.path) as db:
            db.executemany("INSERT INTO movie_release(tmdb_id,imdb_id,theatrical_date,home_date) VALUES(?,?,?,?)", [
                ("1", "tt0000001", "1999-01-01", today),
                ("2", "tt0000002", today, "2999-01-01"),
                ("880", "tt0000003", None, "2020-01-01"),
                ("77", None, None, "2020-01-01"),  # Shared numeric TMDB movie/TV namespace.
                ("5", "tt0000005", "2999-01-02", None),
                ("99", None, today, None),
            ])
            db.executemany("INSERT INTO movie_signal(content_id,source,kind,day,valid_until) VALUES (?,'shows','cinema',?,?)",
                           [(uid, today, today) for uid in ('tt0000002', 'tmdb:99')])
        with sqlite3.connect(self.data / "feeds.sqlite3") as db:
            db.execute("INSERT INTO member VALUES ('hulu','movie',NULL,3,'watchmode:99','Native',2024,99,'movie')")
        params = dict(releases=releases, releaseWindow="home", limit=1)
        first = self.call(**params)
        self.assertEqual((2, 1, ["tt0000003"]), (first["total"], first["next_offset"], [m["id"] for m in first["metas"]]))
        with sqlite3.connect(releases.path) as db:
            db.execute("INSERT INTO movie_release(tmdb_id,imdb_id,home_date) VALUES ('888','tt0000888','2020-01-01')")
        last = self.call(**params, offset=1, snapshot=first["snapshot"])
        self.assertEqual((None, ["tt0000001"]), (last["next_offset"], [m["id"] for m in last["metas"]]))
        self.assertEqual(["tmdb:99", "tt0000002"], [m["id"] for m in self.call(
            releases=releases, releaseWindow="cinema", sort="title")["metas"]])
        self.assertEqual(["tmdb:99"], [m["id"] for m in self.call(
            releases=releases, releaseWindow="cinema", catalog="hulu")["metas"]])
        self.assertEqual(0, self.call(**params, type="series")["total"])
        self.assertEqual(1, self.call(**params, keyword="Spider", watch="unwatched",
                                      watched_movies=["tt0000002"])["total"])
        with sqlite3.connect(releases.path) as db:
            db.execute("UPDATE movie_release SET home_date=NULL WHERE tmdb_id='1'")
            db.execute("UPDATE movie_release SET home_date=?,home_checked_on=? WHERE tmdb_id='2'", (today,today))
        with self.assertRaises(dq.QueryError) as changed:
            self.call(**params, offset=1, snapshot=first["snapshot"])
        self.assertEqual(409, changed.exception.status)

    def test_cold_missing_and_undated_movies_participate_in_counts_and_pagination(self):
        releases = MovieReleases(self.data)
        with sqlite3.connect(releases.path) as db:
            db.execute("INSERT INTO movie_release(tmdb_id,imdb_id) VALUES ('1','tt0000001')")
        with sqlite3.connect(self.data / "feeds.sqlite3") as db:
            db.executemany("INSERT INTO member VALUES ('hulu','movie',NULL,3,?,?,?,NULL,NULL)", [
                ("watchmode:8", "Undated", None), ("watchmode:9", "Future", 2080)])
        params = dict(releases=releases, releaseWindow="home", sort="title", limit=2)
        first = self.call(**params)
        self.assertEqual((4, 2), (first["total"], first["next_offset"]))
        self.assertEqual(["tt0000002", "tt0000003"], [m["id"] for m in first["metas"]])
        with sqlite3.connect(releases.path) as db:
            # Confirming home distribution changes no membership and keeps pagination valid.
            db.execute("UPDATE movie_release SET home_date='2000-01-01' WHERE tmdb_id='1'")
        second = self.call(**params, offset=2, snapshot=first["snapshot"])
        self.assertEqual((4, None), (second["total"], second["next_offset"]))
        self.assertEqual(["watchmode:8", "tt0000001"], [m["id"] for m in second["metas"]])
        announced = self.call(releases=releases, releaseWindow="upcoming", sort="title")
        self.assertEqual(["watchmode:9", "tt0000005"], [m["id"] for m in announced["metas"]])
        self.assertFalse(self.call(releases=releases, releaseWindow="cinema")["metas"])
        with sqlite3.connect(releases.path) as db:
            db.execute("INSERT INTO movie_release(tmdb_id,imdb_id,theatrical_date) VALUES ('2','tt0000002','2001-01-01')")
        unchanged = self.call(**params, offset=2, snapshot=first["snapshot"])
        self.assertEqual(second["snapshot"], unchanged["snapshot"])

    def test_first_run_and_home_override_match_search_filter_and_saved_library_before_date_lookup(self):
        releases = MovieReleases(self.data)
        today = datetime.now(timezone.utc).date().isoformat()
        uid = "tt0000002"
        with sqlite3.connect(releases.path) as db:
            db.execute("INSERT INTO movie_signal(content_id,source,kind,day,valid_until) VALUES (?,'shows','cinema',?,?)", (uid, today, today))
        query = dict(releases=releases, releaseWindow="cinema", type="movie")
        page = self.call(**query)
        self.assertEqual([uid], [m["id"] for m in page["metas"]])
        expected = {"status": "cinema", "homeConfirmed": False, "cinemaUntil": today}
        self.assertEqual(expected, page["movieReleases"][uid])
        request = {"titles": [{"type": "movie", "id": uid}]}
        self.assertEqual(expected, library_facts(request, self.data, releases)["facts"][0]["release"])
        with sqlite3.connect(releases.path) as db:
            db.execute("INSERT INTO movie_signal(content_id,source,kind,day,valid_until) VALUES (?,'foreign-store','home',?,NULL)", (uid, today))
        self.assertEqual(0, self.call(**query)["total"])
        self.assertEqual({"status":"home", "homeConfirmed":True}, releases.lookup([uid])["releases"][uid])
        released = self.call(releases=releases, releaseWindow="home", type="movie")
        self.assertIn(uid, [m["id"] for m in released["metas"]])

    def test_us_last_performance_expires_in_search_and_library_without_a_source_refresh(self):
        releases = MovieReleases(self.data)
        uid = 'tt0000002'
        cutoff = datetime(2026, 11, 29, 7, 15, tzinfo=timezone.utc)
        stamp = int(cutoff.timestamp())
        with sqlite3.connect(releases.path) as db:
            # California is still on November 28, exactly 90 local days after opening.
            db.execute("INSERT INTO movie_release(tmdb_id,imdb_id,theatrical_date) VALUES ('2',?,'2026-08-30')", (uid,))
            write_signals(db, 'scenef-la-central', [(uid,'cinema','2026-11-28','2026-11-29',stamp)], '2026-11-29')
        library_request = {'titles':[{'type':'movie','id':uid}]}
        snapshots = []
        for moment, status in ((stamp-1, 'cinema'), (stamp, 'home'), (stamp+2700, 'home')):
            now = datetime.fromtimestamp(moment, timezone.utc)
            with patch('discover_query.datetime', wraps=datetime) as dc, patch('library_facts.datetime', wraps=datetime) as lc, \
                    patch('movie_releases.time.time', return_value=moment):
                dc.now.return_value = lc.now.return_value = now
                cinema = self.call(releases=releases, releaseWindow='cinema', type='movie')
                self.assertEqual(status == 'cinema', uid in [m['id'] for m in cinema['metas']])
                library = library_facts(library_request, self.data, releases)
                card = library['facts'][0]['release']
                self.assertEqual(card, releases.lookup([uid], enqueue=False)['releases'][uid])
                self.assertEqual(status, card['status'])
                if status == 'cinema':
                    self.assertEqual('2026-11-29T07:15:00Z', card['cinemaExpiresAt'])
                    self.assertEqual(card, cinema['movieReleases'][uid])
                else:
                    self.assertNotIn('cinemaExpiresAt', card)
                snapshots.append(library['snapshot'])
        self.assertNotEqual(snapshots[0], snapshots[1])
        self.assertEqual(snapshots[1], snapshots[2])

    def test_announced_matches_only_known_future_windows_before_paging(self):
        releases = MovieReleases(self.data)
        today = datetime.now(timezone.utc).date().isoformat()
        with sqlite3.connect(releases.path) as db:
            db.executemany("INSERT INTO movie_release(tmdb_id,imdb_id,theatrical_date,home_date) VALUES(?,?,?,?)", [
                ("1", "tt0000001", None, None),               # No evidence
                ("2", "tt0000002", today, "2999-01-01"),      # In cinemas
                ("880", "tt0000003", "2999-01-01", today),    # Already at home
                ("5", "tt0000005", "2999-01-02", "2999-02-01"),
                ("98", None, "2999-01-03", None),             # Only a cinema opening
                ("99", None, None, "2999-01-01"),             # Straight to streaming
                ("77", None, "2999-01-01", None),             # The feed's series shares this TMDB number
            ])
        with sqlite3.connect(self.data / "feeds.sqlite3") as db:
            db.executemany("INSERT INTO member VALUES ('hulu','movie',NULL,3,?,?,2080,?,'movie')", [
                ('watchmode:98', 'Cinema', 98), ('watchmode:99', 'Digital', 99)
            ])
        request = dict(releases=releases, releaseWindow="upcoming", sort="title", hide_unreleased=True, limit=2)
        first = self.call(**request)
        self.assertEqual((3, 2, ["tmdb:98", "tmdb:99"]),
                         (first["total"], first["next_offset"], [m["id"] for m in first["metas"]]))
        second = self.call(**request, offset=2, snapshot=first["snapshot"])
        self.assertEqual((None, ["tt0000005"]), (second["next_offset"], [m["id"] for m in second["metas"]]))
        with sqlite3.connect(releases.path) as db:
            db.execute("UPDATE movie_release SET theatrical_date=? WHERE tmdb_id='5'", (today,))
        with self.assertRaises(dq.QueryError) as changed:
            self.call(**request, offset=2, snapshot=first["snapshot"])
        self.assertEqual(409, changed.exception.status)

    def test_announced_private_watch_filter_never_queues_candidates(self):
        releases = MovieReleases(self.data)
        with patch.object(releases, "lookup", return_value={"pending": True}) as lookup:
            result = self.call(releases=releases, releaseWindow="upcoming", hide_unreleased=True,
                               watch="watched", watched_movies=["tt0000999"])
            self.assertEqual((0, False), (result["total"], result["releasePending"]))
            lookup.assert_not_called()

    def test_broad_announced_warms_this_year_and_next_year_within_one_public_batch(self):
        releases = MovieReleases(self.data)
        year = datetime.now(timezone.utc).year
        current = {f"tt{n:07d}" for n in range(100, 130)}
        future = {f"tt{n:07d}" for n in range(200, 230)}
        with sqlite3.connect(self.data / "catalog.sqlite3") as db:
            db.executemany("INSERT INTO title(id,imdb_id,type,year) VALUES(?,?,'movie',?)",
                           [(int(uid[2:]), uid, year) for uid in current] +
                           [(int(uid[2:]), uid, year + 1) for uid in future])
        with patch.object(releases, "lookup", return_value={"pending": True}) as lookup:
            result = self.call(releases=releases, releaseWindow="upcoming")
            self.assertEqual((31, True), (result["total"], result["releasePending"]))
            lookup.assert_called_once()
            ids = lookup.call_args.args[0]
            self.assertEqual(24, len(ids))
            self.assertEqual((12, 12), (len(current.intersection(ids)), len(future.intersection(ids))))

    def test_filtered_cold_context_only_reads_private_page_from_cache_and_warms_public_search(self):
        releases = MovieReleases(self.data)
        with patch.object(releases, "lookup", wraps=releases.lookup) as lookup:
            result = self.call(releases=releases, releaseWindow="home", keyword="Spider", watch="watched",
                               watched_movies=["tt0000002", "tt0000999"])
            self.assertEqual((1, False), (result["total"], result["releasePending"]))
            self.assertEqual({}, result["movieReleases"])
            lookup.assert_not_called()  # Badges read the same SQLite snapshot as the filter.
            lookup.reset_mock()
            self.assertEqual(6, self.call(releases=releases)["total"])
            self.assertFalse(self.call(releases=releases, releaseWindow="home", type="series")["releasePending"])
            lookup.assert_not_called()
        with sqlite3.connect(releases.path) as db:
            db.execute("INSERT INTO movie_release_check VALUES ('tt0000002',?)", (int(time.time()) + 3600,))
        with patch.object(releases, "lookup", return_value={"pending": False}) as lookup:
            self.call(releases=releases, releaseWindow="home", keyword="Spider")
            lookup.assert_called_once_with(["tt0000003"])
        with sqlite3.connect(self.data / "catalog.sqlite3") as db:
            db.executemany("INSERT INTO title(id,imdb_id,type,name,votes) VALUES(?,?,'movie','Test',?)",
                           [(n, f"tt{n:07d}", n) for n in range(10, 110)])
        with patch.object(releases, "lookup", side_effect=sqlite3.OperationalError("cache busy")) as lookup:
            result = self.call(releases=releases, releaseWindow="home")
            self.assertFalse(result["releasePending"])
            self.assertEqual(24, len(lookup.call_args.args[0]))

    def test_watch_filtered_page_labels_read_only_its_visible_movies_from_cache(self):
        releases = MovieReleases(self.data)
        with sqlite3.connect(releases.path) as db:
            db.execute("INSERT INTO movie_release(tmdb_id,imdb_id,home_date,home_checked_on) VALUES ('2','tt0000002','2020-01-01','2020-01-02')")
        request = dict(watch="watched", watched_movies=["tt0000002", "tt0000003"],
                       watched_series=["tt0000004"], sort="title", limit=1)
        with patch.object(releases, "lookup", wraps=releases.lookup) as lookup:
            series_page = self.call(releases=releases, **request)
            self.assertNotIn("movieReleases", series_page)
            lookup.assert_not_called()
            movie_page = self.call(releases=releases, offset=1, snapshot=series_page["snapshot"], **request)
            lookup.assert_called_once_with(["tt0000002"], enqueue=False)
            self.assertEqual({"tt0000002": {"status": "home", "homeConfirmed": True, "homeDate": "2020-01-01"}},
                             movie_page["movieReleases"])
        with patch.object(releases, "lookup", side_effect=sqlite3.OperationalError("cache busy")) as lookup:
            result = self.call(releases=releases, watch="unwatched", watched_movies=["tt0000002"])
            self.assertEqual(5, result["total"])
            self.assertNotIn("movieReleases", result)
            self.assertFalse(lookup.call_args.kwargs["enqueue"])

    def test_global_order_before_paging_and_stable_end(self):
        all_items = self.call(sort="top_rated")
        page = self.call(sort="top_rated", limit=1)
        self.assertEqual(6, page["total"])
        self.assertEqual("Spider-Man 2", page["metas"][0]["name"])
        self.assertEqual(
            all_items["metas"][1:], self.call(sort="top_rated", offset=1, snapshot=page["snapshot"])["metas"]
        )
        self.assertIsNone(self.call(sort="top_rated", offset=5, snapshot=page["snapshot"])["next_offset"])

    def test_highest_rated_regularizes_sparse_votes_without_changing_ratings_or_counts(self):
        with sqlite3.connect(self.data / "catalog.sqlite3") as db:
            db.executemany("UPDATE title SET rating=?,votes=? WHERE id=?", [
                (8.4, 600000, 1), (10.0, 1, 2), (6.0, 90000, 3), (4.0, 20, 4)
            ])
        result = self.call(type="movie", sort="top_rated")
        self.assertEqual([("Up", "8.4"), ("Spider-Man 2", "10.0"), ("Spider-Man 3", "6.0"),
                          ("Unreleased", None)], [(m["name"], m.get("imdbRating")) for m in result["metas"]])
        self.assertEqual(["Spider-Man 2"], [m["name"] for m in self.call(
            type="movie", min_rating=9, sort="top_rated")["metas"]])

    def test_chart_order_survives_filtering_paging_and_chart_refresh(self):
        with sqlite3.connect(self.data / "feeds.sqlite3") as db:
            db.execute("INSERT INTO feed VALUES ('imdb-top-250','chart-a',?,'imdb')", (int(time.time()),))
            db.executemany("INSERT INTO member VALUES ('imdb-top-250',?,?,?,?,?,2017,NULL,NULL)", [
                ("movie","tt0000003",99,"tt0000003","Spider-Man 3"),
                ("movie","tt0000002",215,"tt0000002","Spider-Man 2"),
                ("series","tt0000004",1,"tt0000004","Series")
            ])
        first = self.call(sort="top_rated", type="movie", limit=1)
        self.assertEqual("Spider-Man 3", first["metas"][0]["name"])
        second = self.call(sort="top_rated", type="movie", offset=1, snapshot=first["snapshot"])
        self.assertEqual(["Spider-Man 2","Up","Unreleased"], [m["name"] for m in second["metas"]])
        self.assertEqual(["Spider-Man 3","Spider-Man 2"], [m["name"] for m in self.call(
            keyword="Spider-Man", sort="top_rated")["metas"]])
        mixed = self.call(sort="top_rated")
        self.assertEqual(["Series","Spider-Man 3","Spider-Man 2"], [m["name"] for m in mixed["metas"][:3]])
        self.assertEqual("Spider-Man 3", self.call(catalog="hulu", sort="top_rated")["metas"][0]["name"])
        with sqlite3.connect(self.data / "feeds.sqlite3") as db:
            db.execute("UPDATE feed SET snapshot='chart-b' WHERE key='imdb-top-250'")
        with self.assertRaises(dq.QueryError) as changed:
            self.call(sort="top_rated", type="movie", offset=1, snapshot=first["snapshot"])
        self.assertEqual(409, changed.exception.status)

    def test_titles_cast_and_combined_filters(self):
        r = self.call(
            keyword="Spider man",
            type="movie",
            year_min=2010,
            year_max=2019,
            genre="Science Fiction",
            min_rating=8,
        )
        self.assertEqual(["Spider-Man 2"], [x["name"] for x in r["metas"]])
        self.assertEqual(3, self.call(keyword="RENÉE TEST")["total"])
        self.assertEqual(1, self.call(keyword="UP")["total"])
        self.assertEqual(0, self.call(keyword="%_")["total"])
        self.assertEqual(1, self.call(genre="Soap")["total"])
        self.assertEqual(5, self.call(hide_unreleased=True)["total"])

    def test_named_catalog_includes_native_ids_and_credits(self):
        r = self.call(catalog="hulu")
        self.assertEqual(["tt0000003", "tmdb:77"], [x["id"] for x in r["metas"]])
        self.assertIn("Watchmode", r["coverage"])
        self.assertEqual(1, self.call(catalog="hulu", type="series", keyword="Renée Test")["total"])
        self.assertEqual(1, self.call(catalog="hulu", min_rating=8)["total"])
        self.assertEqual(0, self.call(catalog="hulu", genre="Action")["total"])

    def test_named_selection_has_its_own_source_credit(self):
        with sqlite3.connect(self.data / "feeds.sqlite3") as db:
            db.execute("UPDATE feed SET source='justwatch-nuvio-us-sample' WHERE key='hulu'")
        r = self.call(catalog="hulu")
        self.assertEqual(2, r["total"])
        self.assertIn("250 movies", r["coverage"])
        self.assertNotIn("Watchmode", r["coverage"])

    def test_ranked_then_remaining_across_boundary(self):
        first = self.call(sort="trending", limit=1)
        self.assertEqual(first, self.call(limit=1))
        self.assertEqual(6, first["total"])
        second = self.call(sort="trending", offset=1, limit=2, snapshot=first["snapshot"])
        self.assertEqual(["Spider-Man 3", "Up"], [x["name"] for x in second["metas"]])
        self.assertEqual(2, self.call(catalog="trending", sort="trending")["total"])
        self.assertEqual(2, self.call(catalog="hulu", sort="trending")["total"])
        with sqlite3.connect(self.data / "feeds.sqlite3") as db:
            db.execute("INSERT INTO chart_gap VALUES ('trending','movie',320)")
        self.assertIn("empty pages", self.call(type="movie", sort="trending")["coverage"])
        self.assertNotIn("coverage", self.call(type="series", catalog="trending"))

    def test_profile_and_changed_data_reject_old_pages(self):
        page = self.call(limit=1)
        for request in ({"profile": 2}, {"genre": "Drama"}):
            with self.assertRaises(dq.QueryError) as ex:
                self.call(offset=1, snapshot=page["snapshot"], **request)
            self.assertEqual(409, ex.exception.status)
        db = sqlite3.connect(self.data / "catalog.sqlite3")
        db.execute("UPDATE meta SET value='two'")
        db.commit()
        db.close()
        with self.assertRaises(dq.QueryError):
            self.call(offset=1, snapshot=page["snapshot"])

    def test_private_watch_sets_and_missing_feed(self):
        request = {"watch": "watched", "watched_movies": ["tmdb:880"]}
        self.assertEqual(
            ["Spider-Man 3"],
            [x["name"] for x in self.call(resolve=lambda *_: "tt0000003", **request)["metas"]],
        )
        self.assertEqual(0, self.call(watch="watched", watched_series=["tt0000003"])["total"])
        with self.assertRaises(dq.QueryError) as ex:
            self.call(catalog="netflix")
        self.assertEqual("catalog_unavailable", ex.exception.code)
        with self.assertRaises(dq.QueryError):
            self.call(**request)
        with patch("discover_query.time.time", return_value=time.time() + 31 * 86400):
            with self.assertRaises(dq.QueryError):
                self.call(catalog="hulu")

    def test_genre_and_profile_status_for_native_ids(self):
        with sqlite3.connect(self.data / "feeds.sqlite3") as db:
            db.execute("INSERT INTO member VALUES ('genre:soap','series',NULL,2,'n77','native',2015,77,'tv')")
        page = self.call(
            catalog="hulu",
            genre="Soap",
            watch="watched",
            watched_series=["tmdb:77"],
            resolve=lambda kind, uid: uid,
        )
        self.assertEqual(["tmdb:77"], [item["id"] for item in page["metas"]])
        with self.assertRaises(dq.QueryError) as ex:
            self.call(
                catalog="hulu",
                genre="Soap",
                watch="watched",
                watched_series=["tmdb:77"],
                resolve=lambda *_: "tt0000004",
                snapshot=page["snapshot"],
            )
        self.assertEqual(409, ex.exception.status)

    def test_cross_feed_id_and_expired_native_title(self):
        self.assertEqual(1, self.call(keyword="Renée Test Show")["total"])
        with sqlite3.connect(self.data / "feeds.sqlite3") as db:
            db.execute(
                "INSERT INTO member VALUES ('trending','series','tt0000004',5,'n22','other name',2015,77,'tv')"
            )
        self.assertEqual(5, self.call()["total"])
        self.assertIn("tt0000004", [m["id"] for m in self.call(catalog="hulu")["metas"]])
        with sqlite3.connect(self.data / "feeds.sqlite3") as db:
            db.execute("DELETE FROM member WHERE source_id='n22'")
        with patch("discover_query.time.time", return_value=time.time() + 31 * 86400):
            self.assertEqual(5, self.call()["total"])

    def test_http_authentication_validation_and_paging(self):
        (self.data / "config.json").write_text(json.dumps({"tokens": {"1": "unitA", "2": "unitB"}}))
        releases = MovieReleases(self.data)
        with sqlite3.connect(releases.path) as db:
            db.execute("INSERT INTO movie_release(tmdb_id,imdb_id,theatrical_date,home_date,home_checked_on)"
                       " VALUES ('42','tt0000042','1998-01-01','1998-08-01','1998-08-02')")
        server = ThreadingHTTPServer(("127.0.0.1", 0), discovery.handler_for(self.data, self.data, releases=releases))
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(thread.join)
        self.addCleanup(server.shutdown)

        def post(token, query, mime="application/json", resource="discover.json"):
            http = HTTPConnection(*server.server_address, timeout=5)
            try:
                http.request("POST", f"/{token}/{resource}", json.dumps(query), {"Content-Type": mime})
                response = http.getresponse()
                self.assertEqual("close", response.getheader("Connection"))
                return response.status, json.loads(response.read())
            finally:
                http.close()

        with patch.object(dq, "DATA", self.data):
            facts_url = {"resource": "library-facts.json"}
            valid = {"titles": [{"type": "movie", "id": "tt0000003"}], "keyword": "spider man"}
            self.assertEqual(404, post("missing", valid, **facts_url)[0])
            for bad in ({}, {"titles": []}, {"titles": valid["titles"] * 101}, {"titles": [None]},
                        {"titles": [{"id": "tt3", "type": "channel"}]}, {**valid, "profile": 1}):
                self.assertEqual(400, post("unitA", bad, **facts_url)[0])
            status, body = post("unitA", valid, **facts_url)
            self.assertEqual(200, status)
            self.assertEqual([True], [f["keywordMatch"] for f in body["facts"]])
            release_url = {"resource": "movie-releases.json"}
            self.assertEqual(404, post("missing", {"ids": []}, **release_url)[0])
            for bad in ({"ids": ["imdb:42"]}, {"ids": ["tt1"] * 101}, {"ids": [42]}, {"profile": 2, "ids": []}):
                self.assertEqual(400, post("unitA", bad, **release_url)[0])
            status, body = post("unitA", {"ids": ["tt0000042", "tmdb:42", "tt0000001"]}, **release_url)
            self.assertEqual(200, status)
            self.assertEqual({"status": "home", "homeConfirmed": True, "homeDate": "1998-08-01", "cinemaDate": "1998-01-01"},
                             body["releases"]["tt0000042"])
            self.assertEqual(body["releases"]["tt0000042"], body["releases"]["tmdb:42"])
            self.assertEqual({"status": "unknown"}, body["releases"]["tt0000001"])
            self.assertFalse(body["pending"])
            self.assertEqual((200, {"releases": {}, "pending": False}), post("unitB", {"ids": []}, **release_url))
            status, filtered = post("unitA", {"releaseWindow": "home"})
            self.assertEqual((200, 3, False), (status, filtered["total"], filtered["releasePending"]))
            self.assertEqual(404, post("missing", {})[0])
            self.assertEqual(400, post("unitA", {}, "text/plain")[0])
            self.assertEqual(400, post("unitA", {"region": "DK"})[0])
            status, first = post("unitA", {"limit": 1})
            url = first["metas"][0]["poster"]
            self.assertTrue(url.startswith(f"http://127.0.0.1:{server.server_port}/poster/"))
            self.assertNotIn("unitA", url)
            with patch(
                "discovery.PosterArt.resolve",
                return_value=(302, "https://m.media-amazon.com/images/M/test.jpg"),
            ) as lookup:
                poster = HTTPConnection(*server.server_address, timeout=5)
                try:
                    poster.request("GET", "/poster/tt0000001.jpg")
                    image = poster.getresponse()
                    self.assertEqual(302, image.status)
                    self.assertEqual(
                        "https://m.media-amazon.com/images/M/test.jpg", image.getheader("Location")
                    )
                    self.assertEqual(b"", image.read())
                    lookup.assert_called_once_with("tt0000001")
                finally:
                    poster.close()
            self.assertEqual((200, 6, 1), (status, first["total"], first["next_offset"]))
            cursor = {"limit": 1, "offset": 1, "snapshot": first["snapshot"]}
            self.assertEqual(409, post("unitB", cursor)[0])
            self.assertEqual(200, post("unitA", cursor)[0])

    def test_reverse_proxy_posters_use_configured_origin(self):
        server = ThreadingHTTPServer(("127.0.0.1", 0),
                                     discovery.handler_for(self.data, self.data, "https://tv.example.invalid"))
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(thread.join)
        self.addCleanup(server.shutdown)
        (self.data / "config.json").write_text(json.dumps({"tokens": {"1": "unitA"}}))
        with patch.object(dq, "DATA", self.data):
            http = HTTPConnection(*server.server_address, timeout=5)
            try:
                http.request("POST", "/unitA/discover.json", json.dumps({"limit": 1}),
                             {"Content-Type": "application/json", "Host": "untrusted.example.invalid"})
                response = http.getresponse()
                self.assertEqual(200, response.status)
                item = json.loads(response.read())["metas"][0]
                self.assertEqual(f"https://tv.example.invalid/poster/{item['imdb_id']}.jpg", item["poster"])
            finally:
                http.close()

    def test_invalid_input(self):
        for req in (
            {"catalog": "all;drop table"},
            {"limit": 0},
            {"limit": None},
            {"type": "any", "year_min": 2020, "year_max": 2000},
            {"sort": "x"},
            {"releaseWindow": "unknown"},
            {"watch": "watched", "watched_movies": [{}]},
            {"offset": 1},
            {"min_rating": True},
        ):
            with self.subTest(req=req), self.assertRaises(dq.QueryError) as err:
                self.call(**req)
            self.assertEqual(400, err.exception.status)


if __name__ == "__main__":
    unittest.main()
