/*
 * Copyright (C) 2025-2026 HChenX
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package hk.uwu.slx.qqmusic

import com.hchen.superlyricx.plugin.api.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class QQMusicTest {
    private val song = QqSong("001Qu4I30nRtz1", 423, "Star", "Mira")
    private val other = "003aAYrm3GE0Ac"
    private val track = TrackSnapshot(QQ_PACKAGE, "423", song.title, song.artist, durationMs = 120000)

    @Test fun readsSongInfoAndOnlyForwardsTrackFields() {
        val found = QqSong.read("SongInfo{mid=${song.mid}, name=other}", "id=423 name=Star singer=Mira·Album next=unused")
        assertEquals(song, found)
        assertEquals(song, QqSong.decode(found!!.encode()))
        assertEquals(setOf("mid", "id", "title", "artist"), JSONObject(found.encode()).keys().asSequence().toSet())
        assertNull(QqSong.read("SongInfo{mid=12345678901234, id=0}", ""))
        assertNull(qqMid("abcd_123456789"))
        assertNull(QqSong.decode("not json"))
    }

    @Test fun currentSessionWinsOverStaleAnchor() {
        val inbox = SongInbox()
        inbox.offer(song)
        assertEquals(song, inbox.match(track, 0))
        assertEquals(song, inbox.match(track.copy(mediaId = "qq:${song.mid}"), 0))
        assertEquals(other, inbox.match(track.copy(mediaId = other), 0)?.mid)
        assertNotEquals(song.mid, inbox.match(track.copy(mediaId = "424"), 0)?.mid)
        assertNull(inbox.match(track.copy(mediaId = null, title = "New song"), 0))
        assertEquals(song, inbox.match(track.copy(mediaId = null), 0))
    }

    @Test fun excludesLiveAndKeepsOrderAcrossSingerShapes() {
        val songs = JSONArray("""[
            {"mid":"000abc00123456","title":"Star (Live)","singer":"Mira","interval":120},
            {"mid":"${song.mid}","title":"Star","singer":[{"name":"Mira"}],"interval":120},
            {"songmid":"$other","songname":"Star","singers":["Mira"],"interval":120}
        ]""")
        assertEquals(listOf(song.mid, other), rankSongs(songs, track).map { it.mid })
    }

    @Test fun directRequestKeepsBothSidecarsAndCachesOnlySuccess() {
        val resolver = QQMusicResolver()
        resolver.onAppHookMessage(QQ_PACKAGE, SONG_ACTION, song.encode())
        var calls = 0
        val ctx = Context(track) { body ->
            calls++
            val params = body.getJSONObject("req_0").getJSONObject("param")
            assertEquals(song.mid, params.getString("songMID"))
            assertEquals(song.id, params.getLong("songID"))
            JSONObject().put("lyric", "4142").put("trans", "Q0Q=").put("roma", "[0,1000]voice")
        }
        val doc = (resolver.resolve(ctx) as ResolveResult.Handled).doc
        assertEquals("qq:${song.mid}", doc.lyricId)
        assertEquals(PluginLyricLine(0, 1000, "AB", "CD", "voice"), doc.lines.single())
        assertTrue(resolver.resolve(ctx) is ResolveResult.Handled)
        assertEquals(1, calls)
    }

    @Test fun onlyConfirmedEmptyDirectResponsesAreInstrumental() {
        val resolver = QQMusicResolver()
        val direct = track.copy(mediaId = song.mid)
        assertTrue(resolver.resolve(Context(direct) { JSONObject().put("lyric", "") }) is ResolveResult.ExplicitNoLyrics)
        assertTrue(resolver.resolve(Context(direct) { JSONObject() }) is ResolveResult.Proceed)
        assertTrue(resolver.resolve(Context(direct) { JSONObject().put("lyric", "!") }) is ResolveResult.Proceed)
        assertTrue(resolver.resolve(Context(direct) { null }) is ResolveResult.Proceed)
    }

    @Test fun failedFirstCandidateDoesNotSuppressSecond() {
        val resolver = QQMusicResolver()
        resolver.onAppHookMessage(QQ_PACKAGE, SONG_ACTION, song.copy(mid = "").encode())
        val ctx = Context(track) { body ->
            val req = body.getJSONObject("req_0")
            if (req.getString("method") == "DoSearchForQQMusicLite") {
                val items = JSONArray(listOf(song.mid, other).map { mid ->
                    JSONObject().put("mid", mid).put("title", song.title).put("singer", song.artist).put("interval", 120)
                })
                JSONObject().put("body", JSONObject().put("item_song", items))
            } else {
                val mid = req.getJSONObject("param").getString("songMID")
                JSONObject().put("lyric", if (mid == song.mid) "" else "[0,1000]OK")
            }
        }
        assertEquals("qq:$other", (resolver.resolve(ctx) as ResolveResult.Handled).doc.lyricId)
    }

    private class Context(override val track: TrackSnapshot, val reply: (JSONObject) -> JSONObject?) : TrackResolveContext {
        override val trackEpoch = 1L
        override val isCancelled = false
        override val core: CoreEngineFacade get() = error("Unexpected core call")
        override val logger: PluginLogger get() = error("Unexpected error")
        override val http = object : PluginHttpClient {
            override fun execute(request: PluginHttpRequest): PluginHttpResponse {
                val data = reply(JSONObject(request.body!!.decodeToString()))
                val json = JSONObject().put("req_0", JSONObject().put("code", 0).put("data", data))
                return PluginHttpResponse(if (data == null) 503 else 200, emptyMap(), json.toString().encodeToByteArray())
            }
        }
        override val parser = object : PluginLyricParser {
            override fun parse(rawText: String, format: LyricFormatHint, title: String, artist: String, album: String, durationMs: Long, lyricId: String?) =
                PluginLyricDoc(listOf(PluginLyricLine(0, 1000, rawText.substringAfter(']'))))
            override fun parseBytes(rawBytes: ByteArray, format: LyricFormatHint, title: String, artist: String, album: String, durationMs: Long, lyricId: String?) =
                if (rawBytes.isEmpty()) null else parse(rawBytes.decodeToString(), format, title, artist, album, durationMs, lyricId)
            override fun mergeTranslation(primary: PluginLyricDoc, translation: PluginLyricDoc) =
                primary.copy(lines = primary.lines.map { it.copy(translation = translation.lines.single().text) })
        }
        override val config = object : PluginConfig {
            override fun getBoolean(key: String, defaultValue: Boolean) = defaultValue
            override fun getInt(key: String, defaultValue: Int) = defaultValue
            override fun getLong(key: String, defaultValue: Long) = defaultValue
            override fun getString(key: String, defaultValue: String) = defaultValue
            override fun putBoolean(key: String, value: Boolean) = error("Unexpected write")
            override fun putInt(key: String, value: Int) = error("Unexpected write")
            override fun putLong(key: String, value: Long) = error("Unexpected write")
            override fun putString(key: String, value: String) = error("Unexpected write")
        }
    }
}
