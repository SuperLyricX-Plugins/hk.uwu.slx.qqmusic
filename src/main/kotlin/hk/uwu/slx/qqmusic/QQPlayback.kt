/*
 * Copyright (C) 2025-2026 HChenX
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package hk.uwu.slx.qqmusic

import com.hchen.superlyricx.plugin.api.TrackSnapshot
import kotlin.math.abs

internal sealed interface Lyrics {
    data class Loaded(val rows: List<QqLine>) : Lyrics
    data class Session(val lrc: String) : Lyrics
    data object Empty : Lyrics
}

internal data class PendingLyrics(val song: QqSong, val lyrics: Lyrics)

/** 只在提交线程访问。缓存按歌曲保留，提交状态只属于当前一轮播放。 */
internal class QQPlayback {
    private val recent = linkedMapOf<String, PendingLyrics>()
    private var session: String? = null
    private var sessionCleared = false
    private var playing: Boolean? = null
    private var submitted: PendingLyrics? = null
    private var submittedTrack: TrackSnapshot? = null
    private var exhausted: PendingLyrics? = null

    // 宿主可能在最后一次重试之后才收到媒体会话。只在下一次有效回调重新投递。
    fun retriesExhausted(event: PendingLyrics) {
        if (session == event.song.key && pending(event)) exhausted = event
    }

    fun offer(song: QqSong, lyrics: Lyrics, preload: Boolean = false): PendingLyrics? {
        val old = recent[song.key]
        if (old != null) {
            if (old.lyrics is Lyrics.Loaded && (preload || lyrics !is Lyrics.Loaded)) return null
            if (old.lyrics is Lyrics.Session && lyrics is Lyrics.Empty) return null
            if (session == song.key && old === submitted && old.song == song && old.lyrics == lyrics) return null
            if (old === exhausted) exhausted = null
        }
        val event = PendingLyrics(song, lyrics)
        recent.remove(song.key)
        recent[song.key] = event
        if (recent.size > 4) recent.remove(recent.keys.first { it != session })
        // 预加载只填缓存，不能根据宿主尚未更新的快照提前发布下一首。
        return event.takeIf { !preload || session == song.key }
    }

    fun update(song: QqSong?, lrc: String?): PendingLyrics? {
        val changed = session != song?.key
        session = song?.key
        sessionCleared = song == null
        if (changed || sessionCleared) resetSubmission()
        if (song == null) return null
        val cached = recent[song.key]
        if (cached?.lyrics is Lyrics.Session && cached.song.title.isBlank() && song.title.isNotBlank()) {
            return offer(song, if (lrc.isNullOrBlank()) cached.lyrics else Lyrics.Session(lrc))
        }
        if (!lrc.isNullOrBlank() && cached?.lyrics !is Lyrics.Loaded && cached?.lyrics != Lyrics.Session(lrc)) {
            return offer(song, Lyrics.Session(lrc))
        }
        return if (changed || retryReady()) replay() else null
    }

    private fun retryReady() = playing != false && exhausted != null && exhausted === recent[session]

    fun onPlaying(active: Boolean): PendingLyrics? {
        if (playing == active) return if (retryReady()) replay() else null
        playing = active
        if (!active) {
            resetSubmission()
            return null
        }
        return replay()
    }

    // 即使 MEDIA_ID 相同，宿主也会在封面、专辑或时长变化时清除上次发布的歌词。
    fun refresh(currentTrack: () -> TrackSnapshot?): PendingLyrics? {
        val last = submittedTrack ?: return null
        val event = submitted ?: return null
        if (session != event.song.key || recent[session] !== event || playing == false) return null
        val host = currentTrack()
        if (host != null) {
            if (!event.song.matches(host)) return null
            val artChanged = last.artHash != 0L && host.artHash != 0L && (last.artHash xor host.artHash).countOneBits() > 10
            val durationChanged = last.durationMs > 0 && host.durationMs > 0 && abs(last.durationMs - host.durationMs) > 2000
            val albumChanged = last.album.isNotBlank() && host.album.isNotBlank() && last.album != host.album
            val restarted = last.positionMs >= 15000 && host.positionMs in 0..5000
            val missingAnchors = last.durationMs <= 0 && last.artHash == 0L && last.album.isBlank()
            val artistChanged = last.artist.isNotBlank() && host.artist.isNotBlank() && last.artist != host.artist
            if (host.isPlaying && !artChanged && !durationChanged && !albumChanged &&
                !(artistChanged && (restarted || missingAnchors))) {
                submittedTrack = last.copy(
                    artHash = last.artHash.takeIf { it != 0L } ?: host.artHash,
                    durationMs = last.durationMs.takeIf { it > 0 } ?: host.durationMs,
                    album = last.album.ifBlank { host.album },
                    positionMs = host.positionMs,
                    artist = host.artist,
                )
                return null
            }
        }
        resetSubmission()
        return replay()
    }

    private fun resetSubmission() {
        submitted = null
        submittedTrack = null
    }

    private fun replay(): PendingLyrics? {
        val cached = recent[session] ?: return null
        if (cached.lyrics is Lyrics.Empty || cached === submitted) return null
        return offer(cached.song, cached.lyrics)
    }

    fun pending(event: PendingLyrics): Boolean = recent[event.song.key] === event && event !== submitted

    fun matches(event: PendingLyrics, host: TrackSnapshot?): Boolean = pending(event) &&
        !sessionCleared && playing != false && (session == null || session == event.song.key) &&
        host != null && host.isPlaying && event.song.matches(host)

    fun accepted(event: PendingLyrics, track: TrackSnapshot) {
        submitted = event
        submittedTrack = track
    }
}
