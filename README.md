# 波点音乐 SuperLyricX 官方参考插件 (`com.hchen.slx.bodian`)

基于 [SuperLyricX Plugin API](https://github.com/HChenX/SuperLyricX) 与 [SuperLyricX-Plugin-Template](https://github.com/HChenX/SuperLyricX-Plugin-Template) 构建的**官方参考示例插件**，面向波点音乐（`cn.wenyu.bodian`）。

通过 Hook 波点音乐本地歌词缓存入口 `LyricsRunner4Flutter` 直接读取宿主下载好的逐字 LRCX / LRC 歌词文件，完整示范了纯 `APP_HOOK`（含 `appHookPolicy` + `setAutoHoldPolicy` 无耦合切歌拦截）架构下 `plugin-api` 的核心能力，供第三方插件开发者参考。

## 架构与 API 演示清单

| 能力模块 | 实现位置 | 说明 |
|---|---|---|
| **插件清单与图标** | `slxp-plugin-manifest.json` / `icon.png` | 纯 `APP_HOOK` 类型、显式作用域 `cn.wenyu.bodian`、`appHookPolicy` 切歌自动拦截声明、最小权限集、192×192 PNG 图标 |
| **全部 4 类声明式设置** | `slxp-plugin-manifest.json` / `BodianConfig.kt` | 完整演示 `BOOLEAN`、`INT`（带 `min`/`max`）、`SELECT`（带 `options`）、`STRING` |
| **静态资产读取** | `src/main/assets/bodian-rules.json` | 通过 `context.openAsset("bodian-rules.json")` 读取插件内置规则 |
| **懒加载 DexKit + 版本缓存** | `BodianAppHookPlugin.kt` | 使用 `context.dexKit.cacheFor(...)` 与 `context.dexKit.open(...)` 定位混淆类 `LyricsRunner4Flutter` |
| **HookTool 4.0 DSL** | `BodianAppHookPlugin.kt` | 使用 `hook(targetConstructor) { after { ... } }` 与 `Reflect` 截取本地缓存文件路径与曲目信息 |
| **自定义格式解析 + 宿主解析器** | `BodianLrcxParser.kt` / `BodianAppHookPlugin.kt` | 逐字解码波点/酷我 `[kuwo:...]` LRCX 产出 `PluginLyricDoc` / `PluginLyricWord`；非 LRCX 回退至 `context.parser.parse` / `bridge.submitRawLyric` |
| **核心引擎有机协同** | `BodianAppHookPlugin.kt` | 演示 `appHookPolicy` + `bridge.setAutoHoldPolicy` 无耦合拦截核心搜词，以及 `holdTrack` / `submitLyric` / `submitRawLyric` / `submitPureMusic` / `submitOffset` / `releaseToCore` / `withdrawLyric` / `fetchOnlineLyrics` + `mergeTranslation` |

## 本地构建与验证

```bash
# 运行单元测试 + SPDX 版权头检查 + 编译打包 .slxp 归档
./gradlew test checkLicenseHeaders packageSlxp
```

产物位于 `build/outputs/slxp/`：
- `com.hchen.slx.bodian-v<version>.slxp`
- `com.hchen.slx.bodian-v<version>.slxp.sha256`

在 SuperLyricX 中点击 **插件 -> 右上角 `+`（导入本地 `.slxp`）** 即可安装测试；如需上架或更新社区商店，在 `CHANGELOG.md` 中补充当前版本日志后推送至 `SuperLyricX-Plugins/com.hchen.slx.bodian` 并打标签（如 `git tag v1.1.0 && git push --tags`）即可自动发布并被商店索引。

## License

[MIT License](./LICENSE)
