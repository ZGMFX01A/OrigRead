# OrigRead 产品主页

原生 HTML / CSS / JavaScript，无构建步骤，无外部字体或运行时依赖。直接发布本目录即可。

## 预览与部署

在仓库根目录运行 `python -m http.server 4173`，访问 `http://localhost:4173/site/`。

GitHub 仓库 **Settings → Pages → Build and deployment → Source** 选择 **GitHub Actions**。合并到 `main` 后，`site/**` 或部署工作流的变更会触发 `.github/workflows/pages.yml`；也可手动运行。工作流上传 `site/`，不构建 Android 项目。首次部署后，以 Actions 返回的地址为准。

中文入口为 `/OrigRead/`，英文入口为 `/OrigRead/en/`，两者都包含完整静态正文。语言切换会更新 URL 并保留当前演示状态，支持浏览器前进、后退和新标签页；旧的 `?lang=en` 链接会在启用 JavaScript 时归一到英文入口。页面语言以 URL 为准，主题与强调色偏好保存在浏览器本地。所有图片均位于 `assets/`，兼容 GitHub Pages 项目子路径。

## 双语 SEO 与分享预览

默认正式地址为 `https://zgmfx01a.github.io/OrigRead/`。中文、英文页面分别提供静态 title、description、canonical、双向 hreflang（含 x-default）、Open Graph 和 Twitter 大图卡片；分享爬虫无需执行 JavaScript。

`assets/og-zh-CN.png` 和 `assets/og-en.png` 为 1200 × 630 的本地 PNG 预览图。编辑源为 `site/maintenance/social-preview.html`，可在本地服务器打开 `/site/maintenance/social-preview.html` 或附加 `?lang=en` 预览；按 1200 × 630 视口导出对应 PNG 后，替换本目录的预览图。

`sitemap.xml` 列出两个正式语言入口。部署后，可将 `https://zgmfx01a.github.io/OrigRead/sitemap.xml` 提交到搜索引擎站长工具。

维护中文正文及 `data-en` 文案时，编辑 `site/index.html`，再运行：

```powershell
python site/maintenance/update-seo.py
```

脚本用 Python 标准库更新双语 head、英文静态正文与站点地图，生成结果一并提交，部署时不构建。不要直接编辑生成的 `site/en/index.html`。`python site/maintenance/update-seo.py --check` 检查产物是否过期，Pages 工作流也会执行此检查。

采用自定义域名时，先修改脚本中的 `SITE_URL` 并重新生成，再部署，保证 canonical、hreflang、OG 图片绝对地址与 sitemap 同步。

## 内容与素材维护

功能以源码为准，README 和 USER_GUIDE 作补充。本次核对的关键入口：

| 内容 | 源码依据 |
| --- | --- |
| Android 8.0+、ARM64、双包名、共享 AI、APK 命名 | `app/build.gradle.kts` |
| 探测顺序、成功短路、候选评分排序 | `app/src/main/java/me/ash/reader/ui/page/home/feeds/subscribe/SubscribeDiscovery.kt`、`SubscribeRssDiscovery.kt`、`SubscribeSourceCandidate.kt` |
| 正向与反向 Citation | `app/src/main/java/me/ash/reader/ui/component/reader/PendingCitationNavigation.kt`、`app/src/llm/java/me/ash/reader/llm/chat/ui/LlmCitationReturnNavigation.kt` |
| OpenAI 兼容、快捷消息、Skills、MCP | `app/src/llm/java/me/ash/reader/llm/runtime/OpenAiCompatibleLlmAdapter.kt`、`chat/ui/LlmArticleAssistantSheet.kt`、`skill/`、`mcp/` |
| 翻译、TTS、带原链接的分享 | `app/src/main/java/me/ash/reader/infrastructure/translation/`、`infrastructure/share/ReadingShareContent.kt`、`ui/page/home/reading/tts/` |
| 配置备份、密钥加密、同机版本同步 | `app/src/main/java/me/ash/reader/infrastructure/backup/`、`infrastructure/editionsync/` |

源码默认本地构建版本为 `1.0.0`，标签构建由 `RELEASE_VERSION` 覆盖。主页不把本地默认值当成最新发布版：浏览器从 GitHub Releases API 读取版本，精确匹配 `OrigRead-vX.Y.Z.apk` 与 `OrigRead-X-vX.Y.Z.apk`。限流、超时、无效响应或缺失对应附件时，下载按钮保留发布页入口，不猜测下载地址。

多源演示遵循本地账户的实际探测顺序：RSS / JSON → RSSHub → 静态网页 → 动态网页；JSON 类地址可先试 JSON。找到可用结果后提前结束，不演示不存在的“总是探测全部来源”。示例网址使用保留的 `.example` 域名，不会实际访问；文章、AI 回答与订阅条目均为本页编写的演示内容，不调用模型。切换卡展示可选能力，不配置真实 AI 服务。

Logo 来自 `assets/readme/logo.png`；中英文截图分别来自 `assets/readme/screenshots/zh-CN/`、`en-US/`。平板截图原文件名 `reading-ai-placeholder.jpg` 保留，内容已目视核实为实机界面。`logo-llm.png` 为 X 版素材，fastlane 图片为其他界面素材；主页选用 README 当前品牌与截图，未混用旧商店图。更新截图时替换本目录的对应副本。

Desktop、指南、许可证和 Read You 致谢链接来自仓库 README。许可证为 AGPL-3.0-only；配置备份不含文章正文、已读与收藏状态，勿与同机版本同步的范围混淆。

## 验证入口

JavaScript 语法：`node --check site/app.js`。

浏览器验证：桌面、平板和手机宽度；双向引用及段内滚动；翻译开关；手机面板切换；四种来源演示；AI 开关；主题色与深浅模式；中英文及截图联动；图片放大、方向键和 Escape；Releases 成功、失败、附件缺失的降级；`prefers-reduced-motion`。
