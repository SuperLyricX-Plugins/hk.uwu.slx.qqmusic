/*
 * Copyright (C) 2025-2026 HChenX
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package hk.uwu.slx.qqmusic

import android.app.Application
import android.app.Instrumentation
import com.hchen.hooktool.kt.hook
import com.hchen.hooktool.reflect.Reflect
import com.hchen.superlyricx.plugin.api.AppHookContext
import com.hchen.superlyricx.plugin.api.AppHookPlugin
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class QQMusicPlugin : AppHookPlugin {
    private val installed = AtomicBoolean()
    private val sender = Executors.newSingleThreadExecutor()
    private var sent: QqSong? = null
    private var sentAt = 0L

    override fun onHookPackage(context: AppHookContext) {
        if (context.packageName != QQ_PACKAGE) return
        val process = Application.getProcessName()
        if (process != QQ_PACKAGE && !process.endsWith(":QQPlayerService")) return
        hook(Instrumentation::class.java) {
            method("callApplicationOnCreate", Application::class.java) {
                before {
                    val app = arg(0) as? Application ?: return@before
                    if (app.packageName != QQ_PACKAGE || !installed.compareAndSet(false, true)) return@before
                    runCatching { install(context, app) }.onFailure { context.logger.w("无法定位 QQ 音乐歌词请求", it) }
                }
            }
        }
    }

    private fun install(context: AppHookContext, app: Application) {
        val version = app.packageManager.getPackageInfo(QQ_PACKAGE, 0).longVersionCode
        val cache = context.dexKit.cacheFor(QQ_PACKAGE, version)
        val key = "qqmusic_lyric_load_bean_class"
        val name = cache.getString(key) ?: context.dexKit.open(context.applicationInfo.sourceDir).use { dex ->
            dex.findClass { matcher { usingEqStrings("LyricLoadBean(songInfo=") } }
                .firstOrNull()?.name ?: error("LyricLoadBean not found")
        }
        // 同时接收 Kotlin 主构造和默认参数桥接构造，避免绑定具体参数个数。
        val targets = context.appClassLoader.loadClass(name).declaredConstructors.filter {
            it.parameterTypes.firstOrNull()?.name?.substringAfterLast('.') == "SongInfo"
        }
        check(targets.isNotEmpty()) { "LyricLoadBean has no SongInfo constructor" }
        for (ctor in targets) {
            hook(ctor) {
                after {
                    val info = arg(0) ?: thisObject ?: return@after
                    val short = runCatching { Reflect.callMethod(info, "shortMessage") as? String }.getOrNull()
                    val song = QqSong.read(info.toString(), short.orEmpty()) ?: return@after
                    // Binder 可能需要启动插件进程，不能阻塞播放器线程。
                    sender.execute {
                        val now = System.nanoTime()
                        if (song == sent && now - sentAt < 800_000_000L) return@execute
                        if (context.bridge.sendToResolver(QQ_PACKAGE, SONG_ACTION, song.encode())) {
                            sent = song
                            sentAt = now
                        }
                    }
                }
            }
        }
        cache.putString(key, name)
    }
}
