#!/usr/bin/env bash
# 审批档位验证（W-RT3）：危险操作「问多严」的三档规则有没有接对。
#
# 起因：审批此前只有「问 / 不问」两态，连续界面操作被弹窗打断十几次，
# 想清净又只能一刀切全放。档位的全部价值在两条纪律里——坏配置退「常规」
# 永不放大权限、全自动只放低风险组（shell / app_manage / git_write 必问）。
# 所以这里既查静态（接线没断、低风险组清单没被改宽），也真编真跑（规则没有反着写）。
#
# 移植说明：来自 runtime/ssh-backend-w5（旧包名 com.example.agentkit）。
# 本轮架构里状态持在 SettingsFacade 而不是 VM，故两条断言的落点随之改到 Facade 上；
# 另加一条「逐步确认连截图回合缓存也不用」——旧分支没有这个缓存，是本轮既有行为。
set -uo pipefail

cd "$(dirname "$0")/../.." || exit 1

TIER="core/src/main/java/com/beichen/polaris/core/agent/ApprovalTier.kt"
GROUPING="core/src/main/java/com/beichen/polaris/core/agent/ApprovalGrouping.kt"
CONFIG="core/src/main/java/com/beichen/polaris/core/ConfigStore.kt"
VM="app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt"
FACADE="app/src/main/java/com/beichen/polaris/ui/SettingsFacade.kt"
SCREEN="app/src/main/java/com/beichen/polaris/ui/SettingsScreen.kt"
SCOPE="core/src/main/java/com/beichen/polaris/core/agent/ApprovalScope.kt"
WORDS="core/src/main/java/com/beichen/polaris/core/agent/UiDangerWords.kt"
CATALOG="core/src/main/java/com/beichen/polaris/core/tool/ToolCatalog.kt"
SCREEN_TEXT="app/src/main/java/com/beichen/polaris/automation/UiScreenText.kt"
DANGER_STEP="app/src/main/java/com/beichen/polaris/ui/ApprovalDangerStep.kt"
DEVICE_CTX="app/src/main/java/com/beichen/polaris/automation/DeviceContextStore.kt"

PASS=0
FAIL=0

pass() { PASS=$((PASS + 1)); printf '  PASS  %s\n' "$1"; }
fail() { FAIL=$((FAIL + 1)); printf '  FAIL  %s\n' "$1"; }

has() {
    local name="$1" file="$2" needle="$3"
    if grep -qF -- "$needle" "$file" 2>/dev/null; then pass "$name"; else fail "$name（缺：$needle）"; fi
}

hasnt() {
    local name="$1" file="$2" needle="$3"
    if grep -qF -- "$needle" "$file" 2>/dev/null; then fail "$name（不该出现：$needle）"; else pass "$name"; fi
}

echo "== 静态：结构 =="

if [ -f "$TIER" ]; then pass "档位规则存在"; else fail "档位规则缺失：$TIER"; fi

# 与 LocalDeviceRules / ResourcePlan 同一条纪律：规则层必须纯 Kotlin，行为断言才编得过、跑得动。
hasnt "规则层不依赖 Android" "$TIER" "import android."

echo "== 静态：三档与坏配置纪律（改语义必须同步改这里） =="

has "三档齐全" "$TIER" "val ALL_MODES: List<String> = listOf(STRICT, STANDARD, AUTO)"
has "逐步确认：会话白名单也失效" "$TIER" "STRICT -> false"
has "坏配置回常规（normalize）" "$TIER" "fun normalize(mode: String?): String = if (mode != null && mode in ALL_MODES) mode else STANDARD"

# 全自动的边界是安全底线：清单里出现高风险组 = 配置坏了比修复前更危险。
# 2026-12-01：第 2 档改成「智能审核」，第 3 档改成「只放可记忆的」——断言随之重写。
# 判据从「清单里有没有某组」改成两条更本质的：
#   ① 第 3 档的放行条件是 memorizable（不可逆操作永远不会被静默放行）；
#   ② 第 2 档必须同时满足「在放行清单里」和「可记忆」（只塞组 = rm -rf 静默执行，见坑一）。
has "完全放权：只放可记忆的授权" "$TIER" "AUTO -> memorizable"
has "智能审核：组与记忆两道门" "$TIER" "memorizable && group in SMART_ALLOW_GROUPS"
has "放行清单含界面操作组" "$TIER" "ApprovalGrouping.GROUP_UI_ACTION,"
has "放行清单含普通 shell 组" "$TIER" "ApprovalGrouping.GROUP_SHELL,"
has "放行清单含纯读组" "$TIER" "ApprovalGrouping.GROUP_SHELL_READ,"
hasnt "阶段常量不再出现 AUTO_ALLOW_GROUPS" "$TIER" "AUTO_ALLOW_GROUPS"
# 截图与外发不进第 2 档：前者因为 App 级隐身没做，后者因为 http_request 是唯一外发通道。
sed -n '/val SMART_ALLOW_GROUPS/,/^    )/p' "$TIER" > /tmp/_smart_set.txt
if grep -q 'GROUP_UI_SCREENSHOT' /tmp/_smart_set.txt 2>/dev/null; then
    fail "第 2 档放行了截图组（App 级隐身未做，等于把银行页交给模型）"
else
    pass "第 2 档不放行截图组"
fi
if grep -q 'GROUP_NETWORK' /tmp/_smart_set.txt 2>/dev/null; then
    fail "第 2 档放行了外发组（http_request 是唯一外发通道，审计 F1）"
else
    pass "第 2 档不放行外发组"
fi

# 读屏与截图必须分属两组：共用一组时，第 2 档要么放行截图（银行页进模型），
# 要么每轮看屏幕都弹一张「ui_tree / {}」的空卡片（真机 2026-12-02）。
if grep -q 'CatalogTool("ui_tree", "ui", Capability.DANGEROUS, Approval.UI_READ)' "$CATALOG"; then
    pass "ui_tree 归读屏组（只读，与截图分开）"
else
    fail "ui_tree 没归 UI_READ —— 与截图共用一组会让第 2 档不是多弹窗就是放行截图"
fi

echo "== 静态：接线 =="
has "设置项存在" "$CONFIG" "approval_tier"
has "配置层坏值出口指向 normalize" "$CONFIG" "ApprovalTier.normalize"
has "状态持在 SettingsFacade" "$FACADE" "ApprovalTier.normalize(configStore.approvalTier())"
has "Facade 有 setter" "$FACADE" "fun setApprovalTier(mode: String)"
has "视图模型有状态" "$VM" "approvalTier: StateFlow<String>"
has "视图模型有 setter" "$VM" "fun setApprovalTier"
# 传的是归组键而不是 grant.key：shell 的 key 带命令前缀，拿 key 比集合永远不等。
# 第三个参数是 grant.memorizable：不可逆操作的授权在这一层就被挡在免问之外。
has "审批入口走档位判定" "$VM" "ApprovalTier.shouldSkipDialog(mode, group, grant.memorizable, ApprovalScope.allows(grant, sessionAllowed))"
has "审批入口取归组键" "$VM" "var group = ApprovalGrouping.groupOf(toolName)"
# 逐步确认档下截图回合缓存要失效，否则「每次都问」名不副实。
has "逐步确认不用截图回合缓存" "$VM" "mode != ApprovalTier.STRICT &&"
has "设置页有档位单选" "$SCREEN" "setApprovalTier"

# 界面高危（转账/付款）的规则与「永不可记忆」由 core 的 JUnit 真编真跑钉着
# （`UiDangerApprovalTest`）：在哪一档生效、能不能被白名单放行，都调用被测函数验证。

# 「前台=?」的修复（2026-12-02）：MEIZU 20 的无障碍树常年为空，包名只能从窗口
# 事件那条路补。三条一起钉——少一条，日志就会退回「读到了字但不知道读的是哪个应用」，
# 而 App 级隐身（银行页不进模型）正卡在这个包名上。
has "读屏包名回落到窗口事件记录" "$SCREEN_TEXT" "DeviceContextStore.foregroundPackageFresh()"
has "包名优先级收敛到一个纯函数" "$SCREEN_TEXT" "internal fun pickPkg("
has "审批日志同时打应用名与包名" "$DANGER_STEP" "snap.describeForeground()"
has "窗口事件记录带时间戳（旧记录不当证据）" "$DEVICE_CTX" "private var foregroundAt"

echo "== 行为：规则真编真跑（有 kotlinc 才跑，CI 里由 gradle 真编） =="

if command -v kotlinc >/dev/null 2>&1; then
    TMP="$(mktemp -d)"
    cat > "$TMP/stubs.kt" <<'EOF'
// 行为断言专用最小桩：只补齐 ApprovalTier.kt 引用的归组常量，判定逻辑一律真实实现。
package com.beichen.polaris.core.agent

object ApprovalGrouping {
    const val GROUP_UI_ACTION = "ui_action"
    const val GROUP_UI_DESTRUCTIVE = "ui_destructive"
    const val GROUP_UI_READ = "ui_read"
    const val GROUP_UI_SCREENSHOT = "ui_screenshot"
    const val GROUP_APP_MANAGE = "app_manage"
    const val GROUP_FILE_WRITE = "file_write"
    const val GROUP_GIT_WRITE = "git_write"
    const val GROUP_GIT_READ = "git_read"
    const val GROUP_DEVICE_OUTPUT = "device_output"
    const val GROUP_SHELL = "shell"
    const val GROUP_SHELL_READ = "shell_read"
    const val GROUP_SHELL_DESTRUCTIVE = "shell_destructive"
    const val GROUP_SHELL_ELEVATED = "shell_elevated"
    const val GROUP_SHELL_UNMEMORIZABLE = "shell_unmemorizable"
    const val GROUP_NETWORK = "network"
    const val GROUP_PRIVATE_READ = "private_read"
}
EOF
    cat > "$TMP/check.kt" <<'EOF'
import com.beichen.polaris.core.agent.ApprovalTier
import com.beichen.polaris.core.agent.ApprovalGrouping
var pass = 0; var fail = 0
fun ok(c: Boolean, n: String) { if (c) { pass++; println("  PASS  $n") } else { fail++; println("  FAIL  $n") } }
fun main() {
// 逐步确认：一律问（会话白名单也失效）
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.STRICT, ApprovalGrouping.GROUP_UI_ACTION, true, true) == false, "逐步确认：低风险组也弹窗")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.STRICT, ApprovalGrouping.GROUP_SHELL, true, true) == false, "逐步确认：允许过也弹窗")

// 智能审核：只问危险的（2026-12-01 起第 2 档真的会放行界面与普通命令）
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.STANDARD, ApprovalGrouping.GROUP_UI_ACTION, true, false) == true, "智能审核：界面操作不问")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.STANDARD, ApprovalGrouping.GROUP_SHELL, true, false) == true, "智能审核：普通 shell 不问")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.STANDARD, ApprovalGrouping.GROUP_SHELL_READ, true, false) == true, "智能审核：只读命令不问")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.STANDARD, ApprovalGrouping.GROUP_FILE_WRITE, true, false) == true, "智能审核：文件写入不问（有自动备份）")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.STANDARD, ApprovalGrouping.GROUP_APP_MANAGE, true, false) == false, "智能审核：应用装卸仍问")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.STANDARD, ApprovalGrouping.GROUP_GIT_WRITE, true, false) == false, "智能审核：GitHub 提交仍问")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.STANDARD, ApprovalGrouping.GROUP_NETWORK, true, false) == false, "智能审核：外发仍问")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.STANDARD, ApprovalGrouping.GROUP_UI_READ, true, false) == true, "智能审核：读屏不问（只读，本机 OCR）")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.STANDARD, ApprovalGrouping.GROUP_UI_SCREENSHOT, true, false) == false, "智能审核：截图仍问（App 级隐身未做）")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.STANDARD, ApprovalGrouping.GROUP_UI_DESTRUCTIVE, true, false) == false, "智能审核：转账必问")

// 坑一：只把组塞进清单、不叠 memorizable，rm -rf 会被第 2 档直接放行
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.STANDARD, ApprovalGrouping.GROUP_SHELL_DESTRUCTIVE, true, false) == false, "坑一：破坏性 shell 即使可记忆也不放行")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.STANDARD, ApprovalGrouping.GROUP_SHELL, false, false) == false, "坑一：不可记忆的普通 shell（提权）不放行")

// 完全放权：不问重复动作，只留不可记忆的那几类
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.AUTO, ApprovalGrouping.GROUP_UI_ACTION, true, false) == true, "完全放权：界面操作不问")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.AUTO, ApprovalGrouping.GROUP_UI_SCREENSHOT, true, false) == true, "完全放权：截图不问")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.AUTO, ApprovalGrouping.GROUP_APP_MANAGE, true, false) == true, "完全放权：装应用不问（可重装）")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.AUTO, ApprovalGrouping.GROUP_GIT_WRITE, true, false) == true, "完全放权：push 不问")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.AUTO, ApprovalGrouping.GROUP_SHELL_DESTRUCTIVE, false, false) == false, "完全放权：删文件仍问一次")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.AUTO, ApprovalGrouping.GROUP_SHELL_ELEVATED, false, false) == false, "完全放权：提权仍问一次")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.AUTO, ApprovalGrouping.GROUP_UI_DESTRUCTIVE, false, false) == false, "完全放权：高危界面授权不可记忆，不放行")
ok(ApprovalTier.shouldSkipDialog(ApprovalTier.AUTO, "mcp:some_tool", false, false) == false, "完全放权：MCP 工具仍问一次")

// 坏配置退常规，永不放大权限
ok(ApprovalTier.normalize("写坏的值") == ApprovalTier.STANDARD, "坏配置：回常规")
ok(ApprovalTier.normalize(null) == ApprovalTier.STANDARD, "未设置：回常规")
ok(ApprovalTier.normalize("") == ApprovalTier.STANDARD, "空串：回常规")
ok(ApprovalTier.normalize("AUTO") == ApprovalTier.AUTO, "合法值原样通过")
ok(ApprovalTier.normalize("strict") == ApprovalTier.STANDARD, "大小写不匹配也算坏配置（不猜）")
println("RESULT: PASS=$pass FAIL=$fail")
if (fail > 0) kotlin.system.exitProcess(1)
}
EOF
    # 目录模式 java -cp "$TMP" 缺 kotlin-stdlib → JVM 静默崩（stderr 被吞，OUT 为空被判红）。
    # 改 -include-runtime jar 自包含，环境无关。
    if kotlinc "$TMP/stubs.kt" "$TIER" "$TMP/check.kt" -d "$TMP/check.jar" -include-runtime >/dev/null 2>&1; then
        OUT=$(java -jar "$TMP/check.jar" 2>/dev/null)
        echo "$OUT"
        grep -q "FAIL=0" <<<"$OUT" && pass "行为断言全过" || fail "行为断言有红"
    else
        fail "行为断言编译失败"
    fi
    rm -rf "$TMP"
else
    echo "  SKIP  本机无 kotlinc，行为断言交 CI（静态断言已全跑）"
fi

echo
echo "TOTAL: PASS=$PASS FAIL=$FAIL"
[ "$FAIL" -eq 0 ] || exit 1
