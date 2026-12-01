# CodexWeb

免 Root 的 Android 单 APK，把一套完整的 AI 编码 Web 工作台塞进手机：**proot + Alpine + Python 标准库后端 + WebView 本地 HTTP/SSE**，直接对接 DeepSeek（或其他 OpenAI 兼容端点）。不需要 Termux、不需要 root、不需要 Gradle。

- 包名：`com.aishell.codexweb`
- 本地服务端口：`8123`
- 鉴权：一次性 token + HttpOnly Cookie + PIN/HMAC + 带凭证的 launch URL
- 会话数据、收藏、设置都存本地，多端通过乐观锁（`base_rev`）同步

---

## 功能

- **四种工作模式**：纯对话（直连+会话自动管理+助手长期记忆，默认）、全能、手机控制（Shizuku）、自定义（可开关会话管理/助手记忆/直连API）
- **DeepSeek 原生能力**：深度思考（`thinking` 参数）、智能搜索（`deepseek_web_search` 工具）、流式输出与推理展示
- **会话管理**：全局搜索、置顶分组、自动标题、重命名、批量删除/清空、消息收藏、历史审查
- **消息操作**（DeepSeek/WorkBuddy 风格图标）：
  - AI 回复：复制 / 重新生成 / 分享（调起系统分享）/ 收藏
  - 用户消息：复制 / 修改（内联编辑，从该轮起重算）
- **上下文省 Token**：稳定前缀 + 冻结摘要快照 + 纯追加历史 + 缓存命中统计
- **自动会话管理（CTX，P1 观察中）**：模型在回复末尾输出 `⟦CTX⟧{topic,boundary,recall}` 标记（UI 自动隐藏），后端解析落盘但不改历史；冻结前缀内的「已知历史话题清单」帮模型判断"回到旧话题"。独立 recall 调用改为**仅在召回触发词命中时**触发（省约 95% 冷调用）。详见下方「自动会话管理」章节。
- **手机能力编排**：用户自制技能模块 + AI 编排（禁止 AI 直接调用 `am`/`input`/`cxdevice` 裸控机）
- **工具链**：内置 apktool / jadx jar，可勾选安装 Java 等环境；抓包、APK 分析、终端
- **后台保活**：前台服务 + 电池优化引导

---

## 目录结构

```
.
├── AndroidManifest.xml          # 应用声明、权限、组件
├── java/                        # Java 源码
│   ├── com/aishell/codexweb/    # MainActivity / BackendService / RuntimePayload / Rootfs / PhoneControlBridge
│   └── moe, rikka/              # Shizuku AIDL 与 API 存根
├── aidl/                        # Shizuku 服务接口
├── res/                         # 图标与字符串
├── src/                         # 运行时的“单一真源”
│   ├── backend/codexd.py        # Python 标准库 HTTP/SSE 后端
│   ├── frontend/index.html      # WebView UI（单文件）
│   ├── guest/launch.sh          # guest 内启动脚本
│   └── version                  # 运行时版本号
├── tools/                       # 构建脚本（见下）
├── assets/payload/              # 运行时载荷（大二进制不在本仓库，见“构建”）
└── build/                       # 构建产物（.gitignore 排除，含签名密钥，绝不入库）
```

---

## 构建

构建链路无 Gradle，直接用 `aapt → javac → d8 → zipalign → apksigner`。

### 前置条件

- **Android SDK**：platform android-34、build-tools 34.0.0（`aapt`/`aidl`/`zipalign`/`apksigner`/`d8.jar`）
- **JDK 17+**
- **运行时载荷**（二进制，未随仓库提供，需自行生成/放置到 `assets/payload/`）：
  - `rootfs.tar.gz`：Alpine aarch64 minirootfs（含 python3、ca-certificates、codex）≈159 MB
  - `bin/{proot,loader,loader-m32,proot-loader}`：Android arm64 交叉编译的 proot
  - `codexweb/tools/{apktool.jar,jadx.jar}`：可从官方发布下载
  - `codexweb/{codexd.py,launch.sh,ui/index.html}` 和 `VERSION`：由构建脚本从 `src/` 自动同步，无需手动放

> 这些大文件被 `.gitignore` 排除，是因为它们超过/接近 GitHub 100 MB 单文件限制，且可从源码或官方渠道重建。`assets/payload/codexweb/` 下的文本文件和 `VERSION` 仍然在仓库中。

### 生成运行时载荷

在 Linux/Termux 上：

```bash
bash tools/build-proot.sh      # 交叉编译 proot 四个二进制（需 NDK + clang）
bash tools/build-payload.sh    # 下载 Alpine、打 rootfs.tar.gz，生成 stage
bash tools/build-apk.sh        # 从 stage 组装并签名 APK
```

`build-payload.sh` 的产物在 `/tmp/cx-payload/out/stage`，`build-apk.sh` 会把它复制到 `assets/payload/`。

### 在 Windows 上构建

如果你已经把 `assets/payload/` 准备齐全（例如从已有环境拷贝），直接用：

```bash
bash tools/build-apk-windows.sh
```

该脚本会：把 `src/` 同步进 `assets/payload/` → aapt 打包 → aidl → javac → d8 → zipalign → 用 `build/codexweb.jks` 签名 → 输出 `build/dist/CodexWeb.apk`。
SDK/JDK 路径可通过环境变量 `SDK` / `JDK` 覆盖（脚本内有默认值）。

> 签名密钥 `build/codexweb.jks` **不在仓库中**。首次构建脚本会自动生成一个新的自签名证书；如果想和已有版本保持同一签名身份，请自行把 keystore 放到 `build/` 下（密码/别名见脚本变量）。

---

## 自动会话管理（CTX）

目标：一个窗口长期对话，自动管理上下文，避免话题爆炸和无关旧话题常驻。

**CTX 协议**：模型每轮在回复末尾输出 `⟦CTX⟧{"topic":..,"boundary":..,"recall":..}⟦/CTX⟧`，UI 自动剥离。三态：`boundary=true` 新话题 / `recall=true` 回到旧话题 / 都 false 为延续。

**当前阶段 P1（只观察，不改历史）**：标记经 `ctx_parse_marker` 宽松解析、畸形降级为保守 false，落盘到轮次 `ctx_meta`；`apply_topic_lifecycle` 只记日志（`would_archive` / `would_recall`），不归档、不重锚。

**省 Token 设计（v86，方案①+②）**：
- **① 冻结话题清单**：`known_topics_block()` 只从已进入压缩快照（`turns[:covered]`）的历史 topic 生成清单，随重锚点才变 → 两次重锚之间字节完全一致，缓存命中不受影响；清单随契约进缓存前缀，让模型能可靠标记"回到旧话题"。
- **② 触发词门控**：独立 recall 冷调用（约 600 未缓存 token）原本每轮延续都发，现改为**只在 `recall_trigger_match()` 命中明确召回词**（"回到刚才/之前说的/还是那个/back to that…"）时才发，普通延续零额外调用。命中/未命中/判定结果都记日志，日志经 `scrub()` 脱敏。开关 `RECALL_JUDGE_FALLBACK`（默认 True）。

**③ boundary AND 门（v87，社区 hermes-agent 思路的 stdlib 降级）**：flash 探测同时显示 `boundary=true` 也会手滑（实际还在同话题却报新话题）。模型标记不再单独触发归档——系统侧用**字符级 Jaccard 词法重叠**（中文 unigram+bigram、英文整词，零依赖、零 LLM 成本）交叉验证：本轮与上一轮输入重叠 ≥ `TOPIC_GUARD_MIN_OVERLAP_JACCARD`（0.10，实测真切换≈0、同话题 0.10–0.29，偏保守取 0.10 避免误杀真切换）时 veto 掉 boundary，视为延续。`apply_topic_lifecycle` 产出 `boundary_effective` / `boundary_veto` / `overlap`，P1 只记录，P2 直接读 `boundary_effective` 决定是否归档（单一 funnel，不动调用点）。阈值标定来自实测：社区英文词级参考 0.2–0.3，中文短句标尺不同已下调。

**④ 标记输出率修复（v88）**：真机发现上述三道门都挂在"模型输出了 ⟦CTX⟧ 标记"这个前提上，而 flash 在长对话里标记输出率仅约 50%（短上下文探测 7/7，长对话尾部衰减）——标记不输出时三道门**同时失明**。根因是"必须输出"的契约在 system 前缀开头，被记忆/摘要/全部历史稀释。对策：`compose_sent_prompt()` 在【当前轮 user 消息末尾】追加一条极简强制行 `CTX_TURN_REMINDER`（离生成点最近、权重最高）；关键是不改 `ctx["prompt_sent"]`，历史 replay 字节不变、缓存前缀不 churn。

**真机结论（v87，9 份诊断包）**：P2 自动召回暂不上线。回测 f1=1.0 但仅 1 个标注样本；4 个无触发词回旧话题轮只有 1 轮判对且输出标记、3 轮整行不输出。话题清单始终未验证（14 轮累计约 15000 字 < 24000 压缩阈值，`covered=0`）。**核心瓶颈是标记输出率，不是缺清单**——v88 即针对此修复。分析详见 `CTX-P1-真机测试分析-v87.md`。

**v88 修复的真实 API 探测（flash）**：单变量对照（当前轮 user 末尾是否加 reminder），忠实导入 APK 同款契约。结果：reminder 变体标记输出率 **23/23 = 100%**，plain（v87 行为）约 **74%**，且 plain 的漏标记全部集中在长回复（≥2500 字）——**根因实证为"回复越长、system 前缀里的标记指令权重衰减越严重"**，reminder 放到离生成点最近的 user 末尾正好对症。`finish_reason=stop` 排除截断假象。探测条件（8 轮固定历史）比真机温和，属保守估计。详见 `CTX-v88-标记输出率探测.md`。

**v88 真机复测通过**：装 v88 真机 8 轮（含 3148 字长回复）`ctx lifecycle` 标记 **8/8 = 100%**（对比 v87 约 50%），核心瓶颈确认修复。第 5 轮无触发词回旧话题也正确判 `recall=true`。详见 `CTX-v88-标记输出率探测.md` 真机复测章节。

**v89**：两端修复"流式输出自动滚动无法打断"——CodexWeb 前端 `src/frontend/index.html` 加 `stickToBottom` 粘性跟随（贴底才滚、发送/切会话强制贴底、滚轮/拖动打断）；Lumetro AI 窗 `AiChatOverlay.kt` 在 `followStreamScroll` 异步回调二次校验 `followIntent` 并在拖动时中止平滑动画。另加标记解析容错（单闭合符 `⟧` 误用、未闭合截断仍正确提取 topic 且边界/召回保守为 false）。方案与验证清单见 `流式输出自动滚动修复方案.md`。

**v107（当前版本 · 修复话题漂移分支丢失助手记忆快照）**：v106 把助手能力迁入纯对话后暴露一个 bug——话题漂移切出的新会话没有继承 `secretary_prefix.txt`，导致新分支 `has_memory=False`、走裸 CTX 直注、从不注入 LOG/NOTE 记录契约，于是模型不输出记忆标记、画像(personal/human/notes/worklog)全空。实机数据证实：session0「济宁儿童公园」在 turn1「带小孩」换到 s-0806-a8c1 后 system_prompt 从 1157→0、injections 从"系统词/角色设定"变"会话管理契约"，turn2 用户明说"你记一下，我家孩子2024年8月生"却只答"记下了"不输出 ⟦NOTE⟧。修复：`confirm_drift_split()` 搬移 turn 后若主线有快照则二进制原子复制到新会话（字节一致，Windows 文本换行污染也已规避）；仅主线有快照才复制，v104 老会话分支零 churn。CTX 契约(823字)/记录契约(296字)/已有快照字节全未动。端到端探针：新会话快照与主线字节完全一致、has_memory 翻正、LOG/NOTE 契约恢复。产物 `CodexWeb-v107-snapshot-inherit.apk`，验签通过、badging `versionCode=107 versionName=1.0.107`；Lumetro 未改（前端无变化）。已存在的空画像旧分支不自动补种（会 churn 前缀），如需迁移需单独授权。未碰探针 KEY、未跑真 API。

**v106（助手能力迁入纯对话 + 移除助手/轻量模式 + 自定义开放能力开关）**：基于 v104 重构。纯对话(chat)现在同时承载会话自动管理(CTX 话题/漂移/标题)与助手长期记忆(persona/human + LOG/NOTE 工作记录)；新增会话首次发送把助手画像冻结成 per-session 快照(1157 字)，后续轮次字节不变不破坏缓存，老 chat 会话无快照→保持 v104 原前缀零 churn；legacy secretary/lite 会话保留原路径字节不动。移除了助手(secretary)与轻量(lite)模式（老会话以 LEGACY_MODES 兼容读取、字节不变）。**marker 率修复**：wire-marked 保存去掉 `not is_secretary` 排除（诊断出的 marker 率退化机制根源），所有 managed 会话都回放含 marker 的原始输出。自定义(custom)模式新增三项能力开关：会话管理/助手记忆/直连API，吸收被删两模式的能力。三端(后端/前端/Lumetro)同步；回归 py_compile + node --check + Gradle 全过、前缀 dry-run system 块 850 chars 未变、红线探针全过。产物 `CodexWeb-v106-assistant-in-chat.apk`，验签通过、badging `versionCode=106 versionName=1.0.106`；配套 `Lumetro-v97-assistant-in-chat-20261201.apk`。本轮未碰探针 KEY、未跑真 API。

**v104（标题质量闸门 + 同主题稳定 + APK 版本号同步）**：实机会话 `s-261129-1009-25b3` 标题从「token与缓存估算」一路变成「4到8字」——模型讨论提示词本身时把契约原文（`topic 换成四到八字短语`、`boundary/recall/kind 三选一`）复述成 marker topic，`auto_title` 照单全收。修复：① `_safe_topic_title()` 拒绝契约元词/超长/引号残留的 topic，回退到用户消息；② `_stable_title()` 用实体 Jaccard 判定"同主题改写"（实测 `token与缓存估算` vs `token用量估算` J=0.286）时保持原标题不改名，真漂移（`玉米上天` vs `火箭回收` J=0.000）仍跟随——阈值 `CTX_TITLE_STABLE_TH=0.20`，锚点不冻结。③ 构建脚本把 `AndroidManifest` 的 `versionCode/versionName` 随 `src/version` 自动同步，系统设置里不再永远显示 1.0（现为 `1.0.104`）。探针 `_ctx_title_gate_probe.py` 22/22（实现前红：4 个实机坏 topic 会进标题），v97 标题生命周期/P1/P2/v95–v103 全套绿。产物 `CodexWeb-v104-title-gate.apk`，验签 SHA-256 通过，APK badging 实测 `versionCode=104 versionName=1.0.104`。

**v103（修复正文引用 ⟦CTX⟧ 被误吞导致的回答截断）**：V101 实机数据（`FILE_1795948281`，`app_version=100`，实为 v100 包，turn 无 wire 字段）第 8/9/10 轮连续在同一句截断——模型回答用户「提示词是不是有 1K」时复述了「最后一行必须输出 ⟦CTX⟧ 标记行」，`output_tokens=306/283/239` 但落盘正文仅 69/73/108 字。根因：`ctx_parse_marker` 的未闭合 opener 分支用 `rfind(CTX_OPEN)` 无条件从引用处吞到文末，并把引用后的正文误当 topic（污染 `ctx_meta`）。修复：闭合匹配优先用严格 `{...}` 形式（畸形闭合仍走宽松兜底），未闭合分支只在 opener 后紧跟 `{` 才当半截标记丢弃；正文中引用 ⟦CTX⟧ 的字面量原样保留。探针 `_ctx_inline_marker_probe.py` 6/6（含"引用+真标记共存"、"引用后无标记"、畸形降级），现有 P1/P2、v95–v102 全套回归绿。产物 `CodexWeb-v103-inline-marker.apk`，验签 SHA-256 通过。

**v102（wire-marked：历史 assistant 保留标记重放，标记率与缓存兼得）**：用户给了 7 天真 Key，把之前因缺 Key 跳过的探针补跑（`_ctx_boundary_probe` 真切换 2/2、延续误触发 0/2；`_ctx_evolution_probe` 正事内演化误报 0/10、真漂移 2/2；`_ctx_recall_probe` 独立召回仍弱是已知未上线项）。真 API 单变量对照（`_ctx_wire_marker_probe.py`，84 样本/变体）发现 v101 的 wire 重放有副作用：把提醒重复塞进历史 user 后，模型学到"用户一直要标记、助手从不输出"，标记输出率从 pure 的 83/84=98.8% 掉到 76/84=90.5%（缓存升到 ~84%）。按用户选定方向改成 wire-marked：`_run_direct` 在剥离前把原始 assistant 输出（含 ⟦CTX⟧）存进 `ctx["assistant_msg_wire"]`，`save_context` 落盘；`replay_assistant_text()` 在 `build_cacheable_context()` 与 `replay_chars()` 中优先重放原始字节，旧 turn 回退剥离文本。UI 气泡、`ctx_meta`、审查页仍读剥离后的 `assistant_msg`，指令不泄漏；非 managed 模式不存额外字段。真 API 复验（`--only inner --repeats 8`）：标记 **48/48=100%**、缓存 **85.4%**，比 pure 的 ~63% 高 22pp。验证：`_ctx_wire_marked_probe.py` 7 组全过（raw 落盘/UI 剥离/ctx_meta 解析/重放优先 raw/旧记录回退/预算一致），wire 探针 + P1/P2 + v95–v101 全套回归绿。产物 `CodexWeb-v102-wire-marked.apk`，验签 SHA-256 通过。Lumetro v95 包接口未变，继续兼容。

**v101（prompt_sent_wire：把每轮标记提醒留在缓存前缀里）**：回答"DeepSeek 官方前端为何 97% 命中"——官方 5888 hit + 166 miss 是约 6000 token 稳定前缀摊薄单轮新增的结构比值，同价同机制；我们 22 轮 71.0% 的差距有三处，其中唯一可低成本修的是 v88 的 `CTX_TURN_REMINDER`（114 字符）只加在当前发出的 user 消息、却用纯 `prompt_sent` 重放历史，导致每轮请求 N+1 都在上一轮 user 文本末尾分叉，这段永远进不了缓存。修法：`_run_direct` 算好发送字节存 `ctx["prompt_sent_wire"]`，`save_context` 落盘到 turn 文件，`replay_user_text()` 在 `build_cacheable_context()` 与压缩预算处优先读该字段；旧 turn 无字段时回退 `prompt_sent`，`prompt_sent` 本身保持纯文本（UI 气泡、标记剥离、v88 输出率路径全不动）。验证：`build/_ctx_wire_replay_probe.py` 7 组全过（实现前红 1 组精确复现断点，实现后全绿；请求 N 成为请求 N+1 的严格前缀；旧记录回退安全；重放字节跨轮一致）；P1/P2、v95–v100 探针全绿（需 API Key 的边界/演化/召回与 HEAD 遗留 centroid 断言除外）。产物 `CodexWeb-v101-wire-replay.apk`，验签 SHA-256 通过。Lumetro v95 包接口未变，继续兼容。

**v100（end 事件带权威标题，AI 窗顶栏实时更新）**：真机包 FILE_1795943116449 数据分析——3 会话/22 轮导出，缓存命中 71.0%（15744/22171 input token），三会话 `covered=0` 说明短会话没触发压缩；漂移漏斗完整跑通（08:59:36「在轨空间站数量」pending→08:59:46 用户拒绝→主线标题回「没厨房晚餐」；09:01:06「今日天气」pending→09:01:18「金乡天气」在 pending 中被 `pending_hold` 留住→09:01:22 确认切出到 `s-261129-0901-1768`，moved=2、cached_before=896、主线前缀未动），分支标题按 v97 演化到「日期时间查询」。**但用户反馈 AI 窗顶栏标题不实时更新**：根因是后端 `_finish()` 先 `q.put(end)` 再 `auto_title()`，两端收到 end 立刻拉 `/api/sessions` 时标题还没写盘，永远慢一轮。修法：后端把 `auto_title` 提到 end 入队之前并把最终标题写进 end 载荷 `res["title"]`（`save_context` 仍在改标题前跑，turn 文件字节不变）；Web 端 `case "end"` 原有 `loadSessions()` 现在读到新标题。Lumetro v95：`AiConsoleClient` 加标题缓存，`end` 载荷 / meta 轮询 / 会话列表三处写入；`AiChatOverlay.refreshSessionTitle` 每次 render 先同步读缓存（meta-only 改名如 Web 改名、漂移确认、压缩改名也能即时跟上），缓存未命中才异步拉取；漂移确认/拒绝后立即拉 meta，不等 1.5s 轮询。验证：新探针 `build/_ctx_end_title_probe.py` 4 组全过（end 入队时 meta 已新标题、载荷带 title、turn 字节不变、手改标题保护）；P1/P2、v95–v99 全部探针回归绿（`_ctx_boundary_probe`/`_ctx_evolution_probe`/`_ctx_recall_probe` 需真 API Key，非回归）。产物 `CodexWeb-v100-end-title.apk` + `Lumetro-v95-end-title-20261129.apk`，均验签通过，v2/v3 签名一致。Lumetro 新增 end.title 为可选字段，旧版后端也可兼容。

**v99（pending 期间轻量判定：回主线自动撤卡）**：真机反馈 pending 卡悬着时新消息跳过全部判定（07:47:09「卡片误触问题」boundary=true 被吞；更早的「继续刚才话题」因此被误搬进分支）。按用户选定方向修：`apply_topic_lifecycle` 在 pending 存在时不再整块跳过，改跑一次轻量判定——有 marker 的正事轮若 `boundary=false` 或 `recall=true`，或无 marker 轮命中本地回主线正则（`PENDING_REVISIT_RE`，零 token），视为用户已表达"不拆"，自动走 `dismiss_drift_split`（含 v98 标题恢复）；其余情况 `pending_hold`，卡保持不动，不归档不召回不加卡。`save_context` 同步放开：无 marker 轮仅在 pending 时调用钩子跑这次轻量判定。配套：被拒绝的漂移 turn 记入 session 根目录私有 `drift_dismissed.json`（不在 CTX_DIR，不会被 `list_context` 当 turn），标题/锚点/慢漂移派生时跳过它，避免 job 末 `auto_title` 再劫持回漂移 topic；**turn 文件一个字节不动**，保住 P2 缓存红线。验证：`_ctx_pending_light_probe.py` 8 组全过（两种回主线撤卡、boundary=true/chat/无词不撤卡、recall 撤卡、不误搬+前缀不变、手动 dismiss 脱标）；P1/P2、v95–v98 全部探针回归绿。产物 `CodexWeb-v99-pending-revisit.apk`，vs v98 仅 codexd.py + VERSION + 版本号显示 + dex + 签名，v2/v3 签名通过。Lumetro 端接口未变，v94 包继续兼容。

**v98（拒绝漂移恢复标题 + 分支继承全部设置）**：真机包 FILE_1795938608276（3 会话）暴露两点：① 用户拒绝「勾股定理」漂移卡后，主线标题停在「卡片误触问题」（漂移轮 auto_title 劫持 + pending 期间后续轮再改名），用户认为主题没偏移、标题应回退；② 分支会话只继承 mode/think/search，漏了 pinned/group/tools_on（联网粘性）。修复：`set_drift_pending` 在 auto_title 之前快照主线标题（title_before + title_auto_before）到 pending；`dismiss_drift_split` 拒绝时若标题仍 auto 管理则恢复到快照（不要求当前标题=漂移 topic，因真机中间轮会改名；手改标题 title_auto=False 一律保护）。`confirm_drift_split` 改为从主线 meta 复制全部设置字段（pinned/group/mode/think/search/tools_on），仅 title/title_auto 替换为分支命名。均只动 meta.json，缓存前缀与 turn 字节不变。验证：`_ctx_dismiss_settings_probe.py`（dismiss 恢复、中间轮改名后仍恢复、手改保护、全设置继承、None 默认语义）全过；P1/P2、v95 kind、v96 锚点/e2e、v97 标题探针全过。产物 `CodexWeb-v98-dismiss-restore.apk`，v2/v3 签名通过，vs v97 仅 codexd.py + VERSION + index.html 版本号 + dex + 签名。Lumetro 端接口未变，v94 包继续兼容。

**v97（标题生命周期：主线切出后恢复 + 分支首注脱标）**：用户反馈 v96 切窗口成功但两个标题不对——① 主线切出「玉米上天」后标题停在被切走的 topic 上，应恢复成漂移前话题；② 分支标题写死「（分支）玉米上天」永不更新，应首次注明、后续当新主线演化。两处都在 `confirm_drift_split`：分支 `title_auto` 由 False→True（首轮保留「（分支）」标记，之后正常 auto_title 用最新正事 topic 改名，标记自然脱落，完全等同新主线）；移走 doomed turn 后对主线重跑 `auto_title(sid)`，从剩余正事 topic 恢复标题（meta.json-only，不碰缓存前缀，用户手改标题由护栏保护）。验证：新探针 `_ctx_title_lifecycle_probe.py`（主线「玉米上天」→恢复「大模型基本原理」、分支「（分支）玉米上天」→推进后「火箭回收」脱标、前缀不变）全过；P1/P2、v95 kind、v96 锚点/端到端探针全过。产物 `CodexWeb-v97-title-lifecycle.apk`，v2/v3 签名通过，vs v96 仅 codexd.py + VERSION + index.html 版本号 + dex + 签名。Lumetro 端接口未变，v94 包继续兼容。

**v96（修复锚点永不成型，真漂移可切会话+净化主线）**：v95 真机包 FILE_1795933113807（11 轮）暴露：标题已从"你好"变成"玉米上天"，但从"大模型基本原理"切入"玉米上天"时**没弹卡、没切新会话、没净化旧会话**。根因不是 kind 失效，而是 v93 锚点成型要求"连续 F=2 个 boundary=false 正事轮"——真机正事轮稀疏（11 轮只有 4 个 marker）且全是 boundary=true 切换轮，锚点永远 `None`，所有真漂移被 `WARMUP` 吞掉（探针 `_ctx_anchor_stuck_probe.py` 完美复现）。修复：`maybe_form_anchor` 加**第二条成型路径** `settled_task`——一个非寒暄的正事 topic 若已立住 ≥`CTX_DRIFT_MIN_TURNS` 轮（且不是当前判定轮），可直接用其实体集补设锚点。双护栏保住 v93 防误报：① 寒暄/笑话 topic 黑名单（打招呼/寒暄/闲聊/你好/问候/笑话）不能当种子；② 必须立住 ≥3 轮（4c 冷开"寒暄→快速排序"在判定轮无历史种子，仍 WARMUP）。实测 t8「玉米上天」现在 `drift_pending`，确认后切走 t8/t9/t10 到「（分支）玉米上天」、旧会话删漂移尾部、摘要/覆盖点不变（缓存前缀安全）。验证：`_ctx_anchor_stuck_probe.py` + `_ctx_split_e2e_probe.py` 全过，P1/P2（含 4c/4d/缓存红线）、v95 kind probe 全过。产物 `CodexWeb-v96-anchor-settled.apk`，v2/v3 签名通过，vs v95 仅 codexd.py + VERSION + index.html 版本号 + dex + 签名。Lumetro 端接口未变，v94 包继续兼容。

**v95（主题定性：闲聊不污染主线 + 标题更新）**：真机包 FILE_1795925287407 暴露 10 轮一次漂移卡没弹、标题钉死在"你好"——根因是 marker 只有 topic/boundary/recall，寒暄和正事在话题管理里平权，且稀疏 marker 让"连续 F 轮 false"锚点永远凑不齐。按用户拍板给 marker 加 `kind:task|chat`（一次性前缀变更，之后逐轮稳定）：
- **契约**：`CTX_CONTRACT` / `CTX_TURN_REMINDER` 加 `kind` 字段（正事=task；寒暄/笑话/闲扯/情绪附和=chat）；`_ctx_body_to_meta` 解析 kind，缺失/非法一律按 task 兜底——旧会话和历史 turn 完全兼容。
- **三处消费**：① `auto_title` / `retitle_on_compact` 用最新正事 topic 命名，跳过尾部闲聊；② `maybe_form_anchor`、`_slow_drift_detected`、`known_topics_block` 只认 task 轮，闲聊话题不进锚点/历史话题清单（仍是 `turns[:covered]` 纯函数，前缀不 churn）；③ `apply_topic_lifecycle` 里 chat 轮的 boundary/recall/slow-drift 全短路——笑话不再误弹卡，正事真漂移照常弹。
- **验证**：`build/_ctx_kind_probe.py` 用真机 10 轮序列回放，6 组断言全过（正文不含笑话、标题取正事、整段零误卡、known_topics 纯正事、正事漂移仍 pending、笑话 boundary=true 被短路）；P1/P2 回归全过。产物 `CodexWeb-v95-topic-kind.apk`，v2/v3 签名通过，vs v94 仅 codexd.py + VERSION + index.html 版本号 + dex + 签名。
- **代价**：kind 字段改变 `CTX_CONTRACT` 冻结前缀 → 升级后首个请求缓存全未命中一次，之后稳定。marker 稀疏（真机 4/10）不影响定性：有 marker 的闲聊轮被正确排除，无 marker 的轮按 task 保守处理。

**v94（确认漂移移出后跳转新会话）**：真机诊断包（FILE_1795923428375）验证 v93 漏斗全链跑通（锚点 formed_at=3、真漂移 J=0→pending→确认→SPLIT moved=2，缓存前缀不变）。按用户要求，确认「移出到独立会话」后直接跳到新会话：
- CodexWeb 前端 `maybeDriftConfirm().decide(true)`：confirm 返回 `new_session` 后 `openSession(ns)`；Lumetro `AiConsoleClient.decideDriftSplit()` 接住返回值并 `switchSession(ns)`。旧会话只删漂移尾部、前缀冻结，不回切/不 re-anchor/recall（后端未改）。
- 产物 `CodexWeb-v94-drift-jump.apk`、`Lumetro-drift-jump-20261129.apk`。`_ctx_p2_test.py` 全过、JS 语法检查通过、v2/v3 签名通过。
- 注：marker 在回答后生成 + pending 门控跳过后续轮判定，"漂移检测滞后一轮"属机制固有；pending 期间用户回主线的轮次在确认时会被 `turns[start:]` 一并搬走（真机日志已复现），是否修正待定。

**v93（锚点成型 + 演化细判，修正 v92 起盘保护）**：补测发现 v92 的两个漏洞并修正——
- **问题 1（marker 脉冲）**：真实 API 三组演化序列（寒暄→正事/换算法/任务扩展/真漂移后追踪，共 20 轮×2）证明 `boundary` 是**切换轮的瞬时脉冲**，真漂移后下一轮立刻回 false（4/4）。所以任何"连续 true>N 轮"的容忍窗口都会 100% 漏掉真漂移——该方案作废。
- **问题 2（起盘误报）**：寒暄→正事那轮 marker 报 true 2/2（契约把"无关新话题"定义为 true，寒暄与正事确实无关）；v92 固定 `turn<3` 保护只挡前 2 轮，寒暄≥3 轮时第 3 轮转正事会被误判漂移。
- **修正 1 · 锚点成型替代固定轮数**：连续 `CTX_ANCHOR_FORM_F=2` 轮 `boundary=false` 时用这两轮 marker topic 的 `_entity_set` **交集**锁定锚点（real data：快排复杂度 + 快排最坏情况 → {快,排}），写 `ctx_anchor.json`（入 `NON_TURN_FILES`），锁定后不滚动。锚点未成型时所有 boundary=true 走 `warming_up` 不弹卡——寒暄转正事不再误报。
- **修正 2 · 演化细判**：锚点成型后，boundary=true 先算本轮 topic 实体集 vs 锚点的 Jaccard；`>=CTX_EVOLVE_SIM_TH(0.05)` 判 `evolving` 不弹卡（接受"实体重合但 topic 不符"的漏判，避免重新引入词面误伤）；真漂移 J=0.00 照常进 pending。细判与低频兜底共用 `_entity_set`/`_jaccard_sets` 同一套实体集。
- **验证**：真实 marker 序列回放——evolution 场景 step3 寒暄转正事 warming_up、step5 锚点成型、step9 真漂移 J=0→drift_pending；drift_followup 场景漂移后延续 0 误报；mid_break 全程无卡。`_ctx_p2_test.py` 新增 4c/4d 覆盖成型与不滚动，P1/P2/压缩/缓存/导出五套回归全过。产物 `CodexWeb-v93-anchor-funnel.apk`（Lumetro 端接口未变、无需重出包，v92 包继续兼容）。
- 探针：`build/_ctx_evolution_probe.py`（3 场景，key 仅环境变量），结果在 `build/` 未入库。

**v92（话题漂移漏斗，替代 v90 的自动归档；起盘保护已被 v93 修正）**：方案收敛为「主线只装原始主题；漂移经用户确认后移出成独立会话、不回切；压缩保功能、缓存保成本，两者都不服务回切」。`apply_topic_lifecycle` 从 AND 门自动归档改写为三级漏斗：

- **粗判（主判据）= marker 的 `boundary`**：真实 API 复测（deepseek-flash，6 探针×2）输出率 12/12=100%、换话题 boundary 2/2、延续追问 0/2——语义判据比词面可靠一个量级，零新增 token。
- **细判 = 词面 overlap 仅作证据**：不再硬 veto。实测 AND 门既误伤了真换话题（词面撞词 overlap=0.163 被 veto）、又漏判延续追问（overlap=0.022 却正确 boundary=false）——词面只作为确认卡上的参考百分比展示。
- **用户拍板 = pending 卡**：boundary=true 且非起盘期（前 3 轮保护）写 `ctx_drift_pending.json`，两端 UI 弹「话题已切换/缓慢偏移，是否移出到独立会话」；确认前主线一字不改。`CODEXWEB_P2=0` 退回纯观察。
- **低频兜底**：每 8 轮比对最近 4 轮 marker topic 与起盘锚点的稀疏实体集（单字+整词，不用 bigram——实测 bigram 质心三种度量全败），防"温水煮青蛙"式带偏；误报只多问一次。
- **确认后执行**：`confirm_drift_split()` 断言移出段全部在压缩 `covered` 之外（否则 409 拒绝），`backup_session` → `create_session` → 尾部连续段**逐字节复制**到新会话并从主线删除；摘要块与 known_topics 块从 `turns[:covered]` 派生、字节不变，主线下一次请求回到历史前缀必然命中缓存。`ctx_drift_measure.json` 在下一轮记录真实 `cached` 前后值——hit_tokens 是唯一成本判据，不猜 TTL。
- 路由：`/api/topic/drift`（查 pending）、`/api/topic/drift/confirm`、`/api/topic/drift/dismiss`。新增状态文件已加入 `NON_TURN_FILES`，不会被 `list_context` 误读成 turn。精简导出带 `drift_pending`/`drift_measure` 字段。
- 测试：`build/_ctx_p2_test.py`（已重写为漏斗语义，含 covered 红线拒绝分支）+ P1/P2/压缩/缓存/导出回归全过。产物 `CodexWeb-v92-drift-funnel.apk`、`Lumetro-drift-funnel-20261129.apk`。v90 设计（自动归档）已被本版替代。

**v91（导出分享修复）**：修复"一键导出实机数据"提示"已调起系统分享"却无反应的问题——
- **根因**：旧版把 159KB JSON 塞进 `Intent.EXTRA_TEXT` 走 Binder，部分系统分享目标静默失败；前端 JS bridge 一返回就报成功，是假成功。
- **原生**：新增 `ExportFileProvider`（纯 framework ContentProvider，零依赖），把导出写入 `filesDir/exports/diag-*.json`，用 `FLAG_GRANT_READ_URI_PERMISSION` + `content://` URI 分享文件，不再塞 Binder；`shareText`/`shareBundle` 通过 `window.__cxShareResult(ok,msg)` **回传真实结果**，失败自动降级为复制到剪贴板。
- **精简导出**：设置页新增「一键导出实机数据（精简 · 推荐）」按钮（`/api/export?lite=1`，约 10-25KB）——保留 caps、每会话的压缩锚点 `covered`、话题卡归档数、CTX P2 状态、缓存命中用量与最近一轮；丢弃配置/记忆/提示词全文与事件。完整版按钮保留。这样日常诊断包能可靠分享，也直接回答"到底压缩没有"的问题。
- 测试：`python build/_export_test.py`（含 lite 体积/屏蔽/ctx 字段断言）+ P1/P2/缓存/压缩回归全过。产物 `build/dist/CodexWeb-v91-export-share.apk`。

**v90（P2 上线，按 A+B 方案）**：不再死磕 recall f1 门槛，改用"降低误判代价"绕开——
- **P2a boundary 自动归档**：`boundary_effective=true`（标记 + Jaccard AND 门双确认）且非会话首轮时，封口 active 话题卡、写摘要、`backup_session(sid,"boundary")` 备份、建新 active 卡。**只动独立的 topic_cards 索引，不改轮次字节、不推进 covered**（缓存前缀 append-only 不变，重锚仍由压缩链路自然触发）。开关 `CODEXWEB_P2=0` 可退回纯观察。
- **P2b 建议式召回**：`recall=true` 时**绝不自动重锚**，只在当前轮 `ctx_meta` 写 `recall_suggestion={topic,card_id}`，经 `/api/topic/suggestion` 下发；两端 UI 显示"是否恢复旧话题 X"提示，用户点"恢复"才调 `/api/topic/restore` 排队一次性注入（`/api/topic/restore/dismiss` 忽略并记住，不再重复提示）。误判代价从"污染上下文"降为"一句提示"，无需 f1≥0.80。
- 修复 P2 状态文件（`topic_cards.json`/`ctx_restore.json`/`ctx_dismissed.json`）被 `list_context` 误读成 turn 的 bug——该 bug 会让 AND 门 prev 取到状态文件、overlap 归零。
- 专项测试 `python build/_ctx_p2_test.py`（8 组：真归档/首轮例外/AND veto/建议只写不恢复/确认恢复排队消费/dismiss 记忆/不改锚点/开关）。

**离线回测脚本**（v90 起 P2 已按 A+B 上线，此脚本保留作观察/审计用途，不再是放行门槛；f1 门槛因 recall 改为建议式而自然消解）：

```bash
# 1) 直接读 App 导出的诊断包（推荐）：log_tail + turns[].user_input 自动填标注模板
python build/_recall_backtest.py --bundle <诊断分享.txt> --out-dir build/backtest

#    （也可读裸日志）python build/_recall_backtest.py --log <codexweb.log> --out-dir build/backtest

# 2) 人工在 build/backtest/annotations.json 给每个 HIT 轮次标 ground_truth (true/false)

# 3) 计算 precision/recall/f1，默认门槛 f1 >= 0.80
python build/_recall_backtest.py --bundle <诊断分享.txt> --annotations build/backtest/annotations.json

# 自测（合成日志，零依赖）
python build/_recall_backtest.py --self-test
```

- **达标（f1 ≥ 0.80）**：P2 按①+②组合上线自动召回（回到旧话题 → 重注入 1~2 张归档话题卡）。
- **不达标**：P2 的召回先以"建议而非自动执行"形态存在（提示用户"这轮像是在回到旧话题 X，是否恢复？"），等 in-body 标记信号质量改善后再升级为自动。

标记解析回归：`python build/_topic_marker_test.py`（含方案①清单字节稳定性、②触发词门控、③ AND 门、④ user 末尾 reminder 不破坏缓存前缀、[17] v89 单闭合符/截断/畸形 JSON 容错测试）。

---

## 安全说明

- API Key 只在本地配置，不回显、不写日志；上下文审查记录会自动屏蔽疑似密钥。
- 载荷 asset 以 STORED 方式打包，保证设备端按字节原样拷贝。
- 本机控制严格走“用户自制模块 + AI 编排”的白名单动作，模型不会获得任意 shell 控机能力。

---

## 许可

见仓库 LICENSE（如未提供，默认仅供个人学习与自用）。
