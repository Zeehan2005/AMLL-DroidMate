# LyricKt 原生歌词模块（原型接入）

来源：<https://github.com/Zennmn/LyricKt>，commit `171c2f4c1dfbe5af9fe80d96d34ee2b88d0ed1da`。

上游源码通过 git submodule 固定在 `third_party/LyricKt`。`:lyrickt` 模块的 `projectDir` 指向 submodule 的 `lyrics/`，但使用本目录的 `lyrickt.build.gradle.kts`（AGP 9 / Java 25 / 依赖版本已对齐宿主工程），不直接使用上游构建脚本。

原项目许可证：AGPL-3.0-only，详见本目录的 `LICENSE` 与 `THIRD_PARTY_NOTICES.md`（第三方许可文本见 `licenses/`）。
