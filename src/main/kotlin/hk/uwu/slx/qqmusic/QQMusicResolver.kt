/*
 * Copyright (C) 2025-2026 HChenX
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package hk.uwu.slx.qqmusic

import com.hchen.superlyricx.plugin.api.LyricResolverPlugin
import com.hchen.superlyricx.plugin.api.PluginLyricDoc
import com.hchen.superlyricx.plugin.api.ResolveResult
import com.hchen.superlyricx.plugin.api.SubmitOptions
import com.hchen.superlyricx.plugin.api.TrackResolveContext
import java.util.concurrent.TimeUnit

class QQMusicResolver : LyricResolverPlugin {
    private val inbox = SongInbox()
    private val recent = LinkedHashMap<String, PluginLyricDoc>(16, 0.75f, true)

    override fun onAppHookMessage(packageName: String, action: String, payload: String) {
        if (packageName == QQ_PACKAGE && action == SONG_ACTION) {
            QqSong.decode(payload)?.let(inbox::offer)
        }
    }

    override fun resolve(context: TrackResolveContext): ResolveResult {
        val track = context.track
        if (track.packageName != QQ_PACKAGE || context.isCancelled) return ResolveResult.Proceed()
        // 宿主会在 8 秒后中断 resolver。把 Hook 等待、检索与所有候选请求计入同一个预算。
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(7200)
        val direct = try {
            inbox.match(track)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return ResolveResult.Proceed()
        }
        val api = QQMusicApi(context, deadline)
        val candidates = if (direct?.mid?.isNotBlank() == true) listOf(direct) else api.search()
        for (song in candidates) {
            if (context.isCancelled || Thread.currentThread().isInterrupted) break
            val cached = synchronized(recent) { recent[song.mid] }
            val doc = cached ?: when (val result = api.fetch(song)) {
                is Fetch.Found -> result.doc.also {
                    synchronized(recent) {
                        recent[song.mid] = it
                        if (recent.size > 16) recent.remove(recent.keys.first())
                    }
                }
                Fetch.Empty -> {
                    // 检索候选无词不代表当前歌曲无词。
                    if (direct?.mid == song.mid) return ResolveResult.ExplicitNoLyrics()
                    continue
                }
                Fetch.Unavailable -> continue
            }
            if (context.isCancelled || Thread.currentThread().isInterrupted) break
            return ResolveResult.Handled(
                doc.copy(
                    title = track.title.ifBlank { song.title }, artist = track.artist.ifBlank { song.artist },
                    album = track.album, durationMs = track.durationMs, lyricId = "qq:${song.mid}",
                ),
                SubmitOptions(
                    sourceLabel = "QQ音乐",
                    enableCoreOffsetCalibration = context.config.getBoolean("enable_core_calibration", false),
                ),
            )
        }
        return ResolveResult.Proceed()
    }
}
