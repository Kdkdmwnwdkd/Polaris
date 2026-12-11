#!/usr/bin/env bash
# 技能库拆分验证：技能装载/导入/授权只剩一个入口（SkillController），且接线没接歪。
#
# 为什么这个 harness 只能做静态断言：
# 这一域的第一行就是 `ImportedSkillRepository(app)`，要真 Application 才跑得动；
# JVM harness 起不来。所以判据落在「谁还在自己装技能」和「转发有没有断」——
# 这两类恰好是拆分最容易出的错，而且**编译能过、界面能跑、功能却悄悄退化**：
#   · 有人又在 VM 里 new 一个仓库 → 两个实例各读各的目录，装完一边刷新一边不刷新；
#   · 转发漏了一个方法 → 界面上那个按钮点了没反应，别处一切正常；
#   · 市场装完不回调技能刷新 → 技能中心显示的还是旧列表，用户以为插件没装上。
set -uo pipefail

cd "$(dirname "$0")/../.." || exit 1

CTL="app/src/main/java/com/beichen/polaris/ui/SkillController.kt"
VM="app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt"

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
# 同 hasnt，但只看非注释行：文件头要写「从 ChatViewModel 搬出」，
# 那是交代来历，不是依赖。把注释也算进去，这条断言就只能一直红着被人忽略。
hasnt_code() {
    local name="$1" file="$2" needle="$3"
    if grep -vE '^[[:space:]]*(//|\*|/\*)' "$file" 2>/dev/null | grep -qF -- "$needle"; then
        fail "$name（代码里出现了：$needle）"
    else
        pass "$name"
    fi
}

echo "== 存在性与单一入口 =="
if [ -f "$CTL" ]; then pass "SkillController 存在"; else fail "SkillController 缺失：$CTL"; fi
has "控制器负责装载（assets + filesDir）" "$CTL" "SkillLoader.loadAll(app)"
# 反例比正例重要：装载若在两地各有一份，谁先谁后取决于初始化顺序，
# 而顺序会随字段排列漂移——这种 bug 只在慢设备上偶发。
hasnt "VM 不再自己装载技能" "$VM" "SkillLoader.loadAll(app)"
hasnt "VM 不再自建技能仓库" "$VM" "ImportedSkillRepository(app)"
hasnt "VM 里不再有第二条导入路径" "$VM" "importRepo.installZip"

echo "== 接线：市场 / 工具装配 / 契约 =="
# 市场装/卸完必须刷新技能快照，否则技能中心停在旧列表。
has "市场装完回调技能刷新" "$VM" "skillsCtl::reload"
# 技能工具（Skill 脚本调工具的那条路）必须用同一份快照与导入集合。
has "工具装配读同一份快照" "$VM" "skills = { skillsCtl.snapshot() }"
has "工具装配用同一份导入集合" "$VM" "importedIds = { skillsCtl.importedIds() }"
has "工具装配的安装走控制器" "$VM" "install = { bytes -> skillsCtl.install(bytes) }"
has "工具装配的卸载走控制器" "$VM" "uninstall = { id -> skillsCtl.removeInstalled(id) }"

# 契约的六个动作一个都不能漏转发：漏了就是「按钮点了没反应」，
# 编译不报错、别处一切正常，只有点到那个按钮的人知道。
has "转发 importFromUrl" "$VM" "override fun importFromUrl(url: String) = skillsCtl.importFromUrl(url)"
has "转发 importDemo" "$VM" "override fun importDemo() = skillsCtl.importDemo()"
has "转发 importFromFile" "$VM" "fun importFromFile(bytes: ByteArray) = skillsCtl.importFromFile(bytes)"
has "转发 importFromUri" "$VM" "override fun importFromUri(uri: Uri) = skillsCtl.importFromUri(uri)"
has "转发 uninstallSkill" "$VM" "override fun uninstallSkill(id: String) = skillsCtl.uninstall(id)"
has "转发 setScriptAuthorization" "$VM" "skillsCtl.setScriptAuthorization(id, allow)"
has "skillInfos 仍由契约暴露" "$VM" "override val skillInfos: StateFlow<List<SkillUiInfo>> get() = skillsCtl.skillInfos"
has "importStatus 仍由契约暴露" "$VM" "override val importStatus: StateFlow<String?> get() = skillsCtl.importStatus"

echo "== 启动分段不丢 =="
# `fields` / `skills` 两刀是启动观测的分界：搬文件时最容易顺手丢掉，
# 丢了不会报错，只是「技能装载」这项从启动明细里消失，慢启动再也归因不到它。
has "fields 分界保留" "$CTL" 'startup.mark("fields")'
has "skills 分界保留" "$CTL" 'startup.mark("skills")'

echo "== 反向依赖 =="
# 控制器不该知道 VM 存在；它一旦能反向拿到 VM，拆出去就白拆了（又会开始长会话逻辑）。
hasnt_code "控制器不引用 VM" "$CTL" "ChatViewModel"

echo "== 自检：断言本身有效 =="
# 上面那条「不引用 VM」是 hasnt_code 判的。如果过滤规则写坏（比如把整行都当注释排除），
# 它会永远绿——而它守的恰恰是「拆出去的东西别又长回去」。所以拿一个已知坏样本走一遍。
T="$(mktemp)"
printf 'val leaked: ChatViewModel? = null\n' > "$T"
if grep -vE '^[[:space:]]*(//|\*|/\*)' "$T" | grep -qF "ChatViewModel"; then
    pass "自检：已知坏样本能被判出"
else
    fail "自检：过滤规则失效，「不引用 VM」是假绿"
fi
rm -f "$T"

echo
echo "SKILL-CONTROLLER: PASS=$PASS FAIL=$FAIL"
if [ "$FAIL" -gt 0 ]; then exit 1; fi
