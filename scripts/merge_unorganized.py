#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
把 F:/未整理 的 4 个待整合集并入 F:/mv（7 分类 / 合集 / 视频 结构），
移动已完成视频、重命名、移动字幕，校验后删除源文件。
下载中(.qkdownloading)与零视频子项不移动、不删除（避免破坏在进行的下载）。

用法:
  python merge_unorganized.py --plan      # 只生成方案 + 打印摘要
  python merge_unorganized.py --apply     # 执行移动 + 删除源 + 写回滚
"""
import os, re, json, shutil, sys

SRC = r"F:\未整理"
DST = r"F:\mv"
VIDEO_EXT = (".mp4", ".mkv", ".avi", ".ts", ".mov", ".flv", ".wmv", ".webm", ".m2ts")
SUB_EXT = (".srt", ".ass", ".vtt", ".ssa")

# ---- 4 个待整组的配置 ----
GROUPS = [
    {"src": "BBC英语启蒙动画《小兽医维达 Vida the Vet》", "cat": "英语启蒙", "col": "小兽医维达", "kind": "bbc"},
    {"src": "DK 图解数学 184 集趣味动画启蒙课程", "cat": "数学认知", "col": "DK图解数学", "kind": "dk"},
    {"src": "汪汪队立大功", "cat": "动画卡通", "kind": "paw"},   # 每季一个合集
    {"src": "上美动画4k修复系列", "cat": "动画卡通", "col": "上美动画4k修复系列", "kind": "shangmei"},
]

SXXEXX = re.compile(r"[Ss](\d{1,2})[\s._-]*[Ee](\d{1,3})")
CN_EP = re.compile(r"第\s*(\d{1,3})\s*[集话話]")
CN_EP_RANGE = re.compile(r"第\s*(\d{1,3})\s*-\s*\d{1,3}\s*[集话話]")
STANDALONE_NUM = re.compile(r"(?<![0-9])(\d{1,3})(?![0-9])")
DUP1 = re.compile(r"\(\s*1\s*\)\s*$")


def list_videos(d):
    out = []
    for f in sorted(os.listdir(d)):
        p = os.path.join(d, f)
        if os.path.isfile(p):
            ext = os.path.splitext(f)[1].lower()
            if ext in VIDEO_EXT:
                out.append(f)
    return out


def list_subs(d):
    out = []
    for f in sorted(os.listdir(d)):
        p = os.path.join(d, f)
        if os.path.isfile(p) and os.path.splitext(f)[1].lower() in SUB_EXT:
            out.append(f)
    return out


def build_plan():
    plan = {"moves": [], "skipped_dl": [], "skipped_empty": [], "warnings": []}
    seen_keys = {}  # (dst_collection_dir, newbase) -> src 用于跨文件去重

    # ---------- BBC ----------
    g = GROUPS[0]
    sdir = os.path.join(SRC, g["src"])
    cdir = os.path.join(DST, g["cat"], g["col"])
    eps = {}  # ep -> list of filenames
    for f in list_videos(sdir):
        m = SXXEXX.search(f)
        if not m:
            plan["warnings"].append(f"BBC 无法解析集数: {f}")
            continue
        eps.setdefault(int(m.group(2)), []).append(f)
    for ep, files in sorted(eps.items()):
        # 同一集优先保留无 (1) 后缀的版本（(1) 在扩展名前，需对茎判断）
        plain = [x for x in files if not DUP1.search(os.path.splitext(x)[0])]
        chosen = (sorted(plain)[0] if plain else sorted(files)[0])
        for x in files:
            if x != chosen:
                plan["skipped_dl"].append((os.path.join(sdir, x), f"BBC 重复集E{ep:02d}(丢弃副本)"))
        title = SXXEXX.sub("", chosen)
        title = os.path.splitext(title)[0].strip(". ").replace("_", " ").strip()
        base = f"{ep:02d}_{title}"
        plan["moves"].append({
            "src": os.path.join(sdir, chosen), "dst": os.path.join(cdir, base + os.path.splitext(chosen)[1].lower()),
            "cat": g["cat"], "col": g["col"]})

    # ---------- DK ----------
    g = GROUPS[1]
    sdir = os.path.join(SRC, g["src"])
    cdir = os.path.join(DST, g["cat"], g["col"])
    for f in list_videos(sdir):
        stem, ext = os.path.splitext(f)
        m = re.match(r"^(\d{1,3})\s*[-\-、,，:：_\.\s]\s*(.*)$", stem)
        if not m:
            plan["warnings"].append(f"DK 无法解析序号: {f}")
            continue
        num = int(m.group(1))
        title = m.group(2).strip()
        title = DUP1.sub("", title).strip()  # 去掉 "(1)"
        base = f"{num:03d}_{title}"
        dst = os.path.join(cdir, base + ext.lower())
        plan["moves"].append({"src": os.path.join(sdir, f), "dst": dst, "cat": g["cat"], "col": g["col"]})

    # ---------- 汪汪队 (每季一合集) ----------
    g = GROUPS[2]
    sdir = os.path.join(SRC, g["src"])
    for season_dir in sorted(os.listdir(sdir)):
        sd = os.path.join(sdir, season_dir)
        if not os.path.isdir(sd):
            continue
        cdir = os.path.join(DST, g["cat"], season_dir)  # 合集名 = 季目录名
        for f in list_videos(sd):
            ep = None
            is_range = False
            m = CN_EP.search(f)
            if m:
                ep = int(m.group(1))
            else:
                m = CN_EP_RANGE.search(f)
                if m:
                    ep = int(m.group(1)); is_range = True
                else:
                    m = STANDALONE_NUM.search(f)
                    if m:
                        ep = int(m.group(1))
            if ep is None:
                plan["warnings"].append(f"汪汪队 无法解析集数: {f}")
                continue
            title = f"第{ep:03d}集" if not is_range else f"第{ep:03d}集(合)"
            base = f"{ep:03d}_{title}"
            dst = os.path.join(cdir, base + os.path.splitext(f)[1].lower())
            plan["moves"].append({"src": os.path.join(sd, f), "dst": dst, "cat": g["cat"], "col": season_dir})

    # ---------- 上美 (扁平单合集, 仅已完成) ----------
    g = GROUPS[3]
    sdir = os.path.join(SRC, g["src"])
    cdir = os.path.join(DST, g["cat"], g["col"])
    film_order = sorted([d for d in os.listdir(sdir) if os.path.isdir(os.path.join(sdir, d))])
    idx = 0
    for film in film_order:
        fd = os.path.join(sdir, film)
        vids = list_videos(fd)
        if not vids:
            # 零视频: 可能仍在下载
            has_dl = any(x.lower().endswith(".qkdownloading") for x in os.listdir(fd))
            plan["skipped_empty"].append((fd, "零视频(下载中?)" if has_dl else "空"))
            continue
        film_cn = film.split(".")[0].strip()  # "三个和尚" / "大闹天宫 (1961)"
        # 多 part 判定: 视频数>1 或文件名含 E01/E02
        is_multi = len(vids) > 1 or any(re.match(r"^E\d+", v) for v in vids)
        for v in sorted(vids):
            idx += 1
            ext = os.path.splitext(v)[1].lower()
            if is_multi:
                pm = re.match(r"^E(\d+)", v)
                part = f" P{int(pm.group(1)):02d}" if pm else f" P{idx:02d}"
            else:
                part = ""
            base = f"{idx:03d}_{film_cn}{part}"
            dst = os.path.join(cdir, base + ext)
            plan["moves"].append({"src": os.path.join(fd, v), "dst": dst, "cat": g["cat"], "col": g["col"]})
            # 字幕: 同目录同名(去扩展名)字幕 -> 跟随重命名
            vbase = os.path.splitext(v)[0]
            for s in list_subs(fd):
                if os.path.splitext(s)[0] == vbase:
                    sdst = os.path.join(cdir, base + os.path.splitext(s)[1].lower())
                    plan["moves"].append({"src": os.path.join(fd, s), "dst": sdst, "cat": g["cat"], "col": g["col"], "sub": True})

    # 全局 dst 去重(极端保险)
    uniq = {}
    drops = []
    for mv in plan["moves"]:
        if mv["dst"] in uniq:
            drops.append(mv["src"])
        else:
            uniq[mv["dst"]] = mv
    plan["moves"] = list(uniq.values())
    plan["dropped_dup"] = drops

    # 统计分类
    by_cat = {}
    for mv in plan["moves"]:
        by_cat.setdefault(mv["cat"], 0)
        by_cat[mv["cat"]] += 1
    plan["by_cat"] = by_cat
    return plan


def print_summary(plan):
    print("=== 合并方案摘要 ===")
    print("移动文件数:", len(plan["moves"]), " (视频+字幕)")
    for c, n in plan["by_cat"].items():
        print(f"  {c}: {n}")
    print("跳过(下载中/重复):", len(plan["skipped_dl"]))
    for s, r in plan["skipped_dl"]:
        print("   -", os.path.basename(s), "::", r)
    print("跳过(零视频子项):", len(plan["skipped_empty"]))
    for s, r in plan["skipped_empty"]:
        print("   -", os.path.basename(s), "::", r)
    print("重复 dropping:", len(plan["dropped_dup"]))
    for w in plan["warnings"][:20]:
        print("  !WARN", w)


def apply_plan(plan):
    # 建目标目录
    dirs = set(os.path.dirname(m["dst"]) for m in plan["moves"])
    for d in dirs:
        os.makedirs(d, exist_ok=True)
    moved = []
    for m in plan["moves"]:
        try:
            shutil.move(m["src"], m["dst"])
            moved.append(m)
        except Exception as e:
            print("MOVE FAIL", m["src"], "->", e)
    # 校验: 目标存在且非空
    bad = [m for m in moved if not (os.path.exists(m["dst"]) and os.path.getsize(m["dst"]) > 0)]
    if bad:
        print("校验失败(目标缺失/空):", len(bad))
        for m in bad:
            print("  ", m["dst"])
        return moved, bad
    # 删除源文件(仅 moved 的源)
    for m in moved:
        try:
            if os.path.exists(m["src"]):
                os.remove(m["src"])
        except Exception as e:
            print("DEL FAIL", m["src"], e)
    # 写回滚: 把目标移回源
    rb = os.path.join(SRC, "_rollback_merge.ps1")
    lines = ["# 回滚: 把已合并文件移回 F:/未整理 原位置", "param()"]
    for m in moved:
        lines.append(f'Move-Item -LiteralPath "{m["dst"]}" -Destination "{m["src"]}" -Force')
    with open(rb, "w", encoding="utf-8") as f:
        f.write("\n".join(lines))
    print("已写回滚:", rb)
    return moved, []


if __name__ == "__main__":
    plan = build_plan()
    if "--plan" in sys.argv:
        print_summary(plan)
        json.dump(plan, open(os.path.join(SRC, "_plan_merge.json"), "w", encoding="utf-8"),
                   ensure_ascii=False, indent=1)
        print("\n已写 _plan_merge.json")
    elif "--apply" in sys.argv:
        print_summary(plan)
        moved, bad = apply_plan(plan)
        print(f"\n完成: 移动 {len(moved)} 个, 校验失败 {len(bad)}")
    else:
        print("usage: --plan | --apply")
