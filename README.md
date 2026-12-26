<!-- markdownlint-disable -->

<div align="center">

<img src="./src-tauri/icons/icon.png" width="112" alt="素记图标">

# 素记 · Suji

**素纸轻记 · 纯粹本地 —— 东方宣纸美学 × Apple Liquid Glass 的 Windows & Android 双端笔记**

基于 Rust 共享核心（`suji-core`）：Windows Tauri 2 + React 19 / Android 纯原生 Jetpack Compose + JNI 构建

[立即下载 (Releases)](https://github.com/blooflyrich/suji/releases/latest) · [完整更新日志](Docs/更新日志.md) · [构建版本记录](Docs/构建版本记录.md) · [反馈问题](https://github.com/blooflyrich/suji/issues) · QQ 交流群：`1093040272`

[![Release](https://img.shields.io/github/v/release/blooflyrich/suji?color=2d5a3d&label=最新版本)](https://github.com/blooflyrich/suji/releases/latest)
[![Platform](https://img.shields.io/badge/Platform-Windows%20x64%20%7C%20Android%20arm64-355c7d)](#下载安装)
[![License: MIT](https://img.shields.io/badge/License-MIT-946b1e.svg)](LICENSE)
![Jetpack Compose](https://img.shields.io/badge/Android-Jetpack%20Compose-4285F4?logo=jetpackcompose&logoColor=white)
![Tauri v2](https://img.shields.io/badge/Desktop-Tauri%20v2-24C8D8?logo=tauri&logoColor=white)
![Rust](https://img.shields.io/badge/Core-Rust%20suji--core-1f2421?logo=rust&logoColor=white)

</div>

<!-- markdownlint-restore -->

---

## 为什么做素记

大多数笔记软件要么强绑账号与云订阅，要么在桌面端与手机端割裂难用。  
**素记（Suji）** 从 v3.0.0 起正式独立演进（早期灵感源自开源项目 [Achilng/floral-notepaper](https://github.com/Achilng/floral-notepaper)），坚持 **100% 纯本地数据、零账号、零云服务、零遥测**，同时把桌面轻量便签扩展为一套覆盖 **Windows + Android** 的完整私人笔记与闪念速记工具：

- **数据完全握在自己手里**：笔记以明文 Markdown/HTML 文件与独立图片/录音附件存放在本地目录，随时可用任意工具打开或一键导出标准 ZIP 全量备份。
- **局域网点对点加密同步**：无需服务器与登录，同一 Wi-Fi 下手机与多台电脑自动发现、端到端加密同步正文、分类、印签、置顶、回收站以及图片与录音本体。
- **东方纸色 × 苹果清透（Liquid Glass）视觉与大屏单手效率**：五套中国传统东方纸色搭配下沉至背景层的洁净宣纸竹帘纹（绝不遮盖图片与按钮）、Apple 风格清透毛玻璃卡片与悬浮舱、八色矿物雅色印签、双列图文瀑布流与真 GPU 丝滑过渡动画，兼顾「随手记」的轻快与「长期整理」的井然。

---

## 核心功能亮点

### 1. 东方古彩「印签（Tag）」系统 & 双列瀑布流卡片墙

- **双源智能印签**：
  - **极简印签条**：每篇笔记标题下方一键 `+ 添加印签`，支持历史印签自动补全、新手推荐印签（复盘 / 灵感 / 待办 / 摘录 / 工作 / 日常）以及层级印签（如 `交易/早盘`、`交易/复盘`）。
  - **正文 `#标签` 自动解析**：在正文任意处输入 `#复盘`、`#交易/早盘` 即可自动提取归档，智能跳过 Markdown 标题、代码块、URL 锚点与十六进制色值，修改正文自动同步且保留手动印签。
  - **卡片快贴弹窗**：在瀑布流或列表卡片上右键 / 长按「管理印签」，无需打开笔记即可批量整理。
- **8 色中国传统矿物雅色盘**：竹青、黛蓝、赭石、胭脂、藤黄、松石、紫檀、墨韵按根标签自动分配（同族层级标签共享色系），浅色与暗夜五套纸色均清雅分明。
- **目录树 ↔ 双列图文卡片墙**：顶栏一键切换；含图笔记顶部自动呈现大封面图，并按「置顶优先 → 最新更新时间倒序」均衡排布左右两列。
- **真 GPU FLIP 丝滑筛选动画**：瀑布流顶部内置横向印签筛选轨（支持单击快切、`多选`/`Ctrl+点击` 多标签交集与父标签命中子标签），切换筛选时保留卡片沿弹簧轨迹从旧列位平滑滑行至新列位，新入场卡片错峰轻柔浮现。

### 2. 双模写作、全能媒体与图片批注

- **Markdown + 普通笔记双模式（支持自定义默认新建类型）**：
  - 在「应用设置 → 写作与阅读」中可自由指定全局默认新建笔记类型（Markdown 或富文本普通笔记），PC 与手机新建入口一键直达。
  - **Markdown 笔记**：支持 GFM 表格/任务列表精确水平对齐勾选动画、代码高亮、KaTeX 数学公式、实时分栏滚动同步、以及桌面端 **760px 黄金阅读版心 ↔ 铺满窗口** 一键切换。
  - **普通笔记（富文本）**：图片与录音直接内联呈现，支持多步独立撤销/重做、截图直接粘贴落盘。
- **上下文浮动格式条 & 动态调频 `/` 斜杠快捷命令**：选中正文文字即刻浮现极简格式胶囊；键入 `/` 呼出快捷插入菜单（插图、粘贴剪贴板图片、录音、待办、提示块、表格、代码块、公式、分割线），按个人使用频次自动将最常用指令前置首位，并自动避开网址、路径与日期。
- **自适应图文排版、原地等比缩放与内置标注**：
  - 笔记内图片默认按自然长宽比自适应排版；点选图片即可在笔记内直接拖拉右下角手柄或点按 `− / +` 等比例缩放（支持一键恢复自适应并跨端同步）；
  - 再点图片或点「大图」进入 **1×–5× 高清缩放灯箱**（支持滚轮/双指缩放、多图切换与点击背景快退），一键进入内置标注画布；
  - 标注画布提供选择/指针、画笔、荧光笔、箭头、矩形、椭圆、底色文字、自动递增序号 `①②③`、真实像素马赛克、90° 旋转、可视化裁剪、50 步撤销重做与一键恢复原图。
- **全场景极速语音笔记 & 清透宣纸语音条（v3.0.0）**：
  - 覆盖 **桌面图标长按快捷方式、主页底部液态玻璃麦克风、Android 悬浮球一级菜单原地录音、笔记编辑器工具栏 / 预览悬浮胶囊、PC 侧栏与 `Ctrl+K` 命令面板** 全场景入口；
  - 全局底部「液态玻璃录音灵动条」实时呈现呼吸红点、12 柱麦克风声波与计时器（极简两键「取消 / 完成」，录音超过 3 秒防误触保护）；
  - 全新自定义「清透宣纸语音条」通过内存 Blob URL 解码播放，彻底根治移动端预览卡在 `0:00` 的问题；瀑布流与列表卡片自动渲染竹青 `语音` 微标与声波视觉。

### 3. 纯本地局域网 P2P 加密同步（Windows ↔ Android，v4.0.0 纯事件驱动静默同步）

- **首次 6 位配对码 + 永久无感同步**：通过 3 分钟一次性 6 位配对码完成 **ChaCha20-Poly1305 AEAD** 双向信任建立，过滤办公室同网陌生设备；配对后自动记忆信任列表，支持「家里 PC ↔ 手机 ↔ 办公室 PC」多设备自由漫游。
- **纯事件驱动静默调度**：取消高频死循环后台轮询，依赖 TCP 17321 被动秒收、编辑防抖推送、冷启动单次对账以及前台切回 / Wi-Fi 恢复静默补同步（正常一致零日志刷屏、不闪灯），并内置可选「每 5 分钟低频兜底」应对单向防火墙环境。
- **穿透 VPN / TUN 局域网发现**：自动枚举物理局域网网卡定向子网广播 + 单播探测，即使双端开启代理 / TUN 虚拟网卡也能稳定直连发现。
- **块级三方合并 + 全量媒体补齐**：正文采用对称幂等块级合并（并发冲突自动保留干净原文副本），标题、多级分类、印签、置顶、隐私状态与软删除回收站随字段级 LWW 一致同步，图片与录音附件经 SHA-256 校验断点补齐。

### 4. Android 纯原生 Jetpack Compose、原生悬浮速记与 120Hz 零掉帧体验（v4.0.0）

- **纯原生架构与 60% 极致瘦身**：v4.0.0 彻底移除 Android WebView，基于 **Jetpack Compose + Kotlin 2.1 + Rust JNI（`suji-core` / `suji-android`）** 全面重铸，安装包由 `51.1 MB` 锐减至 **`20.63 MB`**，冷启动 `130ms` 淡入直达瀑布流。
- **双引擎原生编辑器与中文 IME 护航**：Markdown 源码/实时预览（CommonMark + JLaTeXMath 离线公式 + 编辑切预览块级光标锚点 + 首图宽高比预热 + 120fps 吸顶/吸底图片缩放条）与纯原生块级普通笔记编辑器（完整保留每块 IME `composition`、`Enter` 拆块与行首退格合并、支持 `<ol>`/`<a>` 与 PC 端无损互通）。
- **大屏单手交互舱、防误触设置与 120Hz 零重组侧滑**：底部 Liquid Glass 三件套随键盘帧同步上浮；常驻公开主页 + 独立暗匣双层叠放（左/右滑落锁实时透出普通主页）；设置页采用 6 大可折叠状态卡 + 滑块方向仲裁 + 开关右侧触区隔离 + `150ms` 滚停防误触保护；567×3 真实三语零闪屏瞬切。
- **极简磨砂悬浮球、原地录音与统一截图标注工作台**：任意 App 上层展开悬浮速记 / 原地 AAC 录音 / 无障碍静默截屏 / 全屏素记；悬浮球截图直连与笔记内 100% 共享的 9 工具 Compose 涂鸦标注工作台（画笔/荧光笔/箭头/矩形/椭圆/底色文字/序号 `①②③`/马赛克/90° 旋转/裁剪/原地恢复原图），且原图备份随入库保留。

### 5. 东方宣纸美学、长图海报与桌面效率工具

- **5 套精选东方纸色 + 「彩笺莫奈」动态纸色 + 4 层光学凸面液态玻璃折射（v3.1.1）**：**宣纸**（暖白竹青）、**霜白**（天青月白）、**竹露**（浅青护眼）、**暖羊皮**（夜读暖暗）、**松烟墨**（深邃暗黑），以及第 6 套 **「莫奈（随壁纸日夜）」** 动态纸色（提取 Android 12+ Material You / Windows DWM 主题色经东方低饱和矿物护栏柔化，全端联动悬浮窗与桌面磁贴）；开启液态玻璃质感后，瀑布流卡片完整呈现 4 层光学凸面与底缘棱镜折射光晕（含图卡片提取封面主色，无图卡片按印签矿物色或主题莫奈色微偏折射）。
- **私密防窥与「暗匣」空间（v3.1.0）**：支持**防窥隐藏**（列表与搜索隐藏正文摘要与封面图，防旁人余光窥屏）与**私密暗匣**（从常规列表、分类、印签、搜索与悬浮球中彻底隐身）；支持**移动端瀑布流深拉暗门 / 长按或双击左上角「素记」印徽 / `Ctrl+Shift+L` / 可选顶栏微锁**多入口开启，移动端优先指纹/面容解锁并配独立 4–6 位 PIN 兜底，Android 暗匣与防窥笔记自动开启 `FLAG_SECURE` 防截屏且切后台瞬间自动落锁，隐私级别随局域网同步跨端一致。
- **东方通栏宣纸「素记长图」（v3.2.0）**：纯本地 `1500px` 视网膜级通栏一体化宣纸高清长图渲染（无割裂外衬边、内嵌极细书笺框线与四角轻雅印标），内置宣纸肌理、思源宋体排版与笔记印签胶囊，支持**自定义底部落款、朱砂/主题小印章与整页斜向平铺防盗水印**，实时切换 6 套东方纸色（含壁纸莫奈取色）；PC 一键复制直贴微信/QQ 或保存 PNG，Android 拆分 **「保存到相册」**（MediaStore 免权限直存 `Pictures/素记/`）与 **「分享」** 双按钮。
- **PC 端效率中枢**：标题栏按 `Tab` 直达正文编辑、`Ctrl+K` 全局全文快搜与指令面板（支持 `#标签` 搜索与 `>` 快捷命令 / 快速语音速记）、`Ctrl+Space` 呼出快捷便签小窗、桌面磁贴钉屏、多级嵌套分类目录树（`A/B/C`）、跨端软删除回收站与一键全量 ZIP 备份导出。

### 6. AI 记忆底座（v5.0.0）：全文检索 × 双端离线 OCR × 修改前快照 × 本地 MCP Server

- **纯 Rust CJK 高速全文索引 & 结构化查询**：支持单双字中文切分 + BM25 字段排序，混写 `tag:`、`cat:`、`has:image|audio|ocr|todo`、`kind:`、`after:`、`before:` 精准筛查，严格隔离暗匣与防窥明文。
- **双端离线图片 OCR & 局域网 Sidecar 同步**：Windows（随包内置 **RapidOCR PP-OCRv5** + WinRT 自动降级）与 Android（`onnxruntime-android` + **`PP-OCRv5` 模型按需下载/随时删除**，未下载模型也可查看 PC 同步识字结果）后台静默识字，识别结果按图片哈希存为 `attachments/ocr/<sha256>.json` 并随局域网 LWW 互传，灯箱一键「识字」复制，搜索直出图中文字。
- **修改前本地防误改快照**：写前自动落盘版本快照至 `history/`，双端编辑器支持行级对比与一键回滚，确保本地 AI 整理或误操作均可随时无损恢复。
- **桌面端本地 MCP Server（`suji-mcp.exe`）**：内置 Loopback Streamable HTTP + 独立纯控制台 `suji-mcp.exe` 双通道，在设置页一键复制 Antigravity / Claude Desktop / Cursor 配置即可安全检索与写入公开笔记，**暗匣笔记物理 100% 不可见**。

---

## 界面预览

|             主窗口与双栏编辑              |                 快捷便签小窗                  |                桌面磁贴钉屏                 |
| :---------------------------------------: | :-------------------------------------------: | :-----------------------------------------: |
| ![主窗口截图](Docs/images/主窗口截图.png) | ![小窗多开示例](Docs/images/小窗多开示例.gif) | ![桌面磁贴示例](Docs/images/AI绘画截图.png) |

---

## 下载安装

前往 [GitHub Releases 最新版本](https://github.com/blooflyrich/suji/releases/latest) 获取对应安装包：

| 平台                       | 产物文件                               | 说明                                                                                                                                                             |
| -------------------------- | -------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **Windows x64（推荐）**    | `suji-desktop-v5.0.2-x64-setup.exe`    | NSIS 安装程序（`41.75 MB`），安装时同目录自动部署 `suji-mcp.exe`、**`PP-OCRv5` 高精度离线识字模型**并放行局域网同步端口（UDP `17320` / TCP `17321`）防火墙规则   |
| **Windows x64 便携压缩包** | `suji-desktop-v5.0.2-x64-portable.zip` | 绿色便携包（`45.42 MB`），内含 `suji.exe`、独立控制台 `suji-mcp.exe` 与 **`PP-OCRv5` 离线识字模型**（本地接入 AI 客户端推荐使用此压缩包）                        |
| **Windows x64 单文件便携** | `suji-desktop-v5.0.2-x64-portable.exe` | 单文件绿色版（`37.82 MB`），免安装双击即用（如需完整开箱即用 PP-OCRv5 与 MCP 支持，推荐安装版或便携压缩包）                                                      |
| **Android arm64**          | `suji-mobile-v5.0.2-arm64.apk`         | 纯原生 Jetpack Compose + Rust JNI + `onnxruntime-android`（`com.suji.notes`，`26.00 MB`，支持模型按需下载与从 `v3.x / v4.0.x / v5.0.0–v5.0.1` 原地覆盖无损升级） |

### 从旧版「花笺」零丢失迁移至「素记 v3.0.0」（3 步完成）

1. **电脑端**：安装并打开「素记 v3.0.0」，进入「设置 → 数据目录」指向原 `花笺` 笔记目录（或将旧目录内笔记复制至新目录），所有笔记、分类、印签、图片与录音即刻原样呈现；
2. **手机端**：直接安装 `suji-mobile-v3.0.0-arm64.apk`（与旧版花笺并存不覆盖），在「设置 → 局域网同步」与电脑端配对一次，3 秒自动把全部笔记与媒体完整同步至素记；
3. 核对两端笔记数量与媒体完整无误后，即可安心卸载旧版「花笺」。

### 局域网双端配对（3 步完成）

1. 确保电脑与手机处于同一局域网 Wi-Fi，并在两端「设置 → 局域网同步」中开启同步；
2. 在任意一端点击 **「生成 6 位配对码」**，在另一端输入该配对码完成首次信任配对；
3. 配对成功后即可永久自动无感同步，无需再次输入配对码。

---

## 常用快捷键（桌面端）

| 快捷键                              | 功能                                                                                         |
| ----------------------------------- | -------------------------------------------------------------------------------------------- |
| `Ctrl + K`                          | 打开全局全文快搜与命令面板（键入 `#标签` 搜印签，键入 `>` 执行指令）                         |
| `Ctrl + Shift + L`                  | 快速开启 / 立即落锁私密暗匣（亦支持双击左上角「素记」印徽）                                  |
| `Ctrl + Space`                      | 全局呼出快捷便签小窗（可在设置中自定义）                                                     |
| `Ctrl + S`                          | 立即保存当前笔记                                                                             |
| `/`（编辑器行首或空格后）           | 呼出斜杠快捷插入菜单（图片 / 录音 / 待办 / 表格 / 公式 / 分割线等）                          |
| `V / B / H / A / R / O / T / N / M` | 图片标注画布快捷切换工具（选择 / 画笔 / 荧光笔 / 箭头 / 矩形 / 椭圆 / 文字 / 序号 / 马赛克） |

---

## 技术栈与项目结构

- **共享核心（Rust Workspace）**：`src-tauri/crates/suji-core`（本地文件存储、全文检索、块级三方合并、ChaCha20-Poly1305 纯事件驱动局域网同步、标准 ZIP 备份）与 `src-tauri/crates/suji-android`（57 个 JNI 原生桥接）
- **桌面端（Windows / macOS / Linux）**：Tauri v2 + React 19 + TypeScript + Vite 8 + Tailwind CSS v4 + Konva + KaTeX + i18next
- **Android 纯原生端（`android-native/`）**：Kotlin 2.1 + Jetpack Compose + Coil 3 + Telephoto + Haze + CommonMark + JLaTeXMath，并集成原生悬浮球与悬浮速记窗（`FloatingBubbleService`）、媒体投影/无障碍截屏服务（`ScreenCaptureService` / `FloralAccessibilityService`）与统一暗室标注宿主（`FloatingImageAnnotatorActivity`）

```text
floral-notepaper/
├── android-native/             # Android 纯原生 Jetpack Compose 工程（首页/瀑布流/双引擎编辑器/语音/灯箱/标注/长图/设置/暗匣）
├── src/                        # 桌面端 React 前端与三语国际化基准源（src/locales/{zh-CN,zh-HK,en-US}）
├── src-tauri/                  # Rust Workspace（桌面 Tauri 宿主 + crates/suji-core 共享核心 + crates/suji-android JNI 桥）
├── scripts/                    # 版本同步、三语 XML 生成、命令契约校验、Android/Windows 本地构建脚本
└── Docs/                       # 更新日志、构建版本记录、开发工程铁律（DEV_NOTES）与 Release Notes
```

---

## 从源码构建

### 环境要求

- Node.js 20+ & npm
- Python 3.10+（用于同步 Android 三语资源 `scripts/sync-android-locales.py`）
- Rust Stable Toolchain（Windows 桌面端需 MSVC + WebView2；Android 端另需 `aarch64-linux-android` target、Android SDK/NDK 27 与 JDK 17+）

### 常用命令

```bash
# 安装前端依赖
npm install

# 启动桌面端开发模式
npm run tauri dev

# 运行全量静态检查、前端单测、命令契约与 Rust 工作区测试
npx tsc --noEmit
npm test
npm run lint
npm run check:commands
cargo test --manifest-path src-tauri/Cargo.toml --workspace

# 同步三语资源并运行 Android 纯原生 JVM 单测 / 构建 Release APK（Windows PowerShell）
python scripts/sync-android-locales.py
powershell -ExecutionPolicy Bypass -File scripts/build-android-native.ps1 -Mode test
powershell -ExecutionPolicy Bypass -File scripts/build-android-native.ps1 -Mode release

# 构建桌面端生产安装包
npm run build
npx tauri build
```

---

## 文档与版本历史

- 用户向完整版本演进：[Docs/更新日志.md](Docs/更新日志.md)
- 构建产物、校验与技术复盘台账：[Docs/构建版本记录.md](Docs/构建版本记录.md)

## 致谢

本项目 Fork 自 [Achilng/floral-notepaper](https://github.com/Achilng/floral-notepaper)，感谢原作者构建的优雅底色与桌面便签基础框架。

## 许可证

基于 [MIT License](LICENSE) 开源。
