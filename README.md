# QQ音乐 · SuperLyricX

通过Hook的方式为SuperLyricX 提供 QQ音乐 的歌词

`hk.uwu.slx.qqmusic` 在 QQ 音乐加载歌词时识别歌曲 ID，由 SuperLyricX 的插件进程请求同步歌词、译文和罗马音。无法取得歌曲 ID 时，按歌名、歌手和时长在 QQ 音乐中匹配候选。搜索落空或请求失败时交回 SuperLyricX 处理。

## 使用

1. 在 SuperLyricX 插件页点击 `+`，导入 `.slxp` 并启用。
2. 确认 LSPosed 作用域包含 QQ 音乐（`com.tencent.qqmusic`），完全退出并重新打开 QQ 音乐。
3. 联网播放歌曲。需要校准播放延迟时，在插件设置中开启歌词偏移校准。

## 本地构建

使用 JDK 21、Android SDK 36 和 Build Tools，配置 `ANDROID_HOME` 或在 `local.properties` 指定 `sdk.dir`。

```bash
./gradlew checkLicenseHeaders testDebugUnitTest packageSlxp
```

插件与校验文件输出到 `build/outputs/slxp/`。Windows 可使用 `gradlew.bat`。

## 许可

本插件代码使用 [GPL-3.0](LICENSE)。SuperLyricX 构建模板保留其 [MIT 许可](LICENSE-MIT)。
