#!/usr/bin/env bash
# §11.21.8 ① 自动备份 harness：编译 + 运行（纯 JVM，不加载 Android）。
#
# 只编两个源文件：AutoBackup（判定 / 命名 / 清理 / 文案）与这一个 harness。
# 它「零 Android」这条本身就是闸：谁把 Context 或 Uri 塞进规则层，这里先编译失败。
#
# Android 那半边（AutoBackupRunner / AutoBackupScreen）编不进来，靠 harness 的 D 组
# 读源码钉接线——钉的是「先记尝试再写」「失败要落盘」「不许自己拼包」这类
# 位置关系，不是拿文本冒充行为。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-autobackup

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
STDLIB=$KC_HOME/lib/kotlin-stdlib.jar

if [ ! -x "$KC_HOME/bin/kotlinc" ]; then
  echo "FATAL: 找不到 kotlinc（$KC_HOME/bin/kotlinc）" >&2
  exit 1
fi
SER_PLUGIN=$KC_HOME/lib/kotlinx-serialization-compiler-plugin.jar
SERIALIZATION=$(ls /tmp/w7-jars/kotlinx-serialization-json-jvm-*.jar 2>/dev/null | head -1)
SER_CORE=$(ls /tmp/w7-jars/kotlinx-serialization-core-jvm-*.jar 2>/dev/null | head -1)
for j in "$SER_PLUGIN" "$SERIALIZATION" "$SER_CORE"; do
  if [ ! -f "$j" ]; then echo "FATAL: 缺少依赖 $j" >&2; exit 1; fi
done
DEPS=$STDLIB:$SERIALIZATION:$SER_CORE

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling autobackup harness ..."
"$KC_HOME/bin/kotlinc" -Xplugin="$SER_PLUGIN" -classpath "$DEPS" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/backup/AutoBackup.kt" \
  "$ROOT/scripts/qa/AutoBackupVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$DEPS" -Dpolaris.root="$ROOT" AutoBackupVerificationKt
