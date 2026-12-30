/*
 * Copyright (C) 2025-2026 HChenX
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package hk.uwu.slx.qqmusic

import com.hchen.superlyricx.plugin.api.LyricFormatHint
import com.hchen.superlyricx.plugin.api.PluginHttpRequest
import com.hchen.superlyricx.plugin.api.PluginLyricDoc
import com.hchen.superlyricx.plugin.api.PluginLyricParser
import com.hchen.superlyricx.plugin.api.TrackResolveContext
import com.hchen.superlyricx.plugin.api.TrackSnapshot
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.TimeUnit

internal sealed interface Fetch {
    data class Found(val doc: PluginLyricDoc) : Fetch
    data object Empty : Fetch
    data object Unavailable : Fetch
}

private val endpoints = listOf("https://u.y.qq.com/cgi-bin/musicu.fcg", "https://shu6.y.qq.com/cgi-bin/musicu.fcg")
private val profiles = listOf(
    Triple("19", "1873", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) QQMusic/18.73"),
    Triple("11", "120000", "QQMusic/12.0.0.0 (Android)"),
)

internal class QQMusicApi(private val context: TrackResolveContext, private val deadline: Long) {
    private val track = context.track

    private fun post(url: String, agent: String, comm: JSONObject, request: JSONObject): JSONObject? {
        val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
        if (remaining < 1000 || context.isCancelled || Thread.currentThread().isInterrupted) return null
        val body = JSONObject().put("comm", comm).put("req_0", request)
        val httpRequest = PluginHttpRequest(
            url, "POST", mapOf("User-Agent" to agent), body.toString().encodeToByteArray(),
            "application/json; charset=utf-8", timeoutMs = minOf(remaining, 2000L),
        )
        return try {
            val response = context.http.execute(httpRequest)
            if (!response.isSuccessful) return null
            val root = JSONObject(response.bodyString())
            val result = root.optJSONObject("req_0") ?: root
            if (root.optInt("code", 0) != 0 || result.optInt("code", -1) != 0) return null
            result.optJSONObject("data")
        } catch (e: Exception) {
            context.logger.d("QQ 音乐请求失败：${e.javaClass.simpleName}")
            null
        }
    }

    fun fetch(song: QqSong): Fetch {
        val params = JSONObject().put("songMID", song.mid).put("musicType", 0)
            .put("crypt", 1).put("qrc", 1).put("trans", 1).put("roma", 1)
        if (song.id > 0L) params.put("songID", song.id)
        val request = JSONObject().put("module", "music.musichallSong.PlayLyricInfo")
            .put("method", "GetPlayLyricInfo").put("param", params)
        var allEmpty = true
        for (url in endpoints) {
            for ((ct, cv, agent) in profiles) {
                val comm = JSONObject().put("ct", ct).put("cv", cv).put("uin", "0")
                val data = post(url, agent, comm, request)
                if (data == null || data.opt("lyric") !is String) {
                    allEmpty = false
                    continue
                }
                if (data.getString("lyric").isEmpty()) continue
                allEmpty = false
                val doc = parseChannels(data, context.parser, track, song.mid) ?: continue
                return Fetch.Found(doc)
            }
        }
        return if (allEmpty) Fetch.Empty else Fetch.Unavailable
    }

    fun search(): List<QqSong> {
        if (track.title.isBlank()) return emptyList()
        val comm = JSONObject().put("ct", "11").put("cv", "1003006").put("v", "1003006")
            .put("tmeAppID", "qqmusiclight").put("nettype", "NETWORK_WIFI")
        val params = JSONObject().put("query", "${track.title} ${track.artist}".trim())
            .put("search_type", 0).put("num_per_page", 5).put("page_num", 1).put("grp", 1)
        val request = JSONObject().put("module", "music.search.SearchCgiService")
            .put("method", "DoSearchForQQMusicLite").put("param", params)
        for (url in endpoints) {
            val body = post(url, "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36", comm, request)
                ?.optJSONObject("body") ?: continue
            val songs = body.optJSONArray("item_song") ?: body.optJSONObject("song")?.optJSONArray("list") ?: continue
            return rankSongs(songs, track)
        }
        return emptyList()
    }
}

internal fun rankSongs(songs: JSONArray, track: TrackSnapshot): List<QqSong> =
    (0 until songs.length()).mapNotNull { index ->
        val item = songs.optJSONObject(index) ?: return@mapNotNull null
        val mid = qqMid(item.optString("mid")) ?: qqMid(item.optString("songmid")) ?: return@mapNotNull null
        val singers = item.optJSONArray("singer") ?: item.optJSONArray("singers")
        val artist = if (singers != null) {
            (0 until singers.length()).mapNotNull { i ->
                when (val entry = singers.opt(i)) {
                    is JSONObject -> entry.optString("name")
                    is String -> entry
                    else -> null
                }?.takeIf { it.isNotBlank() }
            }.joinToString("/")
        } else item.optString("singer", item.optString("singername"))
        val title = item.optString("title", item.optString("songname"))
        val score = LyricScorer.scoreCandidate(
            track.title, track.artist, track.durationMs, title, artist, item.optLong("interval") * 1000L,
        )
        if (score <= LyricScorer.MIN_ACCEPT_SCORE) return@mapNotNull null
        QqSong(mid, item.optLong("id", item.optLong("songid")), title, artist) to score
    }.sortedByDescending { it.second }.map { it.first }.distinctBy { it.mid }

// 这里只还原 JSON 中的传输编码，QRC 交给 SuperLyricX 的标准解析器。
internal fun parseChannels(data: JSONObject, parser: PluginLyricParser, track: TrackSnapshot, mid: String): PluginLyricDoc? {
    fun channel(key: String): PluginLyricDoc? {
        val raw = (data.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            if (raw.startsWith('[') || raw.startsWith('<')) {
                parser.parse(raw, LyricFormatHint.QRC, track.title, track.artist, track.album, track.durationMs, "qq:$mid")
            } else {
                val bytes = if (raw.length % 2 == 0 && raw.all { it.digitToIntOrNull(16) != null }) {
                    ByteArray(raw.length / 2) { i ->
                        (raw[i * 2].digitToInt(16) * 16 + raw[i * 2 + 1].digitToInt(16)).toByte()
                    }
                } else Base64.getMimeDecoder().decode(raw)
                parser.parseBytes(bytes, LyricFormatHint.QRC, track.title, track.artist, track.album, track.durationMs, "qq:$mid")
            }
        }.getOrNull()?.takeUnless { it.isEmpty }
    }
    val primary = channel("lyric") ?: return null
    val translated = channel("trans")?.let { parser.mergeTranslation(primary, it) } ?: primary
    val phonetic = channel("roma") ?: return translated
    // 用同一时间对齐算法处理罗马音，不占用或覆盖译文通道。
    val clean = primary.copy(lines = primary.lines.map { it.copy(translation = null) })
    val aligned = parser.mergeTranslation(clean, phonetic).lines
    return translated.copy(lines = translated.lines.mapIndexed { i, line ->
        line.copy(phonetic = aligned.getOrNull(i)?.translation ?: line.phonetic)
    })
}
