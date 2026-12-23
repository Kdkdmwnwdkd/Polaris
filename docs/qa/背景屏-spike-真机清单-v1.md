# 背景屏 spike 真机清单 v1

> 对应 §11.17.6(4)「把 agent 挪到另一块屏上」与 §11.21.12 第 6 条（Droidance 路线立项）。
> 方案、缺口与 Go/No-go 判据见 [`../research/14-background-screen-spike-2026-12-23.md`](../research/14-background-screen-spike-2026-12-23.md)。
> 这条**只能在真机跑**：沙箱能证的只有预检脚本的无设备路径与 mock 分支，不是路线结论。
> 原则：**没勾 = 没测，不算通过**；每个 `[x]` 旁边写清机型 / ROM / API / 现象 / 结果码。

## 机型槽位

| 槽位 | 建议 | 为什么是它 |
|---|---|---|
| S1 | Android 11 或 12（API 30 / 31）一台 | 对面 README 明说 11–13 是实验性：无独立焦点、按键/文字输入短暂占主屏焦点、11/12 锁屏后停 |
| S2 | Android 14 或 15（API 34 / 35）一台 | 主力目标；API 34 起有 `VirtualDisplayConfig` 新签名 |
| S3 | 国产 ROM：小米系 / OPPO·一加·realme 至少各一台 | 两类已知拦路虎：「USB 调试（安全设置）」与「权限监控」 |

低内存设备、Android Go 按对面 README 直接不测（预检会 FAIL）。预检报 `S6`/`S7` WARN 时要记下 `input -d` 与 `am start --display` 是否真的存在——它们决定第 4 步怎么走。

## 怎么跑

```bash
# 0) 接上设备（USB 或无线 adb 均可），确认能看见
ADB=adb bash scripts/qa/device/background-screen-spike.sh \
  --out qa-logs --pkg com.beichen.polaris
```

产物：`qa-logs/background-screen-spike-<型号>-<API>-<时间>.md`，里面 A 段是 AUTO 结果（脚本判），B 段是人工清单（照下面勾），C 段是结论。退出码 0 = AUTO 硬项通过（**不等于**背景屏可用）；1 = 有硬项 FAIL（先解决）；2 = 没设备 / 没 adb（什么都没测）。

> 脚本**不建屏、不拉第三方 App、不改系统设置**。它只读 `getprop` / `pm path` / `dumpsys` / `input`、`am` 的帮助文本。

## A. AUTO 前置项（脚本判，核对即可）

| 项 | 判据 | 说明 |
|---|---|---|
| S1 | API ≥ 30 | 低于 30 直接 FAIL（对面也不做） |
| S2 | `ro.config.low_ram` 不为 true | 低内存设备 / Android Go 不支持 |
| S3 | adb shell 是 uid 2000 | 与 Shizuku UserService 同一身份；uid 0 要注明 |
| S4 | `app_process` / `am` / `input` / `pm` 都在 | 少一个就换机或说明 |
| S5 | `pm path <pkg>` 有输出且 shell 可读 APK | 走 `app_process + APK classpath` 的前提；读不到只能走 Shizuku UserService |
| S6 | `input` 帮助含 `-d` | 没有 → 定向点击可能要走 hidden `InputManager`（待验证） |
| S7 | `am` 帮助含 `--display` | 没有 → 上屏方式待最小验证确认 |
| S8–S12 | Shizuku / 无线调试 / 主屏参数 / 锁屏采样 / 内存与空间 | 信息项，填报告即可 |
| S13 | 厂商已知开关提醒 | 小米系 / OPPO 系自动 WARN |

## B. 人工项（填进报告的 §B，逐条勾）

### B1 通道与身份

- [ ] 已开无线调试并配对（或已启动 Shizuku 并授权北辰）；记下实际走的通道：**Shizuku / 无线 ADB**
- [ ] 小米系：开发者选项已开「USB 调试（安全设置）」；OPPO / 一加 / realme：已关「权限监控」
- [ ] **已关闭无障碍服务**（设置 → 无障碍 → 北辰 关）——排除「其实是无障碍在干活」

### B2 最小验证（等 spike 入口合入后执行；命令与输出贴进报告）

- [ ] 建屏：`dumpsys display` 出现新的虚拟屏；记下 displayId / 名称 / 宽高 / 密度
- [ ] 上屏：目标 App 成功出现在虚拟屏上（不是主屏）
- [ ] 取帧：拿到 PNG（> 0 字节、非纯黑）；记下首帧耗时与文件大小
- [ ] 点击：一次定向输入（`input -d <id> tap` 或等价）能点中按钮、界面有变化
- [ ] 释放：进程退出后 `dumpsys display` 无残留；主屏恢复正常

### B3 焦点 / 锁屏 / 后台（11–13 重点）

- [ ] 主屏被抢焦点的时机与次数（按键 / 文字输入时）；主屏是否可感知地闪
- [ ] 锁屏 30 秒再解锁：任务存活 / 中断（11–12 预期会停，记录实际）
- [ ] 切到别的 App、开省电模式 / 后台限制后：虚拟屏是否被系统回收、Sidecar 是否被杀

### B4 兼容性与归因

- [ ] 记录被拒或异常的目标 App（检测开发者选项 / 无线调试的）
- [ ] 失败时贴 logcat：`adb logcat -d | grep -E "VirtualDisplay|DisplayManager|polaris" | tail -80`
- [ ] 跑 5 分钟：记内存峰值、机身温度、主屏卡顿体感

### B5 结论（对应 research 14 §6）

- [ ] 判定：**GO / NO-GO / 仅部分机型**（圈一个，写一句依据）
- [ ] 下一动作：写第二只手 / 关掉这条 / 限定机型再攒数据

## 回报格式

```
机型 / ROM / API / 槽位（S1·S2·S3） / 走的通道（Shizuku·无线ADB） /
预检：AUTO FAIL=n WARN=n /
B2：建屏(OK/FAIL code) 上屏(OK/FAIL) 取帧(OK/FAIL, 字节, 首帧ms) 点击(OK/FAIL) 释放(OK/FAIL) /
B3–B4 摘要 / B5 判定
```
