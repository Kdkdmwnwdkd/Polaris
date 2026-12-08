#!/usr/bin/env bash
# 读屏接线判据（总表 §7 第 7 条）：每个实现了 AgentTool 且碰读屏 API 的类，
# 必须自己带 SensitiveScreenGuard，且守卫在读之前。
#
# 为什么单独立一个 runner：这条守的不是「名单对不对」（SensitiveAppsTest 已覆盖），
# 而是「新增第四个读屏入口时有没有人拦」。它不需要编译，纯源码结构判定，
# 所以用 Python 而不是 Kotlin harness——后者要拉一遍 classpath，换不来更多判别力。
set -uo pipefail
cd "$(dirname "$0")/../.."
python3 scripts/qa/screen-read-wiring-verification.py
