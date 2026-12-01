package com.nuvio.tv.core.sync

import com.nuvio.tv.TestPreferencesStore
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class HouseholdPlaybackTest {
    private val movie = HouseholdMedia("movie", "tt1000000")
    private val episode = HouseholdMedia("series", "tt1000001", 1, 1)

    @Test fun pausedBufferingSeekAndDoubleSpeedKeepDistinctClocksAcrossMidnight() {
        val sent = mutableListOf<MeasuredPlayback>()
        val clock = PlaybackMeasurement { _, p -> sent.add(p) }
        val midnight = 1_798_761_600_000L
        fun sample(elapsed: Long, position: Long, playing: Boolean, speed: Float = 1f) =
            clock.sample(movie, "one", position, 120_000L, playing, speed, elapsed, midnight - 500 + elapsed)
        sample(0, 0, true)
        sample(500, 500, true)
        sample(1_000, 1_000, false)
        sample(10_000, 1_000, false)
        sample(12_000, 1_000, true)
        sample(12_500, 1_500, true)
        clock.interrupt(midnight + 12_000)
        sample(13_000, 50_000, true, 2f)
        sample(13_500, 51_000, true, 2f)
        sample(14_000, 52_000, false)
        clock.finish(midnight + 15_000)
        val last = sent.last()
        assertTrue(last.ended)
        assertFalse(last.completed)
        assertEquals(2_500, last.activeMs)
        assertEquals(listOf(listOf(0L, 1_500L), listOf(50_000L, 52_000L)), last.ranges)
        assertEquals(listOf(last.sessionId), sent.map { it.sessionId }.distinct())
        assertEquals((1..last.sequence).toList(), sent.map { it.sequence })
    }

    @Test fun repeatedFootageIsMeasuredTwiceAndCoveredOnce() {
        val sent = mutableListOf<MeasuredPlayback>()
        val clock = PlaybackMeasurement { _, p -> sent.add(p) }
        val samples = listOf(0L, 500L, 1_000L, 0L, 500L, 1_000L)
        samples.forEachIndexed { i, pos -> clock.sample(movie, "file", pos, 200_000L, true, 1f, i * 500L, 1000L + i * 500) }
        clock.finish(5_000)
        assertEquals(2_000, sent.last().activeMs)
        assertEquals(listOf(listOf(0L, 1_000L)), sent.last().ranges)
    }

    @Test fun confirmedSourceSwitchResumeAndRestartStayProfileBoundWithSafeAcks() = runTest {
        val stores = mutableMapOf<Int, TestPreferencesStore>()
        val factory = mockk<ProfileDataStoreFactory>()
        every { factory.get(any(), any()) } answers { stores.getOrPut(firstArg()) { TestPreferencesStore() } }
        val identity = mockk<SyncClientIdentity>()
        every { identity.currentClientId() } returns "device-one"
        fun store() = HouseholdProfileOutbox(factory, identity, true)
        val queue = store()
        val visit = queue.visitNumber(1, "opened")
        assertEquals(visit, store().visitNumber(1, "opened"))
        assertEquals(visit.sequence + 1, queue.visitNumber(1, "reopened").sequence)
        val media = episode
        val samples = mutableListOf<MeasuredPlayback>()
        val clock = PlaybackMeasurement { _, playback -> samples.add(playback) }
        clock.sample(media, "a", 0, 200_000, true, 1f, 0, 1_000)
        queue.checkpoint(1, media, samples.last())
        val firstPacket = queue.pending(1).first()
        clock.sample(media, "a", 500, 200_000, false, 1f, 500, 1_500)
        queue.checkpoint(1, media, samples.last())
        queue.acknowledge(1, firstPacket)
        assertEquals(2, queue.pending(1).first().single().body["playback"].asJsonObject["sequence"].asInt)
        clock.complete(1_600)
        clock.sample(media, "b", 0, 200_000, true, 1f, 5_000, 6_000)
        clock.complete(6_100)
        clock.finish(6_200)
        for (sample in samples.drop(2)) queue.checkpoint(1, media, sample)
        val reopened = store()
        val completed = reopened.homePlayback(1).first()
        assertEquals(1L, completed?.sequence)
        assertEquals(media.id, completed?.id)
        assertNull(reopened.homePlayback(2).first())
        suspend fun viewings() = reopened.pending(1).first().map { it.body["playback"].asJsonObject["viewingId"].asString }.distinct()
        assertEquals(1, viewings().size)
        assertEquals(2, reopened.pending(1).first().size)
        val rewatch = PlaybackMeasurement { _, p -> samples.add(p) }
        rewatch.sample(media, "b", 0, 200_000, true, 1f, 0, 1_800_000)
        reopened.checkpoint(1, media, samples.last())
        assertEquals(2, viewings().size)
        assertTrue(reopened.pending(2).first().isEmpty())
    }

    @Test fun automaticFallbackDoesNotReplaceExplicitFileOrSeasonPackAndOfflineReadsRemainAvailable() = runTest {
        val stores = mutableMapOf<Int, TestPreferencesStore>()
        val factory = mockk<ProfileDataStoreFactory>()
        every { factory.get(any(), any()) } answers { stores.getOrPut(firstArg()) { TestPreferencesStore() } }
        val queue = HouseholdProfileOutbox(factory, mockk(), true)
        val chosen = HouseholdSource("pack", "episode-file", "offer", "Release 1", true, true, 1_000L)
        val fallback = HouseholdSource("other", "other-file", "offer2", "Release 2", false, false, 2_000L)
        val auto = chosen.copy(explicit = false, at = 1500L)
        queue.source(1, episode, auto)
        queue.source(1, episode.copy(episode = 2), auto.copy(torrentId = "other", at = 2000L))
        assertEquals(auto, queue.sources(1, episode.copy(episode = 3)).seasonPack)
        queue.source(1, episode, chosen)
        assertEquals(chosen, queue.sources(1, episode.copy(episode = 3)).seasonPack)
        queue.source(2, episode, chosen)
        queue.source(2, episode, fallback)
        assertEquals(HouseholdSources(chosen, fallback, chosen), queue.sources(2, episode))
        assertEquals(chosen, queue.sources(2, episode.copy(episode = 2)).seasonPack)
        assertEquals(HouseholdSources(), queue.sources(3, episode))
        assertNull(queue.sources(2, episode.copy(season = 2)).seasonPack)
        queue.source(2, episode, fallback.copy(label = "https://example.invalid/signed", at = 3000L))
        assertEquals(fallback, queue.sources(2, episode).played)
    }

    @Test fun historyKeepsCloudMarksUnmeasuredAndShowsElapsedAndDistinctTimesForRewatches() {
        val json = com.google.gson.JsonParser.parseString(
            """
            {"history":[
                {"origin":"measured","startedAt":1764547200000,"updatedAt":1764554400000,
                 "activeMs":6840000,"uniqueMs":5400000,"completed":true},
                {"origin":"manual","startedAt":1733011200000,"updatedAt":1733011200000,
                 "activeMs":null,"uniqueMs":null,"completed":true}
             ],"nextHistoryCursor":"opaque"}
            """.trimIndent()
        ).asJsonObject
        val page = HouseholdHistoryPage.read(json)
        assertEquals("opaque", page.nextCursor)
        assertEquals("1:54:00", formatViewingDuration(page.history.first().activeMs!!))
        assertEquals("1:30:00", formatViewingDuration(page.history.first().uniqueMs!!))
        assertNull(page.history.last().activeMs)
        assertEquals("manual", page.history.last().origin)
    }

    @Test fun cloudReplayCannotRecoverAnOlderChangeOrDropNullTombstones() = runTest {
        val factory = mockk<ProfileDataStoreFactory>()
        val memory = TestPreferencesStore()
        every { factory.get(any(), any()) } returns memory
        val queue = HouseholdProfileOutbox(factory, mockk(), true)
        val latest = movie.removal("progress", 1_001, "cloud", 8)
        val older = latest.copy(at = 2_000, cloudEventId = 7)
        queue.changes(1, listOf(latest, older))
        val row = queue.pending(1).first().single().body
        val wire = profileBody(1, "changes" to listOf(row))
        assertTrue(wire["changes"].asJsonArray[0].asJsonObject["value"].isJsonNull)
        assertEquals(8L, row["cloudEventId"].asLong)
    }
}
