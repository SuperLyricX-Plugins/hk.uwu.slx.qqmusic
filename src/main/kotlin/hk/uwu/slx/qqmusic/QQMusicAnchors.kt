/*
 * Copyright (C) 2025-2026 HChenX
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package hk.uwu.slx.qqmusic

import com.hchen.superlyricx.plugin.api.AppHookContext
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexField
import org.luckypray.dexkit.wrap.DexMethod
import java.lang.reflect.Field

private const val CACHE_KEY = "qqmusic_playing_lyrics_v2"
private const val SIMPLE_STATE = " [stateChanged] state "
private const val MANAGER = "LyricLoad#CurrentLoadManager"
private const val LOADED = " [notifyLoadSuc] Song "
private const val OTHER = "onLoadOther 3"
private const val END_TAG = "LYRIC_END_TAG"
private const val QRC_TIME = " [parseTimeForQrc] "

internal class QQMusicAnchors private constructor(descriptors: List<String>, loader: ClassLoader) {
    private val entries = descriptors.iterator()
    private fun method(loader: ClassLoader) = DexMethod(entries.next()).getMethodInstance(loader).apply { isAccessible = true }
    private fun field(loader: ClassLoader) = DexField(entries.next()).getFieldInstance(loader).apply { isAccessible = true }

    val loaded = method(loader)
    val other = method(loader)
    val songInfo = field(loader)
    private val primary = method(loader)
    private val translation = method(loader)
    private val phonetic = method(loader)
    private val lines = field(loader)
    private val text = field(loader)
    private val start = field(loader)
    private val duration = field(loader)
    private val words = field(loader)
    private val wordText = field(loader)
    private val wordStart = field(loader)
    private val wordDuration = field(loader)
    val preloaded = entries.next().takeIf { it.isNotBlank() }?.let {
        DexMethod(it).getMethodInstance(loader).takeIf { method ->
            songInfo.declaringClass.isAssignableFrom(method.declaringClass)
        }
    }

    // 只在回调中取出本次加载的三个对象，避免异步读取时 loader 已被复用。
    fun capture(task: Any): (() -> List<QqLine>)? {
        val main = primary.invoke(task) ?: return null
        val trans = translation.invoke(task)
        val roma = phonetic.invoke(task)
        return {
            val rows = lines.list(main)
            val translations = trans?.let { lines.list(it) }?.takeIf { it.size == rows.size }
            val readings = roma?.let { lines.list(it) }?.takeIf { it.size == rows.size }
            rows.mapIndexed { index, row ->
                QqLine(
                    text.get(row) as? String ?: "", start.getLong(row), duration.getLong(row),
                    translations?.get(index)?.let { text.get(it) as? String },
                    readings?.get(index)?.let { text.get(it) as? String },
                    words.list(row).mapNotNull { word ->
                        val value = wordText.get(word) as? String ?: return@mapNotNull null
                        QqWord(value, wordStart.getLong(word), wordDuration.getLong(word))
                    },
                )
            }
        }
    }

    private fun Field.list(owner: Any?): List<*> = (get(owner) as? List<*>).orEmpty()

    companion object {
        fun resolve(context: AppHookContext, version: Long): QQMusicAnchors {
            val cache = context.dexKit.cacheFor(context.packageName, version)
            val loader = context.appClassLoader
            cache.getString(CACHE_KEY)?.let { saved ->
                runCatching { QQMusicAnchors(saved.lines(), loader) }
                    .onSuccess { return it }
                    .onFailure { cache.remove(CACHE_KEY) }
            }
            val descriptors = context.dexKit.open(context.applicationInfo.sourceDir).use { scan(it) }
            val anchors = QQMusicAnchors(descriptors, loader)
            cache.putString(CACHE_KEY, descriptors.joinToString("\n"))
            return anchors
        }

        private fun scan(dex: DexKitBridge): List<String> {
            val manager = dex.findClass { matcher { usingEqStrings(MANAGER, LOADED) } }.single()
            val loaded = manager.methods.single { it.paramCount == 2 && LOADED in it.usingStrings }
            val other = manager.methods.single { it.paramCount == 3 && OTHER in it.usingStrings }
            val task = loaded.paramTypeNames.first()
            val song = loaded.usingFields.map { it.field }.first {
                it.className == task && it.typeName == other.paramTypeNames.first()
            }
            // 该日志按原词、译文、罗马音的顺序读取三个同类型通道，后面才是辅助歌词。
            val lyric = dex.findClass { matcher { usingEqStrings(END_TAG, "FakeLyric") } }.single()
            val channels = loaded.invokes.filter {
                it.className == task && it.paramCount == 0 && it.returnTypeName == lyric.name
            }.take(3)
            check(channels.size == 3) { "QQ 音乐歌词通道不完整" }
            val lineAccess = lyric.methods.single { END_TAG in it.usingStrings }
            val fields = lineAccess.usingFields.map { it.field }.distinctBy { it.descriptor }
            val lines = fields.single { it.className == lyric.name && it.typeName == "java.util.concurrent.CopyOnWriteArrayList" }
            val text = fields.single { it.className != lyric.name && it.typeName == "java.lang.String" }
            // 播放位置先和行起点比较，再与起点 + 时长比较。
            val times = fields.filter { it.className == text.className && it.typeName == "long" }
            check(times.size == 2)

            val parser = dex.findClass { matcher { usingEqStrings("QrcParser", QRC_TIME) } }.single()
            val split = parser.methods.single {
                it.paramTypeNames == listOf("java.lang.String", text.className) && it.returnTypeName == "void"
            }
            val words = split.usingFields.map { it.field }.first {
                it.className == text.className && it.typeName == "java.util.ArrayList"
            }
            val wordType = split.invokes.single { it.className == parser.name && it.paramCount == 5 }.returnTypeName
            val word = requireNotNull(dex.getClassData(wordType))
            val wordText = word.fields.single { it.typeName == "java.lang.String" }
            val ctor = word.methods.single { it.isConstructor && it.paramTypeNames == listOf("long", "long", "int", "int") }
            val wordTimes = ctor.usingFields.map { it.field }.filter { it.className == wordType && it.typeName == "long" }
            check(wordTimes.size == 2)
            // 下一首的 SimpleLyricLoader 完成解析时不经过当前播放管理器。
            val preload = dex.findClass { matcher { usingEqStrings("SimpleLyricLoader", SIMPLE_STATE) } }
                .singleOrNull()?.methods?.singleOrNull {
                    it.paramTypeNames == listOf("int") && it.returnTypeName == "void" && SIMPLE_STATE in it.usingStrings
                }
            return listOf(loaded.descriptor, other.descriptor, song.descriptor) + channels.map { it.descriptor } +
                listOf(lines, text, times[0], times[1], words, wordText, wordTimes[0], wordTimes[1]).map { it.descriptor } +
                preload?.descriptor.orEmpty()
        }
    }
}
