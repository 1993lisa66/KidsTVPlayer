#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
媒体库整理：分类目录 + 合集/文件重命名 + 清理 macOS 垃圾。

用法：
  python media_organize.py --plan      # 只生成方案（写 plan.json / plan_report.txt），不动文件
  python media_organize.py --apply     # 执行（先备份到 _trash，生成 rollback.ps1）

设计对齐 KidsTVPlayer：
  - 两级结构 分类/合集/视频.mp4（app 按同父目录聚合合集）
  - 文件名 NN_标题.mp4（FilenameParser.LEADING_NUM 取集号；｜之后本来就会被丢弃）
  - 分类只用 CategoryClassifier.ALL 的 7 个词
"""

import json
import os
import re
import sys
import unicodedata
from collections import Counter, defaultdict

ROOT = r"F:\mv"
TRASH = os.path.join(ROOT, "_trash")
PLAN_JSON = os.path.join(ROOT, "_plan.json")
PLAN_TXT = os.path.join(ROOT, "_plan_report.txt")
ROLLBACK = os.path.join(ROOT, "_rollback.ps1")

VIDEO_EXT = {".mp4", ".mkv", ".avi", ".ts", ".m2ts", ".mov", ".wmv", ".flv", ".webm"}
SUB_EXT = {".srt", ".ass", ".ssa", ".vtt"}

# 一级目录 → (分类, 新合集名)
CATEGORY_MAP = {
    "【Vivian课堂】100节英语启蒙动画":
        ("英语启蒙", "Vivian课堂 英语启蒙100节"),
    "【寶寶巴士 - 中文兒歌童謠 - 卡通動畫-幼兒童謠】Children's Songs and Nursery Rhymes Collection - BabyBus":
        ("儿歌童谣", "宝宝巴士 儿歌童谣合集"),
    "【寶寶巴士 - 中文兒歌童謠 - 卡通動畫】健康寶寶 快樂成長 _ 寶寶好習慣兒歌精選 _ Nursery Rhymes _ 寶寶巴士 Babybus":
        ("儿歌童谣", "宝宝巴士 好习惯儿歌"),
    "【寶寶巴士 - 中文兒歌童謠 - 卡通動畫】動物兒歌 _ 兒歌童謠 _ 奇奇 _ Learn Chinese _ 卡通 _ 寶寶巴士 _ BabyBus":
        ("儿歌童谣", "宝宝巴士 动物儿歌"),
    "【寶寶巴士 - 中文兒歌童謠 - 卡通動畫】奇妙漢字世界 _ 學習中文 Learn Chinese _ 寶寶巴士 Babybus":
        ("科普认知", "宝宝巴士 奇妙汉字世界"),
    "【寶寶巴士 - 中文兒歌童謠 - 卡通動畫】奇妙漢字系列動畫第一季3D Animation Episodes and Cartoon Story Series - Learn Chinese Language with BabyBus - Qi Miao Han Zi Series":
        ("科普认知", "宝宝巴士 奇妙汉字 第1季"),
    "【寶寶巴士 - 中文兒歌童謠 - 卡通動畫】奇妙漢字系列動畫第二季 _ 兒童學漢字卡通動畫 _ Learn Chinese _ 寶寶巴士 _ BabyBus":
        ("科普认知", "宝宝巴士 奇妙汉字 第2季"),
    "【寶寶巴士 - 中文兒歌童謠 - 卡通動畫】好習慣養成 _ 兒歌一起唱 _ 貓熊一家 _ 寶寶巴士 Babybus":
        ("儿歌童谣", "宝宝巴士 熊猫一家好习惯"),
    "【寶寶巴士 - 中文兒歌童謠 - 卡通動畫】學數字兒歌 _ Learn Numbers _ 卡通 _ 寶寶巴士 _ BabyBus":
        ("数学认知", "宝宝巴士 学数字儿歌"),
    "【寶寶巴士 - 中文兒歌童謠 - 卡通動畫】安全知識要牢記 _ 安全教育 _ 狗狗動畫 _ 寶寶巴士 Babybus _ 安全警長啦咘啦哆 Sheriff Labrador":
        ("科普认知", "宝宝巴士 安全知识"),
    "【寶寶巴士 - 中文兒歌童謠 - 卡通動畫】寶寶巴士 _ 兒童卡通動畫":
        ("动画卡通", "宝宝巴士 儿童卡通动画"),
    "【寶寶巴士 - 中文兒歌童謠 - 卡通動畫】寶寶巴士 _ 國語兒歌合輯 _ 幼兒童謠":
        ("儿歌童谣", "宝宝巴士 国语儿歌合辑"),
    "【寶寶巴士 - 中文兒歌童謠 - 卡通動畫】寶寶巴士 _ 幼兒教育遊戲 _ 官方預告影片":
        ("其他", "宝宝巴士 游戏预告"),
    "【寶寶巴士 - 中文兒歌童謠 - 卡通動畫】恐龍兒歌 _ 霸王龍卡通動畫 _ Learn Chinese _ 童謠 _ 寶寶巴士 _ BabyBus":
        ("科普认知", "宝宝巴士 恐龙儿歌"),
    "【寶寶巴士 - 中文兒歌童謠 - 卡通動畫】新系列！警長的假期時光 _ 守護季🛡️ _ 安全警長啦咘啦哆 Sheriff Labrador _ 熱門動畫 Kids Cartoon _ 寶寶巴士 BabyBus":
        ("动画卡通", "宝宝巴士 警长假期时光"),
    "【寶寶巴士 - 中文兒歌童謠 - 卡通動畫】科學小知識📒和警長一起學 _ 寶寶巴士 Babybus _ 安全警長啦咘啦哆 Sheriff Labrador":
        ("科普认知", "宝宝巴士 科学小知识"),
    "【寶寶巴士 - 中文兒歌童謠 - 卡通動畫】繪本故事 _ 睡前故事 _ 卡通動畫 _ 兒歌 _ 寶寶巴士 _ BabyBus":
        ("睡前故事", "宝宝巴士 绘本故事"),
    "【寶寶巴士 - 中文兒歌童謠 - 卡通動畫】職業扮演兒歌 _ 醫生，警察，消防員 _ 幼兒音樂 _ 中文兒歌 _ 童謠 _ 寶寶巴士 _ BabyBus":
        ("儿歌童谣", "宝宝巴士 职业扮演儿歌"),
    "【碰碰狐 鯊魚寶寶 (兒童兒歌・故事)】居家英語學習 🏫 鯊魚寶寶 碰碰狐 英文兒歌 精選":
        ("英语启蒙", "碰碰狐 居家英语儿歌"),
    "【碰碰狐 鯊魚寶寶 (兒童兒歌・故事)】碰碰狐！九九乘法兒歌":
        ("数学认知", "碰碰狐 九九乘法儿歌"),
    "【貝樂虎-兒歌童謠-卡通動畫-經典故事】汽車兒歌 _ 車車卡通 _ 交通工具兒童歌曲 _ 聽歌曲學認車 _ 卡通動畫 _ 兒歌 _ 啟蒙 _ 貝樂虎 _ BabyTiger":
        ("儿歌童谣", "贝乐虎 汽车儿歌"),
}

EMOJI = re.compile(
    "[\U0001F000-\U0001FAFF\U00002600-\U000027BF\U00002B00-\U00002BFF"
    "\U0001F1E6-\U0001F1FF\uFE0F\u200D\u20E3]"
)
LEADING_NUM = re.compile(r"^\s*(\d{1,3})\s*[._\-、,，:：]\s*")
NEW_TAG = re.compile(r"[★☆]\s*NEW\s*[★☆]")
BAD_CHARS = re.compile(r'[\\/:*?"<>|]')
MAX_NAME = 45

# 分类展示顺序（与 CategoryClassifier.ALL 一致）
CATEGORY_ORDER = ["儿歌童谣", "动画卡通", "英语启蒙", "数学认知", "科普认知", "睡前故事", "其他"]


def clean_title(stem: str) -> tuple[str, str | None]:
    """返回 (清洗后标题, 集号字符串或 None)"""
    work = stem
    ep = None
    m = LEADING_NUM.match(work)
    if m:
        ep = m.group(1)
        work = work[m.end():]
    # "61_第61节：xxx" 这类集号在前缀里已表达，标题中重复的「第N节/集/课」一并剥掉
    work = re.sub(r"^\s*第\s*\d{1,3}\s*[节節集课課话話]\s*[：:、.．-]?\s*", "", work)
    # 去掉 YouTube 的 ｜ 标签尾巴
    for sep in ("｜", "|"):
        if sep in work:
            work = work.split(sep, 1)[0]
    work = NEW_TAG.sub("", work)
    work = EMOJI.sub("", work)
    work = BAD_CHARS.sub(" ", work)
    work = re.sub(r"[_]+", " ", work)
    work = re.sub(r"\s{2,}", " ", work)
    work = work.strip(" -–—:：·_,，.、+")
    # 全角转半角会对中文无影响，只处理多余标点
    work = unicodedata.normalize("NFC", work)
    if len(work) > MAX_NAME:
        cut = work[:MAX_NAME]
        work = cut
    work = work.strip(" -–—:：·_,，.、+")
    if not work:
        work = "未命名"
    return work, ep


def is_trash(name: str) -> str | None:
    low = name.lower()
    if name.startswith("._"):
        return "mac_apple_hidden"
    if low.endswith(".temp.mp4") or low.endswith(".part") or low.endswith(".crdownload"):
        return "unfinished_download"
    if name in (".DS_Store", "Thumbs.db", "desktop.ini"):
        return "os_meta"
    return None


def build_plan() -> dict:
    ops = {"dirs": [], "files": [], "trash": [], "untouched": [], "warnings": []}
    if not os.path.isdir(ROOT):
        sys.exit(f"根目录不存在: {ROOT}")

    entries = [e for e in os.listdir(ROOT) if os.path.isdir(os.path.join(ROOT, e))]
    # 只处理 CATEGORY_MAP 里列出的合集；_trash 等跳过
    known = [e for e in entries if e in CATEGORY_MAP]
    unknown = [e for e in entries if e not in CATEGORY_MAP and e != "_trash"]
    if unknown:
        ops["warnings"].append(f"未在映射表中的目录（保持不动）: {unknown}")

    for old_dir in known:
        category, new_name = CATEGORY_MAP[old_dir]
        src_dir = os.path.join(ROOT, old_dir)
        dst_dir = os.path.join(ROOT, category, new_name)
        ops["dirs"].append({"src": src_dir, "dst": dst_dir, "category": category, "title": new_name})

        names = sorted(os.listdir(src_dir))
        used = set()
        sub_by_stem = defaultdict(list)
        for n in names:
            p = os.path.join(src_dir, n)
            if not os.path.isfile(p):
                continue
            ext = os.path.splitext(n)[1].lower()
            stem = os.path.splitext(n)[0]
            reason = is_trash(n)
            if reason:
                ops["trash"].append({"src": p, "reason": reason})
                continue
            if ext in SUB_EXT:
                sub_by_stem[stem].append(n)
                continue
            if ext not in VIDEO_EXT:
                ops["untouched"].append(p)
                continue

            title, ep = clean_title(stem)
            if ep is None:
                ops["warnings"].append(f"无集号: {n}")
            base = f"{int(ep):02d}_{title}" if ep else title
            target = base + ext
            i = 2
            while target.lower() in used:
                target = f"{base}_{i}{ext}"
                i += 1
            used.add(target.lower())
            ops["files"].append({"src": p, "dst": os.path.join(dst_dir, target), "kind": "video"})

            # 字幕跟随视频（.en.srt / .zh-Hans.srt）
            for s in sub_by_stem.get(stem, []):
                s_ext = s[len(stem):]  # 保留 .en.srt 这类后缀
                ops["files"].append(
                    {"src": os.path.join(src_dir, s), "dst": os.path.join(dst_dir, base + s_ext), "kind": "sub"}
                )
                sub_by_stem[stem].remove(s)
                break

        # 剩余字幕（无同名视频）保持原名，跟目录一起搬
        for stem, rests in sub_by_stem.items():
            for s in rests:
                ops["files"].append({"src": os.path.join(src_dir, s), "dst": os.path.join(dst_dir, s), "kind": "sub_orphan"})

    # 冲突检查：目标路径重复
    dsts = [f["dst"].lower() for f in ops["files"]]
    dup = [d for d, c in Counter(dsts).items() if c > 1]
    if dup:
        ops["warnings"].append(f"目标重名 {len(dup)} 个，已自动加后缀")
    # 长度检查
    for f in ops["files"]:
        if len(f["dst"]) > 250:
            ops["warnings"].append(f"路径过长 {len(f['dst'])}: {f['dst']}")
    return ops


def report(ops: dict) -> str:
    lines = []
    lines.append(f"根目录: {ROOT}")
    lines.append(f"合集目录: {len(ops['dirs'])}   视频: {sum(1 for f in ops['files'] if f['kind']=='video')}"
                 f"   字幕: {sum(1 for f in ops['files'] if f['kind'].startswith('sub'))}"
                 f"   待清理: {len(ops['trash'])}")
    lines.append("")
    lines.append("== 分类结构 ==")
    by_cat = defaultdict(list)
    for d in ops["dirs"]:
        by_cat[d["category"]].append(d["title"])
    for cat in CATEGORY_ORDER:
        if cat in by_cat:
            lines.append(f"[{cat}] {len(by_cat[cat])} 个")
            for t in sorted(by_cat[cat]):
                n = sum(1 for f in ops["files"] if f["kind"] == "video" and os.path.dirname(f["dst"]) == os.path.join(ROOT, cat, t))
                lines.append(f"    {t}  ({n} 集)")
    lines.append("")
    lines.append("== 清理分类 ==")
    for r, c in Counter(t["reason"] for t in ops["trash"]).items():
        lines.append(f"  {r}: {c}")
    if ops["untouched"]:
        lines.append("")
        lines.append("== 不动文件 ==")
        for u in ops["untouched"][:20]:
            lines.append(f"  {os.path.basename(u)}")
    if ops["warnings"]:
        lines.append("")
        lines.append("== 提示 ==")
        for w in ops["warnings"][:30]:
            lines.append(f"  {w}")
    return "\n".join(lines)


def apply(ops: dict) -> None:
    os.makedirs(TRASH, exist_ok=True)
    rb = ["# 回滚脚本：把文件改回整理前的路径", "$ErrorActionPreference='Continue'"]
    moved = renamed = trashed = 0
    failed = []

    # 1) 建目录 + 移动视频/字幕
    for d in ops["dirs"]:
        os.makedirs(d["dst"], exist_ok=True)

    for f in ops["files"]:
        try:
            os.makedirs(os.path.dirname(f["dst"]), exist_ok=True)
            if os.path.exists(f["dst"]):
                failed.append(f"目标已存在: {f['dst']}")
                continue
            os.rename(f["src"], f["dst"])
            rb.append(f"Move-Item -LiteralPath '{f['dst']}' -Destination '{f['src']}' -Force")
            moved += 1
        except OSError as e:
            failed.append(f"{f['src']} -> {e}")

    # 2) 垃圾文件移入 _trash（保留原目录结构，便于核对/恢复）
    for t in ops["trash"]:
        try:
            rel = os.path.relpath(t["src"], ROOT)
            dst = os.path.join(TRASH, rel)
            os.makedirs(os.path.dirname(dst), exist_ok=True)
            if os.path.exists(dst):
                os.remove(dst)
            os.rename(t["src"], dst)
            trashed += 1
        except OSError as e:
            failed.append(f"{t['src']} -> {e}")

    # 3) 删除空的原合集目录
    for d in ops["dirs"]:
        try:
            left = os.listdir(d["src"])
            if not left:
                os.rmdir(d["src"])
                rb.append(f"New-Item -ItemType Directory -Path '{d['src']}' -Force | Out-Null")
            else:
                failed.append(f"原目录非空，保留: {d['src']} 剩 {left[:3]}")
        except OSError:
            pass

    with open(ROLLBACK, "w", encoding="utf-8") as fp:
        fp.write("\n".join(rb))
    print(f"完成：移动/改名 {moved}，清理 {trashed}，失败 {len(failed)}")
    if failed:
        print("\n== 失败明细（前 20）==")
        for x in failed[:20]:
            print("  " + x)


if __name__ == "__main__":
    mode = sys.argv[1] if len(sys.argv) > 1 else "--plan"
    plan = build_plan()
    with open(PLAN_JSON, "w", encoding="utf-8") as fp:
        json.dump(plan, fp, ensure_ascii=False, indent=1)
    txt = report(plan)
    with open(PLAN_TXT, "w", encoding="utf-8") as fp:
        fp.write(txt)
    print(txt)
    if mode == "--apply":
        print("\n>>> 开始执行 ...")
        apply(plan)
