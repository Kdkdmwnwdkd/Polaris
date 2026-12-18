#!/usr/bin/env python3
"""把《北辰-产品决策总表》按章拆成四页 HTML（源仍是同一份 md，只是渲染时切开）。

用法：python3 scripts/docs/split-table.py

产物（都在 docs/ 下）：
  北辰-产品决策总表.html          §1–§10 + 附录（入口页，老链接不变）
  北辰-产品决策总表-脑子.html     §11.1–§11.18
  北辰-产品决策总表-想法池.html   §11.19–§11.23
  北辰-产品决策总表-变更.html     §12 变更记录

为什么要拆：单页 HTML 已经 590 KB，手机上从 §1 滚到 §12 要滑几十屏。
拆的是 HTML 不是 md——「只维护一份文档」不变，改完 md 重跑本脚本即可。
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts" / "docs"))

import markdown  # noqa: E402
import md2page  # noqa: E402

SRC = ROOT / "docs" / "北辰-产品决策总表.md"
D = ROOT / "docs"

NAV_CSS = """
.pagenav{display:flex;gap:8px;flex-wrap:wrap;margin:0 0 22px}
.pagenav a{font-size:13px;padding:5px 12px;border-radius:999px;background:var(--card);
  border:1px solid var(--line);color:var(--ink2);text-decoration:none}
.pagenav a.on{background:var(--teal);color:#fff;border-color:var(--teal)}
"""

PAGES = [
    ("main", D / "北辰-产品决策总表.html", "北辰 · 产品决策总表",
     "活文档 · 只改这一份 · §1–§10 与附录（脑子 §11 分两页、变更 §12 一页）", "决策"),
    ("brain", D / "北辰-产品决策总表-脑子.html", "北辰 · 脑子（§11.1–§11.18）",
     "活文档 · 只改这一份 · 五器官 / 插件圈 / 四平台 / 开源地图 / 同路人 / 运行层解剖", "脑子"),
    ("ideas", D / "北辰-产品决策总表-想法池.html", "北辰 · 想法池与盘点（§11.19–§11.23）",
     "活文档 · 只改这一份 · 两批想法池 / 可逆性 / 完成度盘点 / 来源", "想法池"),
    ("changes", D / "北辰-产品决策总表-变更.html", "北辰 · 变更记录（§12）",
     "活文档 · 只改这一份 · 每次改动追加一行，按时间排序", "变更"),
]


def split_by(text: str, prefix: str):
    """按 `## `（prefix='## '）或 `### `（prefix='### '）切，跳过代码围栏。返回 [(title, block)]。"""
    lines = text.split("\n")
    heads, fence = [], False
    for i, l in enumerate(lines):
        if l.lstrip().startswith("```"):
            fence = not fence
            continue
        if not fence and l.startswith(prefix):
            heads.append((i, l[len(prefix):].strip()))
    out = []
    for k, (i, h) in enumerate(heads):
        end = heads[k + 1][0] if k + 1 < len(heads) else len(lines)
        out.append((h, "\n".join(lines[i:end]).rstrip() + "\n"))
    return out


def nav_html(current: str) -> str:
    parts = []
    for key, path, _t, _s, label in PAGES:
        cls = ' class="on"' if key == current else ""
        parts.append(f'<a{cls} href="{path.name}">{label}</a>')
    return '<nav class="pagenav">' + "".join(parts) + "</nav>"


def render(body_md: str, title: str, sub: str, current: str) -> str:
    md = markdown.Markdown(extensions=["tables", "fenced_code", "sane_lists", "nl2br"])
    body = md2page.wrap_tables(md2page.drop_lead_h1(md.convert(body_md)))
    out = md2page.HTML.format(
        title=title, sub=sub, body=body, css=md2page.CSS + NAV_CSS,
        badge="活文档", src=SRC.name,
    )
    # 导航放两处：标题下、页脚前（长页滚到底也要能跳）
    idx = out.find('<p class="sub">')
    cut = out.find("</p>", idx) + len("</p>")
    out = out[:cut] + "\n" + nav_html(current) + out[cut:]
    out = out.replace('<p class="foot">', nav_html(current) + '\n<p class="foot">', 1)
    return out


def main() -> None:
    text = SRC.read_text(encoding="utf-8")
    secs = split_by(text, "## ")
    by_head = dict(secs)
    # 首个 `## ` 之前是标题与导读（「这是一份活文档」那几行），别丢
    pre = text[: text.index("\n## ") + 1]
    brain_head = next((h for h in by_head if h.startswith("十一、")), None)
    if not brain_head or "十二、变更记录" not in by_head:
        raise SystemExit("找不到 §11 / §12，标题变了要先改本脚本的匹配")

    main_heads = [h for h, _ in secs if not h.startswith("十一、") and not h.startswith("十二、")]
    main_md = pre + "\n".join(by_head[h] for h in main_heads)

    # §11 按 ### 11.x 再切两段：11.1–11.18 一页，11.19–11.23 一页
    brain_sec = by_head[brain_head]
    subs = split_by(brain_sec, "### ")
    up, down = [], []
    for h, blk in subs:
        m = re.match(r"11\.(\d+)", h)
        if not m:
            up.append(blk)
            continue
        (up if int(m.group(1)) <= 18 else down).append(blk)
    # 第一块（以 `## ` 开头）是章首导语，留在上页，不另造标题
    pre, rest_blocks = up[0], up[1:]
    brain_md = pre + "\n".join(rest_blocks).strip() + "\n"
    ideas_md = "## 十一、脑子（续）：想法池 / 可逆性 / 完成度（§11.19–§11.23）\n\n" + "\n".join(down).strip() + "\n"

    bodies = {"main": main_md, "brain": brain_md, "ideas": ideas_md,
              "changes": by_head["十二、变更记录"]}
    for key, path, title, sub, _label in PAGES:
        html = render(bodies[key], title, sub, key)
        path.write_text(html, encoding="utf-8")
        print(f"wrote {path.name} ({len(html)} bytes)")


if __name__ == "__main__":
    main()
