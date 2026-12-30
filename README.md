# QQ音乐 · SuperLyricX

在 QQ 音乐中播放歌曲时，插件会将当前歌曲的同步歌词直接提交给 SuperLyricX。QQ 音乐加载了逐字时间、译文或罗马音时，插件也会一并提交。

从 1.0.1 起，插件改用纯 Hook 模式（`APP_HOOK`），通过 SuperLyricX 提供的 DexKit 定位当前播放的歌词回调。插件不再单独联网搜词；如果 QQ 音乐没有加载到歌词，插件就不显示歌词。

## 使用

1. 在 SuperLyricX 插件页点击 `+`，导入 `.slxp` 并启用。
2. 确认 LSPosed 作用域包含 QQ 音乐（`com.tencent.qqmusic`），完全退出并重新打开 QQ 音乐。
3. 播放歌曲。如果歌词与声音不同步，可在插件设置中开启「启用歌词偏移校准」。

## 本地构建

使用 JDK 21、Android SDK 36 和 Build Tools，配置 `ANDROID_HOME` 或在 `local.properties` 指定 `sdk.dir`。

```bash
./gradlew checkLicenseHeaders testDebugUnitTest packageSlxp
```

插件与校验文件输出到 `build/outputs/slxp/`。Windows 可使用 `gradlew.bat`。

## 许可

本插件代码使用 [GPL-3.0](LICENSE)。SuperLyricX 构建模板保留其 [MIT 许可](LICENSE-MIT)。
