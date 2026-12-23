#!/usr/bin/env bash
# =============================================================================
# scripts/qa/device/background-screen-spike.sh —— §11.21.12 第 6 条 / §11.17.6(4)
#                                                 背景屏 spike 的**设备预检 + 报告骨架**
#
# 只做两件事：
#   1) 把「这台手机能不能开始跑最小验证」的前置条件抓成证据（AUTO 项直接判 PASS/FAIL/WARN）；
#   2) 生成一份待填的真机报告（SEMI / MANUAL 留给人：没勾就是没测，不是通过）。
#
# 它**不建虚拟屏、不启动第三方 App、不改系统设置**——真正的「用已有 shell 通道
# 建一块虚拟屏 + 截一张图」最小验证入口，要在本预检与方案评审之后另行实现（见
# docs/research/14-background-screen-spike-2026-12-23.md §4）。
#
# 用法：
#   ADB=adb bash scripts/qa/device/background-screen-spike.sh
#   ADB=adb bash scripts/qa/device/background-screen-spike.sh --out qa-logs --pkg com.beichen.polaris
#
# 退出码：0 = 所有 AUTO 硬项通过；1 = 有 AUTO 硬项失败；2 = 没有可用设备 / 找不到 adb
#         （2 不是通过：它表示这份设备上什么都没测。）
# =============================================================================
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../../.." && pwd)"
cd "$ROOT" || exit 1

ADB=${ADB:-adb}
PKG=${PKG:-com.beichen.polaris}
OUT_DIR=${OUT_DIR:-qa-logs}

while [ $# -gt 0 ]; do
  case "$1" in
    --out) OUT_DIR=${2:-}; shift 2 ;;
    --pkg) PKG=${2:-}; shift 2 ;;
    -h|--help) sed -n '2,22p' "$0"; exit 0 ;;
    *) echo "未知参数：$1（--out / --pkg）" >&2; exit 64 ;;
  esac
done

command -v "$ADB" >/dev/null 2>&1 || { echo "SKIP  找不到 adb：$ADB（用 ADB=/path/to/adb 指定）"; exit 2; }
printf '%s' "$PKG" | grep -qE '^[A-Za-z0-9._]+$' || { echo "包名不合法：$PKG" >&2; exit 64; }

SERIALS=$("$ADB" devices 2>/dev/null | tr -d '\r' | sed -n '2,$s/[[:space:]][[:space:]]*device$//p')
if [ -z "$SERIALS" ]; then
  echo "SKIP  没有可用设备（adb devices 为空）"
  echo "      真机清单：docs/qa/背景屏-spike-真机清单-v1.md"
  echo "      接上设备后重跑本脚本；当前不能给出任何结论（COVERAGE INCOMPLETE）。"
  exit 2
fi

mkdir -p "$OUT_DIR"
STAMP=$(date +%Y%m%d-%H%M%S)
overall_hard_fail=0

# 单台设备的 adb 封装：统一 20 秒超时 + 去掉 \r（与 matrix.sh 同一口径，防止断连时挂死）
adb_s() { timeout 20 "$ADB" -s "$1" "${@:2}" 2>&1 | tr -d '\r'; }

for S in $SERIALS; do
  brand=$(adb_s "$S" shell getprop ro.product.manufacturer | tr -d '[:space:]')
  model=$(adb_s "$S" shell getprop ro.product.model | tr -d '[:space:]')
  sdk=$(adb_s "$S" shell getprop ro.build.version.sdk | tr -d '[:space:]')
  rel=$(adb_s "$S" shell getprop ro.build.version.release | tr -d '[:space:]')
  rom=$(adb_s "$S" shell getprop ro.build.display.id | tr -d '[:space:]')

  slug=$(printf '%s' "${model:-device}" | tr -cd 'A-Za-z0-9._-')
  [ -n "$slug" ] || slug=device
  report="$OUT_DIR/background-screen-spike-${slug}-${sdk:-unknown}-${STAMP}.md"

  HARD_FAIL=0
  WARN=0
  rows=""
  ev=""

  add_row() { # id check verdict detail
    local detail="${4//|/\\|}"
    rows="${rows}| ${1} | ${2} | **${3}** | ${detail} |"$'\n'
    case "$3" in
      FAIL) HARD_FAIL=$((HARD_FAIL + 1)) ;;
      WARN) WARN=$((WARN + 1)) ;;
    esac
  }

  # ---------------------------------------------------------------- S1 API 级别
  case "$sdk" in
    ''|*[!0-9]*)
      add_row S1 "Android 11+（API ≥ 30）" FAIL "读不到 ro.build.version.sdk"
      ;;
    *)
      if [ "$sdk" -ge 30 ]; then
        add_row S1 "Android 11+（API ≥ 30）" PASS "API $sdk（Android ${rel:-?}）"
      else
        add_row S1 "Android 11+（API ≥ 30）" FAIL "API $sdk（Android ${rel:-?}）低于 30；对面 README 也明确 Android 11 以下不做"
      fi
      ;;
  esac

  # ---------------------------------------------------------------- S2 低内存 / Go
  lowram=$(adb_s "$S" shell getprop ro.config.low_ram | tr -d '[:space:]')
  chars=$(adb_s "$S" shell getprop ro.build.characteristics | tr -d '[:space:]')
  if [ "$lowram" = "true" ]; then
    add_row S2 "非低内存 / 非 Android Go" FAIL "ro.config.low_ram=true（对面 README 明确低内存设备与 Android Go 不支持）"
  else
    add_row S2 "非低内存 / 非 Android Go" PASS "low_ram=${lowram:-unset}；characteristics=${chars:-unset}"
  fi

  # ---------------------------------------------------------------- S3 shell 身份
  uid=$(adb_s "$S" shell id -u | tr -d '[:space:]')
  case "$uid" in
    2000) add_row S3 "adb shell 身份 = uid 2000" PASS "id -u=2000（与 Shizuku UserService 同一身份）" ;;
    0)    add_row S3 "adb shell 身份 = uid 2000" WARN "id -u=0（root adb）：能跑，但结果不代表普通 shell 通道" ;;
    *)    add_row S3 "adb shell 身份 = uid 2000" WARN "id -u=${uid:-?}（不是 2000）：本机 adb 身份特殊，记录但别当成标准硬件" ;;
  esac

  # ---------------------------------------------------------------- S4 系统命令
  cmd_missing=$(adb_s "$S" shell 'for c in app_process am input pm; do command -v $c >/dev/null 2>&1 || echo $c; done' | tr '\n' ' ')
  if [ -n "${cmd_missing// /}" ]; then
    add_row S4 "系统命令齐全（app_process / am / input / pm）" FAIL "缺：$cmd_missing"
  else
    add_row S4 "系统命令齐全（app_process / am / input / pm）" PASS "四个命令都在"
  fi

  # ---------------------------------------------------------------- S5 被测包 + APK 可读
  pm_path=$(adb_s "$S" shell "pm path $PKG" | sed -n '1p')
  apk=${pm_path#package:}
  if [ -z "$pm_path" ] || [ "$apk" = "$pm_path" ]; then
    add_row S5 "被测包已安装、APK 可被 shell 读" FAIL "pm path $PKG 无输出（先安装一版北辰，或把 --pkg 指向本机已装包名）"
  elif adb_s "$S" shell "test -r '$apk' && echo readable" | grep -q readable; then
    add_row S5 "被测包已安装、APK 可被 shell 读" PASS "$apk"
  else
    add_row S5 "被测包已安装、APK 可被 shell 读" WARN "已安装但 shell 读不到 APK（$apk）：若走 app_process + APK classpath 会失败，只能走 Shizuku UserService"
  fi

  # ---------------------------------------------------------------- S6 input -d
  input_help=$(adb_s "$S" shell "input 2>&1 | head -20")
  if printf '%s' "$input_help" | grep -q -- '-d'; then
    add_row S6 "input 支持 -d（定向到指定屏）" PASS "帮助文本里出现 -d"
  else
    add_row S6 "input 支持 -d（定向到指定屏）" WARN "帮助文本未见 -d：点击/滑动定向可能要走 hidden InputManager（记为待验证）"
  fi

  # ---------------------------------------------------------------- S7 am start --display
  am_help=$(adb_s "$S" shell "am help 2>&1 | head -80")
  if printf '%s' "$am_help" | grep -q -- '--display'; then
    add_row S7 "am start 支持 --display" PASS "帮助文本里出现 --display"
  else
    add_row S7 "am start 支持 --display" WARN "am help 未见 --display（或该版本帮助没列全）：上屏方式留待最小验证确认"
  fi

  # ---------------------------------------------------------------- S8 Shizuku 系（可选通道）
  shizuku_pkgs=$(adb_s "$S" shell "pm list packages" | grep -E 'package:(moe\.shizuku\.privileged\.api|com\.rosan\.sui)$' | sed 's/^package://' | tr '\n' ' ')
  if [ -n "${shizuku_pkgs// /}" ]; then
    add_row S8 "Shizuku 系（可选 shell 通道）" INFO "已装：${shizuku_pkgs}（是否在跑/已授权要在 App 里看）"
  else
    add_row S8 "Shizuku 系（可选 shell 通道）" INFO "未装 Shizuku 系：本次只能走无线调试 ADB"
  fi

  # ---------------------------------------------------------------- S9 无线调试状态
  adb_wifi=$(adb_s "$S" shell "settings get global adb_wifi_enabled" | tr -d '[:space:]')
  tcp_port=$(adb_s "$S" shell getprop service.adb.tcp.port | tr -d '[:space:]')
  add_row S9 "无线调试 / ADB TCP 状态" INFO "adb_wifi_enabled=${adb_wifi:-null}；service.adb.tcp.port=${tcp_port:-unset}"

  # ---------------------------------------------------------------- S10 主屏参数与现有屏数
  wm_size=$(adb_s "$S" shell wm size | tail -1)
  wm_dens=$(adb_s "$S" shell wm density | tail -1)
  disp_n=$(adb_s "$S" shell "dumpsys display 2>/dev/null | grep -c 'DisplayDeviceInfo'" | tr -d '[:space:]')
  add_row S10 "主屏参数（虚拟屏按它取）" INFO "${wm_size:-?} / ${wm_dens:-?} / DisplayDeviceInfo 条数=${disp_n:-?}"

  # ---------------------------------------------------------------- S11 锁屏采样
  lock=$(adb_s "$S" shell "dumpsys window 2>/dev/null | grep -m1 -E 'mDreamingLockscreen|mShowingLockscreen|isStatusBarKeyguard'" | tr -d '\n')
  add_row S11 "当前锁屏状态（采样）" INFO "${lock:-读不到（版本差异，人工看主屏）}"

  # ---------------------------------------------------------------- S12 内存与落盘空间
  mem=$(adb_s "$S" shell "cat /proc/meminfo 2>/dev/null | head -1" | tr -d '\n')
  df_tmp=$(adb_s "$S" shell "df -k /data/local/tmp 2>/dev/null | tail -1" | tr -d '\n')
  add_row S12 "内存 / /data/local/tmp 空间" INFO "${mem:-?}；${df_tmp:-?}"

  # ---------------------------------------------------------------- S13 厂商已知前置
  brand_l=$(printf '%s' "$brand" | tr 'A-Z' 'a-z')
  case "$brand_l" in
    *xiaomi*|*redmi*|*poco*|*blackshark*)
      add_row S13 "ROM 已知前置（对面 README）" WARN "小米系：开发者选项需开「USB 调试（安全设置）」"
      ;;
    *oppo*|*oneplus*|*realme*)
      add_row S13 "ROM 已知前置（对面 README）" WARN "OPPO / 一加 / realme：需关「权限监控」"
      ;;
    *)
      add_row S13 "ROM 已知前置（对面 README）" INFO "品牌 ${brand:-?}：README 未点名额外开关，仍按清单逐项实测"
      ;;
  esac

  # ---------------------------------------------------------------- 写报告
  {
    echo "# 背景屏 spike 预检报告（§11.21.12 第 6 条 / §11.17.6(4)）"
    echo
    echo "- 采集时间：$(date '+%F %T')"
    echo "- adb 序列号：$S"
    echo "- 机型：${brand:-?} ${model:-?} / Android ${rel:-?}（API ${sdk:-?}）/ ${rom:-?}"
    echo "- 被测包：$PKG"
    if [ "$HARD_FAIL" -eq 0 ]; then
      echo "- 预检结论：**AUTO 硬项通过**（WARN ${WARN} 项，可进入人工项）"
    else
      echo "- 预检结论：**有 ${HARD_FAIL} 项 AUTO 硬项 FAIL**（先解决再进人工项）"
    fi
    echo
    echo "> 本报告只证明「前置条件」，**不证明**虚拟屏能建、能截、能点。最小验证结果填在 §B。"
    echo "> 方案与判据：\`docs/research/14-background-screen-spike-2026-12-23.md\`；操作清单：\`docs/qa/背景屏-spike-真机清单-v1.md\`。"
    echo
    echo "## A. AUTO 前置项"
    echo
    echo "| 项 | 检查 | 结果 | 证据 |"
    echo "|---|---|---|---|"
    printf '%s' "$rows"
    echo
    echo "## A2. 原始片段（供核对，不参与判定）"
    echo
    echo '```'
    echo "input help（前 8 行）："
    printf '%s\n' "$input_help" | sed -n '1,8p'
    echo "am help 中 --display 行："
    printf '%s\n' "$am_help" | grep -m3 -- '--display' || true
    echo '```'
    echo
    echo "## B. 人工项（未勾 = 没测，不算通过）"
    echo
    echo "### B1 通道与身份"
    echo
    echo "- [ ] 已开无线调试并配对（或已启动 Shizuku 并授权北辰）；记录实际走的通道：Shizuku / 无线 ADB"
    echo "- [ ] 已按本机品牌处理已知开关（小米系：「USB 调试（安全设置）」；OPPO/一加/realme：关「权限监控」）"
    echo "- [ ] **已关闭无障碍服务**（设置 → 无障碍 → 北辰 关），排除「其实是无障碍在干活」"
    echo
    echo "### B2 最小验证（等 spike 入口合入后执行；命令与输出贴这里）"
    echo
    echo "- [ ] 建屏：\`dumpsys display\` 出现新的虚拟屏；记下 displayId / 名称 / 宽高 / 密度"
    echo "- [ ] 上屏：目标 App 成功出现在虚拟屏上"
    echo "- [ ] 取帧：拿到 PNG（>0 字节、非纯黑）；记下首帧耗时与文件大小"
    echo "- [ ] 点击：一次 \`input -d <id> tap\`（或等价注入）能点中按钮、界面有变化"
    echo "- [ ] 释放：进程退出后 \`dumpsys display\` 无残留、主屏恢复正常"
    echo
    echo "### B3 焦点 / 锁屏 / 后台（Android 11–13 重点）"
    echo
    echo "- [ ] 主屏被抢焦点的时机与次数（按键 / 文字输入时）；主屏是否可感知地闪"
    echo "- [ ] 锁屏 30 秒再解锁后任务是否存活（11/12 预期会停，记录实际）"
    echo "- [ ] 切到别的 App、开省电模式 / 后台限制后虚拟屏是否被回收"
    echo
    echo "### B4 兼容性与归因"
    echo
    echo "- [ ] 记录被拒或异常的目标 App（检测开发者选项 / 无线调试的）"
    echo "- [ ] 失败时贴 logcat：\`adb logcat -d | grep -E \"VirtualDisplay|DisplayManager|polaris\" | tail -80\`"
    echo "- [ ] 资源：跑 5 分钟的内存峰值 / 机身温度 / 主屏卡顿体感"
    echo
    echo "## C. 结论（人工填，对应 research 14 §6）"
    echo
    echo "- 槽位（S1 11–12 / S2 14–15 / S3 国产 ROM）："
    echo "- 最小验证结果码（BGSPIKE PASS/FAIL code=…）："
    echo "- 判定：GO / NO-GO / 仅部分机型（圈一个并写一句依据）："
    echo "- 下一动作："
  } > "$report"

  if [ "$HARD_FAIL" -gt 0 ]; then
    overall_hard_fail=1
  fi
  echo "[$S] ${brand} ${model} API ${sdk}: AUTO 硬项失败=${HARD_FAIL} WARN=${WARN} → $report"
done

if [ "$overall_hard_fail" -ne 0 ]; then
  echo "RESULT: FAIL（有 AUTO 硬项未通过；先解决再进人工项）"
  exit 1
fi
echo "RESULT: PASS（AUTO 前置通过；**不等于**背景屏可用——人工项与最小验证仍未做）"
exit 0
