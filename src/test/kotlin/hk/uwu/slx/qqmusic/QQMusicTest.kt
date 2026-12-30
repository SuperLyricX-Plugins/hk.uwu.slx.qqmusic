/*
 * Copyright (C) 2025-2026 HChenX
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package hk.uwu.slx.qqmusic

import com.hchen.superlyricx.plugin.api.PluginLyricLine
import com.hchen.superlyricx.plugin.api.PluginLyricWord
import com.hchen.superlyricx.plugin.api.TrackSnapshot
import org.junit.Assert.*
import org.junit.Test

class QQMusicTest {
    private val song = QqSong(423, "001Qu4I30nRtz1", "Star", "Mira")
    private val track = TrackSnapshot(QQ_PACKAGE, "423", song.title, song.artist, durationMs = 120000, isPlaying = true)

    @Test fun readsSongInfoFromCurrentPlayer() {
        val raw = "SongInfo{id=423,type=0,tmpPlayKey=,mid=${song.mid},mediaMid=other,name=Star}"
        val short = "type = 0 id = 423 name = Star singer = Mira·Album tmpPlayKey = 0 enableTuningEffect = false"
        assertEquals(song, QqSong.read(raw, short))
        assertEquals(song.copy(mid = null), QqSong.read("SongInfo{id=423,mid=}", short))
        assertNull(QqSong.read(raw, ""))
    }

    @Test fun rejectsStaleAndForeignSessionsEvenWhenTitlesMatch() {
        assertTrue(song.matches(track))
        assertTrue(song.matches(track.copy(mediaId = "qq:${song.mid}")))
        assertFalse(song.matches(track.copy(mediaId = "424")))
        assertFalse(song.matches(track.copy(mediaId = "003aAYrm3GE0Ac")))
        assertFalse(song.matches(track.copy(packageName = "other")))
        assertTrue(song.matches(track.copy(mediaId = null)))
        assertFalse(song.matches(track.copy(mediaId = null, artist = "Nova")))
        assertFalse(song.matches(track.copy(mediaId = null, title = "Moon")))
    }

    private val next = song.copy(id = 424, mid = "003aAYrm3GE0Ac", title = "Moon")
    private val nextTrack = track.copy(mediaId = "424", title = next.title)
    private val full = Lyrics.Loaded(listOf(QqLine("星空", 1000, 2000, "Stars", "xing kong")))

    @Test fun latePreviousSongDoesNotCancelTheNewSongsRetry() {
        val playback = QQPlayback()
        playback.update(next, null)
        val current = playback.offer(next, full)!!
        assertFalse(playback.matches(current, track))
        val stale = playback.offer(song, Lyrics.Empty)!!
        assertFalse(playback.matches(stale, track))
        assertTrue(playback.matches(current, nextTrack))
        playback.accepted(current, nextTrack)
        assertFalse(playback.pending(current))
    }

    @Test fun callbackBeforeSessionAndReturnWithoutAnotherCallback() {
        val playback = QQPlayback()
        playback.update(song, null)
        val early = playback.offer(next, full)!!
        assertFalse(playback.matches(early, nextTrack))
        val current = playback.update(next.copy(mid = null), null)!!
        assertFalse(playback.pending(early))
        assertTrue(playback.matches(current, nextTrack))
        playback.accepted(current, nextTrack)
        assertNull(playback.update(next, "[00:01.00]星空"))
        assertNull(playback.offer(next, Lyrics.Empty))
        playback.update(song, null)
        val replay = playback.update(next, null)!!
        assertSame(full, replay.lyrics)
        assertTrue(playback.matches(replay, nextTrack))
        assertFalse(playback.matches(replay, track))
    }

    @Test fun clearedSessionBlocksStaleHostUntilPlaybackResumes() {
        val playback = QQPlayback()
        playback.update(song, null)
        val early = playback.offer(song, full)!!
        playback.update(null, null)
        assertFalse(playback.matches(early, track))
        val resumed = playback.update(song, null)!!
        assertTrue(playback.matches(resumed, track))
        assertFalse(playback.pending(early))
    }

    @Test fun mediaSessionLyricsAreReplacedOnlyByFullLyrics() {
        val playback = QQPlayback()
        val lrc = "[00:01.00]星空"
        val fallback = playback.update(song.copy(mid = null), lrc)!!
        assertEquals(Lyrics.Session(lrc), fallback.lyrics)
        assertTrue(playback.matches(fallback, track))
        playback.accepted(fallback, track)
        assertNull(playback.update(song, lrc))
        assertNull(playback.offer(song, Lyrics.Empty))
        val upgraded = playback.offer(song, full)!!
        assertTrue(playback.matches(upgraded, track))
        assertNull(playback.update(song, lrc))
        assertFalse(playback.pending(fallback))
    }

    @Test fun preloadWaitsForSessionAndCannotReplaceCurrentLyrics() {
        val playback = QQPlayback()
        playback.update(song, null)
        assertNull(playback.offer(next, full, preload = true))
        assertNull(playback.onPlaying(true))
        val loaded = playback.update(next, null)!!
        assertSame(full, loaded.lyrics)
        assertFalse(playback.matches(loaded, track))
        assertTrue(playback.matches(loaded, nextTrack))
        playback.accepted(loaded, nextTrack)
        assertNull(playback.offer(next, full.copy(rows = emptyList()), preload = true))
        assertNull(playback.offer(next, full))
    }

    @Test fun pauseAndResumeRequireBothPlayerAndHostToBePlaying() {
        val playback = QQPlayback()
        playback.update(song, null)
        playback.onPlaying(true)
        val original = playback.offer(song, full)!!
        assertFalse(playback.matches(original, track.copy(isPlaying = false)))
        playback.accepted(original, track)
        assertNull(playback.onPlaying(false))
        assertFalse(playback.matches(original, track))
        val resumed = playback.onPlaying(true)!!
        assertSame(full, resumed.lyrics)
        assertFalse(playback.matches(resumed, track.copy(isPlaying = false)))
        assertTrue(playback.matches(resumed, track))
        playback.accepted(resumed, track)
        assertNull(playback.onPlaying(true))
    }

    @Test fun interruptedSwitchResumesOnlyTheNewSong() {
        val playback = QQPlayback()
        playback.update(song, null)
        playback.onPlaying(false)
        val old = playback.offer(song, full)!!
        assertFalse(playback.matches(old, track))
        playback.offer(next, full, preload = true)
        val paused = playback.update(next, null)!!
        assertFalse(playback.matches(paused, nextTrack))
        val resumed = playback.onPlaying(true)!!
        assertFalse(playback.pending(paused))
        assertFalse(playback.matches(old, track))
        assertTrue(playback.matches(resumed, nextTrack))
    }

    @Test fun sessionRefreshIgnoresLyricLinesButRecoversAfterHostResets() {
        val playback = QQPlayback()
        playback.update(song, null)
        val first = track.copy(album = "Album", artHash = 1L)
        playback.accepted(playback.offer(song, full)!!, first)
        assertNull(playback.refresh { nextTrack })
        assertNull(playback.refresh { first.copy(title = "星空", artHash = 0L) })
        val art = first.copy(artHash = 65535L)
        val afterArt = playback.refresh { art }!!
        assertTrue(playback.matches(afterArt, art))
        playback.accepted(afterArt, art)
        assertNull(playback.refresh { art })
        val album = art.copy(album = "New Album")
        playback.accepted(playback.refresh { album }!!, album)
        val duration = album.copy(durationMs = album.durationMs + 3000)
        playback.accepted(playback.refresh { duration }!!, duration)
        val lost = playback.refresh { null }!!
        assertFalse(playback.matches(lost, null))
        assertTrue(playback.matches(lost, duration))
    }

    @Test fun lateHostCanRecoverAfterRetriesWithoutAnotherLyricCallback() {
        val playback = QQPlayback()
        playback.onPlaying(true)
        val initial = playback.update(song, "[00:01.00]星空")!!
        assertFalse(playback.matches(initial, null))
        playback.retriesExhausted(initial)
        val retry = playback.onPlaying(true)!!
        assertFalse(playback.pending(initial))
        assertNull(playback.onPlaying(true))
        playback.retriesExhausted(retry)
        val ready = playback.update(song, null)!!
        assertTrue(playback.matches(ready, track))
        playback.accepted(ready, track)
        assertNull(playback.update(song, null))
        assertNull(playback.onPlaying(true))
    }

    @Test fun usesSongInfoWhenNotificationTitleIsMissingOrShowsLyrics() {
        val first = track.copy(title = "", artist = "")
        assertEquals(track, song.metadata(first))
        assertEquals(track, song.metadata(track.copy(title = "星空")))
        assertEquals(track, song.copy(title = "", artist = "").metadata(track))
        val playback = QQPlayback()
        val missing = playback.update(song.copy(title = ""), "[00:01.00]星空")!!
        val corrected = playback.update(song, null)!!
        assertFalse(playback.pending(missing))
        assertEquals(song.title, corrected.song.metadata(first).title)
        assertEquals(missing.lyrics, corrected.lyrics)
    }

    @Test fun keepsAbsoluteWordTimingAndBothSidecars() {
        val row = QqLine("星空", 3000, 1500, "Stars", "xing kong", listOf(
            QqWord("星", 3100, 500), QqWord("空", 3600, 900),
        ))
        val doc = song.document(track, listOf(row))!!
        assertEquals("qq:${song.mid}", doc.lyricId)
        assertEquals(PluginLyricLine(3000, 4500, "星空", "Stars", "xing kong", listOf(
            PluginLyricWord("星", 3100, 3600), PluginLyricWord("空", 3600, 4500),
        )), doc.lines.single())
    }

    @Test fun handlesLastLrcLineAndMissingChannels() {
        val rows = listOf(QqLine("First", 1000, 0), QqLine(" ", 4000, 500), QqLine("Last", 4500, 999999))
        assertEquals(listOf(PluginLyricLine(1000, 4000, "First"), PluginLyricLine(4500, 120000, "Last")),
            song.document(track, rows)!!.lines)
        assertNull(song.document(track, listOf(QqLine(" ", 0, 1000))))
        assertNull(song.document(track, emptyList()))
    }
}
