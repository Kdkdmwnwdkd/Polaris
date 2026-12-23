# 背景屏 spike：shell 身份建一块虚拟屏、截一张图（§11.17.6(4) / §11.21.12 第 6 条）

> 状态：**已立项（2026-12-23），结论待真机**。本轮**产品代码零改动**——不新建服务 / 工具 / 单例，不接 `HandContract`，不改冻结文件。
> 关联：总表 §11.17.6(4)「把 agent 挪到另一块屏上」、§11.21.12 第 6 条、[`13-public-scan-2026-12-22.md`](13-public-scan-2026-12-22.md) §2.3、[`10-agent-mechanisms-2026-11-13.md`](10-agent-mechanisms-2026-11-13.md) §F、[`12-on-device-feasibility.md`](12-on-device-feasibility.md) §六。
> 真机清单：[`../qa/背景屏-spike-真机清单-v1.md`](../qa/背景屏-spike-真机清单-v1.md)；设备预检：`scripts/qa/device/background-screen-spike.sh`。
> 为什么必须真机：要用到隐藏 API、shell（uid 2000）身份、虚拟屏与厂商 ROM 行为——模拟器与沙箱都给不出答案；这一轮只把**能失败的最小实验**立起来，不假装通过。

## 1. 要回答的一个问题

在**一台真实手机**上，用我们**已经有的** shell 身份（uid 2000：Shizuku UserService 或已配对的无线调试 ADB），能不能：

1. 建一块独立虚拟屏（不占用主屏）；
2. 把本机已装、已登录的 App 启动到这块屏上；
3. 从这块屏读到一帧非黑截图（不靠无障碍、不靠 MediaProjection）；
4. 把一次点击 / 滑动送到这块屏，并看到界面变化。

四步都成立，才值得谈「把 agent 挪到另一块屏上」。其中**文字输入**（第 4 步里的非 ASCII / 中文）单独列一条风险（见 §5）——它可能比建屏本身更难。

## 2. 对面怎么走（2026-12-23 复核 Droidance README，290★）

Droidance（Apache-2.0）的做法在 README 里写得很完整，三件套：

1. **自连无线调试**：App 内置 ADB 客户端——mDNS 发现本机端口 → SPAKE2 配对 → Kotlin 的 TLS ADB 客户端用本地 RSA 连系统 `adbd` → 拉起一个常驻的 **shell 身份进程（Sidecar）**；已 Root 或已启动 Shizuku 的设备可改走 Root / Shizuku 起同一个 Sidecar。
2. **虚拟屏**：Sidecar 在手机上创建一块独立的虚拟显示屏，App 在那块屏上打开（用的是同一台手机已装的应用、已登录的账号，不是第二份数据）。
3. **纯视觉**：只读虚拟屏截图（必要时局部放大），不读 UI 层级、不开无障碍、不依赖本地 OCR；点击 / 输入 / 滑动都发往同一块屏，每步后重新截图确认。

README 自己写的**限制**（这些必须进我们的风险表，不能只看「能跑」）：

- 需要 Android 11 及以上；**低内存设备与 Android Go 不支持**。
- **Android 11–13 是实验性支持**：系统没有虚拟屏独立焦点，按键和文字输入会短暂占用主屏焦点；**Android 11、12 锁屏后任务无法继续**。
- 小米系要在开发者选项开「USB 调试（安全设置）」；OPPO / 一加 / realme 要关「权限监控」，否则系统会拦输入。
- 部分 App 会检测开发者选项 / 无线调试并拒绝运行或限制功能。
- 无线调试配对与重启后恢复需要 Wi‑Fi；部分系统会在断网 / 重启 / 长时间闲置后关闭无线调试；重置配对或重启可停掉 Sidecar（被杀后它会自动拉起）。

**和我们的产品口径不同的三点**（不学，见 §8）：它的「人工确认」由智能体按规则判断，并非硬性拦截；本地诊断默认保存模型请求 / 响应 / 截图（目标 7 天 / 512 MiB 的尽力清理，不是硬上限）；运行数据放在 shell 持有的目录里，卸载 App 不会自动删（旧版卸载后可能留下含凭据副本的目录）。

## 3. 我们手里已有什么 / 缺什么

| 环节 | 现状 | 位置 | 缺口 |
|---|---|---|---|
| **自连无线调试**（mDNS + SPAKE2 配对 + TLS ADB + shell v2） | **已有** | `app/.../automation/adb/`：`AdbDiscovery`、`AdbPairingClient` / `Spake2Ed25519`、`AdbClient`、`AdbSession`、`AdbTerminalBackend`（W-51 / W-53 起启用） | 不需要重写；spike 直接复用 `AdbSession.exec` |
| **shell 身份常驻进程** | **已有** | `automation/shizuku/ShizukuShellUserService`（Shizuku UserService，运行在 uid 2000 进程里）；`ShizukuProcess`（反射 `Shizuku.newProcess` 起 `app_process`） | 目前只暴露 `exec(command, timeoutMs)`；建屏 / 取帧要么加 spike 方法，要么起独立 Sidecar。**只配了无线调试、没装 Shizuku 的用户**没有 UserService 宿主，得走 `app_process` + APK classpath（未验证） |
| **通道选择** | **已有** | `automation/ShellChannel.kt`：`ShellChannels.all()` = Shizuku → 无线 ADB，`active()` 取第一个可用 | 可复用来起最小验证命令 |
| **截图** | 有，但只截**主屏**且靠无障碍 | `AgentAccessibilityService.takeScreenshotViaA11y`（API 30+ `takeScreenshot`；W-12 删掉 MediaProjection 后是唯一通道） | 虚拟屏不能用这条；需要从虚拟屏的 Surface（`ImageReader`）取帧。**不为这条路线复活 MediaProjection** |
| **点击 / 输入** | 有 shell 的 `input`，但只认默认屏 / ASCII | `HandContract`：`HandId.ACCESSIBILITY` / `HandId.SHELL`、`HandRouter`、`HandAction` | 没有定向到指定 display；`input text` 只吃 ASCII（`HandRouter` 已显式拒绝非 ASCII）；对面为文字输入自建了输入法 |
| **安全与守卫** | 有 | 审批闸门、未知重放守卫、`ThermalGuard`、`MemoryGuard`、回合小票 / 日志 | **不是本轮**，但 GO 之后必须先解：后台跑时审批卡怎么出现在用户眼前（必须宿主原生卡）；`RunningHalo` 只在 App 界面可见时亮（§11.17.4 边界），后台屏跑时用户看不见「它在干活」 |

一句话：**前半段（自连无线调试 + shell 身份）我们已经有了；缺的是虚拟屏这一侧的四个系统调用面（建屏 / 上屏 / 取帧 / 定向输入）与文字输入。**

## 4. 最小验证（spike 的唯一目标）

按 13 号报告 §2.3 的收口：**先只做「用已有 Shizuku（或无线 ADB）建一块虚拟屏 + 截一张图」**；成了再谈接进 `Hand` 抽象。

**做**：
- 以 shell 身份建一块宽高 / 密度按主屏取的 `VirtualDisplay`，Surface 用 `ImageReader`；
- 把一个指定已装 App 拉到该屏（`am start --display <id>` 或等价调用）；
- 轮询 `ImageReader` 取一帧，写 PNG 到 `/data/local/tmp/`（shell 可写、ADB 可取），打印 `BGSPIKE PASS|FAIL code=... displayId=... bytes=... ms=...`；
- `finally` 释放虚拟屏与 ImageReader，退出进程。

**不做**：不接 UI、不接工具、不改 `HandRouter` / `AppGraph`；不常驻、不自动重启、不写用户目录；不装输入法；不改任何系统设置；不采集用户截图（只留这一帧样本供判定）。

**入口形态（二选一，下一轮写；本轮只给接口与判据）**：
1. `ShizukuShellUserService` 增一个 spike 方法/命令（Shizuku 通道，uid 2000 已在进程里）；
2. `AdbSession.exec("CLASSPATH=<pm path 得到的 apk> app_process /system/bin <SpikeMain> ...")`（无线 ADB 通道；前提是 shell 能读 APK、R8 没把 class 裁掉——所以独立 spike 类要进 keep 规则）。

**隐藏 API 事实（已核到的部分，写死之前按目标 API 分支再核）**：
- AOSP `android14-release` 的 `DisplayManagerGlobal.java`（2026-12-23 WebFetch 读）里，`createVirtualDisplay` 的唯一 public 重载是 `(Context, MediaProjection, VirtualDisplayConfig, VirtualDisplay.Callback, Executor)`；方法上没有 `@RequiresPermission`，实现直接调 `IDisplayManager.createVirtualDisplay(config, callback, projectionToken, packageName)`，`projection` 可为 `null`。该类本身是 `@hide`。
- **不同版本的 `DisplayManagerGlobal` 重载并不一致**（Android 14 引入了 `VirtualDisplayConfig` 新签名；30–32 的旧签名要按各自 AOSP 分支 / 真机报错核对）。文档里不写死某一份签名——真机预检会记录 `NoSuchMethodError` / `SecurityException` 原文，这正是 spike 要回答的问题之一。
- 为什么不用普通 App 身份：普通 App 不能随意建「可承载其他 App」的屏；Droidance 与 `agent-vscreen`（10 号报告 §F）都靠 shell（uid 2000）建屏 + shell 的 `am start --display` 上屏。所以预检第一组项就是「通道与身份」。

**单次实验的判据**：PASS = 建屏成功 + 目标 App 上屏（`dumpsys display` 能看到新 display、`am start --display` 返回成功）+ 取到一帧非黑 PNG（> 0 字节、非纯黑）。点击 / 滑动另记（`input -d <id>` 是否被当前系统接受；不接受就要找 hidden `InputManager`，算第二步）。

## 5. 风险与未知（每条都给「真机怎么判」）

| 风险 | 预判 | 真机上怎么判 |
|---|---|---|
| 隐藏 API 签名 / 权限 | 高：30–34 变过，uid 2000 是否允许建「可放 App」的屏要实证 | 记录 API 级别与异常原文（`NoSuchMethodError` / `SecurityException`）；按目标 API 的 AOSP 分支核对 |
| Android 11–13 焦点 / 锁屏（对面自己标实验性） | 中高：按键与文字输入短暂占主屏焦点；11/12 锁屏后停 | 在 11/12/13 各跑一次：主屏是否被抢焦点；锁屏→解锁后任务是否还活着 |
| 国产 ROM 拦截 | 中高：小米系要开「USB 调试（安全设置）」，OPPO/一加/realme 要关「权限监控」 | 小米 / OPPO·一加·realme 各至少一台按清单跑；失败记录系统版本与提示 |
| 取帧首帧黑 / 延迟 / 内存 | 中：ImageReader 要等首帧、格式转换、3 缓冲约 25MB（1080p） | 记录首帧时间、每帧耗时、内存峰值；低内存机直接预检掉 |
| 文字输入 | **高（产品缺口）**：`input text` 只 ASCII；对面自建常驻输入法 | 先只做点击 / 滑动；非 ASCII 单列问题，GO 之后评估输入法成本值不值 |
| 锁屏 / 省电后台限制；第三方 App 检测开发者选项 | 中 | 锁屏、切别的 App、开省电模式各试；记录被拒的 App |
| 产品安全 / 体验未决 | 不是技术 bug，是拍板项 | 后台跑时审批卡怎么到眼前（宿主原生卡 / 通知 / 拉回前台）；`RunningHalo` 不可见时的「在干活」可见信号；与未知重放 / 过热 / 内存守卫共用同一套 |

## 6. Go / No-go 判据（做完最小验证后拍板）

**GO**（才进入「写第二只手 / 第二条通道」的下一阶段）：
- 在 ≥ 2 个 API 级别（至少含一台 Android 14+）与 ≥ 1 台国产主流 ROM 上，**建屏 + 上屏 + 非黑截图**成立；
- 不破坏主屏正常使用（11–13 的抢焦点在可接受范围；或数据支持把门槛直接定在 Android 14+）；
- 主屏锁屏 / 切后台 / 杀进程后不崩、不遗留虚拟屏（释放后 `dumpsys display` 干净）。

**NO-GO**（写进总表并关掉这条）：
- 目标 ROM 上 shell 身份建屏被系统拒绝且无公开替代；
- 取帧延迟 / 内存让长任务不可用（定性：明显拖慢主屏或发热失控）；
- 只能靠自建常驻输入法或无障碍才可用——那就不是「第二条通道」，成本不划算。

**部分可行**：只记为「实验性，仅 Android 14+ / 指定机型」，不默认开启、不接主循环。

## 7. 本轮交付物

- 本文档：路线、缺口、最小验证定义、风险、判据、不学清单。
- [`docs/qa/背景屏-spike-真机清单-v1.md`](../qa/背景屏-spike-真机清单-v1.md)：照着跑 / 填的操作清单（没勾就是没测）。
- `scripts/qa/device/background-screen-spike.sh`：设备预检 + 报告骨架（读 `getprop` / `pm path` / `dumpsys` / help 文本；不建屏、不启动 App、不改设置）。
- 索引 / 总表 §11.21.12 / §12 / HANDOFF 同步；HTML 重生成。

数字：产品代码零改动——单测 1960、harness 基线 241、文本断言 2024（87 文件）、工具面 66、`AppGraph` 56、`ChatViewModel` 2785 行、`RealAgentLoop` 1389 行均未变；预检脚本在 `scripts/qa/device/`（不是 `run-*.sh`），不进 harness 基线、不进断言体检。

## 8. 不学（Droidance 的代价）

| 它的做法 | 为什么不学 |
|---|---|
| 本地诊断默认保存模型请求 / 响应 / 截图（目标 7 天 / 512 MiB，「尽力清理」） | 我们要排障就显式导出 + 先打码（§11.21.12 第 4 条同口径）；不为排障把原文全留下 |
| 「人工确认由智能体按规则判断，并非硬性拦截」 | 我们的审批是硬闸门；模型无权决定跳过（安全关键卡片必须宿主原生画） |
| 运行数据放 shell 持有目录，卸载 App 不删 | 数据放应用私有目录，卸载即走（备份另说，按既有备份口径） |
| 自建常驻输入法解决非 ASCII 输入 | 先量缺口；未评估前不引入常驻组件 |
| 拿到 shell 后自动拉起、被杀自动重启 | spike 一次性执行、跑完释放；产品化要单独画生命周期与可见性设计 |
