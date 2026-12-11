#!/usr/bin/env bash
# 手 seam 判据（总表 §5.2 第二块 / §9.6 第 1 条）：
# 工具只说 HandAction，shell 命令只在 core/hand/ShellCommand.kt 一处生成。
#
# 为什么不编译：这一条守的是「代码长什么样」，不是「跑起来对不对」。
# 编译级的同类保证已经由 Kotlin 的 sealed when 给了一半（漏一个动作编不过），
# 但挡不住 `else -> null` 和「工具自己再拼一条命令」这两种回潮，所以单独扫源码。
set -uo pipefail
cd "$(dirname "$0")/../.."
python3 scripts/qa/hand-seam-verification.py
