/*
 * Copyright (C) 2025-2026 HChenX
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package hk.uwu.slx.qqmusic

import com.hchen.superlyricx.plugin.api.PluginLyricDoc
import com.hchen.superlyricx.plugin.api.PluginLyricLine
import com.hchen.superlyricx.plugin.api.PluginLyricWord
import com.hchen.superlyricx.plugin.api.TrackSnapshot

internal const val QQ_PACKAGE = "com.tencent.qqmusic"
private val midField = Regex("""\bmid=([a-zA-Z0-9]{14})\b""")
private val shortFields = Regex("""\bid\s*=\s*(-?\d+)\s+name\s*=\s*(.*?)\s+singer\s*=\s*(.*?)\s+tmpPlayKey\s*=""")

internal data class QqSong(val id: Long, val mid: String?, val title: String, val artist: String) {
    // 播放服务的 MEDIA_ID 与 SongInfo.id 对应，元数据里没有 MID。
    val key: String get() = if (id != 0L) id.toString() else "$title\u0000$artist"

    fun matches(track: TrackSnapshot): Boolean {
        if (track.packageName != QQ_PACKAGE) return false
        val mediaId = track.mediaId?.trim()?.removePrefix("qq:")
        if (mediaId != null && mediaId == mid) return true
        val number = mediaId?.toLongOrNull()
        if (number != null && number != 0L && id != 0L) return number == id
        if (mediaId?.length == 14 && mid != null) return false
        return title.isNotBlank() && title.equals(track.title.trim(), true) &&
            (artist.isBlank() || track.artist.isBlank() || artist.equals(track.artist.trim(), true))
    }

    // 媒体会话的首帧可能只有 ID，或把当前歌词行当作标题。
    fun metadata(track: TrackSnapshot): TrackSnapshot = track.copy(
        title = title.ifBlank { track.title },
        artist = artist.ifBlank { track.artist },
    )

    fun document(track: TrackSnapshot, rows: List<QqLine>): PluginLyricDoc? {
        val lines = rows.mapIndexedNotNull { index, row ->
            if (row.text.isBlank() || row.start < 0) return@mapIndexedNotNull null
            val words = row.words.mapNotNull { word ->
                if (word.text.isEmpty() || word.start < 0 || word.duration <= 0) null
                else PluginLyricWord(word.text, word.start, word.start + word.duration)
            }
            // QQ 音乐用 999999 表示 LRC 末行持续到歌曲结束。逐字时间已经是绝对毫秒。
            val end = when {
                row.duration in 1L..999998L -> row.start + row.duration
                words.isNotEmpty() -> words.last().endMs
                else -> rows.getOrNull(index + 1)?.start ?: track.durationMs
            }
            if (end <= row.start) return@mapIndexedNotNull null
            PluginLyricLine(row.start, end, row.text, row.translation?.ifBlank { null }, row.phonetic?.ifBlank { null }, words)
        }
        if (lines.isEmpty()) return null
        val key = mid ?: id.takeIf { it != 0L }?.toString()
        return PluginLyricDoc(lines, track.title, track.artist, track.album, track.durationMs, key?.let { "qq:$it" })
    }

    companion object {
        fun read(raw: String, short: String): QqSong? {
            val fields = shortFields.find(short)?.groupValues ?: return null
            val id = fields[1].toLongOrNull() ?: return null
            val mid = midField.find(raw)?.groupValues?.get(1)?.takeIf { it.any(Char::isLetter) }
            return QqSong(id, mid, fields[2].trim(), fields[3].substringBefore('·').trim())
        }
    }
}

internal data class QqLine(
    val text: String, val start: Long, val duration: Long,
    val translation: String? = null, val phonetic: String? = null, val words: List<QqWord> = emptyList(),
)

internal data class QqWord(val text: String, val start: Long, val duration: Long)
