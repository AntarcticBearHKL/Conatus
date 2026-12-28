# Conatus · 意动桌面

> AI 时代的新桌面：意图即入口，意动即行动。

Nothing Phone (4b) 上的 Agent-native 桌面。

- 显示名：`意动桌面`（Conatus）
- 安装包名（applicationId）：`com.conatus.launcher`
- 代码 namespace / Java 包名：`com.conatus.launcher`（组件类名为 `com.conatus.launcher/com.conatus.launcher.*`）

## 首页结构

- **单一议程流**：`AgendaHomeView`（RecyclerView）按日期纵向排列
  - 每天的条目由 `AgendaFeed` 从以下数据源合并生成，并按类型使用完全不同的卡片样式：
    1. **待办卡片**（`MiniAppStore.todos()`）：按创建日期一张浅绿卡片，直接内联当天待办清单（最多预览 4 项，超出显示「查看全部 N 项」）；点圆圈直接完成 / 恢复，完成项淡化加删除线并显示 `x / y 已完成`；全部完成后卡片进入完成态；底部「全部待办 →」或点卡片空白打开独立待办页
    2. **日程卡片**（`MiniAppStore.calendarOccurrences()`）：金色轻卡片，按时间点排序，显示标题与备注
    3. **通知卡片**（`NotificationCenter`，当前 + 历史去重）：只出现在今天及以前；同一应用 + 同一标题的多条通知折叠为一张浅蓝灰卡片，带应用首字/颜色图标、`+N` 合并数、最新正文，底部有「知道了」按钮。点开卡片在详情弹窗也能点「知道了」，或直接在时间流左右滑动整条通知卡片，都会把该分组标记已读并立即隐藏；`notification_log.db` 的 `notification_reads` 表按「应用 + 标题」分组记录已读的最新一条通知，之后同一分组再来通知时只从该已读通知的下一条开始累计显示。**打开任意应用（由无障碍窗口事件或桌面启动器检测）会自动把该应用所有通知分组标记已读**，当前正在使用应用新到的通知也会直接视为已读。没有「全部已读」入口
    4. **报告 / 回复卡片**（`AgentSurfaceStore` 中仍在活跃状态的 report / reply）：暖珊瑚色 `AGENT 报告 / 回复` 卡片，放对应会话提问时间，显示标题 + 两行摘要；点卡片或「阅读全文 →」在底部弹窗以 Markdown 打开全文。**报告只能归档**：卡片右下角常驻「归档」按钮，详情弹窗底部也有「归档」；归档后状态变为 `archived`、立即从首页时间流消失，归档页（抽屉 archive）继续保留并显示 `ARCHIVED`。归档后在底部显示 5.2 秒的深色撤销条，点「撤销」可恢复原状态。已归档 / 已关闭 / 已替代的旧报告不再常驻首页
    5. **其他活跃 Agent surface**（提问、确认、表单、HTML 等）：暖白卡片，类型标签 + 标题 + 摘要 +「查看 →」，点开走详情
  - 日期表头下方不设筛选栏或「整理」入口，直接进入按天时间流；报告在各自卡片上单独「归档」，没有「全部已读」
  - 所有时间统一为 24 小时制 `HH:mm`
  - 首页是极简扁平时间流：只有纯色平底、文字、圆圈与细线；无卡片、无圆角底块、无阴影、无模糊
  - 待办清单始终置顶在「今天」表头下方（不再按创建日期分散到往日，统一按最新创建排序，首页最多预览 4 条，点卡片进入完整待办页）；只保留 15dp 圆圈 + 文本行；通知只保留发件人 + 内容 + 右侧勾选图标；报告 / 日程 / surface 只保留标题、正文与「阅读 / 归档 / 查看」文字操作，不再有类型标签、计数、卡片底色或时间栏
  - 只有当天日期数字使用陶土色 `#B5533C`；其余日期、周几、天气为浅灰 / 淡灰
  - 默认时间窗口固定为「前面 1 天 + 今天 + 后面 5 天」（昨天 → 今天+5）；首页出现的每一个日期表头都显示周几与天气温度：今天与有内容的日期使用大号日期 + 右侧周几/天气（今天用当前天气，其余日期用 Open-Meteo 每日预报），空白的未来日期保持 40sp 淡灰紧凑数字，但右侧同样带小号周几与天气
  - 某一天的标题滚到顶部后会固定在顶部，吸顶后整块顶部（包含状态栏区域）统一使用相同的纯色纸底；直到这一天的内容全部滚完，被下一天的标题顶上去
  - 屏幕 30 秒无操作后自动滚回今天（当前日期）的标题位置；任何触摸或按键会重新开始计时
  - 首次进入 / 今天上方的行数变化时，只要用户还没手动拖动信息流，每次刷新都会把今天表头钉在顶部纯色带下方（不会因通知 / 待办晚到而被挤到两天前）；用户手动上滑查看昨天后不会被后台刷新拉回，30 秒静置后才回到今天
  - 状态栏区域使用与首页同色的纯色平顶带覆盖，滚动内容在状态栏下方干净消失，不再使用模糊带；全屏页面隐藏状态栏
  - 底部磨砂抽屉 peek（`HomeDrawer`，不再有橙色语音 mic）
    - 收起状态的 peek 是 80dp 扁平底栏：顶部细线 + 短把手，左侧「聊天」+ 数量，右侧四个纯图标快捷入口（主动 / 记忆 / 设置 / 归档），无彩色底块、无文字标签
    - 在 peek 上向上滑动一定距离（48dp）或轻点即可展开「聊天」抽屉；从抽屉任意位置下滑一定距离（48dp）自动关闭，点遮罩或返回键也能关闭
    - 抽屉为全宽直角纯色扁平薄片（`#FBF9F5` + 顶部 1dp 细线，无圆角、无阴影、无模糊），背景仅用 24% 扁平暗幕压暗首页
    - 列表按日期分组：左侧仅大号日期数字（今天陶土色、往日浅灰），右侧仅显示会话标题一行 + 细线分隔；不再有类别 chip、时间、预览、箭头或卡片
    - 抽屉展开时全局悬浮工具条自动让位隐藏，关闭抽屉且回到首页时再出现
    - **Provider 设置**：整套实现与 UI 原样移植自哔哔姬手机端（`ProviderSettingsActivity` + 本地 `ProviderServer` + `ProviderStore` + `ProviderEngine` + `ProviderClient`，WebView 加载 `assets/provider/index.html` 与 `catalog-data.js`）。支持提供商卡片、模型开关/刷新、添加提供商、连接测试、Debug 直连对话与模型发现；状态通过 `/api/state` 持久化到 `bibiagent_provider_v1` 偏好设置。三套配置分开存储：**LLM Provider**（`state_json`，普通对话 / 工具 / 视觉 / 推理；例如 OpenCode Go 的 DeepSeek V4.1 Flash，首次打开时把原有 `agent_api_key` 作为 legacy AI 导入）与 **AR Provider**（`ar_state_json`，用于悬浮工具条语音与快捷对话语音转写，例如 OpenCode Go 的 MiMo-V2.6-Flash，独立配置、不继承旧 key）以及 **Live Provider**（`live_state_json`，专供悬浮窗 Live 的 Gemini 文本/语音/屏幕理解模型，默认 Google AI Studio 的 Gemini Helium，界面标题为 Live Provider（本地 VAD · Gemini 文本/工具））
    - **AR Provider 音频测试**：AR Provider 的界面与 LLM Provider 相同（标题显示 AR Provider（语音识别 · 需支持音频输入）），但所有连接测试都会额外执行「音频输入」步骤：向当前模型发送 1 秒 16kHz WAV 的 `input_audio`，能正常接受则通过；模型不支持音频（如 HKL 的 deepseek）时该步骤失败并提示「音频输入测试失败 / 当前模型不支持音频输入」，添加提供商时不能通过测试保存
    - **全局模型调用**：Agent 对话（`AgentRun` / `AgentChatController`）、通知分析（`NotificationAnalyzer`）、照片分析（`PhotoAnalyzer`）、主动层规划（`ProactiveEngine`）读取 `ProviderStore` 的 LLM Provider 启用项；悬浮工具条语音 / 快捷对话语音（`VoiceInput`）读取 AR Provider 启用项，均经 `ProviderClient` 调用，不再使用写死的 OpenCode Go endpoint / `agent_api_key` / `mimo-v2.6-flash`。未配置可用 AR Provider 时按住语音只提示「未配置 AR Provider，请先在 设置 → AR Provider 中配置」，不录音。悬浮窗 Live 通过 `LiveAgentConfig` 只读取 **Live Provider**（`live_state_json`），与普通 LLM / AR 完全隔离
    - 报告 / 回复不再放在抽屉里，只在首页时间流中查看
    - 首页、抽屉、对话页与悬浮窗全部为纯色平底，不使用模糊、弥散渐变或阴影；首页滚动与刷新不再截屏采样议程列表（已移除 backdrop 采样）
- **全局悬浮工具条（语音 / 隐藏，无文字）**：无障碍服务（`ConatusAccessibilityService`）在其他应用或意动桌面首页桌面前台时通过 `TYPE_ACCESSIBILITY_OVERLAY` 显示双键工具条（`AgentLauncherOverlay`，竖屏 68×128dp，横屏 128×68dp），两个按键都只有图标没有文字：上半是科技感「声纹六边形」声波图标（`@drawable/ic_voice_tech`），下半是隐藏眼睛图标（`@drawable/ic_hide`）。**可直接按住任意按键拖动**到屏幕任意位置，松手用 180ms 动画吸附到最近的**物理长边**（自然竖屏的左/右长边；横屏时对应逻辑上/下边），保留沿边位置；记忆物理长边（`agent_dock_edge`，0=自然左侧长边、1=自然右侧长边）和沿长边中心比例（`agent_dock_along`）到 `conatus_launcher` 偏好（`agent_dock_snapped`）。从未拖动时默认仍在自然竖屏右侧物理长边中点；旋转时控件在设备上的物理位置完全保持不动（`ROTATION_90/180/270` 按物理边与沿边比例映射），只有内部布局与图标随屏幕方向转向保持可读（`语音`/`隐藏` 保持各自物理半区）。**无阴影（无 elevation）、无背景采样、无模糊**：背景为 50% 不透明度的中性纯色（浅色 `#80FFFFFF` 纯白 / 深色 `#80141414` 近黑，无暖黄调），8dp 小圆角。**上半「语音」**：长按约 260ms 直接开始录音并显示旧版半透明半圆录音层（`AgentVoiceHoldOverlay`：全屏淡化 `#E8FFFFFA` + `VoiceArcView` 大半径浅橙弧面 `#FFFFE9DE` 呼吸脉动 + 底部居中提示；该层在工具条之下、不接收触摸，工具条保持可读）；松手时距按下点 ≤72dp →「发送语音」（工具条可在长边任意位置，按下点不必在弧面内；`VoiceInput` 录完交 AR Provider 转写，转写成功自动打开快捷对话并作为首条消息发送）；拖动超过 72dp 后：在弧面内 → 提示「发文字」，松手取消录音并打开文字快捷对话；在弧面外 → 提示「取消」，松手放弃录音。拖动工具条本身须在长按触发前移动（超过 touchSlop 即取消长按进入拖动），或直接拖下半隐藏键。**下半「隐藏」**：点击后只在当前 App/窗口暂时隐藏悬浮条（记录 `dismissedPackage`），切换到其他 App/窗口或回到首页后自动重新出现。**不再使用圆形星球，也不再从悬浮入口启动 Skydive Live 实时接管**（实时接管需求暂缓）。首页 `HomeDrawer` 底部的橙色 mic 已移除；原先从工具条语音键上滑拉抽屉的桥接已取消，抽屉改用自身 peek/标题区域的滑动或点击打开。工具条在意动桌面首页桌面同样显示；仅在快捷对话浮层、实时接管（若启用）、意动桌面全屏/内部页面（应用索引、会话页、Provider 设置等）与锁屏时隐藏，返回后自动出现。

## 悬浮对话（前台窗口互动）

Skydive 实时接管暂缓后，前台互动改为对话形式：长按悬浮工具条「语音」即可直接说话（拖入弧面选择「发文字」也会打开卡片），以普通多轮对话与 LLM 交互。快捷对话卡片 `AgentOverlayActivity` 仍是非全屏圆角卡片覆盖在当前 App 上方。

- **输入可选语音或文字**：长按悬浮工具条语音键直接录音，松开发送后由 `VoiceInput` 转写并打开快捷对话卡片（`AgentOverlayActivity.openWithText`，转写文字自动作为首条消息发送）；工具条语音键拖入弧面选择「发文字」则打开卡片并弹出键盘。卡片输入栏也提供麦克风按钮，可随时语音或直接键盘输入；长按语音键本身也支持在弧面内按住拖出「发文字」或拖出弧面「取消」。语音采用一次性 `VoiceInput` 录音（最长 60 秒）→ **AR Provider（MiMo-V2.6-Flash）** 转写为文字消息，不做常驻监听、不做实时双工；文字消息走普通输入框发送。
- **每轮默认附带前台截图 + UI 树**：`AgentChatController.setScreenContextEnabled(true)`（仅快捷对话开启）会在每条用户消息发送前抓取当前前台窗口的 UI 树（`snapshot(140)`，含 eid/坐标）和一张当前屏幕截图（JPEG，长边 ≤1280px），把 UI 树文本与截图作为同一条用户消息的上下文发给 **LLM Provider（DeepSeek V4.1 Flash）**；对话气泡只显示用户原文。模型可直接使用附带的 eid 调用 `tap_element` / `type_text` / `scroll` / `press_key` 等现有屏幕工具，界面变化后再调用 `observe_screen` / `capture_screenshot` 刷新，其余任务可继续使用现有 Agent 工具。
- **穿透自身的快捷对话层**：`ConatusAccessibilityService` 通过视图 id `:id/agent_overlay_root` 识别并跳过透明的 `AgentOverlayActivity` 窗口，在快捷对话浮层打开时仍取下层真实 App 窗口的截图与无障碍树（若下层是首页则取 MainActivity 窗口），不会把对话卡片或键盘当成目标屏幕。
- **悬浮窗（独立扁平对话框）**：`AgentOverlayActivity` 使用独立的 `agent_overlay_panel.xml`，不再是 `agent_page` 的缩小卡片：紧凑悬浮小纸片（18dp 左右边距、8dp 小圆角、1dp 细边、纯色 `#FCFAF6`、无阴影、无标题文字、无上下文条/操作栏），仅保留左上 20dp 陶土色短强调线、右上关闭 ×（40dp 触控区）、内容区（高度随内容自适应，最多约 34% 可用高度后内部滚动）和底部 44dp 扁平输入条（「回复…」+ 无底圆麦克风 40dp 触控区 + 28dp 陶土色方形发送键 40dp 触控区）。纸片默认停在屏幕中上部（约 20% 高度处）；打开时会通过无障碍 `getWindows()` 检测系统画中画 / 悬浮视频窗口的矩形，自动把纸片挪到该悬浮窗上方或下方，避免快捷对话的关闭 / 麦克风 / 发送键被画中画盖住而点不到。正在处理上一条时再点发送会提示「正在处理上一条，请稍候」。打开动效：扁平 24% 暗幕 180ms 淡入，纸片自下 10px 上浮并淡入 260ms（decelerate、无缩放无回弹），左上强调线延后 40ms 在 220ms 内由 0 展开到 20dp；关闭 120ms 淡出下沉 4dp。首页抽屉打开时悬浮工具条自动让位隐藏；点击遮罩/关闭键/返回键均可关闭；未发送过消息的空对话离场时自动丢弃。
- **AI 对话页（极简扁平）**：`agent_page.xml` + `AgentChatController` + `AgentSurfaceRenderer` 改为无修饰纯色时间流：顶部仅返回箭头 + 标题 + `···` 图标（工具夹 / 结束对话 / 清空 / 长按配置 Key 均在 `···` 菜单里）；正文只有右对齐深色圆角用户块（无姓名/时间）与左对齐纯文本回复（无气泡、无姓名/时间）；待办清单直接渲染为上下细线 + 12/13dp 圆圈 + 文本行，无“待办/进度/查看全部/共 N 项”；工具调用/结果/思考仍默认收进一行极淡的「过程 N」折叠条；内联回复为纯文本；底部只有一条顶部细线 + 扁平输入行「发消息…」+ 30dp 陶土色方形发送键（悬浮窗版本额外在输入与发送之间放无底圆麦克风按钮，录音时变陶土色、转写时变灰并提示「正在收音… / 正在转写…」）。
- **首页聊天抽屉**：`HomeDrawer` 为扁平纯色抽屉（详见首页条目），由自身 peek/标题区域的上滑或点击展开。
- **悬浮工具条**：`AgentLauncherOverlay` 只保留「语音」「隐藏」两个无文字图标键（竖屏 68×128dp，横屏 128×68dp），上方科技感声纹图标 `ic_voice_tech`，下方隐藏眼睛 `ic_hide`。**可按住任意按键拖动**，松手吸附到最近的物理长边，记录物理长边与沿边比例；默认（从未拖动）在自然竖屏右侧物理长边中点；旋转时物理位置保持不动，仅自动切换横竖布局与图标方向（各自保持物理半区）。8dp 小圆角、无 elevation/阴影、无背景采样；背景只是 50% 不透明度的中性纯色（浅色纯白 `#80FFFFFF` / 深色近黑 `#80141414`，无暖黄调），图标按系统深浅色切换。长按语音约 260ms 弹出旧版半透明半圆录音层（`AgentVoiceHoldOverlay` + `VoiceArcView`：全屏淡化、上方浅橙大弧面、底部提示「发送语音」/「发文字」/「取消」），松手按区域发送语音、打开文字输入或取消；点「隐藏」只在当前 App/窗口暂时隐藏悬浮条，切换到其他 App/窗口后自动重新出现；打开快捷对话时隐藏工具条，关闭对话后重新出现。

## 实时接管（Conatus Live，暂缓）

> 以下 Gemini Helium 实时接管栈（本地 VAD 持续监听、悬浮球/透明面板、周期截图节流、排队 steering）已暂停需求；代码保留，但当前悬浮入口不会启动它，普通前台互动统一走上面的悬浮对话流程。

默认配置：直接操控（Drive）+ 陪伴注释（Annotations ON）+ 主动陪伴（Proactive ON）；**思考关闭**（`thinkingLevel=minimal`，不发送 `includeThoughts`，不展示思考行）。面板不再提供功能开关。实时模型来自独立的 **Live Provider**（`live_state_json`），与普通 LLM / AR Provider 完全隔离；默认 Google AI Studio 的 **`gemini-helium`**，可在 设置 → Live Provider 切换 `gemini-3.5-flash-lite` 或其他 Gemini 文本模型（下一轮请求生效）。

- **整体架构（本地 VAD + Gemini 文本/工具）**：旧版 Gemini Live 持续音视频双工链路已替换，不再向云端持续推流，也不再产生任何音频输出费用：
  - **本地 VAD 语音输入**：`LiveVadRecorder` 用 `AudioRecord`（16 kHz / 16-bit mono，`VOICE_RECOGNITION` 音源）持续本地监听，300ms 预录 + 2 帧 (40ms) 起说判定 + 500ms 静音判句 + 15s 上限；只在说完一句后输出一个 WAV 片段，静音期间不发送音频；无语音识别（STT）层，音频直接交给 Gemini 理解。
  - **按需屏幕画面**：`LiveScreenSource` 每约 1s 在本地缓存一张无障碍截图（540px 短边 / 最长边 1280px / JPEG ≤ 88KB，仅在内存，无 MediaProjection 弹窗/提示音）；**只有在真正发起一次模型请求时才附带当前 1 张截图**，不再持续 1 FPS 上传。
  - **Gemini 文本流**：`LiveTextClient` 调用 `POST /v1beta/models/gemini-helium:streamGenerateContent?alt=sse`（`x-goog-api-key`），发送系统指令、多轮 contents（用户音频 WAV / 文字 + 屏幕 JPEG、模型原始 parts、functionResponse）与 `functionDeclarations`（`act` / `get_screen`）；默认思考关闭：`thinkingConfig.thinkingLevel = minimal`，不发送 `includeThoughts`；输出只有文字与 functionCall，无思考摘要、无任何音频输出。若以后把 `thinkingEnabled` 打开，则使用 `low` + `includeThoughts=true` 并在面板显示思考行。
  - **可中断但不自动取消的追加队列（steering）**：新语音或文字到达时进入 `pendingInputs`，不会取消正在进行的 HTTP 请求或正在执行的工具；当前模型文字完成后若带 functionCall，先真实执行所有工具并写回 functionResponse；下一次请求自动把队列中的新语音/文字 + 最新屏幕画面接在工具结果之后一起发送，模型会同时看到真实工具结果和新指令。只有用户点「暂停」才取消当前 HTTP、清空队列并暂停收音与操作（再点「继续」恢复），或点「结束」结束实时会话；未完成的模型输出不会写入历史，不会出现“以为做了但没做”。
- **模型历史与工具协议**：
  - 保留 Gemini 返回的原始 model parts（含 `thoughtSignature` 与 `functionCall`），确保多轮 function calling 校验通过；工具执行后发送对应的 `functionResponse`（带 `id`），历史按最多 26 条裁剪并保证首条是普通用户内容，不破坏调用/响应配对。
  - `get_screen`：读取当前前台应用、屏幕尺寸与最新无障碍树（eid 形如 `e12*|Button|设置|[x,y]`，0–1000 坐标，`*` 可点、`~` 可输入、`%` 可滚动）。
  - `act`：单行命令（沿用 `LiveDsl` 解析）：控制 `tap/longpress/type/enter/scroll/swipe/back/home/recents/notifications/open/wait`；标注 `circle/highlight/arrow/line/label/tapmark/clear`；模式 `mode drive|guide`。
  - `act` 的结果附带刷新后的屏幕树；用旧 eid 而界面已变时返回 `stale_screen` + 最新树让模型立即重试。工具调用在独立 `conatus-live-tools` 线程按顺序执行。
  - 讲解模式（guide）与敏感界面（银行/支付/密码）在本地拒绝控制命令，只允许文字和标注；不可逆动作（发送/付款/删除/卸载/发布/授权等）由 `LiveSafety` 本地拦截，在对话流中写入「需要确认」条目并等待 25 秒（超时自动取消），期间底部两个按钮临时切换为「拒绝 / 允许」，确认后才执行；人类触摸屏幕会取消待确认审批并使等待中的工具动作失效。
- **启动流程**：点悬浮球 → `LiveStartActivity`（缺 Key 时弹出 Live Provider Key 对话框并写回 Live Provider 默认 Google/Gemini Helium 状态；正常启动为透明无内容 Activity）→ 仅缺麦克风权限时才询问（拒绝后 VAD 状态显示「麦克风不可用」）→ `LiveSessionService`（`specialUse|microphone` 前台服务 + 屏幕常亮）→ `LiveAgentSession` 启动本地 VAD、本地截图节拍、`LiveTextClient`，不发送开场问候请求 → **直接展开实时面板**。实时接管期间面板/悬浮球在任意 App **以及意动桌面首页桌面**上方都保持显示，回到首页不会隐藏或暂停；只有进入意动桌面内部设置页/全屏页、快捷对话或锁屏时才暂停隐藏，返回首页或其他应用后恢复。缺配置或模型不合法时错误直接写入对话流。
- **HUD 形态与面板（精简版）**：
  - **球常驻、只有对话面板可隐藏（没有胶囊折叠态）**：实时球在面板打开或隐藏时**始终可见并位于最上层**（可拖动，松手吸附边缘，位置存 `hud_x/hud_y`，状态点在球右下角）。点球切换对话面板的展开/隐藏；**点/下滑面板顶部把手，或点面板外任意位置，只隐藏对话面板，悬浮球保留**；开始实时/点通知都打开面板且球仍在；结束实时后移除面板/球并恢复原来的全局悬浮球。**AI 开始执行工具操作时对话面板自动隐藏（球保留，不遮挡正在被操作的窗口），需要用户确认时再自动展开，确认后隐藏面板**；普通回复不会自动隐藏面板，可随时点把手、点外面或点球隐藏面板。
  - **半透明玻璃背景**：面板使用 `live_hud_panel_bg`（约 65% 不透明度暖色底 + 半透明描边），后面的 App 内容始终可见；VAD 状态与按钮保持可读。
  - **面板内容只有**：当前对话流（从上到下逐条展示 `你` 的语音输入时长与排队状态、`意动桌面` 流式文字回复、`思考`（仅开启思考时才会出现）、`工具 · act/get_screen` 调用内容与真实结果/错误、`需要确认`/错误系统条目）和底部一行 **VAD 状态**（`VAD · 正在监听` / `VAD · 收音中 x.xs` / `VAD · 已暂停` / `VAD · 麦克风不可用` / `VAD · 未启动`）。标题栏、模型名、上下文/延迟行、操控/讲解/思考/注释/主动陪伴 chips、模型选择器、文字输入框与发送、语音开关、取消当前、填写 Key、收起按钮全部删除。
  - **按钮只有两个**：`暂停/继续` 与 `结束`；遇到不可逆动作等待确认时，这两个按钮临时切换为 `拒绝 / 允许`，确认结束或超时后恢复。无点击音效。
- **对 AI 透明**：实时球/面板/遮罩全部是 `TYPE_ACCESSIBILITY_OVERLAY`，`ConatusAccessibilityService` 的无障碍树与截图只取目标应用的 `TYPE_APPLICATION` 窗口（首页只取其 Activity 窗口，忽略所有悬浮 overlay），因此模型看不到自己的悬浮窗、也拿不到其节点；AI 通过手势注入点击/滑动/长按期间，`LiveHudOverlay.setGesturePassThrough(true)` 会临时给球/面板/遮罩加 `FLAG_NOT_TOUCHABLE`（手势完成/超时后恢复），点击直接穿透到下层 App；暂停/结束/拖动/点球/面板滚动仍只由用户直接操作。
- **屏幕常亮**：实时接管整个会话期间不让屏幕自动息屏——`LiveSessionService` 持有 `SCREEN_BRIGHT_WAKE_LOCK`（`Conatus:live-screen`），同时实时球/面板窗口带 `FLAG_KEEP_SCREEN_ON`；结束实时、切换失败或服务销毁时立即释放。手动按电源键锁屏会暂停本地 VAD 与截图并释放常亮。
- **人类优先**：面板「暂停」立即取消当前生成、清空排队、结束待确认审批并暂停 VAD/截图/操作，「继续」恢复；「结束」结束实时；通知栏「停止」动作同样结束实时；隐藏面板时点悬浮球不会把触摸传给下层 App；无障碍 `TYPE_TOUCH_INTERACTION_START` 检测到用户直接接管时取消待确认审批并使等待中的工具动作失效。
- **安全门（`LiveSafety`）**：本地确定性拦截，不依赖模型自觉。发送消息、付款、转账、删除、卸载、发布、授权、退出登录、重置等不可逆动作（含「确定/OK」类通用按钮 + 风险上下文、回车提交风险）自动在对话流中写入「需要确认」并等待 25 秒（超时自动取消），期间仅有的两个底部按钮临时变为「拒绝 / 允许」。`MODE_GUIDE` 与敏感包（银行、支付钱包、密码管理器、验证器、交易所等）强制只讲解不操作；`act` 返回 `guide_mode` / `sensitive` / `canceled`，模型无法绕过。
- **状态与镜像**：模型文字回复写入 `AgentRun` live mirror，语音输入以时长形式记录（`（语音输入 x.x 秒）`）；结束实时后保留 `【实时】…` 对话记录；屏幕 JPEG、音频 WAV、无障碍树只在内存和当前请求中使用，不落盘。
- **隐私与权限**：需要无障碍服务、麦克风权限（拒绝则 VAD 显示麦克风不可用）、悬浮窗/前台服务；无 MediaProjection 系统录屏确认，无云端持续音频/视频流、无语音输出、无文字输入框。
- **设置**：`conatus_live_agent` 持久化 `model`、`mode`、`annotations`、`proactive`、`thinking`、`hud_x`、`hud_y`（开始实时时强制恢复全部能力开启与操控模式）；Live Provider 在 `bibiagent_provider_v1/live_state_json` 持久化（默认 Google · Gemini Helium，预置 Gemini 3.5 Flash-Lite）。
- **条目详情弹窗**：`AgendaDetailSheet`，点击通知 / 报告 / 日程 / 其他 Agent surface 从底部弹出
  - 普通条目显示类型、日期时间、标题、完整内容；通知底部按钮为「知道了」；日程没有操作按钮
  - 报告 / 回复用 `MarkdownRenderer` 渲染 Markdown 正文，底部按钮为「归档」；归档后弹窗关闭并从首页移除
  - 其他 Agent surface 用 `AgentSurfaceRenderer` 内联渲染并可交互
  - 没有右上角关闭按钮；支持从顶部向下滑动、点遮罩、返回键或底部按钮关闭
- **全屏应用列表**
  - 在首页左右滑动，或从屏幕最左 / 最右 48dp 边缘条上下滑动即可展开
  - 边缘上滑展开时字母索引出现在对应一侧（左边缘 → 左侧，右边缘 → 右侧），同一根手指沿边缘继续上下滑动即可按字母滚动列表
  - 应用列表只显示有应用的分组标题（没有应用的开头字母不显示标题行）
  - 每个应用行：名字前显示 34dp 圆形应用图标（`CircleIconView` 圆形裁剪 + 极淡 1dp 细环，无阴影无底板），后面是 27sp 应用名；整行可点打开应用，长按切换收藏
  - 字母索引行距 22dp，只列出实际存在应用的分组字母；整条索引不占满全高，高度贴合字母数量，底边固定在距底部 1/8 处向上排列
  - 列表项 / 搜索项左右边距 14dp / 12dp，字母索引侧保留 72dp 空间
  - 在列表内容上左右滑动或按返回键关闭

## 代码架构

- `MainActivity`：生命周期、系统栏 / insets、权限审计、通知 / 日程 / 表面数据监听、聊天 / 待办等内部页面、应用索引、任务会话页、全屏 surface / HTML 页
- `AgendaFeed`：把待办、日程、通知、报告、Agent surface 合并成按天排序的首页数据
- `AgendaHomeView`：极简扁平首页 RecyclerView、日期 / 条目布局、吸顶表头、顶部纯色平顶带与横向滑动手势
- `HomeDrawer`：底部扁平 peek、上滑 / 下滑手势、聊天列表抽屉与四个顶部图标快捷入口
- `DrawerBlurView`：旧版模糊采样视图，极简扁平改版后已不再使用（保留类文件）
- `AgendaDetailSheet`：底部详情弹窗（普通条目 / Markdown 报告 / 交互 surface），支持下滑关闭
- `MiniApps`：抽屉快捷按钮对应的内部页面（RAG 记忆、主动偏好设置、设置、报告 / 通知归档）
- `ProviderSettingsActivity` / `ProviderServer` / `ProviderStore` / `ProviderEngine` / `ProviderClient` + `assets/provider/*`：从哔哔姬手机端原样移植的 Provider 实现与 UI（本地回环 HTTP 服务 + WebView 设置页 + 多协议模型客户端）
- `AgentRuntime` / `AgentRun` / `AgentChatController` / `AgentBackgroundService`：后台 Agent 运行与对话页
- `AgentLauncherOverlay` / `AgentVoiceHoldOverlay` / `VoiceArcView` / `AgentOverlayActivity`：无文字双图标悬浮工具条（科技声纹键长按录音并弹出旧版半透明半圆弧面，支持「发送语音 / 发文字 / 取消」三区松手；隐藏键临时隐藏；可拖动并在松手时吸附最近物理长边，横竖屏保持物理位置）；`AgentOverlayActivity` 非全屏浮动对话层（独立透明 Activity，圆角卡片尺寸按窗口可见区域计算，键盘弹出时自动上移并收窄；输入栏新增麦克风按钮，支持一次语音转写发送与键盘文字发送；`openWithText` 自动发送已转写语音文本）
- **实时接管栈（暂缓）**：`LiveStartActivity`（无感启动 / Key / 麦克风入口）、`LiveSessionService`（`specialUse|microphone` 前台服务，兼容 `mediaProjection`）、`LiveAgentSession`（Live 会话编排、追加输入队列、工具调用、审批、精简对话流与 VAD 状态、镜像）、`LiveVadRecorder`（本地 16 kHz PCM VAD：预录/起说/静音判句/WAV 输出）、`LiveTextClient`（Gemini `:streamGenerateContent` SSE 流式文本 + 思考摘要 + functionCall，保留 thoughtSignature 多轮历史）、`LiveScreenSource`（无障碍 JPEG 帧流本地缓存（默认，无系统弹窗）/ VirtualDisplay 兼容路径 + 代数栅栏）、`LiveDsl`（`act` 工具命令解析）、`LiveSafety`（本地风险门与敏感包）、`LiveAnnotationOverlay`（透明标注层）、`LiveHudOverlay`（可拖动悬浮球 + 精简对话面板，无胶囊态；AI 不可见且手势可穿透）、`MaxHeightScrollView`（对话流高度上限滚动容器）、`LiveAgentConfig`（独立 Live Provider 配置解析与模型名）
- **对话流架构（前后端分离）**：`ConversationDb`（`ai_conversations.db`）是 AI 对话的唯一数据源，包含 `conversations` / `messages` / `events` / `tool_calls` / `surfaces` 表。后端循环（`AgentRun` 主对话、`NotificationAnalyzer` 通知分析等）在后台运行，把元数据、消息、事件、工具调用及结果写入数据库（旧 `agent_runs/*.json` 自动迁移）；前端 `AgentChatController` 只订阅数据库变化并从 `events` / `messages` 表渲染对话消息，不再直接接收引擎事件。所有前端数据（报告 / 回复 / 提问 / 确认 / 表单 / HTML 等 surface）都只能由对话中的工具调用产生，`tool_calls` 记录 `surface_id`、`surfaces` 表保存由该工具调用生成的前端数据；Agent 的普通纯文本不会自动生成首页回复，首页时间流只展示工具调用产出的报告 / 回复与互动
- **通知分析只读**：`NotificationAnalyzer` 只更新通知报告 / 摘要 / 建议，不再自动创建待办、提醒，也不自动写入长期记忆或偏好；是否处理完全由用户决定
- `MiniAppStore`、`NotificationCenter`、`NotificationInsights`、`NotificationAnalyzer`、`AgentSurfaceStore`、`ProactiveEngine`：本地数据与后台分析
- `AgentToolbox` 及 `Agent*Toolbox`：Agent 工具集

旧版首页（通知卡片、周条、时间轴、旧的全屏报告页、旧报告归档页、perceive/wish 动画等）的代码与资源已删除。

## 构建 / 安装

```powershell
cd D:\Dev\Conatus
.\gradlew.bat assembleDebug
C:\Programs\AndroidSDK\platform-tools\adb.exe install -r app\build\outputs\apk\debug\app-debug.apk
```

APK：`app/build/outputs/apk/debug/app-debug.apk`

## 壁纸

`SolidWallpaper` 只在 `wallpaper_version` 变化时设置一次纯色系统壁纸；`LockWallpaper` 只在 `lock_wallpaper_version` 变化时清除独立锁屏壁纸。改颜色改 `res/values/colors.xml` 的 `paper` 并提升对应版本号。

## 锁屏行为

锁屏不再停止 / 暂停任何对话任务；只有屏幕控制类工具在锁屏时返回 `screen_locked` 失败结果，对话继续。`AgentBackgroundService` 用前台服务和 partial wakelock 保持运行中的任务。

## 字体

`Fonts` 统一使用 Alibaba PuHuiTi（`res/font/alibaba_puhuiti*.ttf`）；日期数字使用系统 `sans-serif-black`。
