/*
 * Copyright (C) 2025-2026 HChenX
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package hk.uwu.slx.qqmusic

import android.app.Application
import android.app.Instrumentation
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import com.hchen.hooktool.kt.hook
import com.hchen.hooktool.reflect.Reflect
import com.hchen.superlyricx.plugin.api.AppHookContext
import com.hchen.superlyricx.plugin.api.AppHookPlugin
import com.hchen.superlyricx.plugin.api.LyricFormatHint
import com.hchen.superlyricx.plugin.api.SubmitOptions
import com.hchen.superlyricx.plugin.api.TrackSnapshot
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class QQMusicPlugin : AppHookPlugin {
    private val installed = AtomicBoolean()

    override fun onHookPackage(context: AppHookContext) {
        if (context.packageName != QQ_PACKAGE) return
        val process = Application.getProcessName()
        if (process != QQ_PACKAGE && !process.endsWith(":QQPlayerService")) return
        hook(Instrumentation::class.java) {
            method("callApplicationOnCreate", Application::class.java) {
                before {
                    val app = arg(0) as? Application ?: return@before
                    if (app.packageName != QQ_PACKAGE || !installed.compareAndSet(false, true)) return@before
                    runCatching {
                        val version = app.packageManager.getPackageInfo(QQ_PACKAGE, 0).longVersionCode
                        QQMusicHooks(context, QQMusicAnchors.resolve(context, version)).install()
                    }.onFailure { context.logger.w("无法安装 QQ 音乐歌词 Hook", it) }
                }
            }
        }
    }
}

private class QQMusicHooks(private val context: AppHookContext, private val anchors: QQMusicAnchors) {
    private val sender = Executors.newSingleThreadScheduledExecutor()
    private val retryMs = longArrayOf(100, 200, 400, 800, 1000, 1000)
    private val playback = QQPlayback()
    private var musicSession: MediaSession? = null

    fun install() {
        val playerProcess = Application.getProcessName().endsWith(":QQPlayerService")
        if (playerProcess) hookSession()
        hook(anchors.loaded) {
            before { capture(arg(0) ?: return@before, preload = false) }
        }
        hook(anchors.other) {
            before {
                // 257 是当前播放，40 是 STATE_LOAD_EMPTY；加载中、网络及解析错误都不是纯音乐。
                if (arg(1) != 257 || arg(2) != 40) return@before
                enqueue(arg(0) ?: return@before, null)
            }
        }
        if (playerProcess) anchors.preloaded?.let { method ->
            hook(method) {
                before {
                    // SimpleLyricLoader 只有 70 表示解析完成，50 仅表示下载成功。
                    if (arg(0) == 70) capture(thisObject ?: return@before, preload = true)
                }
            }
        }
    }

    private fun capture(task: Any, preload: Boolean) {
        runCatching {
            val info = anchors.songInfo.get(task) ?: return
            val read = anchors.capture(task) ?: return
            enqueue(info, read, preload)
        }.onFailure { context.logger.w("无法读取 QQ 音乐歌词回调", it) }
    }

    private fun hookSession() {
        hook(MediaSession::class.java) {
            method("setMetadata", MediaMetadata::class.java) {
                after {
                    val source = thisObject as? MediaSession ?: return@after
                    val metadata = arg(0) as? MediaMetadata
                    val id = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)?.toLongOrNull()
                    if (metadata != null && id == null) return@after
                    // 通知栏可能用当前歌词行替换 TITLE，车载字段仍是原始歌名和歌手。
                    val song = metadata?.let {
                        QqSong(
                            id ?: 0L, null,
                            it.getString("ucar.media.metadata.UCAR_TITLE") ?: it.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(),
                            it.getString("ucar.media.metadata.UCAR_ARTIST") ?: it.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty(),
                        )
                    }
                    val lrc = metadata?.getString("ucar.media.metadata.LYRICS_WHOLE")
                    sender.execute {
                        if (song == null && source !== musicSession) return@execute
                        if (source !== musicSession) {
                            musicSession = source
                            playback.update(null, null)
                            val state = source.controller.playbackState
                            playback.onPlaying(state?.state == PlaybackState.STATE_PLAYING)
                        }
                        playback.update(song, lrc)?.let { submit(it) }
                        if (song != null) checkMetadata()
                    }
                }
            }
            method("setPlaybackState", PlaybackState::class.java) {
                after {
                    val source = thisObject as? MediaSession ?: return@after
                    val active = (arg(0) as? PlaybackState)?.state == PlaybackState.STATE_PLAYING
                    sender.execute {
                        if (source !== musicSession) return@execute
                        playback.onPlaying(active)?.let { submit(it) }
                        if (active) checkMetadata()
                    }
                }
            }
        }
    }

    // 系统投递元数据晚于应用的 setMetadata 返回，等宿主处理完切歌再核对。
    private fun checkMetadata() {
        sender.schedule({
            playback.refresh { context.bridge.currentTrack() }?.let { submit(it) }
        }, 250, TimeUnit.MILLISECONDS)
    }

    private fun enqueue(info: Any, read: (() -> List<QqLine>)?, preload: Boolean = false) {
        sender.execute {
            runCatching {
                val short = Reflect.callMethod(info, "shortMessage") as? String ?: return@execute
                val song = QqSong.read(info.toString(), short) ?: return@execute
                val lyrics = if (read == null) {
                    Lyrics.Empty
                } else {
                    val rows = read()
                    if (rows.none { it.text.isNotBlank() }) return@execute
                    Lyrics.Loaded(rows)
                }
                playback.offer(song, lyrics, preload)?.let { submit(it) }
            }.onFailure { context.logger.w("无法读取 QQ 音乐歌词", it) }
        }
    }

    private fun submit(event: PendingLyrics, attempt: Int = 0) {
        if (!playback.pending(event)) return
        val accepted = runCatching {
            val track = context.bridge.currentTrack() ?: return@runCatching false
            if (!playback.matches(event, track)) return@runCatching false
            val meta = event.song.metadata(track)
            if (meta.title.isBlank() || !submitCurrent(event, meta)) return@runCatching false
            playback.accepted(event, track)
            true
        }.onFailure { context.logger.w("无法提交 QQ 音乐歌词", it) }.getOrDefault(false)
        if (accepted) return
        if (attempt < retryMs.size) {
            sender.schedule({ submit(event, attempt + 1) }, retryMs[attempt], TimeUnit.MILLISECONDS)
        } else {
            playback.retriesExhausted(event)
        }
    }

    private fun submitCurrent(event: PendingLyrics, track: TrackSnapshot): Boolean {
        val doc = when (val lyrics = event.lyrics) {
            Lyrics.Empty -> return context.bridge.submitPureMusic(QQ_PACKAGE, track.title, track.artist, track.durationMs)
            is Lyrics.Loaded -> event.song.document(track, lyrics.rows)
            is Lyrics.Session -> context.parser.parse(
                lyrics.lrc, LyricFormatHint.LRC, track.title, track.artist, track.album, track.durationMs,
                event.song.id.takeIf { it != 0L }?.let { "qq:$it" },
            )
        } ?: return false
        if (doc.isEmpty) return false
        val options = SubmitOptions(
            sourceLabel = "QQ音乐",
            enableCoreOffsetCalibration = context.config.getBoolean("enable_core_calibration", false),
        )
        if (!playback.matches(event, context.bridge.currentTrack())) return false
        return context.bridge.submitLyric(QQ_PACKAGE, doc, options)
    }
}
