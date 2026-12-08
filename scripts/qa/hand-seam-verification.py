#!/usr/bin/env python3
"""手 seam 判据：**工具说动作，不说命令**（总表 §5.2 第二块 / §9.6 第 1 条）。

## 这条补的是什么

`runOnService` 原来收一个 `shizukuCommand: (() -> String)?` 的 lambda，
每个工具自己拼 `"input tap $x $y"`。两种坏法都不会报错：

1. **新动作无处安放**：以后要给 `input` 加长按时长、要换 AppFunction 通道，
   得把 5 个工具的 lambda 全改一遍，改漏的那个在真机上表现是「点了没反应」。
2. **能力表散落**：想知道「shell 这只手能不能送中文」，得读 5 个文件；
   而 `input text 你好` 是**静默丢弃**，代码里看不出来。

收进 `core/hand/ShellCommand.kt` 之后，判据要做的是防止**回潮**——
下一个人图省事又在自己工具里写一句命令字符串，编译、单测、真机全都不响。

## 三条判据

- H1：app 层不得出现 shell `input` 命令字面量（命令只在 `core/hand/ShellCommand.kt` 里生成）。
- H2：调 `runOnService` 的工具必须显式给出 `action =`（null 也要写，表示「这只手做不了」）。
- H3：`ShellCommand.of` 必须逐条列出每个动作，**不得用 `else ->` 兜底**——
  `else` 能让新动作直接编译通过，却永远拿不到命令。
- H4：`app_launch` 必须留着 uri / DeepLink 这条路（参数 + 说明 + 系统提示），
  否则「接口优先、UI 兜底」的排序会被悄悄删回「只会点界面」。

退出码：0 合规；1 有回潮；3 环境不具备。
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
APP_SRC = ROOT / "app/src/main/java/com/beichen/polaris"
SHELL_COMMAND = ROOT / "core/src/main/java/com/beichen/polaris/core/hand/ShellCommand.kt"

# `input` 命令的四种形态。加新子命令时同步加这里——这张表就是「什么算手拼命令」的真源。
COMMAND_PATTERNS = [
    '"input tap',
    '"input swipe',
    '"input text',
    '"input keyevent',
]

CLASS_RE = re.compile(r"^(?:internal\s+|private\s+|open\s+|abstract\s+)*class\s+(\w+)", re.M)


def split_classes(text: str):
    marks = [(m.start(), m.group(1)) for m in CLASS_RE.finditer(text)]
    out = []
    for i, (pos, name) in enumerate(marks):
        end = marks[i + 1][0] if i + 1 < len(marks) else len(text)
        out.append((name, text[pos:end]))
    return out


def main() -> int:
    if not APP_SRC.is_dir() or not SHELL_COMMAND.exists():
        print(f"SKIP 找不到源码树：{APP_SRC} / {SHELL_COMMAND}", file=sys.stderr)
        return 3

    fails: list[str] = []
    checked_tools = 0

    # ---- H1：命令字面量只许出现在 seam 自己那里 ----
    for path in sorted(APP_SRC.rglob("*.kt")):
        text = path.read_text(encoding="utf-8", errors="replace")
        rel = path.relative_to(ROOT)
        for pat in COMMAND_PATTERNS:
            if pat in text:
                line = text[: text.index(pat)].count("\n") + 1
                fails.append(f"{rel}:{line} 自己拼了命令 {pat}…（应该改成 action = HandAction.…）")

    # ---- H2：调 runOnService 的工具必须显式给 action ----
    for path in sorted(APP_SRC.rglob("*.kt")):
        text = path.read_text(encoding="utf-8", errors="replace")
        rel = path.relative_to(ROOT)
        for name, block in split_classes(text):
            if "runOnService(" not in block:
                continue
            checked_tools += 1
            if "action = " not in block:
                fails.append(f"{rel}:{name} 调了 runOnService 但没给 action（兜底通道不知道该做什么）")

    if checked_tools == 0:
        # 一个都没扫到说明识别失效了，这比红更危险：它会永远绿。
        fails.append("没扫到任何 runOnService 调用点——类切分或方法名改过了")

    # ---- H3：动作清单必须穷举，不许 else 兜底 ----
    src = SHELL_COMMAND.read_text(encoding="utf-8")
    start = src.find("fun of(action: HandAction)")
    end = src.find("fun keyCodeFor", start)
    body = src[start:end] if start >= 0 and end > start else ""
    if not body:
        fails.append("找不到 ShellCommand.of 的函数体（方法被改名或挪走了？）")
    else:
        if re.search(r"\belse\s*->", body):
            fails.append("ShellCommand.of 里有 else -> 兜底：新动作会编译通过但永远拿不到命令")

        # 逐支解析：名字列表 + 该支返回什么。
        # 只查「名字在不在」不够——把 LongPress 改成 `-> null` 名字仍在，
        # 长按会静默退回无障碍、shell 上直接不可用，编译与单测都不响。
        branches: dict[str, str] = {}
        for seg in re.split(r"\n\s*is HandAction\.", body)[1:]:
            head, _, rest = seg.partition("->")
            names = [n.strip() for n in head.replace("HandAction.", "").split(",") if n.strip()]
            ret = rest.strip().split("\n")[0].strip()
            for n in names:
                branches[n] = ret

        # 期望表：这张表就是「调试通道这只手到底会做什么」的规格。
        # 加新动作时**必须**同时决定它落在哪一边，否则判据红。
        MUST_WORK = ["Tap", "LongPress", "Swipe", "TypeText", "Key"]
        MUST_REFUSE = ["TapNode", "ReadTree"]
        for a in MUST_WORK:
            if a not in branches:
                fails.append(f"ShellCommand.of 少了 {a} 这一支（新动作会静默没有命令）")
            elif branches[a] == "null":
                fails.append(f"ShellCommand.of 把 {a} 写成了 null——调试通道明明做得到，只是没人写")
        for a in MUST_REFUSE:
            if a not in branches:
                fails.append(f"ShellCommand.of 少了 {a} 这一支（新动作会静默没有命令）")
            elif branches[a] != "null":
                fails.append(f"ShellCommand.of 让 {a} 返回了非 null——这只手读不了界面，命令发出去也不会有结果")

    # ---- H4：接口优先这条路不能悄悄消失 ----
    app_ctl = ROOT / "app/src/main/java/com/beichen/polaris/tools/AppControlTools.kt"
    prompt = ROOT / "core/src/main/java/com/beichen/polaris/core/DefaultPrompt.kt"
    if app_ctl.exists():
        t = app_ctl.read_text(encoding="utf-8")
        seg = t[t.find("class AppLaunchTool"):] if "class AppLaunchTool" in t else ""
        if not seg:
            fails.append("找不到 AppLaunchTool（改名了？H4 的检查位置要跟着改）")
        else:
            if 'JsonSchema.prop(\n            "uri"' not in seg and '"uri"' not in seg:
                fails.append("app_launch 没有 uri 参数：DeepLink 直达这条路易被删掉")
            if "DeepLink" not in seg:
                fails.append("app_launch 的描述里没有 DeepLink：模型不会想到可以直达")
    if prompt.exists() and "DeepLink" not in prompt.read_text(encoding="utf-8"):
        fails.append("系统提示里没有 DeepLink：接口优先的排序只在工具里说，模型看不到")

    for f in fails:
        print(f"  ❌ {f}")
    if fails:
        print(f"\n手 seam：{checked_tools} 个工具，{len(fails)} 处不合规")
        return 1

    print(f"手 seam：{checked_tools} 个工具全部通过（只说动作；命令生成只在 ShellCommand 一处）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
