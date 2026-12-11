#!/usr/bin/env python3
"""读屏接线判据：**每一个读屏入口都必须先过隐身边界**（总表 §7 第 7 条）。

## 这条补的是什么

`SensitiveScreenGuard` 2026-12-02 就接进了三条入口（`ui_tree` / `ui_screenshot` / OCR），
名单匹配也有单测。缺的从来不是「规则对不对」，而是**新增第四条入口时没人拦**：
只要新工具里写了一句 `takeScreenshotViaA11y()`，它就绕过了银行 / 支付类应用的隐身，
而这件事在编译、单测、真机上都**没有任何报错**——表现只是「那个工具能读到银行页面」。

所以判据不写「这三个文件里有没有守卫」，而是**扫全部工具类**：
凡是碰了读屏 API 的类，必须自己带守卫，且守卫在读之前。

## 为什么按类切而不是按文件

`UiAutomationTools.kt` 里住着 `ui_tree / ui_tap / ui_click` 好几个类。
按文件判会让 `ui_tap` 的读屏调用替 `ui_tree` 顶包：守卫删了也看不出来。

## 已知边界

- 只认 `READ_APIS` 里列的动作。新增读屏通道（例如录屏、UI 自动化框架）时，
  **必须同时加进这张表**，否则新入口天然免检。表在 `READ_APIS`，注释写清了为什么。
- 只做静态结构判断，不判断守卫内部逻辑（那由 `SensitiveAppsTest` 覆盖）。

退出码：0 全部合规；1 有入口没接守卫 / 守卫在读之后；3 环境不具备（找不到源码树）。
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SRC = ROOT / "app/src/main/java/com/beichen/polaris"

# 读屏动作。加新通道时**必须**同时加到这里——这张表就是「哪些调用算读屏」的单一真源。
READ_APIS = [
    "takeScreenshotViaA11y",   # 无障碍截图（ui_screenshot / OCR 的唯一通道）
    "rootInActiveWindow",      # 无障碍读树
    "ShellUiBackend.dumpTree", # 调试通道读树（Shizuku / 无线调试）
    "MediaProjectionManager",  # 已删；留着是为了有人把它加回来时立刻红
]

GUARD = "SensitiveScreenGuard.blockIfSensitive"
# 守卫自己当然不守卫自己。
EXEMPT_FILES = {"SensitiveScreenGuard.kt", "SensitiveApps.kt"}

CLASS_RE = re.compile(r"^(?:internal\s+|private\s+|open\s+|abstract\s+)*class\s+(\w+)", re.M)


def split_classes(text: str):
    """按 `class Xxx` 切块。返回 [(类名, 块文本)]。"""
    marks = [(m.start(), m.group(1)) for m in CLASS_RE.finditer(text)]
    out = []
    for i, (pos, name) in enumerate(marks):
        end = marks[i + 1][0] if i + 1 < len(marks) else len(text)
        out.append((name, text[pos:end]))
    return out


def main() -> int:
    if not SRC.is_dir():
        print(f"SKIP 找不到源码树：{SRC}", file=sys.stderr)
        return 3

    checked = 0
    fails: list[str] = []
    for path in sorted(SRC.rglob("*.kt")):
        if path.name in EXEMPT_FILES:
            continue
        text = path.read_text(encoding="utf-8", errors="replace")
        rel = path.relative_to(ROOT)
        for name, block in split_classes(text):
            # 只查「模型能调到的入口」= 实现了 AgentTool 的类。用接口判、不用名字后缀：
            # 服务 / 桥（AgentAccessibilityService、ShellUiBackend）是通道的实现，不该
            # 自己拦自己；而工具类叫不叫 *Tool 是命名习惯，不能当判据。
            if ": AgentTool" not in block:
                continue
            hit = next((a for a in READ_APIS if a in block), None)
            if hit is None:
                continue
            checked += 1
            tag = f"{rel}:{name}"
            if GUARD not in block:
                fails.append(f"{tag} 调用了 {hit}，但没有 {GUARD}")
                continue
            # 顺序只在 execute 方法体内比：构造参数的默认值（如 OcrTool 注入的
            # `takeScreenshotViaA11y()`）只是**定义通道**，真正的读发生在 execute 里。
            # 拿整个类块比会把「注入点」当成「已经读了」，误判成守卫太晚。
            body = block[block.index("fun execute"):] if "fun execute" in block else block
            reads = [i for i in (body.find(a) for a in READ_APIS) if i >= 0]
            if reads and body.index(GUARD) > min(reads):
                fails.append(f"{tag} 守卫在 {hit} 之后才执行（先读了才拦，等于没拦）")

    if checked == 0:
        # 一条都没扫到说明识别规则失效了，这比红更危险：它会永远绿。
        print("FAIL 没扫到任何读屏入口——READ_APIS 或类切分规则失效了")
        return 1

    for f in fails:
        print(f"  ❌ {f}")
    if fails:
        print(f"\n读屏接线：{checked} 个入口，{len(fails)} 个不合规")
        return 1

    print(f"读屏接线：{checked} 个入口全部通过（都先过隐身边界 {GUARD}）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
