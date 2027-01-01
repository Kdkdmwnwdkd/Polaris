# AGENTS.md

本仓库的**状态入口**是 [`HANDOFF.md`](HANDOFF.md)。任何自动化助手在改动代码前先读它：
它写了现在做到哪、下一步做什么、环境坑在哪、以及怎么判断「改对了」。

## 三条硬约束（细节见 HANDOFF §4）

1. `:core` 不许 import `ui` / `tools` / Compose / `MainActivity`。
2. `scripts/qa/arch-baseline.txt` 与 `scripts/qa/harness-baseline.txt` **只减不增**。
3. 工具守卫的裁决只有 `Abstain` / `Deny`，**不许加 `Allow`**——只能拦不能放行，是这套设计的安全性质。

## 当前阶段：P1 已解冻（2026-11-19）

冻结令见 [`docs/architecture/P1-冻结令-2026-11-17.md`](docs/architecture/P1-冻结令-2026-11-17.md) 顶部的「已解冻」标记：
用户 2026-11-19 明确指示「解冻 P1 做吧」，仓库进入 P1 结构性重构阶段。

新增工具 / 设置项的判据回到常规：**先写判据，再进 `ToolAssembler`**（装配单点由架构守卫 H 组守）。

> 为什么这行要写日期：本节从 2026-11-17 起一直停冻结态，而 `HANDOFF.md` 早在 11-19 就解冻了。
> 两个入口一个说「只修不加」、一个说「正在重构」，按 AGENTS.md 办事的人会把正常改动当违规。
> 改状态时**连带改这里**——状态入口不一致，比状态写错更难查。

## 改动前先确认基线是绿的

```bash
bash scripts/qa/run-all.sh > /tmp/qa-full.log 2>&1; echo "exit=$?"
grep '^==== 汇总' /tmp/qa-full.log     # 期望 FAIL=0、SKIP=0；PASS 不得低于 scripts/qa/harness-baseline.txt 的 172
bash scripts/qa/gate.sh /tmp/qa-full.log # 期望 GATE PASS
bash scripts/qa/run-arch-guard-verification.sh   # 期望 0 失败
```

> 这里原来写死「期望 PASS=103 SKIP=38」，是 2026-10 的数字。harness 已到 172 条，
> 照旧数字去核对会把一次全绿误判成异常。**PASS 下限只认 `harness-baseline.txt` 那个数，不在文档里抄第二份。**

汇总里出现 FAIL 时，先看是不是环境问题（HANDOFF §5 两个坑：CA 证书缺失、kotlinc 缺 `-kotlin-home`），
**不要**直接改代码去迁就失败。

## 精简代码 / 文案前先过一遍 CI（2027-01-01 用户要求）

教训：2026-12-31 为压工具面预算删掉 `ui_tree` 描述里「与 `systemPrompt` 重复」的句子，本地 `run-all.sh` 全绿——因为 `run-prompt-protocol-verification.sh` 缺 Gradle 产物被 SKIP；CI 上它真跑了，断言「重新调用 / 不要重复 / 唯一可行通道」缺失，整轮红。

- 精简前先看 `.github/workflows/build.yml` 里 **CI 跑而本地 `run-all.sh` 会 SKIP 的 harness**（本地全量日志的 `SKIP` 行约 42 个，多因缺 Gradle 编译产物 / APK / adb；`run-prompt-protocol`、`run-prompt-cache`、`run-markdown`、`run-r2r4` 等都在内）。
- 删文案前先 `grep -rn "要删的字面" scripts/qa` 查有没有断言；删完本地至少跑 `run-tool-surface-verification.sh`（满载 ≤4100）与相关 harness，提交信息里注明「CI-only harness 未本地跑」。
- 推送后盯 CI `build` 作业的 `QA gate` 步骤（约 35 分钟出结果），绿了才算完；不要等用户发现。
