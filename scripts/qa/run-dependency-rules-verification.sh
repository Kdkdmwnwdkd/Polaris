#!/usr/bin/env bash
# §11.21.4 未做项 ④「语义依赖的人工表」QA 行为验证：编译 + 运行（纯 JVM，不加载 Android）。
#
# 编四个零 Android 源文件：Effects（内置规则表）、DependencyRules（校验/净化/合并/
# 序列化）、DependencyBook（落盘 + .bak 回退）、AtomicJsonFile（原子写）。
# 谁把 Context / 单例 / UI 塞进这条链，这个 runner 会先编译失败，算一道闸。
#
# 为什么必须有判据：用户规则只补不替、动作词太短会到处误报、删了没落盘会「重开又
# 回来」——三种坏法都不报错、不崩溃，只是提示默默变错或界面上说了不算。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-deprules

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
STDLIB=$KC_HOME/lib/kotlin-stdlib.jar
SER_PLUGIN=$KC_HOME/lib/kotlinx-serialization-compiler-plugin.jar
SERIALIZATION=$(ls /tmp/w7-jars/kotlinx-serialization-json-jvm-*.jar 2>/dev/null | head -1)
SER_CORE=$(ls /tmp/w7-jars/kotlinx-serialization-core-jvm-*.jar 2>/dev/null | head -1)
for j in "$KC_HOME/bin/kotlinc" "$SER_PLUGIN" "$SERIALIZATION" "$SER_CORE"; do
  if [ ! -f "$j" ]; then echo "FATAL: 缺少依赖 $j" >&2; exit 1; fi
done
DEPS=$STDLIB:$SERIALIZATION:$SER_CORE

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling dependency-rules harness ..."
"$KC_HOME/bin/kotlinc" -Xplugin="$SER_PLUGIN" -classpath "$DEPS" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/io/AtomicJsonFile.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/effects/Effects.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/effects/DependencyRules.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/effects/DependencyBook.kt" \
  "$ROOT/scripts/qa/DependencyRulesVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$DEPS" DependencyRulesVerificationKt
