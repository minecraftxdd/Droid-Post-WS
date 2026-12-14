# Droid-Post 开发 Agent 指南

> 本文件是给 AI / 开发 Agent 的项目内规则。开始任何代码、配置或文档修改前，先完整阅读本文件；
> 与 README 描述冲突时，以实际代码和本文件为准，并同步修正 README。

## 0. 工作方式（必须遵守）

- **每次完成一个可交付改动，先在本地 `git commit`，不要 `git push`。** 推送由用户执行。
- 一次提交只做一件事；不要把无关改动混进同一个 commit。
- 提交信息使用：`type(scope): 中文摘要`，正文用 bullet 说明「根因 / 改动 / 验证」。
  - 常用 type：`fix`、`feat`、`docs`、`refactor`、`chore`。
  - 示例：`fix(bridge): 按 ws-proxy 用回执 to 配对，修复 HTTP 下发一直超时`。
- 修改前先读相关代码和 README，不要凭猜测改协议、端口或字段名。
- 不要删除、回滚或覆盖用户未提交的改动；禁止 `git reset --hard`、`git checkout -- .` 等破坏性操作。
- 不提交密钥、jks / keystore、本地路径、构建产物、日志和崩溃文本。

## 1. 项目边界

- 这是一个 Android App：前台服务内运行 Ktor（HTTP 与 WebSocket 同端口），并内嵌单文件 Web 管理页。
- 定位是**现场联调工具**，不是生产服务端：记录存内存，模板与 token 用 SharedPreferences。
- **离线/热点可用是硬要求**：不引 CDN、不外链字体 / JS / CSS / 图标；所有资源随 APK 内嵌。
- 不擅自引入 Compose、Room、KSP、Gson、前端构建链；当前 UI 是原生 Activity + `assets/web/index.html` 单文件。
- 主要文件：
  - `app/src/main/java/com/yisike/droidpost/server/DeviceServer.kt`：前台服务、端口探测、全部 HTTP / WS 路由。
  - `core/DeviceRegistry.kt`：WS 连接表、HTTP→WS 桥接、监听任务、心跳清扫。
  - `core/DeviceStore.kt`：模板 / token 持久化、记录内存队列。
  - `core/Events.kt`：管理页实时事件广播 + 最近 200 条日志环形缓冲。
  - `core/Protocol.kt`：上报端点表、错误码、默认模板、签名算法。
  - `app/src/main/assets/web/index.html`：桌面 + 手机管理页（单文件，零外部依赖）。

## 2. 页面 UI：必须遵循腾讯 WeUI

设计基准：**<https://github.com/Tencent/weui>**（微信官方设计库，MIT）。

- 手机端（`max-width: 880px`）严格按 WeUI 规范：底部 tab、cells / card、按钮、开关、半屏弹层、toast、分组标题与提示。
- 桌面端（`> 880px`）保留左侧栏仪表盘，但颜色、圆角、间距、状态色继续复用同一套 WeUI token，不要另起设计系统。
- **离线实现方式**：把 WeUI 官方 token 与组件规范内联到 `index.html`；禁止引入 CDN 或外部字体。不要因为“用 WeUI”而破坏热点离线可用。
- 复用现有类：`.m-card`、`.m-row`、`.m-rec`、`.m-group-t`、`.m-hint`、`.m-tabbar`、`.btn`、`.modal`、`.toast` 等。
- 同时维护深浅两套主题（`--weui-BG-*` / `--weui-FG-*` / `--weui-BRAND` 等映射），默认深色。
- 新增 UI 必须同时检查：
  - 手机宽度约 360px；
  - 桌面宽度约 1200px；
  - 深色与浅色主题；
  - 控制台无报错、无横向溢出。
- 桌面端与手机端是两套渲染路径（如 `renderConsole()` 与 `renderMobileConsole()`）。改控制台、指令、记录等页面时，两套路径都要处理，公共状态/函数尽量复用。

## 3. 版本号：按提交自动递增

版本号**不再手工修改**，由 `app/build.gradle.kts` 在构建时自动派生：

- `versionCode = git rev-list --count HEAD`
- `versionName = "$baseVersion.$gitCommitCount-dev"`
- 当前 `baseVersion = "0.1"`；发大版本时只改 `baseVersion`。
- 每产生一次提交，下一次构建的 `versionCode` / `versionName` 自动 +1。
- 关于页显示的版本来自 `PackageManager` 的 `versionName`，经 `/health` 的 `version` 字段返回。
- CI 必须使用 `actions/checkout` 的 `fetch-depth: 0`，否则浅克隆提交数恒为 1。
- `tools/preview/serve.mjs` 的 mock 版本同样按 `baseVersion + git 提交数` 计算。
- `index.html` 的 `APP_VERSION_FALLBACK` 仅用于直接 `file://` 打开等拿不到 `/health` 的场景，不参与真机版本。
- **禁止**在 `defaultConfig` 里重新写死 `versionCode` / `versionName`。

## 4. WS / HTTP 协议不能改坏

HTTP 与 WS 共用同一端口；设备通过 `WS /ws` 接入。

- `declare`：以 `sn` 注册设备，返回 `declare_ack`。
- `ping`：刷新心跳，返回 `pong`；90 秒无心跳清理连接。
- HTTP → WS 下发：`POST /api/send/{sn}`，服务端下发：

  ```json
  { "cmd": "to_device", "from": "<随机消息ID>", "extra": "", "to": "<sn>", "data": { ... } }
  ```

- 回执配对**以 gitee `ws-proxy` 为准**：服务端把消息 ID 放在 `from`，设备回执把同一个 ID 放在 **`to`**；服务端用 `to` 匹配挂起请求。
  - 兼容旧模拟端：`from` / `data.to` / `data.from`。
  - 回执命中后立即完成 HTTP 响应并消费该帧，不再进入监听任务自动回复。
- 消息 ID 必须随机（`Message` + 12 位十六进制），**不能用递增序号**：设备可能按消息 ID 去重，重启后会丢消息。
- 一次下发只向设备发一帧；等待回执期间禁止监听任务自动回复，避免设备收到多余指令。
- 同一设备允许多个并发挂起请求，必须按 SN 列表保存，不能用单槽覆盖。
- 端口候选固定为 **8080 → 8081 → 8082 → 8888**，按序探测，不使用随机端口。换端口后必须提示设备修改上报地址。
- 设备上报的响应模板（`Result` / `Msg` / `Content`）可现场配置，业务代码不要硬编码响应分支。
- 记录按类型存内存，每类上限 1000 条；管理页日志环形缓冲 200 条。杀进程即丢记录，不要假装持久化。
- 签名算法：`sha1(sort(iot_sn, token, iot_timestamp, iot_nonce) 拼接)`；未配置 token 的 SN 默认放行，便于联调。

## 5. Android 兼容

- 固定组合：`compileSdk 35` / `minSdk 26` / `targetSdk 30`，Gradle 8.7 / AGP 8.6.1 / Kotlin 2.1.0 / JDK 17。
- `targetSdk` 压到 30 是为了避开 Android 12+ 前台服务启动限制、13 通知权限、14 FGS 类型强校验；不要随意提高。
- 清单不声明 `foregroundServiceType`；`startForeground` 使用两参数版本；通知渠道创建带版本保护。
- 前台服务、WifiLock、Ktor 启动链路分别兜异常，避免单点失败杀进程。
- 未捕获异常写入 `filesDir/crash.txt`；排障入口：启动页、我的 → 本机信息、`GET /api/crashlog`。
- 修改 Web 资源后，真机需重新安装 APK 或刷新页面；WebView 可能缓存旧 assets。

## 6. 构建与验证

- 本机不一定具备完整 Android 工具链；优先用现有 Gradle / JDK 17 验证，最终以 GitHub Actions 构建为准。
- UI 本地预览：

  ```bash
  node tools/preview/serve.mjs
  # 预览台 http://localhost:8787/
  # 真实页面 http://localhost:8787/app/
  ```

- 验收台：`tools/acceptance/`（Python 标准库代理 + 测试页），覆盖 15 个上报端点、模板热改、WS 桥接、监听任务、心跳清扫。
- Kotlin 改动至少执行 `git diff --check`；能构建就执行 `gradle :app:assembleDebug`。
- Web 改动必须实际打开页面验证：筛选 / 分页 / 弹层 / 滚动 / 深色浅色 / 手机与桌面宽度。
- 协议改动必须同时验证：设备在线、下发成功、回执按 `to` 配对、超时返回 -3、断连返回 -2、控制台无重复响应。

## 7. 编码约定

- Kotlin 使用 4 空格缩进；注释用中文，解释“为什么”，不要复述代码。
- Web 保持单文件、原生 JS、无构建步骤；不要把 `index.html` 拆成需要打包的模块。
- JSON 统一使用 Android 内置 `org.json`，不要引入 Gson / Moshi。
- 协程作用域跟随服务生命周期；`onDestroy` 中停止服务、取消 scope、释放 WifiLock。
- 修改接口、协议、端口、版本策略或 UI 规范时，同步更新 `README.md` 与本文件。
- 日志与错误信息对现场排障友好：保留 `dir=bridge` 的 `send / reply / reply-sn / duplicate / unknown-id / timeout`。

## 8. 常见坑

- Ktor CIO bind 失败可能导致二次异常：端口必须先探测再创建引擎，全部失败要明确落状态，不能假装已监听。
- 同一 SN 重连时，旧连接关闭不能删掉新连接（`unregister` 要比较 session 实例）。
- 回执 `from` 往往是设备 SN，不是消息 ID；优先看 `to`，不要退回按 `from` 硬配。
- JSON 的 `"null"` 字符串、`JSONObject.NULL` 与空字符串要区分；解析前先 trim / 判空。
- URL 里的 `sn` / `taskId` 要做 `encodeURIComponent`，Ktor 侧用 `call.parameters` 取。
- 控制台筛选、自动滚动等状态跨页面重渲染时要保留；筛选计数用「当前 / 总数」。
- 设备主动上报可能触发监听任务；有挂起回执时优先配对，避免自动回复被设备当成新指令。

## 9. 提交前检查清单

- [ ] 只改了本次任务相关文件。
- [ ] Kotlin / JS 无明显语法错误，`git diff --check` 通过。
- [ ] UI 已在 360px 手机宽度与 1200px 桌面宽度、深色与浅色下验证。
- [ ] 协议 / 端口 / 版本 / UI 规范变化已同步 README。
- [ ] 没有提交密钥、jks、构建产物、日志、本地路径。
- [ ] 已在本地 `git commit`，提交信息符合 `type(scope): 中文摘要`，未执行 `git push`。
