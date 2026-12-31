# Suji 开发复盘与工程约束笔记（DEV_NOTES）

> 本文档持续追加沉淀项目重构与排障过程中的核心决策思路、踩坑根因及硬性工程约束，供后续开发与新会话快速对齐，避免重复踩坑。

---

## 2026-12-03 · v4.0.0 Android 纯原生重构复盘（为什么放弃在初版修补，改为「保底重做 UI + 分块分段」）

### 一、背景与决策核心思路

在首次尝试将移动端由 Tauri WebView 重写为纯原生 Jetpack Compose（分支 `feat/v4-native-android`）时，虽然功能清单几乎全部写了一遍，但真机对照 `v3.2.2` 出现大量**UI 错位排列、手势/动效掉质与边缘细节遗漏**。

经逐层代码审计，我们没有选择「继续在 3,700 行巨石文件上修修补补」，也没有「从零全部推倒重来」，而是采用 **「保底重做 UI + 分块分段真机验收」** 策略：

1. **精准剥离并复用已验证的底层资产（约占全工程 35%–40% 工作量）**：
   - 从 `main (v3.2.2)` 新建干净分支 `feat/v4-native-modular`，仅 cherry-pick 纯 Rust 核心工作区抽离与 JNI 桥接（`suji-core` + `suji-android` 51 个接口，桌面端 `src-tauri` 仅改 73 行且 `cargo check` / 153 项 Rust 单测全绿）；
   - 直接复用与 `v3.2.2` 逐行一致的 6 个既有原生服务（`FloatingBubbleService` 等）、`SujiBridge`/`SujiRepository`/`QuickNoteIngestor` 及核心解析器与单测。
2. **先建防错位原子层，再分 Stage 逐块重写 UI**：
   - 将状态拆为按领域隔离的 StateHolder（`AppSessionViewModel` / `HomeFilterStateHolder` / `SyncStateHolder`），用 `StateFlow.combine` 真正缓存派生列表；
   - 在 Stage 1 先固化精确几何 Token（`SujiTokens`）、双层 Haze 液态玻璃（`SujiGlassSurface`）、防错位原子组件库（`SujiPrimitives`）与零抖动零重组侧滑容器（`SujiSwipeBackContainer`），经真机预览 APK 过眼后再逐段推进 Stage 2（首页）→ Stage 3（编辑器）→ Stage 4（媒体/设置/收尾）。
3. **三语国际化一次做真**：
   - 编写 `scripts/sync-android-locales.py`，以 `zh-CN` 为锚点自动把 `src/locales/{zh-CN,zh-HK,en-US}/translation.json` 转为 Android `values*/strings_i18n.xml`（376×3 词条，跨语序翻转仍保持 `%1$s`/`%2$s` 参数位对齐），配合 `ProvideSujiLocale` + `AppCompatDelegate.setApplicationLocales` 实现 120fps 零闪屏瞬切。
4. **跨会话无缝接力与最终收尾机制**：
   - 所有 Stage 顺次提交在**同一条连续分支** `feat/v4-native-modular` 上，不产生多分支手工合并成本；
   - 在工作区根目录维护轻量交接文档 `v4重构交接手册.md`（记录分支、最新 commit、文件清册、铁律与下一段交接词），每完成一个 Stage 就新开会话保持上下文清爽，全部过关后单开一个「总装发布会话」统一清理沙盒、双端验测、更新日志并合入 `main`。

---

### 二、踩过的坑（实锤根因与修复对照）

#### 1. 流程与上下文坑

- **大爆炸重写 + 全仓大补丁导致巨石膨胀与「清单幻觉」**：
  - _现象_：`feat/v4-native-android` 在 18 分钟内一次灌入 12,383 行，随后又做了两轮 +7,602 / +12,146 行全仓补丁，导致 `EditorScreen.kt` 膨胀至 **3,719 行**（单函数 1,774 行）、`HomeScreen.kt` **2,507 行**、`SettingsScreen.kt` **1,849 行**、`SujiViewModel.kt` **1,466 行**。
  - _根因_：巨量单文件本身就会撑爆后续修改上下文，AI 只记得功能名词（关键词全有），却丢失 `v3.2.2` 数十个版本积累的交互与像素细节，补丁叠补丁极易修 A 坏 B。
- **后端能力已写好但 UI 漏接**：
  - _现象_：`SujiRepository.cleanUnusedImages()`、`nativeSyncSetDebounce`、`HomeScreen` 对 `backgroundImagePath` 的渲染代码都已存在，但设置页压根没接入口；`readingWidth`、`应用内更新检测` 等漏掉。

#### 2. Compose UI 排布与视觉错位坑

- **Compose `Row` 与 CSS Flexbox 收缩优先级相反，导致窄屏挤压/竖排折行**：
  - _现象_：编辑页顶栏把 7 个控件直接平铺在一个 `Row` 里，左侧未加 `weight(1f)`，右侧胶囊文本未设 `maxLines = 1, softWrap = false`，窄屏或系统放大字体时右侧按钮被挤成两行竖字或裁切出屏。
  - _修复_：收口到 `SujiTopBar`，强制左区 `Modifier.weight(1f)` 优雅截断、右区固定宽度零压缩，所有胶囊/标签强制 `maxLines = 1, softWrap = false`。
- **裸用 Material 3 默认 `Switch` 与 `IconButton` 破坏对齐**：
  - _现象_：M3 `Switch` 粗厚（52×32dp）且带 48dp 隐形触控外撑，直接撑乱设置行高与右侧基线；`IconButton` 的最小触控区干扰顶栏与分类树 1B 三键垂直对齐。
  - _修复_：统一替换为 `SujiCompactSwitch`（38×22dp）与基于 `Box` 的精确槽位 `SujiIconSlot`（顶栏 `34×34dp`、分类 1B 三键 `26×26dp`）。
- **`SujiGlassSurface` 硬编码 `22.dp` 圆角且叠画双层边框**：
  - _现象_：`drawRoundRect` 写死 `CornerRadius(22.dp)` 后又叠加 `.border(..., shape)`，导致底部圆形语音键和小胶囊出现错位双重圆角边缘。
  - _修复_：通过 `shape.createOutline(size, layoutDirection, this)` 绘制唯一一层严格贴合任意 `shape` 的渐变光学棱线。
- **跨页顶栏几何基准不统一 & Logo 涟漪撑大导致 10dp 横跳**：
  - _现象_：主页顶栏 48dp、设置页 44dp、编辑页无固定高度且缺底线；Logo 长按条件插入 `34.dp Canvas` 导致旁边「素记」文字瞬间右移 10dp 再回弹。
  - _修复_：`SujiTokens` 统一全应用顶栏 `44.dp` + `0.6.dp` 底线；Logo 固定 `24.dp` 尺寸，涟漪改用 `drawBehind` 绘制不占布局空间。
- **`BasicTextField` 占位符与输入文本上下基线错位**：
  - _现象_：`decorationBox` 未用 `Box(contentAlignment = Alignment.CenterStart)` 且占位字号与输入 `textStyle` 不一致。
  - _修复_：收口到 `SujiSingleLineInput`，统一字号、行高与 `Alignment.CenterStart`。

#### 3. 性能、手势与输入法暗伤坑

- **Haze 液态玻璃父子自引用 + 背景纹理漏出采样源**：
  - _现象_：`HomeScreen` 外层 `Column` 挂 `.hazeSource(hazeState)`，内部卡片 `WaterfallNoteCard` 又调 `hazeEffect(hazeState)` 形成循环引用，而 `PaperTextureOverlay` 反而落在 `hazeSource` 外面。
  - _修复_：采用**双层兄弟 Haze 架构**——`PaperBackgroundLayer` 独立挂载 `bgHazeState` 专供卡片玻璃采样；内容区整体挂载 `dockHazeState` 专供底部 Dock 与悬浮菜单采样。
- **侧滑返回坐标反馈抖动 + 120Hz 全树重组**：
  - _现象_：`sujiSwipeBack` 把 `.graphicsLayer { translationX }` 写在 `.pointerInput` 之前，拖动位移污染了局部触摸坐标；同时 `MainActivity` 暗幕在组合阶段直接读取 `swipeProgress`，导致侧滑每一帧触发整个页面树 120Hz 重组；且横滑锁定时未收起浮层。
  - _修复_：`SujiSwipeBackContainer` 将 `pointerInput` 置于外层绝对静止 `Box`，内层仅做 GPU `graphicsLayer` 位移；底层缩放与暗幕只在 `graphicsLayer`/`drawBehind` 阶段读取 `MutableFloatState` 实现 **0 次重组**；横滑锁定第 1 帧回调 `onSwipeLock()` 立即收起浮层。
- **普通笔记块编辑器丢弃 IME `composition`**：
  - _现象_：`PlainBlockEditorPane` 每次重组重建 `TextFieldValue(annotated, safeSelection)` 丢弃 `composition`，破坏中文拼音输入法候选与组字；且缺失回车拆块、行首退格合并以及 `<ol>`/`<a>` HTML 跨端保真。
- **假多语言空壳 + 无缓存计算属性 + 封面图绕过缓存**：
  - _现象_：切繁中/英文只弹 Toast，全项目 `stringResource` 数为 0；`SujiUiState.visibleNotes / allTags` 为无缓存 `get()` 属性，Toast 变化就全库重排；瀑布流封面在 `LaunchedEffect` 手写 `BitmapFactory.decodeFile` 反复读盘解码。
  - _修复_：脚本自动生成真实三语资源；过滤排序改 `StateFlow.combine` + `stateIn` 缓存；封面图全面走 Coil3 内存缓存。

---

### 三、后续必须遵守的工程约束规则

#### A. 协作与迭代节奏规则

1. **严禁大爆炸全量重写**：大模块迁移必须先走 `/plan` 明确分期边界，拆成可独立编译、可真机验收的 Stage（单次会话只聚焦 1 个 Stage）。
2. **真机逐段门禁**：每个 Stage 必须产出真机 APK 并通过视觉/手感验收，再开下一新会话推进，并用根目录交接手册同步最新 commit 与验收结论。
3. **代码体量红线**：正式 UI 单文件 **≤ 450 行**、单个 `@Composable` **≤ 150 行**；禁止 40+ 参数从 `MainActivity` 层层透传。

#### B. Compose UI 对齐与渲染规则

4. **原子原语先行**：顶栏、图标槽、胶囊、开关、分段条、单行输入框、玻璃容器、分组卡片一律使用 `ui/design/` 统一组件，禁止业务页散写裸 M3 `Switch` / `IconButton` 或手搓局部样式。
5. **横向 `Row` 防挤压铁律**：所有横向容器必须显式划分「可收缩区（`weight(1f)` + `maxLines = 1, overflow = Ellipsis`）」与「不可压缩区（`maxLines = 1, softWrap = false` + 固定 `dp` 槽位）」。
6. **双层 Haze 与单层轮廓描边铁律**：严禁在 `hazeSource` 子树内对同一个 `HazeState` 调用 `hazeEffect`；任何自定义玻璃描边必须基于 `shape.createOutline(...)`，严禁硬编码固定圆角。
7. **高频手势零重组铁律**：手势监听（`pointerInput`）必须挂在不受自身动画平移影响的静止父容器；拖动手势进度只能写入状态并在 `graphicsLayer` / `drawBehind` 阶段读取，严禁在 Composition 阶段消费高频帧值。
8. **动效不改布局尺寸**：涟漪、呼吸光环、选中高亮等微动效优先使用 `drawBehind` / `graphicsLayer`，严禁在动画起止时改变容器宽高导致文字或邻近控件跳动。

#### C. 数据、输入法与回归验证规则

9. **中文 IME 保护铁律**：任何封装 `BasicTextField` 的富文本/代码/块编辑器都必须完整保存并传递 `TextFieldValue`（含 `composition`），绝不可在重组时用 `(text, selection)` 重新构造丢弃 `composition`。
10. **派生数据必须缓存、图片必须走缓存**：列表搜索/标签/分类聚合必须由 `StateFlow.combine` 缓存计算，避免无关 UI 状态变化触发全库遍历；本地缩略图/封面图一律走 Coil3 内存缓存并锁定宽高比防跳动。
11. **真实多语言契约**：严禁写“仅存偏好/弹 Toast”的空壳语言切换；新增或修改文案统一同步到 `src/locales/*/translation.json` 并运行 `scripts/sync-android-locales.py` 重新生成 Android XML。
12. **全链路回归门禁**：每次提交前必须验证：
    - 触碰 Rust 时跑通 `cargo test -p suji-core` 与桌面端 `cargo check`；
    - 触碰 Android 逻辑或资源时跑通 `scripts/build-android-native.ps1 -Mode test` 与 `-Mode release`（确认零 Kotlin 警告、`lintVitalRelease` 与 R8 通过）。

---

## 2026-12-04 · Stage 2 真机视觉、交互与焦点生命周期精修复盘（commits `5bdea58` / `6fb7e3d` / `22c279a`）

### 一、核心解决思路

Stage 2 主干功能落地后，通过真机逐屏走查暴露出 12 处「逻辑上没错、但真机手感/视觉显糙」的细节问题。本轮精修围绕四条主线一次性系统收口，而不是逐点打补丁：

1. **排版与视觉光学对齐体系化**：
   - 解锁 `HarmonyOS_Sans_SC.ttf` 可变字体的 `400/500/600/700` 真实四字重，恢复标题、正文、元信息的清晰字重层级；
   - 在原子层（`SujiPill`、`SujiSingleLineInput`）与业务卡片层（`sujiTightTextStyle`）全面禁用 Android 遗留 `includeFontPadding` 并启用 `LineHeightStyle(Alignment.Center, Trim.Both)`，从根上消除 CJK 文字在小胶囊内下沉、卡片行距失衡与清单卡片偏厚的问题；
   - 区分「内容卡片玻璃（全画布无缝棱镜漫射）」与「控制舱/菜单玻璃（`enablePrism = false` 纯净雾面玻璃）」，统一圆角、留白与有图/无图等高比例。
2. **数据行为贴合直觉（零闪现草稿 + 按序封面）**：
   - 把新建笔记从「先写空文件进库再打开」改为纯内存草稿路由（`SujiRoute.Editor(noteId = "")`），彻底消灭空笔记闪烁与同步引擎误回填标题；
   - 将瀑布流/清单封面的判定从「全文有图即显示」收紧为「首图位于正文头部顺序内（跳过重复首行标题后前 30 个非空白字符以内）」，并在 IO 线程预热缓存保证首帧零读盘。
3. **常驻首页的输入法与焦点全链路闭环**：
   - 因导航壳常驻 `HomeScreen` 以换取零抖动滑返，底栏搜索框一旦获焦便不会随键盘收起或子页切换自动失焦。改为六重联防（Manifest `stateAlwaysHidden|adjustResize` + 监测 `WindowInsets.ime` 关闭自动清焦 + 列表滚动清焦 + 搜索外区域非消费式触摸清焦 + 路由切入/切回清焦 + 同级浮窗互斥收起），同时让底栏随 `navigationBars.union(ime)` 帧同步上浮、视口加 `.imePadding()` 避免键盘遮挡。
4. **呼吸感与完整退场的分层动效编舞**：
   - 2A 长按浮卡改为「缓存非空节点 + `updateTransition` 三层独立动画」：全屏高斯模糊独立渐融（0.5dp ↔ 22dp，不整体缩放，左右留足 44dp 虚化退场区）、预览卡轻弹性弹簧浮起并伴随微幅悬浮呼吸感、菜单错峰 45ms 自下缘柔和绽开；
   - 瀑布流与目录树保持 `Lazy` 容器常驻，以 `Modifier.animateItem` 弹簧重排替代硬切换。

---

### 二、踩过的坑（现象 → 根因 → 修复对照）

#### 1. 视觉排版与光学对齐坑

- **可变字体单字重塌陷导致全站缺粗细层次**：
  - _现象_：标题设为 `FontWeight.Bold`，真机看起来却与正文一样细弱。
  - _根因_：`HarmonyOS_Sans_SC.ttf` 是可变字体（含 `fvar` 表），但 `SujiTheme.kt` 仅注册了一个 `Font(R.font.harmonyos_sans_sc)` 默认 400 字重，导致 `Medium/SemiBold/Bold` 全回退到 400。
  - _修复_：显式通过 `FontVariation.Settings(FontVariation.weight(400/500/600/700))` 注册四档字重。
- **Android 默认 `includeFontPadding = true` 破坏微胶囊居中与卡片垂直韵律**：
  - _现象_：新建菜单的「默认」19dp 胶囊文字明显下沉贴底；瀑布流标题/摘要/标签/日期之间空隙一大一小如狗啃；清单卡片每行上下叠加隐形字高冗余，整卡虚高至 ~90dp（长宽比例笨重）。
  - _修复_：在 `SujiPill`、`SujiSingleLineInput` 及 `sujiTightTextStyle` 全面启用 `PlatformTextStyle(includeFontPadding = false)` + `LineHeightStyle(Alignment.Center, Trim.Both)`；小高度胶囊（`≤ 22.dp`）自动收紧至 `10.sp` / `7.dp` 水平内边距；清单卡片重构为 **~56–58dp 紧凑双行条带**（首行 Bold 标题 + 状态微标 + 右贴等宽日期；次行单行摘要 + 右贴印签/分类；缩略图缩至 `40×40dp` 与无图卡片完全等高）。
- **局部 `drawRect` 截断大半径径向渐变造成底栏色带割裂**：
  - _现象_：底栏「搜索 / 分类 / 语音」胶囊中间出现一条明显横向明暗分界线，像上下两块拼在一起。
  - _根因_：`SujiGlassSurface` 在 `0..36%` 和 `62..100%` 高度的局部矩形内绘制大半径径向渐变，导致渐变在 `36%`/`62%` 处被硬裁切；同时底栏控制舱不应叠加卡片用棱镜偏色，且未筛选状态的「分类」按钮多了嵌套边框。
  - _修复_：棱镜渐变为全画布无缝绘制；新增 `enablePrism: Boolean = true`，底栏/麦克风/浮窗/2A 菜单统一 `enablePrism = false` 走纯净雾面玻璃；未选中分类按钮去除多余内嵌描边。
- **宣纸卡片套用 `hazeEffect` 抹平细纹 + 透明卡片用 `Modifier.shadow` 出现「回字形」挖空内框 + `BlurMaskFilter` 导致 120Hz 掉帧**：
  - _现象_：1）卡片开 `hazeEffect(8~20dp)` 后背景宣纸 6dp 横纹消失显得像实心卡；2）改用多路 `BlurMaskFilter` + `clipOutPath` 后 120Hz 滚动轻微掉帧；3）改用 Android 原生 `Modifier.shadow(elevation = 9.dp)` 配合高透明玻璃卡后，卡片呈「回字形」（外圈透明暗影、中间出现一块偏白内矩形）。
  - _根因_：1）`6.dp` 周期细纹经大半径高斯模糊对比度归零；2）Android Skia/HWUI 假定所有 `Modifier.shadow` 投影体都是**不透明实体**，主动把阴影正中央挖空省填充率，透过透明玻璃卡就直接暴露出「外暗环 + 内白框」的回字形假象；3）每帧 `BlurMaskFilter` / `clipOutPath` 与未缓存 `Brush` 击穿 8.3ms 帧预算。
  - _修复_：宣纸卡片切为 `blurRadius = 0.dp` 纯透晶体层（中段白度 ≤ `10%`，宣纸纹路从左到右均匀直出）、补齐 **360° 亮白菲涅尔外棱边（含底边反光）**；彻底移除透明卡片的 `Modifier.shadow`，改为 `drawWithCache` 预缓存 **6 圈严格位于卡片轮廓之外（内边界 `≥ 0`）的渐变圆角描边柔影**（0 内部像素、0 `BlurMaskFilter`、0 `clipOutPath`、0 逐帧分配）。
- **`LazyRow` 误用 `weight` 吞字 + 胶囊混用 `alignByBaseline()` 导致数字偏低一高一低**：
  - _现象_：顶部标签筛选轨一度因 `weight` 只剩 `• 22`；改用 `alignByBaseline()` 后，较矮的数字（`9.5sp`）被强行拉齐中文底边基线，视觉重心比中文和圆点明显偏低（一高一低）。
  - _根因_：1）`LazyRow` 传入 `Constraints.Infinity`，`Modifier.weight` 会被压成 `0px`；2）在单行微胶囊内，较矮的数字应与中文、圆点共享**水平中轴几何中心**（如 `v3.2.2` CSS `align-items: center; line-height: 1` 上下对称缩进 1px），而不是压到底部基线；3）此前还混用了系统默认字体与 `Monospace`、且数字误承大行高。
  - _修复_：禁 `weight` 改 `Modifier.widthIn(max = ...)`；移除 `alignByBaseline()`，全标签轨统一 `26.dp` 高度与 `LocalSujiFontFamily`（数字配 `fontFeatureSettings = "tnum"`），文本 `11.sp/11.sp` 与数字 `10.sp/10.sp` 严格 `lineHeight = fontSize` + `includeFontPadding = false` + `LineHeightStyle(Center, Trim.Both)`，与 `4.5.dp` 圆点直接在同一 `Row(verticalAlignment = Alignment.CenterVertically)` 中心轴对齐。

#### 2. 数据直觉与封面判定坑

- **点击新建即刻写空文件进库，引发空笔记闪现与标题误回填**：
  - _现象_：点 `+` 后如果没写字马上退出，首页会先闪出「无标题笔记」再消失；停留一会儿则会被自动填成「未命名笔记」变成垃圾空笔记。
  - _根因_：`createNewNote` 点击瞬间就落盘创建空记录并推送到列表，触发局域网同步防空兜底逻辑 `fallback_title` 回填「未命名笔记」。
  - _修复_：引入纯内存未落盘草稿路由 `SujiRoute.Editor(noteId = "", draftKind, draftCategory, draftInVault)`，只有真正产生标题/正文内容时才落盘生成真实笔记。
- **瀑布流忽略图片在正文中的真实顺序，尾部插图也被顶上封面**：
  - _现象_：图片明明写在笔记最末尾，瀑布流卡片却强行在顶部展示预览图。
  - _根因_：只检查了 `note.coverImage != null`，未校验图片在正文中的出现位置。
  - _修复_：在 `CoverMetaCache` 增加 `isLeadingCoverInContent()`，跳过重复首行标题后统计首图前的非空白字符数（`≤ 30` 字符视为首部封面），并在发布 `_allNotes` 前于 IO 线程批量预热缓存。

#### 3. 输入法、焦点生命周期与弹窗互斥坑

- **点过一次搜索后光标常驻，每次回到主页自动弹出输入法**：
  - _现象_：搜索过一次后即使按返回收起键盘、点开笔记或切页回来，搜索框光标依然闪烁，一回到主页系统就自动弹出软键盘。
  - _根因_：1）Android 关闭软键盘并不会自动清除 Compose `BasicTextField` 焦点；2）`SujiAppShell` 为保零抖动滑返让 `HomeScreen` 长期常驻不卸载；3）`AndroidManifest.xml` 仅设 `adjustResize` 缺少 `stateAlwaysHidden`。
  - _修复_：清单改为 `stateAlwaysHidden|adjustResize`；`BottomDockSearchCapsule` 监听 `WindowInsets.ime` 从可见变为不可见时立刻 `clearFocus(force = true)`；`HomeScreen` 在列表滚动时、搜索框聚焦态点击 `HomeMainCanvas` 任意区域时（`PointerEventPass.Initial` 不消费事件，首击卡片/标签仍直接生效）以及路由/暗匣切换时全链路清焦收键；`SujiAppShell` 在 `session.route` 切换时同步清焦收键。
- **底栏被输入法遮挡 & 展开新建菜单后点搜索不自动收回**：
  - _现象_：点搜索弹键盘后整个底栏被压在键盘后面；若先展开 `+ | ⌃` 新建菜单再点搜索，菜单会悬在键盘上方不收起。
  - _根因_：底栏仅用了 `navigationBarsPadding()` 未并入 `WindowInsets.ime`；新建菜单的透明关闭遮罩位于底栏 `Column` 下方，点搜索胶囊直接命中了输入框而绕过遮罩。
  - _修复_：底栏改为 `.windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))`、内容视口加 `.imePadding()`；为搜索胶囊左侧区域（含放大镜图标）挂统一点击聚焦与交互拦截，获焦或点击清空时主动关闭 `createMenuOpen` 与 `syncPopoverOpen`。

#### 4. 动效退场与流式过渡坑

- **2A 长按浮卡铺太满且退场动画被提前截断**：
  - _现象_：旧版浮卡横向空间过窄难点击空白退场，且关闭时瞬间消失毫无过渡。
  - _根因_：`AnimatedVisibility` 内部写了 `val current = note ?: return@AnimatedVisibility`，`note` 置 `null` 第 0 帧即提前返回，退场动画根本没机会播放。
  - _修复_：用 `cachedNote` 缓存最后一个非空笔记，待 `updateTransition` 完成退场（`!currentState && !targetState`）后再清空；外层左右留白放宽至 `44.dp` 配全屏渐融模糊，卡片 252dp + 阶梯菜单 224dp 分层弹簧与呼吸悬浮。
- **搜索结果空态切换硬切闪烁**：
  - _现象_：`if (notes.isEmpty()) Empty else LazyGrid` 在输入关键词增减结果时反复销毁重建列表，体验生硬。
  - _修复_：保持 `LazyVerticalStaggeredGrid` / `LazyColumn` 常驻，卡片/行项挂载 `Modifier.animateItem` 弹簧重排，空态作为同级 `AnimatedVisibility` 浮层柔和缩放显隐。
- **暗匣单层包裹 `SujiSwipeBackContainer` 导致左/右滑落锁时底层一片空白**：
  - _现象_：在暗匣视图中左滑或右滑落锁退出时，滑开露出的一侧只有纯白宣纸底色，看不到普通主页内容。
  - _根因_：原先只在唯一的 `HomeScreen` 内部用 `if (inVault) SujiSwipeBackContainer { homeContent() }` 包裹并直接切换数据源，暗匣层滑走时下方没有任何已挂载的普通主页。
  - _修复_：在 `HomeFilterStateHolder` 新增独立缓存流 `publicDerived` 始终持有普通主页笔记；在 `SujiAppShell` 中让普通主页常驻底层，暗匣视图作为独立 `VaultHomeOverlay` 叠在其上方接入 `SujiSwipeBackContainer` 与零重组景深暗幕，滑返落锁全程实时露出普通主页（且落锁立即卸载暗匣层，不留隐私残影）。

---

### 三、新增硬性工程约束规则（续编，Stage 3~4 及后续开发必守）

13. **可变字体与光学居中铁律**：
    - 凡引入可变字体（`.ttf` 含 `fvar`），必须在 `FontFamily` 中通过 `FontVariation.weight(...)` 显式注册 `400/500/600/700`；
    - 凡高度紧凑的胶囊（`SujiPill`）、微标签、列表元信息行、单行输入框及菜单项，必须显式设置 `PlatformTextStyle(includeFontPadding = false)` 与 `LineHeightStyle(Alignment.Center, Trim.Both)`，严禁依赖 Android 默认字高留白；
    - 横向列表卡片严禁让日期等单个元信息独占第三行拉厚卡片，有图与无图卡片应保持统一紧凑高度（~56–60dp）。
14. **液态玻璃分型、光学透纸与 120fps 零卡顿铁律**：
    - 严禁在局部高度 `drawRect` 中绘制大半径径向渐变造成色带硬切；
    - 宣纸底纹上的滚动列表/瀑布流卡片（`enablePrism = true, blurRadius = 0.dp`）严禁对每张卡片开启大半径 `hazeEffect`（高半径高斯模糊不仅会把 6dp 周期宣纸细纹 100% 抹平显得像实心卡片，还会触发每帧 10+ 次 GPU 离屏模糊导致 120Hz 滑动掉帧），应直接走高通透晶体叠加层让宣纸纹路自然透出；仅底部交互舱、浮窗、2A 浮卡/菜单及编辑页浮层开启 `dockHaze` 实时背景模糊（且浮层类 `enablePrism = false`）；
    - 卡片玻璃所有 `Brush` 与 `Outline` 必须放入 **`Modifier.drawWithCache`** 缓存，杜绝每帧绘制分配；基底（`156°` 通透渐变、中段白度 ≤ `10%`）与双色底部折射池绘制在 `drawContent()` 之前，上/左厚玻璃内倒角与 **360° 亮白菲涅尔外棱边（含底边反光）** 绘制在 `drawContent()` 之后；
    - **透明/半透明玻璃表面绝对禁止使用 `Modifier.shadow`（Skia/HWUI 假定投影体不透明，会挖空中间投影导致卡片内部出现「回字形」双框），也严禁在滚动列表中堆叠 `BlurMaskFilter` + `clipOutPath`（引发 120Hz 掉帧）**；透明玻璃卡片统一使用 `drawWithCache` 预缓存的**纯卡外多圈渐变圆角描边柔影**（内边界严格 `≥ 0`，卡片内部 0 像素触碰，满帧 120fps）。
15. **草稿纯内存延迟落盘与封面按序预热铁律**：
    - 任何「新建笔记」入口必须进入纯内存草稿态（`noteId = ""`），仅在用户产生实质输入时首次落盘，严禁点击即写空文件污染列表或触发同步标题回填；
    - 预览封面必须基于正文真实出现顺序判定，且相关文件扫描必须在 IO 线程预热进缓存，严禁在 UI 组合阶段同步读盘。
16. **常驻页面焦点与输入法全链路回收铁律**：
    - 主 Activity 固定 `android:windowSoftInputMode="stateAlwaysHidden|adjustResize"`；
    - 常驻底座页内的输入框必须同时具备五项回收机制：**IME 关闭自动清焦**、**列表开始滚动自动清焦**、**点击输入框外区域非消费式清焦**、**点击同级功能键清焦**、**路由切换/返回主页自动清焦收键**；
    - 位于底部的输入交互舱必须使用 `WindowInsets.navigationBars.union(WindowInsets.ime)` 随键盘帧同步上浮，上方滚动内容区必须配合 `.imePadding()`。
17. **同级浮窗与遮罩互斥铁律**：
    - 凡处于关闭遮罩层之上的交互控件（如底栏搜索框、顶栏按钮），在点击或获焦时必须主动关闭所有已展开的同级弹出菜单与浮窗，不能假设底层透明遮罩一定能拦截点击。
18. **可空状态动效缓存与列表常驻重排铁律**：
    - 由可空数据驱动的弹窗/浮层必须缓存非空快照直至退出动画完全结束，严禁在退出帧因 `data ?: return` 截断退场；
    - 实时搜索与多维筛选视图禁止用 `if (isEmpty)` 销毁/重建 `Lazy` 列表，必须保持列表常驻并接入 `Modifier.animateItem` 弹簧重排，空态以叠层 `AnimatedVisibility` 过渡呈现。
19. **Compose 无限宽容器与胶囊图文光学居中铁律**：
    - 在 `LazyRow` / `horizontalScroll` 等水平无限宽（`Constraints.Infinity`）容器内，严禁对子项或其内部文本使用 `Modifier.weight(...)`（含 `fill = false`），否则宽度会坍缩为 `0px` 导致文字消失；必须使用 `Modifier.widthIn(max = ...)` 控宽；
    - 单行胶囊内同时存在圆点 `•`、中文文本与较小字号数字时，**严禁对不同字号文本/数字使用 `Modifier.alignByBaseline()`**（会把矮数字压到底边导致肉眼明显一高一低，且在固定高 `Row` 下还会顶偏上沿）；正确做法是统一 `LocalSujiFontFamily`（数字配 `fontFeatureSettings = "tnum"`）、严格设置 `lineHeight = fontSize` + `PlatformTextStyle(includeFontPadding = false)` + `LineHeightStyle(Alignment.Center, Trim.Both)`，直接置于同一 `Row(verticalAlignment = Alignment.CenterVertically)` 实现三者中心轴对称居中。
20. **滑返页面「底层常驻 + 顶层滑返」双层叠放铁律**：
    - 凡接入 `SujiSwipeBackContainer` 的视图（包括暗匣、回收站、设置、关于、分类浏览、编辑器等），**必须作为独立顶层叠放在已挂载的底层页面之上**，且底层页面须持有独立数据源（如 `publicDerived`），绝不可把唯一的根页面直接原地切数据源再套 `SujiSwipeBackContainer`（否则侧滑必露空白底色）；
    - 含隐私内容的顶层滑返层（如暗匣）退出动画须采用 `ExitTransition.None`（滑返手势已完整将其滑出屏外后再调用落锁），避免按钮落锁或切后台落锁时短暂残留私密数据。

---

## 2026-12-04 · Stage 3 双引擎编辑器、超长图交互与丝滑转场复盘（commits `909b63a` / `a667258` / `777df2b` / `9b2caf1` / `8b58a80`）

### 一、踩过的坑（现象 → 根因 → 修复对照）

#### 1. 滚动视口坐标与超长图吸顶/吸底坑

- **`boundsInRoot()` 被滚动视口裁切，导致超长图吸顶纹丝不动、下滑时右下角缩放手柄逆向飞升**：
  - _现象_：选中超长截图后，顶部反色操作条停死在图片最顶端（滑进屏幕中段后完全看不见）；向上（往开头）滑时右下角缩放手柄会跟着上来，但向下浏览时手柄反而倒着往屏幕上方飞走。
  - _根因_：在 `verticalScroll` 子树中误用 `LayoutCoordinates.boundsInRoot()`——它返回的是**已被滚动容器裁切后的可见矩形**。当超长图顶部滑出视口后，`boundsInRoot().top` 恒被钳死等于 `viewport.top`（算出 `vp.top + margin - imgTop == margin` 恒为固定值，吸顶完全失效），而 `boundsInRoot().height` 随继续下滑不断变小，使吸底 Y 叠加图片真实上移产生双倍上冲。
  - _修复_：改用未裁切的 **`coords.positionInRoot().y` 与 `coords.size.height.toFloat()`**，并在 `.offset { readScrollValue(); ... }` 的 Placement 阶段直接计算偏移（0 重组 120fps）；吸底计算同时扣除无键盘时的底部系统导航栏高度；为正文容器与固定标题区挂 `detectTapGestures` 支持轻点任意空白退出选中。

#### 2. 首图宽跳残影与浮层销毁重建闪现坑

- **打开笔记首张竖屏图出现 1 帧巨幅闪烁残影（如【bug-12.4.1】）**：
  - _现象_：打开带竖屏首图的笔记时，首图先闪现一下宽大残影，下一帧骤缩回正常画廊比例。
  - _根因_：`ResizableNoteImageBlock` 首帧无真实宽高比（`intrinsicAspect == null`）时按 `82%` 默认宽度布局；而首图恰好命中主页封面 Coil3 内存缓存首帧即绘出，同帧 `onSuccess` 写入竖图比例后下一帧宽度猛缩到 `42%~66%`，叠加页面滑入渐显便呈明显闪烁残影。
  - _修复_：新增 `EditorImageAspectCache`，在 `EditorSessionController.loadInitial()` 结束加载前与插图落盘后于 IO 线程以 `BitmapFactory(inJustDecodeBounds = true)` + `ExifInterface` 方向校正零解码预热正文内全部本地图片真实宽高比（正则同时兼容 Markdown 尖括号含空格路径 `![](<a b.png>)` 与 HTML `<img>`），令首帧直接锁死最终宽比与 `aspectRatio` 高度；未命中缓存的远端图在取得真实宽高比前首帧保持 `alpha = 0f` 避免宽跳；`onSuccess` 仅在宽高比差异 `> 0.02f` 时更新避免冗余重组。
- **点空白取消选中图片时，底部右手悬浮胶囊闪现一下再滑走**：
  - _现象_：长文下滚已隐藏底部悬浮胶囊，点图片再点空白退出选中时，底部悬浮胶囊会闪现一帧后又立刻滑下去。
  - _根因_：此前用 `if (... && !hasSelectedImage)` 在选中图片时把 `PreviewRightHandFloatingCapsule` 直接从组合树销毁，清空了内部 `scrollHidden` 与 `lastScroll`；退选后组件从零重建，首帧以 `hidden = false`（满不透明度）画出，下一帧 `snapshotFlow` 读到 `cur - 0 > 18` 又立刻滑走。
  - _修复_：预览态全程常驻挂载悬浮胶囊，改为传入 `forceHidden = hasSelectedImage` 与独立 `scrollHidden` 组合驱动显隐，`lastScroll` 以当前 `scrollState.value` 初始化，并在完全隐退（`alpha <= 0.005f`）时跳过绘制省 GPU 模糊。

#### 3. 编辑器输入法、长文光标遮挡与系统贴图坑

- **长文末尾空行 / 中下段点击编辑被软键盘遮挡 + 标题标签被顶出屏外**：
  - _现象_：① 软键盘弹起后，末尾空行及长文中下段点击处仍被键盘或 44dp 格式栏盖住看不见光标；② 标题与标签随正文滚走被顶出屏幕视觉失衡。
  - _根因_：① 标题与印签放在 `verticalScroll` 内随正文滚动；② `BasicTextField` 仅在获焦瞬间（软键盘尚未动画升起、视口尚未收缩时）触发一次 `BringIntoView`，等键盘完全升起压缩视口后不再补滚。
  - _修复_：`EditorMetaHeader` 固定在 `EditorTopBar` 下方独立于滚动体之外；`.imePadding()` 与 44dp IME 格式栏避让放在 `verticalScroll` 外层严格裁齐滚动视口；`MarkdownSourcePane` 监听 `imeBottomPx`、`viewportBounds?.height`、`scrollState.maxValue`、`value.selection`、`textLayout`（**绝不监听 `scrollState.value`**，保证键盘态可自由上下翻阅不抢滚），通过 `layout.getCursorRect(caret)` 主动推滚光标至格式栏上方 `32.dp`；普通笔记文本块同步基于 `onTextLayout` 精确光标 `Rect` 调 `BringIntoViewRequester`。
- **Compose `BasicTextField(TextFieldValue)` 默认吞掉输入法剪贴板贴图**：
  - _现象_：点击输入法剪贴板里的图片无法直接粘贴进笔记。
  - _根因_：Compose 1.8 `BasicTextField(TextFieldValue)` 未向 `EditorInfo` 声明 `image/*`，未接 `InputConnectionCompat` / `OnReceiveContentListener` 与自定义 `LocalTextToolbar` 粘贴拦截，且部分输入法仅提供无 MIME 头的 `content://` URI。
  - _修复_：新增 `EditorImagePasteScope`（`InterceptPlatformTextInput` + `EditorInfoCompat.setContentMimeTypes` + `InputConnectionCompat.createWrapper` + `ViewCompat.setOnReceiveContentListener` + `performContextMenuAction(paste)` + `LocalTextToolbar`），并在 `EditorMediaIo` 增加 PNG/JPEG/WEBP/GIF/BMP/HEIC 文件头魔数嗅探。

#### 4. Markdown 预览排版与待办细节坑

- **待办复选框与首行文字错位、勾选待办漏柔化附图、插待办自带多余「待办事项」占位字**：
  - _现象_：① 复选框垂直偏高或偏低；② 勾选待办后仅文字划线变浅，紧跟其后的附图（含待办内 `mediaBlocks` 以及空一行紧跟的顶层 `![](...)`）保持原亮度；若把整列外层设 `alpha(0.45f)` 则点选图片后悬浮操作条也发虚；③ 点待办按钮强行插入「待办事项」四字需手动删字。
  - _修复_：复选框放入 `Box(Modifier.height(firstLineHeightDp), Alignment.Center)` 按首行真实行高垂直居中；`MarkdownPreviewBody` 与 `MarkdownListEntryView` 双路透传 `dimMedia`（仅作用于未选中的图片画框本身，不划线且选中态工具栏 100% 锐利）；待办快捷按钮仅插入干净 `- [ ] `；图片预览默认采用画廊级自适应居中比例（横图 86%、方图 74%、竖屏长截图按 340dp 高等比收敛至 42%~66%）配反色高对比度悬浮操作条。

#### 5. 转场动效硬跳、空头闪现与侧滑离屏回拉坑

- **笔记打开底层缩放/暗幕 0ms 硬跳、首帧空纸闪现、侧滑退场叠加 `scaleOut` 边缘倒拉**：
  - _现象_：① 点开笔记或点返回键时，底层主页瞬间从 `1.0` 硬跳 `0.968` 且暗幕突闪；② 打开笔记用 `it / 3` 横滑过生硬，且未用内存元数据预填导致先闪几毫秒空白纸再硬弹出标题正文；③ 对已通过 `SujiSwipeBackContainer` 滑至 `+widthPx` 屏外的页面若叠加 `scaleOut(0.95f)`，围绕中心缩小会把页面左边缘倒拉回屏幕右侧约 `2.5%` 宽度形成闪边。
  - _修复_：在 `SujiAppShell` 用 `Animatable` + `derivedStateOf` + 纯 GPU `graphicsLayer`/`drawBehind` 实现零重组弹性景深呼吸缩放与柔和暗幕（侧滑关闭时 `snapTo(visualDepth)` 无缝承接零回弹）；笔记打开采用专属柔润共享展开曲线（`EaseSilky` + `scaleIn(0.935f)` 柔和微弹性 + 轻浮升 + `22dp → 0dp` 卡片圆角舒展），且 `EditorSessionController` 第 0 帧即用 `NoteMetadata` 预填标题/日期/印签，正文就绪后 `8dp` 轻盈上浮呼吸淡入；侧滑关闭切 `ExitTransition.None` 彻底杜绝离屏缩放回拉。

---

### 二、新增硬性工程约束规则（第 21–25 条，Stage 4 及后续必守）

21. **滚动容器内吸顶/吸底坐标禁区铁律**：
    - 在 `verticalScroll` / `LazyColumn` 子树内计算元素相对视口的吸顶/吸底坐标时，**严禁使用 `LayoutCoordinates.boundsInRoot()`**（已被滚动视口裁切，必导致吸顶失灵、吸底下滑逆冲）；必须使用未裁切的 `coords.positionInRoot()` 与 `coords.size`，并在 `.offset { ... }` Placement 阶段读取滚动状态实现 0 重组 120fps 跟随（吸底同步扣除无键盘时的底部系统导航栏高度）。
22. **自适应比例图片首帧锁框铁律**：
    - 凡宽度或高度依赖图片真实宽高比动态计算的展示块，必须在数据加载 IO 阶段通过 `BitmapFactory(inJustDecodeBounds = true)` + `ExifInterface` 方向校正零解码预热本地图宽高比（正则须兼容 Markdown 尖括号含空格路径与 HTML `<img>`），首帧即锁定最终宽比与 `aspectRatio` 高度；未命中缓存的远端图在 `intrinsicAspect == null` 首帧须保持 `alpha = 0f`，杜绝先按默认宽画出再骤缩的 1 帧闪烁残影。
23. **含滚动/显隐状态的浮层常驻铁律**：
    - 凡带滚动联动显隐的悬浮控件（如预览右手胶囊、底栏），在因互斥场景临时隐藏（如选中图片、展开弹窗）时，**严禁通过 `if (!mutex)` 从组合树销毁重建**（会清空滚动记忆并在恢复首帧闪现），必须保持常驻挂载并以 `forceHidden` 参数组合驱动平滑显隐，`lastScroll` 以当前 `scrollState.value` 初始化，完全隐退后（`alpha <= 0.005f`）再跳过绘制省 GPU 模糊开销。
24. **长文编辑器 IME 视口与中段光标防遮挡铁律**：
    - 编辑器固定头（标题/元数据/印签）须独立于 `verticalScroll` 之外防顶出屏；`.imePadding()` 与键盘伴随工具栏高度避让须写在滚动容器外层裁齐视口；源码与块编辑器须基于 `onTextLayout` 精确光标 `Rect` 监听 `imeBottomPx` / 视口高 / `maxValue` / 选区主动推滚（留 ≥ 32dp 呼吸留白，严禁将 `scrollState.value` 写入 `LaunchedEffect` 键避免键盘态抢滚）；编辑输入框须通过 `InterceptPlatformTextInput` + `InputConnectionCompat` + `OnReceiveContentListener` + 文件头魔数嗅探承接系统与输入法剪贴板贴图。
25. **丝滑转场零硬跳与侧滑离屏退场铁律**：
    - 打开/关闭全屏子页时，底层页面景深缩放与暗幕必须由 `Animatable` + `derivedStateOf` + `graphicsLayer`/`drawBehind` 驱动（0 重组、严禁 0ms 硬跳，侧滑关闭须 `snapTo` 当前视觉深度无缝交接）；笔记打开须第 0 帧用内存 `NoteMetadata` 预填标题与印签避免空纸闪现；凡 `SujiSwipeBackContainer` 经手势滑出屏外关闭的路由，退场动画必须切 `ExitTransition.None`，严禁对已离屏内容叠加 `scaleOut` 导致边缘倒拉入屏。

---

## 2026-12-04 · Stage 4A 模块化设置页、暗匣安全回收站与关于页复盘

### 一、关键排障与架构加固记录

1. **修复 `SujiRepository.cleanUnusedImages` 的 JNI 返回值反序列化错配**：
   - _现象与根因_：Rust `suji-core` `clean_unused_images(&note_id, &content)` 及 `suji-android` JNI 桥实际返回 `Result<Vec<String>, AppError>`（JSON `{"ok":["a.png", ...]}`），但 Kotlin 侧原先误用 `Int.serializer()` 解码，导致调用清理未使用图片必报反序列化失败。
   - _修复_：改为 `ListSerializer(String.serializer())` 并 `.map { it.size }`，同时在设置页「全库清理未使用图片」中仅遍历活跃笔记目录逐篇调用 Rust 清理，绝不误删回收站或待同步附件。
2. **回收站未解锁暗匣「零泄露 + 防误清」双保险**：
   - _问题_：未解锁暗匣时前端已过滤掉 `note.isVault` 笔记，但如果此时用户点「清空回收站」并直接调用 `nativeNotesTrashEmpty()`，Rust 侧会把底层隐藏的已删暗匣笔记一并永久清空。
   - _修复_：抽离 `TrashPrivacyFilter` 纯逻辑并在 `Stage4ASettingsTrashAboutTests` 锁死：未解锁时既彻底隐藏暗匣已删笔记与防窥正文摘要，又在检测到 `rawCount > visibleCount` 时自动改走 `purgeNotesBatch(visibleIds)`，仅清除用户可见项，绝不静默销毁隐藏的暗匣笔记。
3. **设置页横向滑块与 `SujiSwipeBackContainer` 零冲突**：
   - _方案_：`SujiSwipeBackContainer` 在外层 `PointerEventPass.Main`（子→父冒泡阶段）检测 `change.isConsumed`；自定义 `SettingsLinearTrackSlider`（同时服务字号/缩进/防抖/背景图 5 项滑块与莫奈色相/浓淡光谱条）在 `Main` 通道第一时间消费 `down` 与拖动事件，手指拖动任意滑块绝不误触滑返退出设置页。
4. **独立 `PaperBackgroundLayer.kt` 与 `Stage1VerificationPages.kt` 退场**：
   - 将宣纸底纹与自定义背景图（`cover` / `contain` / `repeat`、遮罩、缩放、横纵定位、Android 12+ GPU 实时模糊）抽离至独立 `PaperBackgroundLayer.kt` 并经 `LocalSujiBackground` 全局注入，同步将 `SujiGlassSurface.kt` 压回 331 行；彻底删除临时验机沙盒 `Stage1VerificationPages.kt`，全 `ui/` 正式模块 100% 守住单文件 ≤ 450 行与单 `@Composable` ≤ 150 行红线。

### 二、新增硬性工程约束规则（第 26–28 条）

26. **JNI 契约双端逐行核对铁律**：
    - 接入任何既有 JNI 接口前必须同步核对 `suji-android/src/lib.rs` 与 `suji-core` 的真实返回 Rust 类型（`Vec<T>` / `usize` / `bool` / tagged enum），严禁凭 Kotlin 方法签名或记忆臆断 `KSerializer`。
27. **隐私过滤视图批量清空边界铁律**：
    - 在存在权限/暗匣过滤的列表（如回收站）执行「全部清空」等破坏性操作时，若当前视图隐藏了受保护条目（`!vaultOpen && rawCount > visibleCount`），严禁调用无差别全库清空接口，必须显式传入当前可见条目 ID 列表执行精准批量删除。
28. **折叠动效 `spacedBy` 禁区与前台零系统级重载铁律**：
    - 严禁将 `AnimatedVisibility(expandVertically/shrinkVertically)` 直接作为 `Column(verticalArrangement = Arrangement.spacedBy(...))` 的子节点（退场缩至 `0.dp` 期间仍占槽位保留 `spacedBy` 间距，最后一帧卸载瞬间造成底边硬跳）；必须把触发行与 `AnimatedVisibility` 放入独立的零间距 `Column`，并将 `padding(top = ...)` 写进 `AnimatedVisibility` 内容体内部随裁切框一起平滑归零；
    - 严禁在前台 Compose 组合期（如 `LaunchedEffect`）直接调用 `AppCompatDelegate.setApplicationLocales(...)`（且 `AndroidManifest.xml` 须同时声明 `locale|layoutDirection`），否则将触发 Activity 重建或系统级配置重载爆闪；前台切语统一仅靠 `LocalSujiResources` 0ms 瞬切，系统级语言与 `UiModeManager.setApplicationNightMode` 均延迟至 `MainActivity.onStop()` 退后台时静默同步；
    - 悬浮球拖至底部删除靶区仅写入 `temporarilyDismissed = true` 临时隐藏，`MainActivity.onResume()` 必须同步复位 `FloatingBubbleStore.setTemporarilyDismissed(this, false)` 并前台静默拉活服务（`showBubble = false`），确保下次打开并退出素记时自动恢复浮现。

---

## 2026-12-05 · Stage 4B 全局语音速记、多图高清灯箱/三文件涂鸦标注与通栏宣纸长图复盘

### 一、关键设计决策与排障记录

1. **图片涂鸦标注「新路径落盘 + 首次真原图扁平键备份」方案**：
   - _核查发现_：`suji-core` `AttachmentStore::save_original(name, bytes)` 会调用 `sanitize_file_name(name)` 仅取最后一个 `/` 或 `\` 后的 basename 且按 `!path.exists()` 幂等写入；同时原地覆写旧图片路径既会导致 Coil3 内存缓存陈旧，也不利于局域网增量同步识别变更，且多次标注若不沿用新文件名转存首次原图（同 Web v1.3.4 教训），二次打开将找不到原图备份。
   - _方案_：标注保存统一先读取已有真原图（优先扁平化键 `images_<noteId>_<file>`，回退 basename 兼容 PC 端已标注图），若无则读取当前本地图字节；随后经 `repo.saveImageBytes(noteId, "png", bytes)` 生成新 UUID 路径并立即把真原图按**新路径扁平键**写入 `attachments/originals/`，预热 `EditorImageAspectCache` 后替换正文引用（保留 Markdown `alt`/HTML `width` 且不破撤销栈），零缓存陈旧并自动触发同步。
2. **暗匣解锁态全局语音速记「先上锁再写音频与刷新」**：
   - 独立语音速记（桌面快捷方式 `ACTION_QUICK_VOICE` / 底栏麦克风键）在 `vaultOpen` 时创建笔记后，**第一时间调用 `repo.setPrivacy(created.id, "vault")`**（位于 `saveAudioFromPath` 与 `onReloadNotes()` 之前），任意一步失败即 `purgeNote(created.id)` 清理空壳，杜绝异步事件触发列表刷新时语音笔记短暂暴露于公开首页。
3. **Kotlin 2.1 语言版本与全 API 兼容**：
   - `PosterModelAndParser.kt` 初版在 `?.let { ...; continue }` 中使用了 Kotlin 2.2 的 non-local `break/continue in inline lambdas`，改为标准 `if (match != null) { ...; continue }` 后全量 0 警告编译通过；
   - 标注文字描边反色改用纯 Kotlin Rec.709 相对亮度 `AnnotatorSpec.isLightColor(argb)`，避开 `android.graphics.Color.luminance(int)` API 限制并实现 JVM 单测覆盖。
4. **体量红线与职责拆分**：
   - 全局媒体状态抽离至 `ui/state/MediaOverlayStateHolder.kt`（238 行），保持 `AppSessionViewModel.kt` 445 行 `≤ 450`；
   - 涂鸦标注严格拆为 3 文件（`ImageAnnotatorModel.kt` 396 行 / `ImageAnnotatorCanvas.kt` 369 行 / `ImageAnnotatorOverlay.kt` 365 行），通用 API 29+ `MediaStore` 直存 `Pictures/素记/` 与 `FileProvider` 分享抽至 `SujiMediaExporter.kt`（113 行）供灯箱与长图复用；
   - 通栏宣纸长图拆为 `PosterModelAndParser.kt`（348 行）、`PosterBitmapRenderer.kt`（324 行）、`PosterCanvasDecorations.kt`（236 行）、`PosterExportSheet.kt`（241 行）、`PosterSheetChrome.kt`（254 行）、`PosterCustomizePanel.kt`（159 行）；编辑器媒体回调抽至 `EditorMediaBindings.kt`（96 行），`NoteEditorScreen.kt` 收敛至 391 行；全 `ui/` 零文件超 450 行、Stage 4B 零 `@Composable` 超 150 行。

### 二、新增硬性工程约束规则（第 29–31 条）

29. **媒体标注不可变路径与真原图跟随铁律**：
    - 图片涂鸦标注保存与「恢复原图」必须通过 `saveImageBytes` 落盘为新附件路径并替换正文引用（同步预热 `EditorImageAspectCache`），严禁原地覆写旧文件；每次保存前须先尝试读取历史真原图再按新路径扁平键（无 `/`、`\` 避免 `sanitize_file_name` 跨笔记同名覆盖）转存备份，读取时兼容 PC 端 basename 回退。
30. **根级媒体浮层层级、滑返互斥与暗匣先锁铁律**：
    - 全局录音灵动条、多图灯箱、涂鸦标注与长图海报统一挂载在 `SujiAppShell` 根 `hazeSource(overlayHaze)` **外部兄弟层**且位于 `SujiGlobalToast` **之下**（保证全屏浮层内保存/取消 Toast 仍清晰可见）；任一媒体/录音浮层激活期间必须禁用暗匣与所有子页的 `SujiSwipeBackContainer`，画布与音频进度条同时在 `PointerEventPass.Main` 消费触摸事件；暗匣态新建独立语音笔记必须先完成 `setPrivacy("vault")` 再写入音频与触发列表刷新，失败即彻底清理空壳。
31. **全屏叠层防触摸穿透与禁用态按钮必消费铁律（Stage 4B 真机踩坑）**：
    - Compose 中 `Modifier.background(...)` **不会**拦截触摸事件，`Modifier.clickable(enabled = false)` 在禁用态也**不会**消费点击；若全屏叠层（如 `ImageAnnotatorOverlay`、`ImageLightboxOverlay`）未在根容器挂载无涟漪 `.clickable(MutableInteractionSource(), null) {}` 屏蔽层，用户连续点击「撤回」在 `canUndo` 翻为 `false` 的第二下会直接**穿透**到底层 `EditorTopBar` 正下方的「悬浮球」胶囊，触发 `moveTaskToBack(true)` 将整个 App 切回桌面！
    - 凡全屏或半透明模态叠层一律在根容器显式消费全部未处理点击，且叠层顶栏内可禁用图标槽（如 `StudioIconPill`）须保持点击消费、在回调内部判断 `if (enabled) onClick()`；同时切换 `workingBitmap`（旋转/原地恢复原图）须延迟 `~64ms` 再 `recycle()` 旧位图，严防 Compose 当前帧读到已回收位图。
32. **全屏转场 120Hz 零掉帧铁律（进出笔记性能踩坑）**：
    - **严禁在进出全屏子页的 `graphicsLayer` 中逐帧重建 `RoundedCornerShape(...)` + `clip = true`**（会迫使 HWUI 每帧重建整屏圆角裁切蒙版并与内部 `hazeSource`/`hazeEffect` 叠加离屏重绘）；进出转场应仅用纯 GPU 缩放/位移/速敛淡入（`fadeIn ≤ 150ms`）；
    - **严禁在全屏 `SujiSwipeBackContainer` 拖动中设置 `alpha < 1f`**（即使 `0.94f` 也会触发全屏 18MB RGBA8888 离屏 `saveLayer`），且拖动期必须用同步 `mutableFloatStateOf` 更新位移而非每次 `ACTION_MOVE` `scope.launch { snapTo }`；
    - 重复底纹（如 `PaperTextureOverlay`）必须在 `drawWithCache` 中预烘焙为极小 `ImageBitmap` + `TileMode.Repeated` `ShaderBrush`（把每帧 ~200 次 `drawLine` 压成 2 次 `drawRect`）；无消费者的 `hazeSource`（如编辑页 `bgHaze`、未录音时的根级 `overlayHaze`）必须关闭或按需挂载；
    - 常驻底层 `HomeScreen` 的 `session` 参数须屏蔽 `route` / `toastMessage` / `freshDraftNoteId` 并保持 **严格 `===` 引用稳定**（兼容 Kotlin 2.1 Strong Skipping 对含 `List` 数据类的引用比较），防止开/关子页与弹 Toast 时触发整页瀑布流重组；
    - 长文 Markdown/HTML 解析必须前置到 `Dispatchers.Default` 后台线程、`SharedPreferences` 异步读取、`wordCount` 以 `derivedStateOf` 缓存，超长预览首开先渲染首屏 24 块（`165ms` 后或用户开滚/切预览定位时全量展开），底部实时雾面胶囊错峰 `150ms` 浮现避开进场首帧模糊争抢；编辑切预览定位须采用单调推进的**块级锚点映射**（而非易被长图拉偏的字符百分比）并在 IME 收起后再静默微调一次（`onConsumePreviewFocus` 须在高亮动画 `finally` 中调用防 `LaunchedEffect` 提前自取消）。
33. **草稿落盘导航身份保稳与纯事件驱动静默同步铁律**：
    - 凡延迟落盘草稿在编辑中途原地回写 `noteId`（`"" -> "<uuid>"`）的路由（`SujiRoute.Editor`），根导航壳 `LaunchedEffect` **严禁直接监听整个 `data class` 路由值**，必须监听独立于 `noteId` 的会话级导航键 `route.navigationKey`（基于 `sessionKey`）；同时底层常驻 `HomeScreen` 在收到 `dismissSignal` 时仅可收起自身弹层（`closePopupsOnly()`），绝不可调用全局 `focusManager.clearFocus` / `keyboardController?.hide()` 强行中断前台编辑页的标题/正文输入法；点底栏 `+` 进入编辑时亦不可向系统发送多余 `hideSoftInput` 避免键盘竞态；
    - 双端共享 `suji-core` 同步运行时采用「**纯事件驱动 + 轻量兜底**」调度：彻底禁用固定高频死循环轮询，靠 TCP 17321 被动秒收 + `notify_local_change()` 防抖推送 + 冷启动单次 2.5s（消除重复撞车）+ 前台 `onResume`（`≥ 10s` 冷却）/ WiFi 恢复（`≥ 3s` 冷却 + `UdpDiscovery::probe_once()` 唤醒缓存）静默补同步；后台静默轮次走 `run_round_quiet()`，仅在 `Skipped` / `Aborted` / 瞬时 `Failed` 时按 `3s → 10s` 有限退避，正常一致与 `NoPeer` 时零诊断日志刷屏、不发 `sync-started`（不闪同步灯）、去重静默状态上报；仅保留可选 `fallback_poll_secs`（默认 `0` 关闭，支持 `300s` = 5 分钟单向防火墙兜底），且凡修改 `suji-core` / `suji-android` 后打 Android APK 严禁加 `-SkipRust`。
34. **跨入口媒体工作台唯一化、设置页竖滑防误触四重防护与编辑标签态零竞态交接铁律（【bug-12.5.2】精修沉淀）**：
    - 悬浮球截图/选图编辑必须通过独立 `taskAffinity` 且 `excludeFromRecents="true"` 的暗室宿主 `FloatingImageAnnotatorActivity` 直接复用 `StandaloneImageAnnotatorStudio`（与笔记内 `ImageAnnotatorOverlay` 100% 共享画布/工具/导出代码，严禁维护两套独立画板），并经 `imageOriginals` 映射在速记入库时一并写入 `attachments/originals/` 备份，保证入库后仍可原地「恢复原图」；
    - 纵向滚动设置页内的滑条（`SettingsLinearTrackSlider`）严禁在 `ACTION_DOWN` 直接 `consume()` 跳值或对裸轻点跳值，必须使用 `awaitFirstDown(requireUnconsumed = true)` + 方向仲裁（仅当 `|dx| >= |dy| * 1.5` 且达 `<= 7.5dp` 阈值时才锁定消费，既即时让位给 `verticalScroll` 又早于 `SujiSwipeBackContainer` 12dp 阈值阻断误滑返）；同步叠加 **6 大分组可折叠状态卡**、**`SettingsToggleRow` 开关触区右侧隔离（左侧留出安全滚动通道）** 与 **`LocalSujiClickGuard` 150ms 滚停惯性防误触**；
    - 编辑器标签条 `editing` 必须提升至 `EditorOverlayFlags.tagEditing` 作为单一事实源（绝不在子组件内私有化并用 `LaunchedEffect` 延迟回传）：在画布根层用 `PointerEventPass.Initial` 非消费监听外部点击（抬手瞬间在 `Main` 通道前收起避免按下塌缩错位光标）与拖动/滚动自动收回，并在标题/正文 `onFocusChanged(true)` 同步复位；同时 `EditorImagePasteScope` 的 `InterceptPlatformTextInput` 对可编辑正文恒常启用（仅 `OnReceiveContentListener` 按 `!tagEditing` 门控），彻底杜绝打开标签后切回正文导致 IME 格式工具栏消失与剪贴板贴图失效。

---

## 2026-12-05 · v4.0.0 正式发布、双端安全出包与日常维护复盘

### 一、发布期踩坑记录

1. **桌面 `tauri.conf.json` `beforeBuildCommand` 误杀用户运行中进程 + Windows PowerShell 5.1 `--config` 吞引号**：
   - `tauri.conf.json` 的 `beforeBuildCommand` 包含 `taskkill /F /IM suji.exe`，在开发者/用户电脑正开着素记使用时直接跑 `npm run tauri build` 会强行关闭当前应用；同时在 Windows PowerShell 5.1 中给 `npx tauri bundle --config '{...}'` 传内联 JSON 字符串会被吞掉双引号导致 JSON 解析报错。
   - _做法_：先 `npm run build` 更新 `dist/`，再 touch `src-tauri/build.rs` 并运行 `cargo build --release --bin suji --features custom-protocol`，最后将 `{"build":{"beforeBuildCommand":""},"bundle":{"useLocalToolsDir":true}}` 写入独立临时 JSON 文件并通过 `--config <file>` 传给 `npx tauri bundle --bundles nsis --no-sign`，全程零干扰用户正在使用的桌面端。
2. **`lint-staged` 调用 `cargo fmt --manifest-path ... -- <file>` 的全工作区格式化副作用**：
   - 只要暂存了任意 `.rs` 文件，`.husky/pre-commit` 会触发 `cargo fmt --manifest-path src-tauri/Cargo.toml -- <staged>`；在 Rust 中 `cargo fmt` 忽略位置文件参数而直接格式化整个 workspace，导致工作区多出大量未修改 `.rs` 文件的未暂存格式化 diff；且本机终端必须把 `RUSTUP_HOME`、`CARGO_HOME` 与工具链 `bin` 放进 `PATH` 才能正常执行 pre-commit 钩子。
3. **历史 `sync_e2e.rs` 集成测试夹具陈旧与 CI 挂死隐患**：
   - `e2e_auto_trusts_unknown_peer_without_pair_code` 仍停留在 v1.2.6 无条件自动配对假设，在 v1.4.0 白名单拦截后因主动端零建连导致轮询通道死循环挂死；5 项 `e2e_real_fs_*` 用例向 `serve_incoming` 硬编码传入 `"dev-a"`，与 `FsSyncStore` 自动生成的真实 UUID 握手错配触发 20s 超时。现已改为从 `load_state().device_id` 读取真实设备 ID、在测试等待循环检测 `a_task.is_finished()` 防挂死，并升级为 6 位配对码白名单端到端回归（14/14 用例 0.14s 全绿）。

### 二、新增硬性工程约束规则（第 35–36 条，v4.0.x 后续维护必守）

35. **双端安全出包、版本一键同步与升级签名指纹铁律**：
    - 全仓版本号（`package.json`、`src-tauri/tauri.conf.json`、3 个 `Cargo.toml`、`android-native/app/build.gradle.kts` 共 6 处）一律通过 `node scripts/set-version.mjs <ver>` 幂等同步，严禁手工漏改；
    - Windows 本地打包前先检查 `Get-Process -Name 'suji','素记'`，若本机正在运行桌面素记，严禁直接跑带 `taskkill` 的 `npm run tauri build`，必须走 `npm run build` → touch `src-tauri/build.rs` → `cargo build --release --bin suji --features custom-protocol` → `npx tauri bundle --bundles nsis --no-sign --config <独立 JSON 文件>`（严禁在 Windows PowerShell 5.1 内联 JSON 传参给 `--config`）；
    - Android `com.suji.notes` 在 `v3.0.0–v4.0.0` 沿用固定升级签名证书（SHA-256 `5c60e8f7…`）以支持老用户原地覆盖无损升级；若未来启用 `SUJI_KEYSTORE_*` / `android-native/keystore.properties` 切换全新正式 Release Keystore，属于破坏覆盖安装兼容性的签名变更，必须提前在更新说明中指引用户先同步/备份后再卸载重装，并严禁将 `*.jks`/`*.keystore`/`keystore.properties` 提交入库。
36. **全工作区回归门禁与 `lint-staged` 提交洁净铁律**：
    - 凡触碰 Rust 核心、同步协议、配对或桌面后端，提交前必须跑通 `cargo test --manifest-path src-tauri/Cargo.toml --workspace`（覆盖 `suji-core` + 桌面 `suji` + `sync_e2e` 全量测试，不得只跑 `-p suji-core`），且 `sync_e2e` 等待通道循环必须检测任务提前退出防 CI 挂死；
    - 涉及 `.rs` 文件提交时须先配置 `RUSTUP_HOME`/`CARGO_HOME` 入 `PATH` 以正常走通 `.husky/pre-commit`，并在提交后立即执行 `git status` 核查，若 `cargo fmt` 附带修改了未暂存的无关 `.rs` 文件须及时 `git checkout -- <path>` 还原保持工作区洁净；发布 GitHub Release 统一使用 `E:\toolchain\gh\bin\gh.exe` 并核对 `Latest` 标记及全部附件字节大小。
37. **清单自动「待办」被动回填、桌面图片原生剪贴板与横屏悬浮球贴边避让铁律（v4.0.x 体验精修沉淀）**：
    - **存量元数据一次性被动回填边界**：在 `suji-core` `list_notes()` 中对历史笔记做一次性自动补标（如 `todo_tag_initialized`）时，必须在过滤回收站**之前**原地更新完整 `metadata_file.notes` 再落盘（避免把软删条目抹出 `metadata.json`），且**严禁推进 `updated_at`**（否则升级首开会打乱旧笔记排序并引发双端 LWW 时钟冲突）；同时 Android `EditorDraftPersistence` 在 `createNote` / `updateNote` 成功后必须回传 `updated.tags`（草稿首次落盘须合并 `snap.tags + created.tags` 防覆盖自动印签），确保编辑页印签栏即时同步；
    - **桌面端图片复制零卡顿防污铁律**：PC 端复制笔记图片严禁仅靠异步取图后调 `navigator.clipboard.write`（WebView2 异步 IPC 后易丢失临时用户手势且仅接受 PNG、直接绘 `asset://` `<img>` 易触发跨域 Canvas 污染），亦严禁走 `@tauri-apps/api/image` `Image.new` 把千万级 RGBA 像素序列化为 JSON 数组；统一先 `fetch(resolvedSrc)`（失败回退 `attachments_get`）→ 离屏 Canvas 取 RGBA → 经 `tauri::ipc::Request` raw binary payload（`images_copy_rgba`）直写 `tauri-plugin-clipboard-manager` `write_image`，并在全局 `ContextMenuProvider` 为 `.markdown-selectable` / `.floral-rich-editor` / `.floral-lightbox-backdrop` 内的 `<img>` 放行右键「复制图片」；
    - **Android 横屏全屏悬浮球独立坐标与刘海/手势避让铁律**：`FloatingBubbleService.onConfigurationChanged` 严禁用竖屏旧 `bp.x` 与横屏新 `screenW / 2` 比较吸附（竖屏右侧像素坐标小于横屏半宽会导致每次横屏看视频必跳左手边），且不得直接沿用竖屏 `bp.y` 压到底部进度条；必须将竖屏与横屏位置独立持久化（横屏默认右手边 `44%` 高度），为 `bubbleParams` 显式启用 `FLAG_LAYOUT_NO_LIMITS` 与 API 28+ `LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES` 消除全屏刘海留白并支持静置平滑贴边收进，同时在 API 29+ 为 `BubbleButtonView` 声明 `systemGestureExclusionRects` 防止贴边点击/拖拉误触系统返回手势；
    - **双端同开笔记实时热同步与单调时钟铁律**：`suji-core` `update_note` 必须与 `set_tags`/`toggle_pin` 一致采用 `now_ms.max(note.updated_at.timestamp_millis() + 1)` 单调 LWW 时钟，防止 PC 与手机存在数秒时钟偏差时后改一端元数据回退；Android `EditorSessionController.syncExternalMetadata` 在收到远端 `allNotes` 变更且 `saveState == SAVED`、无 IME `composition` 时，必须经 `EditorDraftPersistence` 串行互斥锁热拉取最新正文并**同步更新 `seedSavedBaseline`**（否则随后反向改回原值会被误判未变更而跳过落盘），PC 端 `MainWindow`（含分栏直刷）与 `NotePad` 亦同步热刷。
38. **主页印签置顶跨设备同步、作用域隔离与抽屉滑返互斥铁律（v4.0.x 印签管理升级沉淀）**：
    - **置顶印签跨端 LWW 与旧端向后兼容边界**：置顶印签在 `metadata.json` 与 `SyncState` 中按公开（`pinned_tags`）/ 暗匣（`vault_pinned_tags`）物理分桶持久化，并携带 `(updated_at, device_id)` 在 `commit_merge` 确定性收敛；**严禁将其纳入 `state_fingerprint`**（否则与 v4.0.0 旧端同步时 `Verify` 指纹错配）；`PinnedTagsState::is_empty_default` 必须同时判定 `updated_at == 0 && tags.is_empty() && device_id.is_empty()`，绝不可仅按 `tags.is_empty()` 跳过序列化（否则用户显式清空全部置顶后会因缺字段被对端旧非空列表复活），且 `save_preserving_newer_tombstones` 须同步按 LWW 保留更新的置顶状态；
    - **全局印签改名/合并/删除隔离与段级联动铁律**：`rename_tag` / `delete_tag` 必须显式按 `vault_only` 隔离公开/暗匣并跳过回收站（`deleted_at.is_some()`），层级父子联动必须按 `/` **路径段**比较（严禁裸前缀字符串切片，既防 `"工作"` 误改 `"工作室"`，也防非 ASCII 大小写折叠字节偏移越界），命中笔记统一推进单调 LWW 时钟并置 `tags_initialized = true`；单行筛选轨仅对当前作用域 `scopedTags` 中真实存在的印签做置顶提权排序，杜绝暗匣置顶向公开主页泄露；
    - **底部玻璃抽屉与暗匣滑返互斥铁律**：位于 `HomeScreen` / `VaultHomeOverlay` 内的底部液态玻璃抽屉（`TagDrawerSheet`）展开期间必须通过 `onTagDrawerOpenChange` 禁用外层 `SujiSwipeBackContainer`；**严禁将大面积 `hazeEffect` 直接挂在随 `graphicsLayer { translationY }` 平移的节点上**（Haze 1.5.2 在 84% 屏高平移时会每帧 1.0x 全分辨率重模糊 260 万像素导致明显卡顿，且接近底缘时因源区裁切失配引发闪白）；正确方案是**将 `hazeEffect(inputScale = HazeInputScale.Fixed(0.35f), noiseFactor = 0f)` 固定在绝对静止的背景层**，Draw 阶段用预分配 `Path` 按单一 `MutableFloatState(renderY)` 裁切圆角顶缘，内容层作为兄弟节点仅做纯 GPU `translationY`，全程无 `dragging` 组合期布尔切换、0 次重组、无 `Modifier.shadow`，并待退场动画落地后再回调 `onDismiss` 卸载；
    - **圆形/圆角玻璃按钮水波纹防矩形外溢铁律**：凡基于 `SujiGlassSurface(shape = CircleShape / RoundedCornerShape)` 的可点击按钮（如底栏圆形麦克风键），`.clickable(...)` **必须挂在 `SujiGlassSurface` 内容体内部（`.clip(shape)` 之后）**，严禁写在 `SujiGlassSurface` 外部 `modifier`（否则长按 Material 涟漪会在裁切前绘出未裁切的矩形阴影框）。
39. **双端深度性能优化、桌面 Raw Binary IPC 与高频交互零卡顿铁律（v4.0.x Stage P1–P4 全链路复盘沉淀）**：
    - **Rust 共享存储与桌面 Tauri 命令异步化边界**：
      - 任何对存量笔记做被动扫描的补标逻辑（如 `list_notes` 补封面/标签/音频标记）必须配备一次性完成标记（如 `media_meta_initialized` / `tags_initialized`），否则无封面/无音频的笔记将在每次列表刷新时重复全盘读 `.md`；所有字符串切片必须基于字节级 ASCII 比较，严禁在任意 UTF-8 正文上做固定字节偏移切片（防止中文字符边界 panic）；
      - `write_json_atomic` 严禁直接把 `serde_json::to_writer_pretty` 指向裸 `File`（会触发数万次 1~4 字节 write syscall），须先序列化到内存缓冲或 `BufWriter` 单次落盘；
      - Tauri 2 中所有涉及磁盘 I/O、加解密、媒体读写或剪贴板处理的命令均须声明 `async fn` 并将阻塞操作放进 `tokio::task::spawn_blocking`，严禁以同步命令占死 WebView2 STA UI 线程或以同步磁盘 SHA-256 阻塞 Android 2 线程 Tokio 池；
    - **桌面 WebView2 附件 Raw Binary IPC 与媒体按需加载铁律**：
      - 桌面端二进制附件上传/下载（`attachments_save` / `attachments_save_original` / `attachments_get` / `attachments_restore_original`）一律走 `tauri::ipc::Request` raw body（HTTP header 携带经 `encodeURIComponent` / 服务端 percent-decode 保护的 UTF-8 元信息）与 `tauri::ipc::Response`，**严禁再经 `Array.from(Uint8Array)` / `Vec<u8>` JSON 数值数组序列化**（4~5 倍体积膨胀且阻塞 JS 主线程）；图片编辑器底图改用同源 Blob Object URL（关闭即 `URL.revokeObjectURL`）并按需在保存/恢复原图时再查 `originals/`；
      - `SujiAudioPlayer` 须用 `preload="metadata"` 并在挂载期仅命中内存缓存，真正点击播放时再拉取附件与 `AudioContext.decodeAudioData` 解码 PCM，避免打开多录音笔记瞬间触发并发解码卡顿；
    - **React 19 / WebView2 渲染隔离、滚动晶体玻璃与微标签光学对齐铁律**：
      - 透明 WebView2 HWND 下的滚动列表卡片（`data-card-glass="on"`）对齐 Android 铁律 #14，彻底禁用逐卡 `backdrop-filter: blur(...)` 与 7~8 层阴影，改为高通透晶体渐变 + 亮白棱边 + ≤2 层柔影，配合 `content-visibility: auto; contain: layout style paint`；`html.theme-transition` 仅作用于顶层结构容器，严禁 `html.theme-transition *` 全局通配触发全 DOM 样式重算；折叠分类收起时卸载子节点，卡片墙 FLIP 仅测量视口附近卡片且 `> 80` 张自动跳过；
      - 拖拽调宽（侧栏/分栏）严禁在 `mousemove` 逐帧 `setState` 或保留 `width` CSS 过渡（拖拽期强制 `transition-none` 并直写 DOM 宽度 / CSS 变量，松手提交单次 React 状态）；`ResizeObserver` 与 `MarkdownPreview` `components` `useMemo` 严禁依赖逐键变化的 `content` 或无用回调（防止每击键重建观察者或卸载重建图片/音频组件）；`useAudioRecorder` 等高频（18Hz）计时/波形状态须经订阅模式隔离至叶节点 `RecordingPill`；非 `split` 模式不得触发 `splitPreviewState` 更新；
      - `notes-changed` 事件须附带 `sourceWindow` 与 `(noteId, updatedAt)`，主窗跳过自身保存回声的冗余全库重拉并按字段对比保稳 `NoteMetadata` 引用，`NotePad` `tile` 态跳过全量 `listNotes()`；离屏预热保活的侧滑面板（`AboutPanel` / `SettingsPanel`）在 `!active` 时必须暂停跑马灯动画、挂起 `UpdateSettingsSection` 事件监听并在过渡结束后切为 `visibility: hidden` 释放合成层；
      - PC 端所有带底色/边框的小字号微标签（如 `QQ 群`、`MIT`、`默认`、`⌘K`、列表分类/防窥/语音徽章）对齐 Android `sujiTightTextStyle`，统一加 `inline-flex items-center leading-none` 与对称垂直内边距，消除中英混排或小字号底色框虚高偏心。
    - **Android 编辑器异步解析、缩放松手防闪与滑返期防抖/模糊隔离铁律（Stage P2 真机实锤沉淀）**：
      - 预览区改为 `Dispatchers.Default` 异步解析后，图片拖拽缩放松手（`onDragEnd`）或步进/勾选待办若直接清空临时状态等待重解析返回，必然在异步解析完成前的 1~2 帧回弹旧 `widthPercent`（长图高度剧烈跳变连带吸顶工具条/手柄闪烁）；必须采用双保险：① 提交变更时同步原地乐观 patch `parsedState` 中的目标 `MdBlock`（支持顶层/引用/列表嵌套与 URL 解码匹配，未改块严格保引用，`effectiveHtml` 未变时直接免去整篇重解析）；② 在 `ResizableNoteImageBlock` 保留短暂 `PendingWidthCommit` 过渡锁值并先 `onCommit` 再清 `draggingPct`（松手即刻隐藏 `%` 浮标但锁住目标宽度直至上游新值抵达，同值松手跳过空提交）；
      - 将自动保存防抖拉长至 `450ms` 后，缩放完图片顺手左滑退出极易在滑返动画正中间撞上落盘，引发顶栏状态重组与 `_allNotes` 更新带动底层常驻 `HomeScreen` 重排掉帧；同时若图片仍处选中态，`onSwipeLock` 清空 `selectedImageKey` 会令仅依赖 `hasSelectedImage || isExiting` 的底部 `PreviewRightHandFloatingCapsule` 在滑返首帧反向弹出并开启全分辨率 `hazeEffect(dockHaze)` 逐帧重模糊平移中的大图；正确做法是在 `SujiSwipeBackContainer` 补齐 `onSwipeLock` / `onSwipeCancel` 联动 `isSwipingBack`：滑返期暂停待触发的防抖落盘（离屏后由 `flushBeforeExit` 经 `NonCancellable` 立即写盘，取消滑返回弹后自动补存防丢字），并将底部胶囊 `forceHidden` 扩为 `hasSelectedImage || isExiting || isSwipingBack` 且滑返/退场期传 `dockHaze = null` 暂停实时模糊，同时避免 `SujiSubpageOverlays` 与 `NoteEditorScreen` 重复触发 `clearFocus`/`hideSoftInput` IPC；
      - Android 常规自动保存须在 `SujiBridge` 以 `ThreadLocal` 仅屏蔽当前 JNI 调用线程同步回抛的 `notes-changed` 回声（绝不影响 Tokio 后台同步线程的远端事件），配合 `AppSessionViewModel.patchSavedNote` 原地 patch 单条 `NoteMetadata` 与 `EditorSessionController` `LocalSaveStamp(updatedAt, wordCount)` 过滤自身保存回流，彻底消除每次自动保存触发的 4× JNI 全库重拉与自我热重载，同时完整保留双端远端热同步与中文 IME `composition` 保护。
40. **未引用媒体防回流、全库安全清理与自定义字体双端契约铁律（【bug-12.6.1】Stage B1 沉淀）**：
    - **局域网同步媒体引用集过滤边界**：`sync_list_media` 扫描磁盘全量 `images/` / `attachments/` / `audio/`，若某端存有正文已删但文件未清的残留图片，每次清理后下一次局域网同步都会从对端原样拉回形成死循环；`SyncEngine::exchange_attachments` 必须将 `NoteStore::collect_referenced_media_paths`（覆盖**全部活跃笔记 + 回收站笔记 + 暗匣笔记**，并合并本轮待落盘的 `remote_notes`/`incoming_notes` 正文，含 URL `%` 百分号解码路径）同时用于过滤本端对外广播的 `advertised_catalog` 与向对端请求的 `needed` 清单（既不广播废图，也不从旧版对端拉回废图），且绝不修改 `Envelope` 线协议与 `state_fingerprint`；
    - **全库未使用图片清理铁律**：`clean_all_unused_images` 必须先遍历全部现存笔记（含回收站）构造跨笔记共享引用集，清理范围严格限定为「活跃笔记 `images/<note_id>/`」与「已彻底不存在对应笔记的 `images/<orphan_id>/`」，严禁触碰回收站目录、`attachments/originals/`、`audio/` 或推进任何笔记 `updated_at`；
    - **桌面自定义字体与 Tauri 双注册表契约**：PC 端新增任意 `#[tauri::command]` 必须同时注册进 `src-tauri/src/lib.rs` 的桌面端与 Android 端两份 `tauri::generate_handler![...]`（通过 `npm run check:commands` 静态拦截）；桌面系统字体枚举使用 Windows GDI `EnumFontFamiliesExW` 过滤 `@` 竖排字体，前端须清洗 CSS 注入字符（`;`、`{`、`}`、换行、引号）并仅注入 `--font-body` / `--font-display`（保留 `--font-mono`），输入框打字仅做零延迟实时预览、失焦/回车/点选才落盘防击键写盘；React `useEffect` 驱动异步拉取时严禁将内部修改的 `loading` 状态写入自身依赖数组（会立刻触发重渲染并执行 cleanup 置 `cancelled = true` 导致永久卡加载）。
    - **Android 全库清理 JNI、标注工具动态排序与编辑页元信息对齐契约（Stage B2 沉淀）**：Android 端接入 Rust 全库图片清理须直接走 `SujiBridge.nativeImagesCleanAllUnused()`（覆盖活跃笔记目录与孤立目录，成功时同步清理 `MediaFileResolver` 缓存），并在协程回调内使用预先捕获的 `LocalSujiResources` 读取带参三语文案；图片标注工具栏动态排序抽离至 `AnnotatorToolOrder.kt`（固定 `SELECT` 第一位、仅在实际提交有效绘图 / `STEP` 落标 / 新建非空 `TEXT` 时计次写 `SharedPreferences` 并用 `LazyRow(key)` + `animateItem()` 即时重排），确保不突破 `ImageAnnotatorModel.kt` 450 行红线；编辑页元信息行与 `EditorWordCountText` 禁用 `FontFamily.Monospace` 改用 `LocalSujiFontFamily` + `fontFeatureSettings = "tnum"` + `11.sp / 11.sp` `sujiTightTextStyle`，并拆出 `EditorMetaInfoRow` 守住单 `@Composable` ≤ 150 行。
    - **Android 图片标注文字框比例保真与实测选框契约（Stage B2 补修沉淀）**：① `AnnotatorDrawScratch.getOrRenderCommittedLayer` 对超过 `2048px` 的高竖图（如 1.5K/2K 屏幕全屏画布）严禁分别 `coerceIn(1, 2048)`（会仅压扁长边而宽边不缩，导致提交后全图层文字卡片纵向拉扁、缩放 `liveOverride` 退出时又回弹比例），必须经 `computeCommittedLayerSize` 按最长边等比缩放；② 文字卡片选中虚线框必须与 `drawTextObject` 共用同一份 `Paint.measureText` 实测几何（`measureTextLayout` / `measureAnnotatorObjectBounds`），严禁绘制走实测而选框走估算字符数+不同 padding（否则缩放至不同字号时底色卡片红框会与外层虚线框逐渐贴合或错位）；③ `AnnotatorSpec.resizeObject` 对 `TEXT`/`STEP` 须以物理像素空间（`dx * imageW, dy * imageH`）从初始按点 `startPoint` 计算等距缩放倍率并放宽 `computeTextSizePx` 钳位上下界，避免竖屏长图 X/Y 归一化尺度失衡与首帧跳变。
    - **Android 悬浮球同进程直连入库、编辑后台防回盖、IME 快捷栏与 Freeform 小窗拉起契约（Stage B3 沉淀）**：① 悬浮窗保存修改绝不可仅靠 `MainActivity.tryDispatchPendingQuickNotes()`（`MainActivity` 不在内存时直接吞掉），须同进程直接驱动 `QuickNoteIngestor.drainAsync` + `MainActivity.onExternalQuickNoteDrained`，且队列入库必须采用「先 `peekPendingJson` 预览、逐条确认 `createNote`/`updateNote` 成功后再 `removePendingItems` 与清理临时媒体」防止写盘失败静默丢稿（核心队列反序列化改走 `kotlinx.serialization` 以免纯 JVM 单测踩 `org.json` 未 mock 桩）；② `NoteEditorScreen` 监听 `Lifecycle.Event.ON_PAUSE` 时须调用不置位 `exitFlushed` 的 `flushOnPause()`（取消 450ms 防抖并立即落盘），**严禁复用置位 `exitFlushed = true` 的 `flushBeforeExit()`**（否则从悬浮窗切回前台编辑页时热同步将被 `if (exitFlushed)` 永久屏蔽且后续退页丢字）；③ `FloatingLocalNoteReader` 须在后台线程优先走 `SujiRepository.getNote`/`listNotes` 权威读盘并兼容 `${note.id}.md` 与 `File.separator` 回退；取消悬浮窗「无损追加模式」割裂感，全部已有笔记统一直接全文编辑（`replace`），Plain HTML 笔记通过 `【图片N】`/`【录音N】` 占位映射 `preservedMediaTags` 在写回时无损还原原始 `<img>`/`<audio>` 标签与属性；④ 悬浮速记输入法快捷栏抽离至 `FloatingNoteFormatBar.kt` / `FloatingNoteFormatOps.kt`，全部按钮置 `isFocusable = false`、仅通过 `Editable.insert`/`replace` 增量修改以保中文 IME `composition`，点「收键」先把焦点交接给可获焦的 `cardFrame` 防焦点回弹；⑤ 悬浮球一级菜单统一使用自绘 `20dp` 矢量图标 `FloatingQuickMenuIconView` 并命名为「小窗素记」（卡片顶栏为「小窗」），按方案 8A 抽至 `FloatingQuickLauncher.kt` 并声明 `MainActivity` `android:resizeableActivity="true"`，绝不写入空草稿，优先以居中 `launchBounds` + 反射 `WINDOWING_MODE_FREEFORM(5)` 拉起小窗并在 ROM 拦截时无缝回退常规 `startActivity`；⑥ **自由小窗顶部系统标题栏（Caption Bar）防白条铁律**：严禁在 `MainActivity.onStop()` 按应用内浅色纸张向 `UiModeManager.setApplicationNightMode` 写入 `MODE_NIGHT_NO`（会覆盖整进程 `TaskInfo.configuration.uiMode` 导致系统深色模式下弹出小窗顶栏强制变纯白），应用级夜色必须始终保持 `MODE_NIGHT_AUTO` / `MODE_NIGHT_FOLLOW_SYSTEM`；**严禁使用 `Resources.getSystem().configuration.uiMode` 判定系统深浅色**（Android 上 `Resources.getSystem()` 静态返回 `UI_MODE_NIGHT_NO`（`0x10 != UNDEFINED`），导致系统深色误判为 `false` 反而显式传出浅色标志），必须经 `Context.resources.configuration.uiMode` 配合 `UiModeManager.nightMode`（`resolveSystemDarkMode`）实时判定，在第 0 帧即同步 `decorView` 背景、多窗 `isAppearanceLightStatusBars`、API 33+ `TaskDescription`（`primaryColor` / `backgroundColor` / `statusBarColor`）及 API 35+ `APPEARANCE_LIGHT_CAPTION_BARS` | `APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND` + `WindowInsets.captionBar` 顶栏衬底。
41. **双端统一首部封面判定、长竖图裁切锚点与 PC 瀑布流渐进挂载铁律（【bug-12.7.1】Stage C1 沉淀）**：
    - **首部封面三态派生字段边界**：`suji-core` `NoteMetadata` 本地派生字段 `cover_is_leading`（与 Android `CoverMetaCache.isLeadingCoverInContent` 1:1：跳过重复首行标题后首图前非空白字符 ≤ 30 字）**必须定义为 `Option<bool>` 搭配 `#[serde(default, skip_serializing_if = "Option::is_none")]`**，严禁使用 `bool` + `skip_serializing_if = "Not::not"`（会把 `Some(false)` 省掉导致旧库/前端误判为未初始化）；存量库在 `list_notes()` 过滤回收站前单遍原地回填，严禁推进 `updated_at` 或纳入同步线协议/`state_fingerprint`；Android `CoverMetaCache.warmLeadingCoverFlags` 对 `coverIsLeading != null` 的笔记直接跳过 `.md` 读盘，消除冷启动含图笔记阻塞；
    - **长竖屏截图封面防空白中段铁律**：双端瀑布流与侧栏/预览缩略图遇到原始宽高比 `< 0.72`（如 9:20 手机截图）的封面时，严禁使用默认居中 `object-cover` / `Alignment.Center`（极易切到笔记中段纯白宣纸），必须切换为上移锚点（PC `object-[50%_15%]` / Android `BiasAlignment(0f, -0.70f)`）优先露出顶部标题与首段内容；
    - **PC 瀑布流大库 `> 80` 篇渐进挂载边界**：PC `NoteCardWall` 在超出 `80` 篇时必须采用前缀切片（初挂 `80` 篇 + `IntersectionObserver(rootMargin: "320px 0px")` 每次 `+60` + 点击兜底按钮），仅在搜索词/筛选印签改变时重置上限（编辑/置顶单篇不折叠已展开列表），新批卡片自然追加列尾零换列跳动，`≤ 80` 篇完整保留 GPU FLIP 弹簧重排。
42. **WebView2 非被动滚轮锚点缩放、Konva 负几何锁死根治与双端矢量 Sidecar 铁律（【bug-12.7.1】Stage C2 沉淀）**：
    - **WebView2 非被动 `wheel` 拦截与 Flex `margin: auto` 滚动锚点铁律**：React 合成 `onWheel` 在浏览器默认为 `passive: true`，无法阻止 WebView2 对 `Ctrl + 滚轮` 触发整页缩放；图片标注器（`50%–400%`）与大图灯箱（`100%–500%`）必须各自绑定原生 `{ passive: false }` `wheel` 监听（标注器仅拦截 `e.ctrlKey || e.metaKey`，不改动正文编辑器内嵌选框），并在 `ImageEditor.css` 滚动视口使用子元素 `margin: auto` 替代 `align-items/justify-content: center`（防止放大超视口时上/左缘落入不可滚动负坐标），配合 `useLayoutEffect` 同步回写 `scrollLeft`/`scrollTop` 将光标下图像像素钉在指针正下方；
    - **Konva `Layer._waitingForDraw` 永久锁死根治、细线命中与箭头/马赛克坐标铁律**：`konva@9.3.22` 在 `<Rect>` 传入负宽/负高配 `cornerRadius > 0` 时，`Util.drawRoundedRectPath` 会向 `ctx.arc` 传入负半径抛出 `IndexSizeError`，且 `Layer.batchDraw()` 无 `try/finally` 导致 `layer._waitingForDraw` 永久卡死为 `true`（表现「画完隐身，点保存直调 `layer.draw()` 才一次性出现」）；所有实时预览与已提交 `<Rect>`/`<Ellipse>`/马赛克/裁剪遮罩必须通过 `safeNormalizeRect` 与 `safeCornerRadius` 彻底消除负尺寸与 `NaN`，`brush`/`highlighter`/`arrow`/`rect`/`ellipse` 统一设置 `hitStrokeWidth >= 16`；Konva `<Arrow>` 与 `<Line>` 使用舞台绝对坐标 `points` 时节点 `x`/`y` 必须初始化为 `0`（严禁把起点同时写入 `x`/`y` 与 `points` 导致提交后双倍偏移）；PC 马赛克离屏采样块边长须按 Stage 笔触粗细计算（细 `4px` / 中 `6px` / 粗 `9px`，`computeMosaicBlockSize`），严禁在已缩放的 Stage 上取 `16px` 巨块。
    - **双端本地矢量 Sidecar（方案 3-A）与 JNI 可空契约铁律**：`AnnotationDocV1`（`version: 1`, `rotationSteps: 0..3`, `baseKey?`, `objects` 归一化 `[0..1]` 坐标与相对短边 `widthFraction`）由 `AttachmentStore` 原子覆盖写入 `attachments/annotations/<safe_name>.json`，严格排除出 `sync_list_media`、`safe_media_path` 与 `clean_all_unused_images`；PC 端水合 `initialDoc` 必须在底图真实尺寸算定之后执行（严禁按 `720×520` 占位尺寸反归一化）；基于旧烘图/裁剪图二次加注时须将旧图存入 `originals/base_<key>` 并写入 `baseKey`（绝不覆盖真原图），执行裁剪或「恢复原图」时须清理对应 sidecar 防错位；双端「恢复原图」均须原地替换画布底图并清空标注层留在编辑器内（待用户点击保存才落盘），严禁直接关闭退出标注工作台；Android `SujiRepository.decodeEnvelope` 遇 `{"ok":null}` 会抛空响应异常，因此 `nativeAttachmentsLoadAnnotations` 必须与 `nativeAttachmentsRestoreOriginal` 一致在无文件时直接返回 `null` `jstring`，并在 `proguard-rules.pro` 显式保留 `AnnotationDoc*` 序列化器。
    - **Android 大图灯箱纯 GPU 零重组多点缩放铁律**：`telephoto 0.15.1` 的 `ZoomSpec.maxZoomFactor` 相对原始像素而非适配视口尺寸（小图或特定比例下可缩放范围为 0），且其内嵌旧版 `TransformableNode` 易与 Compose 1.8 `HorizontalPager` / `Initial` 退场拖动手势冲突；灯箱统一改用 Coil 3 `AsyncImage`（`size(2560, 4096)` + `Scale.FIT` + `Precision.INEXACT`）配合自研 `ImageLightboxGestures.kt` 纯 GPU `graphicsLayer` + `MutableFloatState` 多点捏合（1×–5× 围绕双指中心）、双击（1× ↔ 2.5× 围绕落点）与放大态边界钳位平移，`HorizontalPager(userScrollEnabled = !isDraggingDismiss && !isCurrentZoomed)` 仅经 `derivedStateOf` 在跨越 `1.02×` 时切换，零逐帧重组且与 1× 翻页/退场完全解耦。
43. **纸色与莫奈彩韵解耦、无损迁移及微标签下伸部防裁切铁律（【bug-12.7.1】Stage C3 沉淀）**：
    - **东方纸色与「莫奈彩韵」严格分层解耦**：双端 `PAPER_THEMES` / `PAPER_THEME_PRESETS` 仅保留 5 款静态东方纸色（`xuan` / `frost` / `bamboo-mist` / `parchment-dark` / `pine-ink`），严禁将 `"monet"` 混入纸色选项；`AppConfig` 独立持有 `accentMode`（`"paper"` | `"monet"`，默认 `"paper"`）与 `monetTintPaper`（默认 `false`）。`accentMode == "monet"` 且 `monetTintPaper == false` 时，莫奈仅覆写强调色、卡片选中态、`--suji-accent-rgb` / `--suji-prism-*-rgb`（Android 对应 `accent*` / `prism*`）与液态玻璃折射，纸底与墨色必须 100% 保持当前所选静态纸色；仅当 `monetTintPaper == true` 时在当前纸色基底上通过线性插值（`paper*` 权重 `0.62`、`cloud` `0.45`、`ink*`/`stone` `0.35`）混入莫奈调色板，且底层调色板仍锁定浅底 `L >= 93` / 深底 `L <= 16` 护栏以确保深浅明度严格区分；
    - **旧配置 `"monet"` 跨层幂等无损迁移**：`suji-core` `load_config` / `save_config`（`normalize_appearance_config`）、PC `index.html` / `applyTheme`（`migrateLegacyAppearance`）与 Android 冷启动 `AppearanceConfigSync.buildInitialSessionState` / `reconcileFromConfig` 必须在读入 `paperTheme == "monet"` 时自动无损迁为 `xuan`（深色态 `pine-ink`）+ `accentMode = "monet"` 并原样保留 `monetSeedHex`；`AppConfig` 新增字段均附带 `#[serde(default)]` 与 Kotlin 默认参数，绝不纳入 LAN 同步协议或 `state_fingerprint`；
    - **PC 微标签 `leading-none` + `truncate` 下伸部防裁切铁律**：桌面端瀑布流卡片/侧栏/底部速览的印签微胶囊（`.floral-tag-pill`）若在固定紧凑高度（`17–18px`）上对内层 `<span className="truncate">` 使用 `leading-none`（`line-height: 1`），`overflow: hidden` 会沿字框下沿直接切掉英文小写字母的下伸部（如 `bug` 的 `g`、`j`、`p`、`q`、`y`）；微标签容器与截断文本必须采用 `leading-[1.35]` 并保证足够净高度（`h-[18px]`–`h-[19px]`）确保中英文及下伸部完整居中显示。
44. **Android 冷启动浅色状态栏防覆写、Windows 高 DPI 任务栏图标与 PC 更新器闭环铁律（【bug-12.8.1】沉淀）**：
    - **Android 12+ 冷启动 `SplashScreen` 覆写浅色状态栏文字铁律**：当系统处于深色模式而应用设为浅色纸色时，`values-night-v31/themes.xml` 的 `windowLightStatusBar = false` 与 `SplashScreenView` 退场会覆写 `onCreate` 组合首帧（窗口尚未附着前）写入的 `isAppearanceLightStatusBars`；且 `isReady` 翻为 `true` 拆除启动页时若 `LaunchedEffect` 未把 `session.isReady` 纳入键且未在生命周期重刷，状态栏图标将被系统重置为浅色隐身。必须在 `super.onCreate` 后即按持久化外观（`resolveSujiColors`）计算初始状态栏明暗（同时严守第 40-⑥ 条：多窗自由小窗保持跟随系统深浅色），并在 `LaunchedEffect(..., session.isReady)`、`SplashScreen` `doOnEnd + decorView.post`、`onAttachedToWindow`、`onResume` 与 `onWindowFocusChanged(true)` 经 `WindowCompat` + API 30+ `WindowInsetsController` 同步加固；
    - **Windows Tauri 2 高 DPI 任务栏/托盘图标防糊铁律**：`tauri-codegen` `CachedIcon::new_ico` 硬编码解码 `&icon_dir.entries()[0]` 作为 `default_window_icon()`，且 `tauri-runtime-wry` 仅下发 `WM_SETICON(ICON_SMALL)` 而未设 `ICON_BIG`；若 `icon.ico` 按 Pillow 默认升序写入（第 0 帧为 `16×16`），高 DPI 任务栏会把 16px 位图强行拉伸发糊。`icon.ico` 必须按**从大到小**顺序（`256, 128, 96, 64, 48, 40, 32, 24, 16`）直接从 2048px 母版重采样打包 PNG-in-ICO（附 Rust 单测锁死 `entry[0] == 256×256`），并在 Windows 窗口创建及 `ScaleFactorChanged` 时经 `LoadImageW(32512, GetSystemMetricsForDpi(...), LR_SHARED)` 原生按 DPI 下发 `WM_SETICON(ICON_BIG/ICON_SMALL)`；
    - **PC 更新器默认源、自动下载闭环与状态可见性铁律**：默认检查/下载源统一 `GithubFirst`，未显式配置 `FLORAL_NOTEPAPER_MIRROR_CHYAN_RES_ID` 或 CDK 时禁止联网请求原上游 `floral` Mirror酱，且移除 Mirror酱 `NotAvailable` 的 `break` 短路；重查命中本机已下载版本时保留 `Downloaded` 状态与 `asset_path` 防反复重下；自动检查、手动检查与开启 `autoDownload` 均须在释放 Check 任务锁后闭环触发后台下载；设置页以 `mode="full" hideDownloadSource` 直接提供「检查更新」与上次检查时间，保存开关提示与检查结果通知分离。
45. **Android 纯阅读态折叠元信息头防震荡与首页闪念速记条暗匣零泄露铁律（v4.0.x 体验精修沉淀）**：
    - **纯阅读态元信息折叠防回弹震荡与固定头边界**：`EditorMetaHeader` 仅在「Markdown 纯预览态 + 标题未获焦 + 非印签编辑态 + 长文可滚总量充足（`maxValue >= minScrollRangePx`）」时允许滚动微收起元信息行与印签条（编辑态、普通笔记与短文保持 100% 固定头，严守第 24 条）；内部 `AnimatedVisibility` 必须置于零 `spacedBy` 容器并把顶距写进内容体（严守第 28 条）；由于收起/展开头部会改变正文视口高度并同步改写 `scrollState.maxValue`，`PreviewHeaderCollapseTracker` 在检测到 `maxValue != lastMaxValue` 时必须同步基准并清零方向累计，严禁把触底夹紧位移误判为反向滑屏触发循环震荡；
    - **首页长按 `+` 闪念速记条暗匣先锁后写与滑返互斥边界**：`HomeBottomDock` 长按 `+` 呼出 `QuickThoughtBar` 须保留完整 `TextFieldValue` 保护中文 IME `composition`（严守第 9 条），弹窗激活期间同步通过 `onTagDrawerOpenChange` 禁用暗匣外层 `SujiSwipeBackContainer`；暗匣解锁态发送闪念时，严禁直接带明文内容调 `createNote`，必须沿用「空壳 `createNote` → 立即 `setPrivacy("vault")` → `updateNote` 回写标题正文（借 `suji-core` `merge_manual_and_inline_tags` 自动抽取 `#标签`）」三段式，任一步失败即彻底清理空壳。
    - **移动端中文与全角输入法 `#标签` 解析边界**：中文输入法打字时 `#` 常直接紧贴汉字/句末标点（如 `点子#灵感/随笔`、`！#灵感/随笔`）或输出全角 `＃`/`／`（如 `＃灵感／随笔`）；`suji-core` `extract_inline_tags`、`sanitize_single_tag` 与 Android 端 `QuickNoteContentComposer`/`normalizeTag`/`MarkdownSyntaxHighlight` 必须先剥离 `http(s)://` URL（防 `https://.../苹果#历史` 误匹配），再放行非 ASCII 字符及中英标点作为前导边界并把全角 `＃`/`／` 归一化为 `#`/`/`，同时保持 `C#9`/`foo#bar` 与色值/纯数字过滤不受影响。
46. **v5.0 派生检索索引隐私隔离、内容寻址 Sidecar 通道隔离与本地防误改快照边界（Stage D0 沉淀）**：
    - **派生检索缓存双端绝对脱敏与同毫秒防陈旧铁律**：`data_dir/cache/search_index_v1.json` 仅为可随时从明文重建的派生加速缓存（绝不入同步与 ZIP 备份）；对 `privacy == "masked"` 笔记建立索引时**严禁采集或落盘 `body_plain`、`body_norm`、`file_name_norm` 与 `ocr_entries`**（读盘反序列化时亦执行二次剥离防御），`SearchScope::Public` 永远跳过 `vault` 且 `masked` 命中摘要固定为 `"私密内容已隐藏"`；所有写盘钩子（`save_metadata`、`sync_apply_write_in_memory`、`sync_apply_delete_in_memory`、`save_ocr_sidecar`）必须主动调用 `mark_dirty_all`/`mark_dirty_doc` 标脏，彻底消除粗粒度文件系统 mtime 下同毫秒修改读到旧索引的隐患。
    - **内容寻址 Sidecar 与旧媒体同步通道隔离铁律**：OCR Sidecar 存于 `attachments/ocr/<sha256>.json`（64 位小写 hex 按图片字节寻址，图片标注/裁剪后哈希改变即自动重识，`status = "ok" | "empty"` 防止无字图片死循环重复识别），走独立 `SidecarStore` 与 `safe_sidecar_rel_path` 校验，**严禁放宽 `AttachmentStore::safe_media_path` 或 `sync_list_media`**（否则新旧端混用或后续接入双端不同 OCR 结果时会触发老版本 `missing_paths` 冲突告警）；`clean_all_unused_images` 连带清理孤儿 OCR JSON 时须保持 `CleanAllUnusedImagesResult` 既有字段不变，不破坏两端序列化契约。
    - **本地防误改快照强制前置落盘与隐私不降级铁律**：`data_dir/history/<note_id>/<ts>_<nonce>_<source>.json`（不入同步与备份，单篇保留 `20` 份 / `30` 天 / 全库上限 `50 MiB`）作为 MCP 与恢复操作的原子安全网，写前创建失败必须中止修改；`restore_note_snapshot` 必须先保存当前态 `"pre_restore"` 快照，且恢复标题/正文/分类/类型/标签时**严禁覆写或降级笔记当前 `privacy`**；`delete_note`/`delete_notes_batch`/`empty_trash` 物理删稿时须连带清理对应 `history/<note_id>/`。
47. **局域网 OCR Sidecar 能力协商、单轮四元组 LWW 与防回流/并发沉淀（Stage D1 沉淀）**：
    - **时序与向后兼容双锚点**：`Envelope::Hello` 新增 `#[serde(default)] pub sidecars: bool`，且 Sidecar 摘要**严禁进入 `SyncState` 与 `state_fingerprint()`**（v4.0.x 旧端反序列化缺省为 `false` 后整段跳过，紧随 `AttachmentData` 直接进入 `Verify`，零 Abort）；`SyncEngine::exchange_sidecars()` **必须紧随 `exchange_attachments()` 之后、`Verify` 之前**执行，确保本轮刚补齐的新图片字节已在磁盘落盘，令 `NoteStore::collect_referenced_image_hashes()` 当轮即可算出新图 SHA-256，实现「笔记 + 图片 + OCR Sidecar」单轮一次性收口；
    - **四重防线与后台 OCR 竞态保护**：接收端 `SidecarWire` 落盘前必须依次通过：① 请求白名单校验（`requested_paths.contains(&wire.rel_path)`，拒绝未请求注入与孤儿 Sidecar）；② `safe_sidecar_rel_path`（仅放行 `ocr/<64-hex>.json`）与字节数/SHA-256 复核；③ 传输头 `SidecarSyncMeta` 与 JSON 载荷内 `status`/`schema_version`/`updated_at_ms`/`device_id` 一致性核验（防伪造头字段覆写）；④ **写盘前从磁盘重读现存 Sidecar 再跑一遍 `should_pull_sidecar`**（防止同步耗时窗口内本机后台 OCR 刚产出更优结果却被对端旧帧回退）；
    - **对称幂等四元组 LWW 与聚合刷新**：`should_pull_sidecar(local, remote)` 按 `(status_rank(ok=1, empty=0), schema_version, updated_at_ms, device_id)` 严格全序裁决（`file_hash` 相等直接幂等跳过；四元组全等时双端均为 `false` 杜绝同毫秒碰撞循环），保证有效识字结果永远不被更晚的 `"empty"` 误覆盖且双端单轮收敛零振荡；整轮仅在 `pulled > 0` 时调用一次聚合 `notify_sidecars_updated()` 触发 `mark_dirty_all` + `on_change`（避免批量传输引发 N 次事件风暴，零变更静默轮次保持零日志零刷新）。
48. **双端离线图片 OCR 引擎、低优先级后台扫描与检索微标边界（Stage D2 沉淀）**：
    - **Windows WinRT `Windows.Media.Ocr` 缩放与语言包防呆铁律**：WIC `BitmapTransform` 的 `SetScaledWidth` / `SetScaledHeight` 早于 `ExifOrientationMode::RespectExifOrientation` 生效，计算缩放倍率**必须读取解码器原始物理尺寸 `decoder.PixelWidth()`/`PixelHeight()`**，再用变换后像素容器尺寸归一化 `OcrLineBox.bbox`；行内中文字符间的多余空格经 `normalize_winrt_ocr_line` 仅折叠双侧均为 CJK 的单空格（保留英文/数字分词）；未安装中文 OCR 语言包时必须显式返回错误码 `ocrLanguagePackMissing`，并立即**暂停后台队列自动重试**（待用户点击设置引导 `ms-settings:regionlanguage` 后人工重检恢复），严禁在异常分支死循环唤醒扫描；
    - **Android 纯离线内置 ML Kit 包体守门与 120Hz 零干扰红线**：Android OCR 严禁引入依赖 GMS 的 `play-services-mlkit*`，采用纯离线 `com.google.mlkit:text-recognition-chinese:16.0.1` + R8 + `abiFilters = arm64-v8a`（先经隔离 Release APK 实测体积增量为 `+12.85 MB`，正式产物 `35,575,023` bytes / `33.93 MB`，相对 D1 基线 `21,987,695` bytes / `20.97 MB` 增加 `+13,587,328` bytes / `+12.96 MB`）；`AndroidOcrWorker` 严格运行于 `THREAD_PRIORITY_BACKGROUND` 单线程串行队列（启动延迟 `3s`、图片间隔 `300ms`），只调度主进程生命周期外不阻塞 120Hz 瀑布流与中文 IME `composition`，且 `suji-android` `nativeOcrSave` 落盘后仅通知 `SyncRuntime::notify_local_change()`，**严禁每图发射 `notes-changed` 全量刷新风暴**；
    - **本地开关隔离、防窥脱敏与检索单测防碰撞铁律**：`AppConfig.auto_ocr_enabled`（默认 `true`）仅本地生效，**绝不纳入 `SyncState` / `state_fingerprint()`**，防止开关不同步破坏或污染混版校验；PC 与 Android 搜索接入 `notes_search_v2` 展示 `图中文字` 微标与摘要时，**对 `privacy == "masked"` 笔记双端均硬性阻断 `Ocr` 微标与任何识字摘录**（Android 通过 `resolveCardSearchPresentation` 兜底截断）；此外因 `search/index.rs` 会索引 `file_name_norm`，端到端同步测试构造唯一 OCR 检索词应使用带非十六进制前缀的标识（如 `FP-8889`），避免与随机笔记 UUID/时间戳十六进制串发生偶发碰撞。
49. **v5.0 本地 MCP Server 双通道隔离、暗匣物理不可见、写前快照与 Loopback 防护铁律（Stage D3 沉淀）**：
    - **纯控制台双通道与单实例隔离**：独立控制台二进制 `suji-mcp.exe`（`crates/suji-mcp`）严禁声明 `windows_subsystem = "windows"` 或引入 `tauri` / `tauri_plugin_single_instance`；运行时优先经 `config_dir/mcp-runtime.json` 桥接至桌面宿主 `127.0.0.1:<port>/mcp`（校验响应头 `X-Suji-Mcp: 1`，遇 Token 轮换 `401` 仅重读 `mcp.json` 重试一次绝不降级绕过），当宿主未启动或运行态陈旧不可达时，必须先持有 `data_dir/sync/.suji.lock`（Windows `LockFileEx` / Unix `flock`）跨进程排他锁再直连 `suji-core::mcp`，写盘变更后须同步调用 `search::flush_index()` 刷新 `data_dir/cache/search_index_v1.json`；
    - **PolicyGate 硬隐私阀门与防存在性探测**：`privacy == "vault"` 与已软删（`deleted_at.is_some()`）笔记在全部 13 个工具、`resources/*` 与分类/印签聚合中物理不可见（含暗匣独占分类名隐藏、跨篇 `suji_get_image_ocr` 归属校验），直接访问统一返回与随机不存在 UUID 字节级一致的 `note_not_found`（严禁返回 `permission_denied`）；`masked` 默认彻底隐身，开启 `allowMasked` 后亦严格读取脱敏（仅搜标题/分类/印签、摘要/预览/正文均为 `"私密内容已隐藏"`、OCR 零泄露）且一律拒绝写入（`write_not_allowed`）；
    - **写前强制快照与 Loopback HTTP DNS Rebinding 防护**：`suji_append_note` / `suji_add_tags` / `suji_toggle_todo` / `suji_restore_snapshot` 必须同步前置落盘 `SnapshotStore` 快照，落盘失败立即中止原笔记修改（`restore_note_snapshot_with_backup` 同步先存 `"pre_restore"` 且绝不降级 `privacy`）；`src-tauri/src/mcp_http.rs` 严格仅绑定 `127.0.0.1`，先校验唯一 `Host`（严格匹配回环地址与实际绑定端口）与 `Origin`（拒绝非本机或 `null`，`OPTIONS` 不下发 CORS 放行头）再进行常量时间 Bearer Token 比对，审计日志 `data_dir/sync/mcp-audit.log` 超过 `2 MiB` 自动滚动截断且绝不落盘任何 Token 或防窥明文；**热重载防端口漂移边界（Stage D5 修复）**：`McpHttpRuntime::reload()` 必须持有 `lifecycle_lock` 串行化，当端口未变且 `handle.is_running()` 时通过 `handle.update_config()` 原地更新 `ServerState.config`（不关闭不重绑，彻底消除切换 `mode`/Token 时因旧 `TcpListener` 未释放导致从 `17325` 漂移至 `17326` 的竞态），停启路径须通过 `ListenerDropSignal(Condvar)` 先等 `drop(listener)` 同步释放 OS 端口，且 `mcp_save_config` / `mcp_regenerate_token` 须将 `reload()` 放进 `run_blocking` 执行；
    - **NSIS / 便携打包零侵入集成与双端命令齐平**：不在 `tauri.conf.json` 硬编码未先构建即令 `tauri-build` 报错的 `externalBin`，改由 `nsis-hooks.nsh`（`NSIS_HOOK_POSTINSTALL` 条件随包打入 + `NSIS_HOOK_PREUNINSTALL` 卸载清理）配合 `build-artifacts.yml` / `build-windows-local.ps1` / `set-version.mjs` 随包携带 `suji-mcp.exe`；桌面与 Android `generate_handler![]` 同步补齐 9 个新命令（`snapshots_*` 3 个双端共享 + `mcp_*` 6 个桌面真实/Android 占位），每次改动通过 `npm run check:commands` 锁死齐平。
50. **桌面 MCP 面板离屏隔离、配置脱敏复制、大词表类型防溢出与双端快照回滚同步边界（Stage D4 沉淀）**：
    - **离屏预热隔离、错误态二次同步与配置脱敏**：`SettingsPanel` 在桌面端长期离屏预热保活，内嵌 `McpSettingsSection` 仅在 `active === true` 时才拉取 `mcp_get_config` / `mcp_get_status` / `mcp_get_client_config` 与订阅 `notes-changed`（遵循第 39 条）；`mcp_save_config` 或 `mcp_regenerate_token` 抛错时（例如配置已落盘但端口绑定失败）须主动二次刷新配置与运行态展示真实 `lastError`；客户端 JSON `<pre>` 预览默认按 `!showToken` 脱敏防截屏泄露 Bearer Token，而一键复制按钮始终通过 `@tauri-apps/plugin-clipboard-manager` `writeText`（非 Tauri 环境回退 `navigator.clipboard`）写入完整配置 JSON，彻底规避 WebView2 异步 IPC 后临时用户手势失效；
    - **双端历史快照回滚原子刷新闭环**：回滚历史快照前须先将当前笔记未落盘脏改写盘（PC `saveCurrentNote(true)` / Android `EditorDraftPersistence.flushDirtyUnlocked()`），保证 Rust `"pre_restore"` 快照不丢失用户最新内存编辑；PC 回滚成功后须先写 `lastLocalSaveRef` 屏蔽自身 `notes-changed` 回声，并同步调用 `applyNote`、`setSplitPreviewState`、`replaceNoteMetadata` 与 `refreshNotes()`（确保源码、分栏预览、`RichTextEditor` 与卡片墙同步刷新）；Android `suji-android` 补齐 `nativeSnapshotsList` / `nativeSnapshotsGet` / `nativeSnapshotsRestore` 后，`EditorSessionController.restoreSnapshot` 在持锁回滚后调用绝不置位 `exitFlushed` 的 `resetBaselineForRestore` 并更新 `lastLocalSaveStamp`，保持后续编辑保存与退页冲刷完好；
    - **大词表下 `i18next` `ReturnType<typeof useTranslation>["t"]` 防 `TS2589` 边界**：当 `src/locales/zh-CN/translation.json` 规模逼近 800 个嵌套 key 时，切勿在内部子函数/Props 接口中写 `t: ReturnType<typeof useTranslation>["t"]`（会触发 `react-i18next` 泛型条件重载与全局 `ParseKeys` 联合类型深度递归膨胀导致 `TS2589`），统一使用 `import type { TFunction } from "i18next"` 显式声明。
51. **双端 RapidOCR (`PP-OCRv5 mobile`) 升级、Win11 System32 DLL 碰撞规避与 WinRT MTA 并发锁定铁律（v5.0.0 升级沉淀）**：
    - **跨端共用纯 Rust 算法内核与官方内嵌词典**：`suji-core/src/ocr_pipeline.rs` 统一承载竖向重叠切片（`1280px` / `200px` overlap，避免手机长截图宽被压糊）、BGR `(v / 255 - 0.5) / 0.5` 预处理、DBNet 轮廓凸包最小外接矩展开、透视/双线性裁切、batch=6 识别拼接及长图重叠行去重；`PP-OCRv5` `rec` 模型（`ch_PP-OCRv5_rec_mobile.onnx`）使用 ONNX 自定义元数据 `character` 键内嵌词典，构建 CTC 查找表时须严格遵循「按行切分 → 末尾追加 `" "` → 索引 `0` 插入 `"blank"`」，双端无需额外携带外部 `ppocr_keys.txt`；
    - **Windows `suji_onnxruntime.dll` 避让 System32 碰撞 & WinRT `CoIncrementMTAUsage`**：Windows 11 24H2 系统目录自带旧版 `C:\Windows\System32\onnxruntime.dll`（v1.17），Windows 加载器按基名去重，若随包释放同名 `onnxruntime.dll` 在混用环境下极易引发跨版本结构崩溃；Windows 随包动态库统一重命名为 `suji_onnxruntime.dll`（v1.22.0）由 `ort = "=2.0.0-rc.10"` (`load-dynamic`) 显式按路径加载。同时 `ocr_win.rs` 的 `ComInitGuard` 必须在首次 `enter()` 调用 `CoIncrementMTAUsage` 永久锚定进程级 MTA，防止单线程或测试线程退出调 `CoUninitialize()` 将 MTA 引用计数归零后使 `windows-rs` 全局 `FactoryCache` 指针悬空触发并行 `0xc0000005`；
    - **Android 移除 ML Kit 改用 `onnxruntime-android` + 按需模型下载**：Android `build.gradle.kts` 移除 `com.google.mlkit:text-recognition-chinese` 并引入 `com.microsoft.onnxruntime:onnxruntime-android:1.22.0`（限定 `arm64-v8a`），同时开启 `packaging.jniLibs.useLegacyPackaging = true` 压缩打包 `libonnxruntime.so` 与 `libsuji_android.so`（APK 实测由 `34.06 MB` 降至 `25.93 MB`），`proguard-rules.pro` 保留 `ai.onnxruntime.**`；`PP-OCRv5` ONNX 模型（约 `20.5 MB`）改为按需从 ModelScope 下载至 `<filesDir>/ocr-models/ppocrv5/`（先写 `.part` 并行/流式校验 SHA-256，支持设置与灯箱内随时下载/取消/删除），未下载模型前默认零占用且无损消费 PC 同步来的 OCR Sidecar。
52. **OCR 阅读顺序非传递比较器 `sort_by` 崩溃、JNI Panic 边界与重识状态守卫铁律（v5.0.0 排障 Stage R1 沉淀）**：
    - **严禁在 `slice::sort_by` 中使用带容差阈值的二维比较器**：`suji-core/src/ocr_pipeline.rs` 原先在 `extract_dbnet_boxes`（`|ya - yb| <= 10.0`）与 `merge_and_sort_sliced_lines`（`|a_cy - b_cy| <= min_h * 0.55`）直接按容差切换比较 `x`/`y`，错位/多栏真实截图形成比较环时触发新版 Rust `smallsort` 运行时全序校验 panic（PC 表现为 `suji-ocr-win` 后台线程静默死亡且标志位永久锁死，Android 表现为 panic 跨越 JNI `extern "system"` 边界触发 `SIGABRT` 秒闪退）；所有几何阅读顺序排序必须改为**先按 `y`/`cy` 严格全序（`total_cmp`）排序 → 线性按锚点阈值分组聚行 → 行内再严格按 `x` 排序**，并常备交错环与 `NaN` 回归单测；
    - **JNI `extern "system"` 入口 `catch_unwind` 与桌面 Worker RAII 状态复位铁律**：`suji-android/src/lib.rs` 中全部 `nativeOcr*` JNI 桥接入口必须通过 `run_jni_guarded` 包裹 `std::panic::catch_unwind`，捕获 panic 记录 `app_log` 并返回安全默认值/错误 JSON，严禁 panic 穿过 FFI 边界直杀进程；桌面端 `ocr_win.rs` 须以 `recognize_guarded` 隔离单图识别、`OcrRunStateGuard`（`Drop` 时清理 `running` 并于 unwind 时复位 `reprocess_legacy_requested`）及循环外层 `catch_unwind` 保活后台线程，且 `ocr_rapid.rs` 的 `ENGINE_CELL` `Mutex` 仅可锁住 ONNX `det.run` / `rec.run` 推理阶段（`charset` 外置无锁读取），绝不持有跨后处理的全局引擎锁；
    - **历史图片重识状态展示口径隔离**：`OcrLibrarySummary.pendingImages` 仅统计完全缺失 OCR Sidecar 的新图，而在全库已有旧引擎（`winrt-ocr` / `mlkit`）Sidecar 时值为 `0`；重识历史图片期间 `SettingsPanel.tsx`（及 Android 设置页）必须区分 `pendingImages > 0` 与 `reprocessingLegacy && legacyEngineImages > 0`，展示「剩余历史图片数」（`settings.ocr.statusReprocessing`），严禁继续透传 `pendingImages` 误导为「待处理 0 张」。
53. **Android 端 OCR 异步协程令牌守卫、实时计数隔离与移动端推理内存峰值铁律（v5.0.0 排障 Stage R2 沉淀）**：
    - **`activeJobToken` + `try/finally` 异步状态复位与会话闲置释放守卫**：`AndroidOcrWorker` 在 `queueLock` 内每次取消或接管后台队列前必须先递增 `activeJobToken` 再 `scanJob?.cancel()`，`launchQueueLoopLocked` 外层 `try/finally` 仅当 `activeJobToken.get() == token` 时才复位 `scanJob = null`、`running = false`、`reprocessingLegacy = false`、`pendingCount = 0` 并刷新计数，彻底杜绝旧任务取消后迟到的 `finally` 误清新任务状态；灯箱按需识别 `recognizeImage` 在进入 `ocrDispatcher` 前后维护 `activeOnDemandCount`，后台队列彻底完成且 `activeOnDemandCount == 0` 时调用 `recognizer.closeSessions()` 释放 ONNX Runtime 原生内存，`deleteModels()` 须先排空 `ocrDispatcher` 再关会话删文件；
    - **成功/失败实时扣减与设置页历史重识口径一致**：后台扫描每张图片无论识别成功还是文件缺失/推理失败均实时扣减剩余计数（普通队列扣减 `pendingCount`；`legacyOnly` 重识模式保持 `pendingCount = 0` 并逐张实时递减 `legacyCount`，结束后再调 `refreshLegacyCount()` 校准）；`OcrSettingsBlock` 通过 `resolveOcrSettingsHintState` 在 `reprocessingLegacy && pendingCount == 0` 时消费 `R.string.tr_settings_ocr_status_reprocessing`（或排队中提示），严禁显示「待处理 0 张」；
    - **移动端 ONNX 推理内存峰值防 LMK 强杀铁律**：`SujiAndroidOcrRecognizer` 移动端常量收紧为 `DET_LIMIT_SIDE_LEN = 960`、`REC_BATCH_SIZE = 2`、`MAX_WIDTH_PX = 1280`、`MAX_PIXELS = 8_000_000L`（防止长图切片叠加 ORT 张量击穿低内存手机 LMK）；`extractRgbBytes` 改用 64 行条带复用缓冲区避免整片 `IntArray` 瞬时峰值，`validSlices.lastIndex` 在送入 DBNet/Rec 推理前即刻 `recycle()` 原位图，并将 `detData`/`probMap`/`recBatchData` 隔离在短生命周期辅助方法与 `sliceRgb = null` `finally` 作用域内及时让 GC 回收；`decodeBoundedBitmap` 对旋转/缩放异常路径保底回收中间位图，且所有 `suspend` `runCatching` 必须向上透传 `CancellationException`。
54. **分类目录增删改确定性 LWW 同步、存量目录基线防复活与非空零误删铁律（【bug-12.19】Stage E1 沉淀）**：
    - **根因与协议边界**：旧版仅靠笔记 `meta.category` 搬运文件隐式创建分类目录，无独立分类状态表与删除墓碑，且桌面 `categories_create` / Android `nativeCategoriesCreate` 漏调同步唤醒（仅刷新 UI），导致「新增含笔记分类会随笔记同步、删除分类或空分类修改无法同步」。现于 `SyncState::categories` 与 `MetadataFile::category_states` 新增 `BTreeMap<String, CategorySyncEntry>`（`(updated_at, device_id, deleted)` 确定性全序裁决，对称幂等 `merge_category_maps`），并在 `SyncStateStore::save_preserving_newer_tombstones` 中合并并发落盘状态；**严禁将 `categories` 纳入 `state_fingerprint()`**，确保与 v4.0.x/v5.0.0 旧端完全向后兼容。
    - **升级前存量目录 `updated_at = 1` 静态基线防复活铁律**：`sync_state_inputs()` 对磁盘上存在但尚未写入 `category_states` 的历史目录必须填入静态基线 `updated_at = 1, device_id = ""`，**严禁填入 `Utc::now()`**（否则未记录过状态表的旧端会在同步瞬间以最新时间戳击败对端的真实删除墓碑导致分类复活）；所有本地激活入口（`create_category`、`create_note`、`move_note_to_category`、`rename_category` 新目标）须对逐级祖先推进单调时钟 `now_ms.max(prev + 1)`，重命名与删除均须先在改盘/入回收站前收集子目录并记录墓碑，同时桌面 `categories_create` 与 Android `nativeCategoriesCreate` 补齐 `notify_sync_of_local_change` / `notify_changed()`。
    - **`commit_merge` 先笔记后分类顺序与零误删安全阀**：`SyncEngine::commit_merge` 中 `save_categories_sync` **必须置于笔记合并循环之后**（被删分类下的笔记须先迁回未分类，目录变空后再移除），且 `should_save_state` 与 `use_batch` 均须纳入 `categories_changed`；同步落盘构造 `protected` 集合覆盖全部笔记（含公开/防窥/暗匣/回收站）及其逐级祖先，按路径长度升序创建、按深度降序删除，且 `dir_is_safe_to_remove_for_sync` 遇任意非目录文件、符号链接、受保护路径或更新的活跃子分类立即中止移除（绝对零误删用户数据）。
55. **双端长文悬浮回顶按钮 `Int.MAX_VALUE` 哨兵、分栏双向同步抑制与浮层零重组互斥铁律（【bug-12.19】Stage E2 沉淀）**：
    - **Android Compose `ScrollState.maxValue` 未测量哨兵守卫**：`ScrollState` 在首帧布局测量前 `maxValue` 恒为 `Int.MAX_VALUE`；回顶按钮滞回状态机（`EditorBackToTopTracker`）必须显式拦截 `maxValue == Int.MAX_VALUE || maxValue < minScrollRangePx`，防止首帧或短文切换瞬时误判为超长文档闪烁显现。
    - **Android 常驻零重组与 `PreviewRightHandFloatingCapsule` 避让边界**：`EditorBackToTopButton` 须常驻挂载于 `NoteEditorOverlaysHost`（绝不随互斥条件销毁重建，遵循铁律 #23），显隐与淡入位移全程走 `graphicsLayer { alpha; translationY }`（完全隐退 `alpha <= 0.005f` 时跳过绘制省 `dockHaze` 模糊开销），而与底部预览右手胶囊之间的上下避让位移须使用 **Placement 阶段 `.offset { IntOffset(0, liftYState.value.roundToInt()) }`**（既保持 0 次重组，又确保 `hazeEffect` 实时采样区与点击命中框严格跟随视觉位置）；`.clickable(...)` 必须置于 `SujiGlassSurface` 内容体内部（`.clip(shape)` 之后）防止涟漪外溢（铁律 #38）。`PreviewRightHandFloatingCapsule` 采用纯 Kotlin `PreviewCapsuleScrollTracker`（守卫 `Int.MAX_VALUE`、短文及布局变更 `maxValue` 跳变）：顶部/底部自动显示，中段累计下滑收起、中段累计上滑呼出，且滑到底部触发显示后若从底部返回上滑离开底缘则自动收起并在本次连续滑动停稳前抑制重弹，消除 120Hz 高刷屏下单帧 `delta` 失效及触底后回滑胶囊常驻不收的问题。
    - **PC 分栏模式回顶防双向滚动互搏与焦点保护**：点击「▲ 顶部」同时对分栏源码（`contentRef`）与预览（`previewScrollRef`）触发 `scrollTo({ top: 0, behavior: "smooth" })` 时，必须在起滚前调用 `cancelScheduledScrollSync()` 并设置短期抑制窗（`scrollSyncSuppressUntilRef` 700ms，两端均到顶 `<= 2px` 即提前解除），防止双路平滑动画互触发双向同步造成抖动或卡死；按钮须挂载 `onMouseDown={(e) => e.preventDefault()}` 防止点击抢走编辑光标焦点，且滞回判定须覆盖普通笔记（`plainScrollRef`）、Markdown 预览、源码编辑与分栏全部四类视口。
56. **双端图片标注文字统一字重、零描边填充、盒体同源与光学居中铁律（【bug-12.19】Stage E3 沉淀）**：
    - **PC Konva 严禁对文字展开 `common` 或硬编码宽度/依赖 `<Label>` 默认基线**：向 `<Text {...common}>` 展开 `common` 会把画笔 `stroke` 与 `strokeWidth` 叠加成同色文字描边导致无底色文字显粗；硬编码 `width: 220` / `height: 28` 会破坏自适应盒体一致；`<Label>` + `textBaseline="middle"` + 标量 `padding` 在中文/混排下存在垂直光学偏移。统一改为纯函数 `textLayout.ts`（`computeEditorTextLayout`）+ 单一 `<Group>`（带底色绘内缩 `cardInset` 圆角 `<Rect>` 边框、无底色绘同尺寸透明命中 `<Rect>`）+ `<Shape sceneFunc>` 以 `textBaseline="alphabetic"` 与 `actualBoundingBox*` 实测墨迹包围盒零描边纯填充绘制（实时画布、`Transformer` 选框、Sidecar 居中换算、`<textarea>` 编辑态字重/字号/行高/颜色及 `stage.toDataURL()` 烘图 1:1 同源），并监听 `document.fonts.ready` / `loadingdone` 重算触发 `trRef.current.forceUpdate()`。
    - **Android 标注文字严禁对无底色叠加 `Paint.Style.STROKE` 或分离 `padX`/`padY`**：旧版无底色文字额外绘有 `textSize * 0.16f` 描边且与带底色使用不同 `padX`/`padY`（`0.24/0.18` vs `0.56/0.34`），且裸用 `fontMetrics.ascent + descent` 居中导致偏心。现将纯 Kotlin `computeTextLayoutMetrics` 与 `android.graphics.Paint` 解耦（零 Android 桩即可在 JVM 单测直测光学居中误差），在 `Paint.Align.LEFT` 下采集 `getTextBounds`（避免不同 ROM 居中偏移）、切回 `Paint.Align.CENTER` 纯填充零描边绘制；带底色与无底色共享 `outerHalfW` / `outerHalfH`、`padX` / `padY` 与基线偏移，卡片边框向内偏移 `borderStrokeWidth * 0.5f`，确保画布绘制、选中虚线框（铁律 #40）、命中检测、拖拽缩放、导出烘图与 Sidecar 还原完全同源。
57. **Android 悬浮球速记遵循默认笔记类型与图片反色悬浮条排版防穿透铁律（【bug-12.25】Stage F1 沉淀）**：
    - **悬浮球新建速记类型与序列化一致边界**：`QuickNoteIngestor` 新建速记（截屏/语音/文字/`ACTION_SEND`）严禁硬编码 `kind = "plain"`，必须经 `QuickNoteRepositoryAdapter.getDefaultNoteKind()` 优先读取权威 Rust `AppConfig.default_note_kind`（回退本地偏好 `"markdown"`）并由 `QuickNoteContentComposer.normalizeQuickKind` 归一化；Markdown 分支图片引用含空格或括号时须包裹 `<...>` 且换行统一归一 `\n`，避免与 `MarkdownMathAndMutations.updateImageWidth` 失配；更新已有笔记仍严格沿用 `existing.kind`。
    - **图片反色悬浮条（`EditorImageToolbar`）紧凑比例与禁穿透边界**：左侧 `- / 百分比 / +` 须收口为紧凑步进器（`24dp` 轻槽位 + `LocalSujiFontFamily` `tnum` `widthIn(min = 34.dp)`，禁用 `FontFamily.Monospace` 造成松散宽隙），胶囊两端留白与圆角端盖光学对称并在红色删除键前加细分隔线（全部标签设 `maxLines = 1, softWrap = false` 并走三语资源）；根容器与禁用态按钮（如 `20%` 时的 `-`、`100%` 时的 `+`、自适应态的 `适应`）必须按铁律 #31 保持点击消费（禁用态仅关闭 `indication` 并在回调内判 `enabled`），杜绝误触穿透底层图片收起工具条。
58. **双端 Markdown 块级媒体单换行防幽灵空行与顶层段距防穿透折叠铁律（【bug-12.25】Stage F2 沉淀）**：
    - **PC `remarkBreaks` 块级媒体边界与显式换行保留**：块级渲染的 `<img>`（Markdown `image` / `imageReference`、仅包图片的链接/样式容器，以及 `renderHtml` 开启时的 HTML `<img>` / `<audio>`）本身已独占成行，紧贴其前后的单次软换行若经 `remarkBreaks` 转为 `<br />` 会在 `my-2.5` 之上叠加一整行幽灵空行（导致「加回车空一行反而比单换行间隙小」）；`remarkBreaks` 须在 mdast 阶段扫描紧邻块级媒体的连续 `break` 区间并**仅剔除 1 个**结构性换行，既彻底消除单换行幽灵 `<br />`，又完整保留用户显式手写的 HTML `<br />`（`type === "html"`）、多余连续硬换行、普通文字间单换行及 `> [!NOTE]` 提示块；`MarkdownPreview.tsx` 按 `renderHtml` × `hasMath` 维持 4 组模块级静态 `remarkPlugins` 数组，避免逐帧重分配破坏 `MarkdownBody` `memo`。
    - **PC 顶层段距防 CSS 2.1 外边距穿透折叠与独立 HTML `<img>` 补齐**：仅对 `.markdown-selectable > p + p` 设 `margin-top: 0.65em` 不足以拉开图文分段——`<p><img class="my-2.5" /></p>` 若无 BFC，其内部图片 `margin-bottom: 10px` 会穿透 `<p>` 与后继 `<p>` 的 `0.65em` 折叠为 `max(10px, 9.1px) = 10px`；且缩放后的独立行 HTML `<img width="72%" />` 在 CommonMark 中作为 Type 7 HTML 块直接挂载在 `.markdown-selectable` 下不包 `<p>`。因此必须在 `App.css` 顶层直系选择器上组合 `.markdown-selectable > p { display: flow-root; }`（建 BFC 且不裁切选中描边与阴影）、`.markdown-selectable > p + p { margin-top: 0.65em; }` 与 `.markdown-selectable > p + img, .markdown-selectable > img + p { margin-top: calc(0.625rem + 0.65em); }`，不触及 `li > p` / `blockquote > p` / `.markdown-alert > p` 内部紧凑度，也不改变 `scrollSync.ts` 的顶层块索引映射。
    - **Android `emitParagraphWithMedia` 边界孤立换行裁剪契约**：`SujiMarkdownParser.emitParagraphWithMedia` 将同段落 `Image` / HTML 媒体拆成独立 `ImageBlock` / `AudioBlock` 时，必须按 `afterMedia` / `beforeMedia` 状态分别调用 `trimLeadingBoundaryBreak` / `trimTrailingBoundaryBreak` 仅剥离紧贴媒体块边界的 1 处孤立换行（含可选水平空白），完整保留正文内部换行与显式 `<br />`，并在 `insideHtmlAudio` 期间跳过标签内软硬换行；待办/列表项复用同一路径自动受益。
59. **更新器过期版本自愈、Android 居中光标、双端裸待办媒体兼容与 `diff3` 防嵌套冲突铁律（【bug-12.25】收口沉淀）**：
    - **PC 更新器过期版本清理边界**：`src-tauri/src/updater/state.rs` 的 `normalize_state` 须在 `asset_missing` 检查前判定非安装中状态是否已满足 `current >= latest`（跨版本直装同样适用），满足时重置为 `Idle`（保留 `channel`）避免误报 `Failed(updateInstallAssetMissing)`；`recover_with_current_version` 同步清理过期下载包目录且在 `Installing | InstallScheduled` 分支统一按 `>=` 收尾；前端 `presentation.ts` / `UpdateSettingsSection.tsx` 对 `available` / `downloaded` / `downloading` 叠加 semver `latest > current` 兜底门控。
    - **Android `BasicTextField` 居中光标防遮挡窄标点**：Compose 默认 `2.dp` 光标绘制在 `[cursorLeft, cursorLeft + 2.dp]`（整体右偏 `+1.dp`），在 `HarmonyOS_Sans_SC` 下恰好完全盖住 `!` 等极窄标点竖干；`MarkdownSourcePane` 补齐 `PlatformTextStyle(includeFontPadding = false)` + `LineHeightStyle(Alignment.Center, Trim.None)`，隐藏内置光标改由 `decorationBox` 内 `drawWithContent` 绘制居中于 `cursorLeft` 的 `1.5.dp` 圆头细光标（`Animatable` 闪烁仅在 Draw 阶段读取，0 次重组且 100% 保留原生 `TextFieldValue`、选区手柄与中文 IME `composition`）。
    - **双端待办媒体插图与裸 `[ ]` 解析齐平**：Android `insertImageMarkdown` / `insertAudioMarkdown` 与 PC `insertTextAtCursor` 遇行前为裸待办标记（`^\s*(?:>\s*)*(?:[-*+]|\d+[.)])\s+\[[ xX]\]\s*$`）时严禁前置 `\n`（保留或补齐单个空格同行输出 `- [ ] ![](...)`）；双端解析器（Android `SujiMarkdownParser.resolveTaskItemChecked`、PC `remarkBareTaskLists` 置于 `remarkGfm` 之后 / `remarkAlerts` 与 `remarkBreaks` 之前）同步将存量 `- [ ]\n![](...)` / `- [ ]\n\n![](...)` / `- [ ]![](...)` / `- [ ]` 归一化为真复选框并剔除孤立首换行，消除 `• [ ]` 退化与 `taskOrdinal` 错位。
    - **`suji-core` `diff3` 区间对齐、原子冲突块与防嵌套降级**：旧版 `diff_against_base` 在块数变化（加空行拆段/并段）时强拆为「假删除 + 无条件插入」，且 `split_blocks` 会腰斩含空行的冲突块并在后续轮次多层嵌套。现将 `merge.rs` 升级为对称 `diff3` 共同锚点区间对齐（中性标签 `版本 A / 版本 B`），两侧修改同一区间且均无冲突标记时先尝试行级 `diff3` 自动无冲突合并；`blocks.rs` 用栈识别已闭合冲突区间并保持原子不切分（忽略孤立未闭合 `<<<<<<<`）；`SyncEngine::commit_merge` 在合并冲突且任一侧/基准已含冲突标记时降级为确定性 LWW 并归档干净双版本副本（绝不产生嵌套 `<<<<<<<` 或双 `>>>>>>>`），不改动 `Envelope` / `SyncState` / `state_fingerprint()`。
