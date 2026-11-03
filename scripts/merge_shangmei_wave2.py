#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
merge_shangmei_wave2.py
把 F:/未整理/上美动画4k修复系列 中「已完成下载」的子项并入
F:/mv/动画卡通/上美动画4k修复系列，续接现有编号(从最大编号+1)，
移动视频(不移动下载器截图jpg)，校验后删除源子项目录与上次遗留元数据。
"""
import os, re, json, sys, shutil, hashlib

SRC = r"F:\未整理\上美动画4k修复系列"
DST = r"F:\mv\动画卡通\上美动画4k修复系列"
ROOT = r"F:\未整理"
PLAN = os.path.join(ROOT, "_plan_wave2.json")
ROLLBACK = os.path.join(ROOT, "_rollback_wave2.ps1")

VIDEO_EXT = (".mkv", ".mp4", ".ts", ".avi", ".mov", ".webm")

def list_videos(d):
    out = []
    if not os.path.isdir(d):
        return out
    for f in os.listdir(d):
        p = os.path.join(d, f)
        if os.path.isfile(p) and f.lower().endswith(VIDEO_EXT):
            out.append(f)
    return sorted(out)

def cn_title(folder):
    # 文件夹名形如 三个和尚.Three.Monks.1981... -> 取首个 '.' 之前的中文段
    base = os.path.basename(folder.rstrip("/\\"))
    return base.split(".", 1)[0].strip()

EP_RE = re.compile(r"[Ee](\d{1,3})")

def ep_num(fname):
    # 从源文件名提取集号(下载器命名 E02 / E13)，无则返回 None
    m = EP_RE.search(fname)
    return int(m.group(1)) if m else None

def main():
    mode = sys.argv[1] if len(sys.argv) > 1 else "--plan"
    os.makedirs(DST, exist_ok=True)

    # 现有目标：最大编号 + 已有(片名,大小)指纹(用于真重复判定)
    existing_idx = 0
    existing_fp = set()   # (title, size)
    for f in os.listdir(DST):
        m = re.match(r"^(\d+)_(.+)$", f)
        if m:
            existing_idx = max(existing_idx, int(m.group(1)))
            p = os.path.join(DST, f)
            if os.path.isfile(p):
                t = m.group(2).split(" P")[0].strip()
                existing_fp.add((t, os.path.getsize(p)))
    next_idx = existing_idx + 1

    moves = []        # {src,dst,size}
    warnings = []
    skip_dup = []      # 真重复(同名同大小)
    stub_empty = []    # 零视频子项(不移动)

    for sub in sorted(os.listdir(SRC)):
        sd = os.path.join(SRC, sub)
        if not os.path.isdir(sd):
            continue
        vids = list_videos(sd)
        title = cn_title(sub)
        if not vids:
            stub_empty.append(sub)
            continue
        n = len(vids)
        for f in vids:
            src = os.path.join(sd, f)
            size = os.path.getsize(src)
            # 真重复判定：同名(去集号)同大小 -> 跳过(避免并入已存在的集)
            if (title, size) in existing_fp:
                skip_dup.append((sub, f))
                warnings.append(f"跳过(目标已存在同名同大小): {title} / {f}")
                continue
            ep = ep_num(f)
            part = f" P{ep:02d}" if ep is not None else (f" P{n:02d}" if n > 1 else "")
            ext = os.path.splitext(f)[1].lower()
            newname = f"{next_idx:03d}_{title}{part}{ext}"
            moves.append({"src": src, "dst": os.path.join(DST, newname), "size": size})
            next_idx += 1

    plan = {
        "moves": moves, "warnings": warnings,
        "skip_dup": skip_dup, "stub_empty": stub_empty,
        "next_idx_start": existing_idx + 1,
    }
    if mode == "--plan":
        json.dump(plan, open(PLAN, "w", encoding="utf-8"), ensure_ascii=False, indent=2)
        print(f"待移动视频: {len(moves)}  续编号起点: {existing_idx+1}")
        print(f"真重复跳过: {len(skip_dup)}  零视频stub: {len(stub_empty)}  告警: {len(warnings)}")
        for w in warnings[:20]:
            print("  !", w)
        print("--- 样例 ---")
        for m in moves[:8]:
            print("  ", os.path.basename(m["src"])[:42], "->", os.path.basename(m["dst"]))
        # 特别列出舒克和贝塔(验证未漏并)
        sh = [m for m in moves if "舒克和贝塔" in m["dst"]]
        print(f"--- 舒克和贝塔 本次并入 {len(sh)} 集 ---")
        for m in sh:
            print("  ", os.path.basename(m["dst"]))
        return

    # ---- apply ----
    # 1) 移动
    moved = 0
    for m in moves:
        shutil.move(m["src"], m["dst"])
        moved += 1
    # 2) 校验(大小一致)
    failed = []
    for m in moves:
        if not os.path.exists(m["dst"]) or os.path.getsize(m["dst"]) != m["size"]:
            failed.append(m["dst"])
    if failed:
        print("校验失败:", len(failed))
        for f in failed[:20]:
            print("  FAIL", f)
        sys.exit(2)
    # 3) 写回滚
    with open(ROLLBACK, "w", encoding="utf-8") as fh:
        fh.write("# 回滚：把本次并入的视频移回源目录(需手动重建分类结构)\n")
        for m in moves:
            fh.write(f'Move-Item -LiteralPath "{m["dst"]}" -Destination "{m["src"]}"\n')
    # 4) 删除源子项目录(已并入的 + 零视频stub) 及旧元数据
    removed_dirs = 0
    for sub in sorted(os.listdir(SRC)):
        sd = os.path.join(SRC, sub)
        if not os.path.isdir(sd):
            continue
        try:
            shutil.rmtree(sd); removed_dirs += 1
        except Exception as e:
            warnings.append(f"删除源目录失败 {sub}: {e}")
    removed_meta = 0
    for meta in ("_plan_merge.json", "_rollback_merge.ps1"):
        p = os.path.join(ROOT, meta)
        if os.path.exists(p):
            os.remove(p); removed_meta += 1
    # 5) 若 F:/未整理 顶层已空则报告
    left = [e for e in os.listdir(ROOT)] if os.path.isdir(ROOT) else []
    print(f"移动成功: {moved}  校验失败: 0")
    print(f"删除源子项目录: {removed_dirs}  删除旧元数据: {removed_meta}")
    print(f"F:/未整理 剩余顶层条目: {left}")
    print(f"目标上美合集视频总数: {len(list_videos(DST))}")

if __name__ == "__main__":
    main()
