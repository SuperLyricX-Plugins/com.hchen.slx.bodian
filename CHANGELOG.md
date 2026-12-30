# Changelog

## [1.1.2] - 2026-12-30
- 新增版本化更新日志支持（构建打包时强制校验 `CHANGELOG.md` 对应版本条目并同步至插件商店）
- 升级 GitHub Actions 构建工作流至原生 Node 24 版本

## [1.1.1] - 2026-12-30
- 刷新版本号用于验证商店更新状态与即时同步链路

## [1.1.0] - 2026-12-29
- 重构为纯 `APP_HOOK` 架构，移除多余的 `BodianResolverPlugin` 隔离进程依赖
- 启用 `appHookPolicy` 与动态 `bridge.setAutoHoldPolicy` 切歌自动拦截核心搜词

## [1.0.1] - 2026-12-29
- 优化插件图标为全出血 192×192 PNG，消除浅色描边光晕

## [1.0.0] - 2026-12-29
- 首次发布：通过 Hook 波点音乐 `LyricsRunner4Flutter` 缓存实现逐字 LRCX / LRC 歌词解析
