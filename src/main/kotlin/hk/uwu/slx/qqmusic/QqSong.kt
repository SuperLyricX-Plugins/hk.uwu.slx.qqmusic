/*
 * Copyright (C) 2025-2026 HChenX
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package hk.uwu.slx.qqmusic

import com.hchen.superlyricx.plugin.api.TrackSnapshot
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal const val QQ_PACKAGE = "com.tencent.qqmusic"
internal const val SONG_ACTION = "song_info"

private val midPattern = Regex("[A-Za-z0-9]{14}")
private val idPattern = Regex("[0-9]{1,15}")
private val midField = Regex("""\bmid\s*=\s*([a-zA-Z0-9]+)\b""")
private val idField = Regex("""\bid\s*=\s*(\d+)\b""")
private val titleField = Regex("""\bname\s*=\s*([^,}]+)""")
private val shortFields = Regex("""\bid\s*=\s*(\d+).*?\bname\s*=\s*(.*?)\s+singer\s*=\s*(.*?)\s+\w+\s*=""")
private val hexLabel = Regex("[0-9a-fA-F]{16,}")

internal fun qqMid(raw: String?): String? = raw?.trim()?.takeIf { midPattern.matches(it) && it.any(Char::isLetter) }
private fun songId(raw: String?): Long? = raw?.takeIf(idPattern::matches)?.toLongOrNull()?.takeIf { it > 0 }
private fun label(raw: String?): String = raw.orEmpty().trim().takeIf {
    it.length in 1..80 && it.first() !in "{[<" && !it.contains("://") && !it.equals("null", true) &&
        it != "未知歌手" && it != "未知专辑" && it.none(Char::isISOControl) && !hexLabel.matches(it)
}.orEmpty()

internal data class QqSong(val mid: String, val id: Long, val title: String, val artist: String) {
    fun encode(): String = JSONObject().put("mid", mid).put("id", id).put("title", title).put("artist", artist).toString()

    companion object {
        fun read(raw: String, short: String): QqSong? {
            val fields = shortFields.find(short)?.groupValues
            val mid = qqMid(midField.find(raw)?.groupValues?.get(1)).orEmpty()
            val id = songId(fields?.get(1)) ?: songId(idField.find(raw)?.groupValues?.get(1)) ?: 0L
            if (mid.isEmpty() && id == 0L) return null
            val title = label(fields?.get(2)).ifEmpty { label(titleField.find(raw)?.groupValues?.get(1)) }
            return QqSong(mid, id, title, label(fields?.get(3)?.substringBefore('·')))
        }

        fun decode(payload: String): QqSong? {
            val json = runCatching { JSONObject(payload) }.getOrNull() ?: return null
            val mid = qqMid(json.optString("mid")).orEmpty()
            val id = songId(json.optString("id")) ?: 0L
            if (mid.isEmpty() && id == 0L) return null
            return QqSong(mid, id, label(json.optString("title")), label(json.optString("artist")))
        }
    }
}

// SongInfo 与媒体会话可能先后到达。数字 ID 用来关联 MID，不能把上一次的 MID 当作新曲目。
internal class SongInbox {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var last: QqSong? = null
    private var capturedAt = 0L

    fun offer(song: QqSong) = lock.withLock {
        last = song
        capturedAt = System.nanoTime()
        changed.signalAll()
    }

    fun match(track: TrackSnapshot, waitMs: Long = 800L): QqSong? = lock.withLock {
        val raw = track.mediaId?.trim()?.removePrefix("qq:")
        val mid = qqMid(raw)
        val id = songId(raw)
        fun current(): QqSong? {
            val song = last ?: return null
            if (mid != null) return song.takeIf { it.mid == mid }
            if (id != null && song.id > 0) return song.takeIf { it.id == id }
            if (System.nanoTime() - capturedAt > TimeUnit.SECONDS.toNanos(5)) return null
            if (song.title.isBlank() || !track.title.trim().equals(song.title, true)) return null
            if (song.artist.isNotBlank() && track.artist.isNotBlank() &&
                LyricScorer.calculateArtistSimilarity(track.artist, song.artist) == 0.0) return null
            return song
        }
        var remaining = TimeUnit.MILLISECONDS.toNanos(waitMs)
        var match = current()
        while (mid == null && match == null && remaining > 0) {
            remaining = changed.awaitNanos(remaining)
            match = current()
        }
        match ?: if (mid != null || id != null) QqSong(mid.orEmpty(), id ?: 0L, track.title, track.artist) else null
    }
}
