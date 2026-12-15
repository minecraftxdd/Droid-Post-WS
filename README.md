# Droid-Post · 设备 Http 服务端（Android 端）

把一台 Android 设备变成局域网内的 **HTTP + WebSocket 服务端**，用于人脸识别、门禁、访客终端的现场联调：接收设备上报、按可配置模板回复、通过网页查看记录与日志、向设备下发指令并等待回执。

原型是 PC 上的 `http-web`（Node + Express + Socket.IO）。本项目把同样的能力搬进 Android App —— 一台手机或安卓板子即可在现场开热点完成调试，不依赖 PC，也不依赖外网。

**项目地址**：<https://github.com/minecraftxdd/Droid-Post-WS>（源码、README、云打包产物）

**开发约定**：Agent / 开发规则见 [AGENTS.md](AGENTS.md) 与 [docs/agent/AGENTS.md](docs/agent/AGENTS.md)。

---

## 一、用途

| 场景 | 怎么用 |
| --- | --- |
| 设备出厂 / 现场调试 | 把设备的服务器地址指向手机 IP，验证上报字段、回调格式、响应分支 |
| 无 PC 环境 | 手机开热点，设备直连 `http://<手机IP>:<服务端端口>`（默认 8080，见 2.8） |
| 模拟服务端响应 | 每个上报端点可现场改 `Result / Msg / Content`，验证固件对放行、拒绝等分支的处理 |
| 指令下行联调 | `POST /api/send/{sn}` 经 WebSocket 推给设备，同步等待回执 |
| 接口验收与排障 | Web 管理页实时查看上报记录、请求 / 响应日志、在线设备 |
| 签名校验验证 | 给指定 SN 配 token，强制校验 `iot_signature` |

**当前定位是开发 / 联调工具，不是生产服务端**：记录存内存、使用 debug 签名、尚无正式发布包。

---

## 二、已实现功能

### 2.1 内嵌 Web 管理界面

浏览器打开 `http://<手机IP>:<服务端端口>/` 即进入管理页（默认 8080；端口冲突时自动退让，见 2.8）。单文件内嵌在 APK 的 assets 中，**零外部依赖、断网可用**。App 启动后也会直接内嵌同一页面（WebView）。

| 模块 | 内容 |
| --- | --- |
| 服务概览 | 服务地址、在线设备、记录总数、实时订阅数、在线设备列表、指令下发（在线设备下拉 / 手动 SN / 指令模板） |
| 15 个记录页 | 实时列表、详情（payload 结构化展示、换行正常渲染）、单条删除、整类清空 |
| 响应模板 | 下放到每个记录页底部，只编辑本端点，支持保存 / 恢复默认 |
| 控制台 | 我的 → 实时控制台，实时请求 / 响应日志流，服务端缓存最近 200 条 |
| 设备与指令 | 设备 token 配置、监听任务管理 |
| 实时通道 | `WS /events` 广播，断线 3 秒重连；WS 不可用时 6 秒轮询兜底 |
| 移动端适配 | 手机端按 [WeUI](https://github.com/Tencent/weui) 设计语言适配（详见 2.9）：底部三 tab（HTTP / WebSocket / 我的）的小程序式布局，HTTP 页一行一个上报端点并实时显示条数，点进查看记录与模板；桌面宽屏仍保留左侧栏；深浅主题均取 WeUI 官方配色 |
| App 启动页 | 与管理页同款深色配色：logo、运行状态、HTTP 地址；服务起来后淡出并显示内嵌管理页 |
| 本机信息 | 我的 → 本机信息：运行状态、HTTP / WS 地址、在线设备 / 记录 / 订阅、管理接口、崩溃日志（原 App 首页内容迁到这里） |
| 关于 | 我的 → 关于（桌面端为「系统 → 关于」）：项目简介、**版本号**、运行参数与 **GitHub 项目地址**，点击在系统浏览器打开 |

### 2.2 设备上报端点（HTTP）

15 个端点统一走「可选签名校验 → 记录 → 按模板回复」。默认响应为 `{"Result":0,"Msg":"ok","Content":{}}`；在线比对、自定义编号、在线验证、二维码在线、密码验证 5 个端点默认带 `Content.allow=true`，访客入口默认带 `Content.url`。

| 记录类型 | 上报端点 | 页面名称 |
| --- | --- | --- |
| `face` | `POST /api/v1/record/face` | 识别记录 |
| `stranger` | `POST /api/v1/stranger` | 陌生人 |
| `visit` | `POST /api/v1/recordvisit` | 人证记录 |
| `recognition` | `POST /api/v1/recognition` | 在线比对 |
| `verify` | `POST /api/v1/verify_user` | 在线验证 |
| `enroll` | `POST /api/v1/updateEnrollResult` | 录入结果 |
| `addFace` | `POST /api/v1/addFace` | 自定义编号 |
| `qrcode` | `POST /api/v1/qrcode_recognition` | 二维码在线 |
| `clientRecord` | `POST /client_write_record` | 二维码离线 |
| `doorbell` | `POST /api/v1/doorbell_press` | 门铃触发 |
| `userUpdate` | `POST /api/v1/user/inf_photo` | 用户信息 |
| `uploadFace` | `POST /api/v1/uploadFaceInfo` | 人员同步 |
| `location` | `POST /api/v1/location` | 位置上报 |
| `passwordVerify` | `POST /api/v1/verify_password` | 密码验证 |
| `webQrcode` | `POST /web_qrcode_url` | 访客入口 |

模板通过 `POST /api/templates` 修改后立即生效，并持久化在 SharedPreferences 中；重启 App 不丢失。

### 2.3 设备接入协议（`WS /ws`）

| 指令 | 行为 |
| --- | --- |
| `declare` | 以 `sn` 注册设备，返回 `declare_ack` |
| `ping` | 刷新心跳，返回 `pong` |
| 任意携带回执消息 ID 的帧 | **主关联**：按回执的 `to`（= 下发帧的 `from` 随机消息 ID）精确唤醒挂起的 HTTP 桥接请求，设备返回的整帧 JSON 回显到网页；命中即消费该帧。兼容旧模拟端把 ID 放在 `from` / `data.to` / `data.from` |
| `response` | 老协议：未命中主关联时再按 `from` / `to` 兜底，取 `data` 子对象作为回执（兼容模拟设备） |
| 其他 | 未携带消息 ID 时按设备 SN + cmd 精确后缀兜底关联；仍不命中且**该设备无挂起请求**时，才命中监听任务（`data.cmd`）按模板自动回复 |

断连自动清理连接表；90 秒无心跳主动清除。

### 2.4 HTTP → WS 桥接

`POST /api/send/{sn}` 把 JSON 指令下发给已连接设备并挂起等待回执：设备未连接返回 `-2`，30 秒无回执返回 `-3`，正常回执包装为 `{"code":0,"msg":"ok","data":{...}}`。

关联键为下发帧里的 `from`：**后台自动生成的随机消息 ID**（`Message` + 12 位随机十六进制串，如 `Message3f9a2b1c8d07`），每次下发都不同，**不能用递增序号**（重启后重复会被设备按消息 ID 去重而丢弃）。服务端按协议下发：

```json
{
  "cmd": "to_device",
  "from": "Message3f9a2b1c8d07",
  "extra": "",
  "to": "<设备编号>",
  "data": { "cmd": "setDoor", "user_id": "xxxx", "value": "on" }
}
```

其中 `data` 就是网页「指令 JSON」输入框的内容，**服务端原样转发、不补任何业务字段**；字段名和取值要按固件要求填（例如 `value` 不要写成 `velue`）。网页桌面端 placeholder 与手机端默认值已给出上述示例。也兼容 ws-proxy 的 `{"cmd":"setDoor","data":{...}}` 写法——服务端会摊平成 `data: {"cmd":"setDoor", ...}` 后再下发。

设备收到后把这个消息 ID **放进回执的 `to` 原样带回**（与 ws-proxy 的 `pendingMessages.has(message.to)` 一致），例如发送 `{"cmd":"setDoor",...}` 后回 `{"cmd":"setDoorRet","to":"Message3f9a2b1c8d07",...}`。服务端按 `to` 精确配对挂起的 HTTP 请求并**立即完成响应**，把设备返回的完整 JSON 放在响应的 `data` 中，网页直接展示；**不要求回执的 cmd 是 `response`**，任意携带正确消息 ID 的帧都是回执。

关键约束（避免重复下发 / 重复响应）：

- 整个链路只在下发时向设备发**一帧**；回执帧命中后立即被消费，不再进入 cmd 分发或监听任务自动回复。设备重复回执同一消息 ID 时也会被吞掉，不会触发第二次自动回复。
- 等待回执期间，禁止监听任务向该设备自动回复，否则设备会把 reply 当成新指令。
- 同一设备的挂起请求各自独立保存（按 SN 的列表），不再单槽覆盖导致并发下发时旧请求必然超时。
- 回执 ID 兼容顶层 `to`（主协议）与旧模拟端的 `from`，以及 `data.to` / `data.from`（对象或字符串化 JSON）。

若固件未回传消息 ID（或改写了它），退化为按设备 SN 与「下发 cmd + `Ret`/`Ack`/`Result`/`Response`/`Rsp`」精确后缀兜底关联，仍不会走到 30 秒超时。桥接全过程（`send` / `reply` / `reply-sn` / `duplicate` / `unknown-id` / `timeout`）以 `dir=bridge` 写入控制台日志并缓存最近 200 条，真机上可直接看出设备回传的消息 ID 是否配对成功。

网页 / 手机端「指令下发」还提供：

- 设备 SN 可从在线设备下拉选择，也可手动输入；在线列表每 5 秒随 `/health` 自动刷新。
- 内置模板：设置可通行人员类型（`setPassType`）、控制设备开门/关门（`setDoor`）、设备音量（`setVolume`）；选择后自动填入 JSON 并显示参数说明。
- 「存为模板」可把当前 JSON 保存为自定义模板，保存在浏览器 `localStorage`，支持覆盖同名模板与删除。

### 2.5 管理接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/` | Web 管理页 |
| GET | `/health` | 健康检查，返回 ok / **version**（versionName，关于页展示）/ ip / port（**实际端口**）/ requestedPort / portFallback / online / devices / pending / records / subscribers |
| GET | `/api/logs` | 最近 200 条请求日志 |
| GET | `/api/crashlog` | 最近一次未捕获崩溃的完整堆栈（无 adb 时排障用，`hasCrash` / `stack`） |
| GET / POST | `/api/templates` | 查询 / 修改响应模板（`body` 留空恢复默认） |
| GET / POST | `/api/devices` | 查询 / 配置设备 token |
| DELETE | `/api/devices/{sn}` | 清除指定设备的 token |
| GET | `/api/records/counts` | 各类记录条数（一次拉全，仅数字，不返回记录内容） |
| GET | `/api/records/{type}` | 按类型查询记录（字符串数组，每项为 JSON 文本） |
| DELETE | `/api/records/{type}` | 清空某类记录 |
| DELETE | `/api/records/{type}/single` | 按 `ts` 删除单条记录 |
| POST | `/api/send/{sn}` | 下发指令并等待回执 |
| GET / POST / DELETE | `/api/listen`、`/api/listen/{taskId}` | 监听任务管理 |
| WS | `/events` | 管理页实时事件（record / log / templateUpdated / hello） |
| WS | `/ws` | 设备接入协议 |

### 2.6 签名校验与记录

- 未配置 token 的 SN 默认放行（便于联调）；配置后必须带 `iot_sn`、`iot_timestamp`、`iot_nonce`、`iot_signature`，算法为 `sha1(sort(sn, token, ts, nonce) 拼接)`，大小写不敏感。
- 记录按类型存内存队列，每类上限 1000 条；**杀进程即丢失**。模板与 token 为持久化数据。

---

### 2.7 Android 11 适配与崩溃排障

- 版本组合 `minSdk 26 / targetSdk 30 / compileSdk 35`：Android 11（API 30）不触发 12+ 的前台服务启动限制、13 的通知权限、14 的 FGS 类型强校验。
- 清单**不声明** `foregroundServiceType`，`startForeground` 统一用两参数版本；`POST_NOTIFICATIONS` 只在 API 33+ 运行时申请；通知渠道创建带 `SDK_INT >= O` 保护。
- 启动链路（前台服务、WifiLock、Ktor）各自兜住异常，避免单点失败让整个进程被系统杀掉。
- 若仍闪退：`DroidPostApp` 会把未捕获异常写入 `filesDir/crash.txt`。重新打开 App，启动页上的「查看崩溃日志」或「我的 → 本机信息」会显示堆栈；服务起来后也可在浏览器访问 `http://<手机IP>:<实际端口>/api/crashlog` 取到同样内容，把 `stack` 贴出来即可精确定位。

### 2.8 端口冲突与自动退让

- 端口候选固定为 **8080 → 8081 → 8082 → 8888**，按序试绑，8080 优先（设备端上报地址通常写死 8080）。**不使用随机端口**，否则设备会全部离线。
- 启动前先用 `java.net.ServerSocket`（`SO_REUSEADDR`）逐个探测：被占用的端口直接跳过，只对确认可用的端口创建 Ktor 引擎，从源头避开 `BindException`。注意 Ktor CIO 自身未开启 `reuseAddress`，极端 `TIME_WAIT` 场景下仍可能「探测通过但绑定失败」，此时由 catch 兜住并自动退到下一个端口。
- 真实端口、启动结果、失败原因统一写入 `core/ServerStatus`（进程内静态 + SharedPreferences），并同步到：
  - 前台服务通知（成功显示「端口 X 已监听」，失败显示「端口冲突，服务未启动」）；
  - App 启动页（服务未起来时显示原因与重试）与「我的 → 本机信息」；
  - `/health` 的 `port` / `portFallback` 字段与 `WS /events` 的 hello 帧；
  - Web 管理页地址栏（换端口时带 `⚠ 8080 被占用` 提示）。
- **⚠ 换端口后必须同步修改设备端上报地址**，否则服务活着但设备全部离线。「我的 → 本机信息」与通知都会给出该提示。
- 四个候选全部失败时，服务不会假装「已监听」；`START_STICKY` 会在下次重建时重试。`DroidPostApp` 对明确的 `BindException` 只落堆栈、不杀进程，避免「重启 → 撞同一端口 → 再崩」死循环。
- 排障：先看通知栏与「我的 → 本机信息」；服务已起来时 `curl http://<手机IP>:<实际端口>/health` 可直接看到 `port` 与 `portFallback`。

### 2.9 手机端 WeUI 风格

手机布局（≤880px）按腾讯微信官方设计库 [WeUI](https://github.com/Tencent/weui)（2.6.26，MIT）适配，**不引 CDN、不下载字体**：把官方设计变量与组件规范直接内联进 `assets/web/index.html` 的媒体查询里，热点离线环境同样可用。

| 项目 | WeUI 规范 | 本页对应 |
| --- | --- | --- |
| 页面底色 | `--weui-BG-0`（浅色 `#ededed` / 深色 `#111`） | `body`、`.content` |
| 分组卡片 | `--weui-BG-2`（浅色 `#fff`），8px 圆角、16px 外边距 | `.m-card`（对应 `weui-cells__group_form`） |
| 列表行 | 17px 正文、16px 内边距、最小 56px 行高、1px 分隔线 | `.m-row` / `.m-rec`（对应 `weui-cell`） |
| 分组标题 / 提示 | 14px `--weui-FG-1` / 12px `--weui-FG-2` | `.m-group-t` / `.m-hint`（对应 `weui-cells__title` / `__tips`） |
| 品牌色 / 链接色 | `--weui-BRAND` `#07c160`、`--weui-LINK` `#576b95` | 主按钮、激活态、开关、外链 |
| 按钮 | `weui-btn` / `weui-btn_primary`（8px 圆角、品牌绿、500 字重） | `.btn`（次要，对应 `weui-btn_default`）/ `.btn.primary` |
| 底部导航 | `weui-tabbar`：8px 内边距、10px 标签、激活项品牌色、无指示条 | `.tabbar` / `.tabbtn` |
| 开关 | `weui-switch`：52×32 轨道、28px 滑块 | 深色模式切换 |
| 弹层 / 提示 | `weui-half-screen-dialog`、`weui-toast`（居中深色圆角块） | `.modal` / `.toast` |
| 状态色 | `--weui-RED` `#fa5151`、`--weui-ORANGE`、`--weui-BLUE` | 危险操作、警告、POST 标签 |

浅色（微信原生灰白）与深色两套官方 token 都做了映射，跟随「我的 → 深色模式」切换；默认仍为深色，与 App 启动页配色一致。`theme-color` 也同步为 `#ededed` / `#111`。桌面宽屏（>880px）保持原有侧栏仪表盘，不受影响。

## 三、技术栈

| 项 | 版本 / 选型 |
| --- | --- |
| 语言 | Kotlin 2.1.0 |
| 服务端 | Ktor 3.1.3（CIO + WebSockets），单进程双协议同端口，默认 8080 / 冲突自动退让 |
| 协程 | kotlinx-coroutines-android 1.10.1 |
| 构建 | Gradle 8.7 / AGP 8.6.1 / JDK 17 |
| SDK | `compileSdk 35` / `minSdk 26` / `targetSdk 30`（适配 Android 11） |
| 存储 | SharedPreferences（模板、token）+ 内存队列（记录） |
| 界面 | 原生 Activity + 内嵌单页 HTML（不引入 Compose / Room / KSP） |
| 保活 | 前台服务（不声明 FGS 类型，兼容 Android 11）+ 通知渠道 + WifiLock + 明文放行 |
| 打包 | GitHub Actions → debug APK |
| 版本 | `0.1.<git 提交数>-dev`（versionCode = 提交数，构建时自动派生） |

> 版本说明：AGP 8.7 要求 Gradle 8.9+，因此固定为 AGP 8.6.1 + Gradle 8.7 这一组官方兼容组合。`targetSdk` 压到 30 是为了不触发 Android 12+ 的前台服务启动限制、13 的通知权限与 14 的 FGS 类型强校验；后续要装 Android 14+ 机型时再调回 35。

---

## 四、云打包（GitHub Actions）

工作流：`.github/workflows/android-build.yml`

- 触发：`push main`、`v*` tag、手动 `workflow_dispatch`
- 环境：JDK 17 + Gradle 8.7 + android-35 / build-tools 35.0.0
- **无需配置任何 Secret 即可出包**：由 Gradle 在 runner 上自动生成 `debug.keystore`，并通过 `actions/cache` 缓存，保证多批 APK 签名一致、可覆盖安装
- 产物：`DroidPost-dev-<run>.apk` 上传到 Actions 的 Artifacts；打 `v*` tag 时自动创建 Release 并附加 APK

正式签名密钥**后置**。以后在仓库 Settings → Secrets and variables → Actions 补齐下面 4 项，同一条流水线会自动切换为 `assembleRelease` 正式签名，工程与脚本都不用改：

| Secret | 值 |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | jks 文件的单行 base64 |
| `KEYSTORE_PASSWORD` | 密钥库口令 |
| `KEY_ALIAS` | 密钥别名 |
| `KEY_PASSWORD` | 密钥口令 |

### 4.1 版本号自动递增

版本号**不再手工修改**，由 `app/build.gradle.kts` 在构建时按 git 提交数自动派生：

- `versionCode = git rev-list --count HEAD`
- `versionName = "$baseVersion.$gitCommitCount-dev"`
- 当前 `baseVersion = "0.1"`；每产生一次提交，下一次构建的版本自动 +1（如 `0.1.30-dev` → `0.1.31-dev`）。
- 关于页显示的版本来自 `PackageManager` 的 `versionName`，经 `GET /health` 的 `version` 字段返回。
- 发大版本时只改 `app/build.gradle.kts` 里的 `baseVersion`，不要手写 `versionCode` / `versionName`。
- CI 已配置 `actions/checkout` 的 `fetch-depth: 0`；浅克隆会导致提交数不完整、版本号恒为 1。
- `index.html` 的 `APP_VERSION_FALLBACK` 仅用于直接 `file://` 打开等拿不到 `/health` 的场景。

打 `v*` tag 出 Release，或 push `main` 出开发包即可，无需额外改版本文件。

---

## 五、快速开始

1. 推送代码并等待构建：

   ```bash
   git push -u origin main
   ```

2. 打开仓库 Actions 页，等 `Android APK` 跑完，在 Artifacts 下载 `DroidPost-dev-*.apk`。
3. 安装到 Android 11（或更高）设备。后续版本可直接覆盖安装（debug 签名一致）；若装过其它同名包，先卸载。
4. 让设备与手机处于**同一网段**（推荐手机开热点，或在路由器给手机 MAC 做 DHCP 静态绑定）；路由器不能开 AP 隔离。
5. 浏览器打开 `http://<手机IP>:<服务端端口>/` 进入管理页（默认 8080）；实际端口以通知栏、「我的 → 本机信息」或 `/health` 返回的 `port` 为准，App 启动页与本机信息也会显示当前 IP。

验活与上报（若服务端已自动换端口，把下面命令里的 `8080` 换成实际端口）：

```bash
# 健康检查
curl http://<手机IP>:8080/health

# 上报一条识别记录
curl -X POST http://<手机IP>:8080/api/v1/record/face -d '{"sn":"TEST001"}'

# 查看记录
curl http://<手机IP>:8080/api/records/face

# 现场改响应模板（再上报一次，返回体应跟着变）
curl -X POST http://<手机IP>:8080/api/templates \
  -d '{"endpoint":"/api/v1/record/face","body":"{\"Result\":1,\"Msg\":\"deny\",\"Content\":{}}"}'
```

记录列表的「设备 SN」与实时事件里的 `sn` 取自上报报文中的 `sn`（如 `{"sn":"SCA312", ...}`），`iot_sn` 头只作兜底；记录详情头部只显示时间戳，不再输出空的 `sn` 字段。

`tools/acceptance/` 下另有一个 PC 端批量验收台（Python 标准库代理 + 单页测试台），可一键跑完 15 个端点、模板热改、WS 桥接与心跳清扫，不依赖真机之外的任何库。

---

## 六、目录结构

```
.
├── .github/workflows/android-build.yml   # GitHub Actions 云打包
├── AGENTS.md                             # Agent 规则入口（指向 docs/agent/AGENTS.md）
├── docs/agent/AGENTS.md                  # 给 Agent 的开发规范 / UI / 版本 / 提交要求
├── app/
│   ├── build.gradle.kts                  # SDK 版本、自动版本号、签名回落、Ktor 依赖
│   └── src/main/
│       ├── AndroidManifest.xml           # 权限、前台服务、明文放行
│       ├── assets/web/index.html         # 内嵌 Web 管理页（单文件）
│       ├── java/com/yisike/droidpost/
│       │   ├── DroidPostApp.kt           # 全局崩溃堆栈落盘（filesDir/crash.txt）
│       │   ├── MainActivity.kt           # 启动前台服务、显示本机 IP 与崩溃堆栈
│       │   ├── core/
│       │   │   ├── Protocol.kt           # 端点表、错误码、默认模板、签名校验
│       │   │   ├── DeviceStore.kt        # 模板 / token 持久化、记录内存队列
│       │   │   ├── DeviceRegistry.kt     # WS 连接表、桥接、监听任务、心跳清扫
│       │   │   └── Events.kt             # 管理页实时广播与日志环形缓冲
│       │   └── server/DeviceServer.kt    # 前台服务 + 全部 HTTP / WS 路由
│       └── res/
│           ├── mipmap-*/                  # 启动器图标（5 档密度 + 自适应前景）
│           ├── mipmap-anydpi-v26/        # 自适应图标定义（API 26+）
│           ├── drawable-*/               # 通知栏小图标（纯白 alpha 单色）
│           ├── values/                   # 应用名、自适应图标背景色
│           └── xml/                     # 网络安全配置（明文放行）
├── tools/
│   ├── generate_icons.py                # 图标资源生成脚本（Pillow，可复现）
│   ├── preview/                         # 手机预览台（node serve.mjs）
│   └── acceptance/                      # PC 端批量验收台（可选）
├── build.gradle.kts / settings.gradle.kts / gradle.properties
├── .gitignore
└── README.md
```

---

## 七、当前限制与后续计划

**当前限制（使用必读）**

| 项 | 说明 |
| --- | --- |
| 记录不持久 | 内存队列，杀进程丢失；模板和 token 不受影响 |
| debug 签名 | 正式 jks 未配置，不能上架；jks 与口令需离线备份，丢失后无法覆盖升级 |
| `applicationId` | 发布后不可更改，当前为 `com.yisike.droidpost` |
| 网络前提 | 设备与手机必须同网段；手机走移动数据时拿到的是运营商 NAT 地址，设备不可达 |
| 压缩关闭 | `isMinifyEnabled = false`，避免 R8 裁掉序列化相关代码 |
| 字段口径 | 设备接口原文尚未入库，上报字段以实际固件为准 |

**后续计划**

| 阶段 | 内容 |
| --- | --- |
| 阶段 4a | Room 落库，记录 / 设备 / 模板持久化 |
| 阶段 4b | Compose 界面、门铃通知 |
| 阶段 5 | 息屏 8 小时保活：WakeLock、电池优化白名单、厂商省电策略适配 |
| 并行 | 补齐 `docs/reference/` 两份设备接口原文，定真实字段 |

**本地构建**：工程刻意不带 `gradle-wrapper.jar`，用 Android Studio 打开会自动补 wrapper。本地需 **JDK 17**（本机 JDK 25 与 Gradle 8.7 不兼容）；云端构建已绕开该问题，推荐直接用 GitHub Actions 出包。

---

## 八、使用的项目与参考链接

本项目为独立实现（Kotlin + Ktor），协议与界面参考了若干现有项目，底层依赖与工具来自开源生态。下面列出用到的项目及官方网址，便于溯源与查证。

### 8.1 本项目与参考项目

| 项目 | 类型 | 网址 | 在本项目中的作用 |
| --- | --- | --- | --- |
| Droid-Post（本项目） | 自有仓库 | <https://github.com/minecraftxdd/Droid-Post-WS> | 源码、README、云打包产物 |
| http-web | 参考原型（Gitee） | <https://gitee.com/xiangdada/http-web> | HTTP 侧参照：15 个 `/api/v1/*` 上报端点、响应模板、签名校验、记录管理、Web 管理界面（原项目为 Node + Express + Socket.IO） |
| ws-proxy | 参考原型（Gitee） | <https://gitee.com/xiangdada/ws-proxy> | WS 侧参照：`declare` / `ping` / `to_device`、回执按 `to` 配对、监听任务、超时策略（原项目为 Node + ws） |

### 8.2 开源依赖与构建工具

| 项目 | 版本 | 官方网址 | 用途 |
| --- | --- | --- | --- |
| Kotlin | 2.1.0 | <https://kotlinlang.org/> | App 主要开发语言 |
| Ktor | 3.1.3 | <https://ktor.io/> | HTTP + WebSocket 服务端（CIO 引擎、WebSockets 插件） |
| kotlinx.coroutines | 1.10.1 | <https://github.com/Kotlin/kotlinx.coroutines> | 协程：心跳清扫、HTTP→WS 桥接挂起 |
| Android Gradle Plugin（AGP） | 8.6.1 | <https://developer.android.com/studio/build> | Android 构建插件 |
| Gradle | 8.7 | <https://gradle.org/> | 构建工具 |
| JDK（Eclipse Temurin） | 17 | <https://adoptium.net/> | 编译与运行环境（本地与 CI） |
| Android SDK | 35 | <https://developer.android.com/sdk> | `compileSdk 35` / `minSdk 26` / `targetSdk 30` |
| WeUI | 2.6.26（MIT） | <https://github.com/Tencent/weui> | 手机端 UI 设计规范，官方 token 内联到单页 HTML（不引 CDN） |

### 8.3 辅助工具（随仓库携带，非 App 运行时依赖）

| 工具 | 官方网址 | 用途 |
| --- | --- | --- |
| GitHub Actions | <https://github.com/features/actions> | 云打包（`.github/workflows/android-build.yml`） |
| actions/checkout | <https://github.com/actions/checkout> | 检出代码（`fetch-depth: 0` 供版本号按提交数派生） |
| actions/setup-java | <https://github.com/actions/setup-java> | 安装 JDK 17 |
| actions/cache | <https://github.com/actions/cache> | 缓存 `debug.keystore`，保证多批 APK 签名一致 |
| gradle/actions/setup-gradle | <https://github.com/gradle/actions> | 安装 Gradle 8.7 |
| actions/upload-artifact | <https://github.com/actions/upload-artifact> | 上传 APK 产物 |
| softprops/action-gh-release | <https://github.com/softprops/action-gh-release> | 打 `v*` tag 时创建 Release 并附加 APK |
| Python + Pillow | <https://python-pillow.org/> | `tools/generate_icons.py` 生成图标资源（纯绘制、可复现） |
| Node.js | <https://nodejs.org/> | `tools/preview/serve.mjs` 本地手机预览台 |

### 8.4 原协议文档（备查）

| 文档 | 网址 |
| --- | --- |
| 设备接口（API）对接指南 | <https://docs.qq.com/doc/DSXRtcWNSUXhQaXZE> |
| HTTP 设备接口 | <https://www.showdoc.cc/286732791253185?page_id=1858556223116740> |
| WebSocket 设备接口 | <https://www.showdoc.cc/286682190140856?page_id=1858753401021513> |

> 说明：`http-web` / `ws-proxy` 仅作协议与界面参照，本项目用 Kotlin + Ktor 独立实现，未引入其 Node 运行时代码；所有前端资源随 APK 内嵌，离线与热点环境均不依赖外网或 CDN。
