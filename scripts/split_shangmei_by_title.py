#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
把 F:/mv/动画卡通/上美动画4k修复系列 的扁平视频，按「标题」拆分成子目录，
每个标题目录 = 一个合集（电视端会显示为独立卡片 + 独立封面）。

规则：
  - 标题 = 文件名去掉前导 `NNN_` 与尾部的 ` Pxx` 段标记后的主体
  - 每个标题目录内视频按原始全局序号升序，重编号为 001, 002, ...
  - 同名 .ass/.srt/.vtt 字幕跟随移入对应标题目录，并改名为首视频同 stem
  - 父级孤儿 poster.jpg（旧 AI 封面）删除（父目录不再是合集）

结构变化（对 app 的影响）：
  原：动画卡通/上美动画4k修复系列/<NNN_标题>.mp4   （单合集，143 集）
  新：动画卡通/上美动画4k修复系列/<标题>/<NNN_标题>.mp4  （56 个合集）
  categoryOf 取「合集目录直接父」= 上美动画4k修复系列 → 成为自定义分类标签，
  首页会新增「上美动画4k修复系列」分类，其下挂 56 个标题合集。

用法：
  python split_shangmei_by_title.py --plan     # 只输出方案，不改动
  python split_shangmei_by_title.py --apply    # 执行移动+重命名
"""
import os, re, json, shutil, sys

SRC = r"F:\mv\动画卡通\上美动画4k修复系列"
PLAN = os.path.join(SRC, "_plan_shangmei_split.json")
VIDEO_EXT = (".mkv", ".mp4")
SUB_EXT = (".ass", ".srt", ".vtt")


def title_of(fn: str) -> str:
    s = re.sub(r"^\d+_", "", fn)          # 去前导编号
    s = re.sub(r"\s+P\d+", "", s)         # 去 Pxx 段标记
    s = os.path.splitext(s)[0]            # 去扩展名
    return s.strip()


def parse_idx(fn: str) -> int:
    m = re.match(r"^(\d+)_", fn)
    return int(m.group(1)) if m else 0


def build():
    files = os.listdir(SRC)
    vids = sorted([f for f in files if f.lower().endswith(VIDEO_EXT)], key=parse_idx)
    subs = [f for f in files if f.lower().endswith(SUB_EXT)]
    groups = {}
    for f in vids:
        groups.setdefault(title_of(f), []).append(f)

    title_new = {}     # title -> [new basenames in order]
    moves = []         # (src, dst)
    for t in groups:
        fl = sorted(groups[t], key=parse_idx)
        names = []
        for i, f in enumerate(fl, 1):
            core = os.path.splitext(re.sub(r"^\d+_", "", f))[0]  # 去编号+去扩展名
            rest = core[len(t):] if core.startswith(t) else core  # 保留 Pxx 等后缀
            ext = os.path.splitext(f)[1].lower()
            new = f"{i:03d}_{t}{rest}{ext}"
            names.append(new)
            moves.append((os.path.join(SRC, f), os.path.join(SRC, t, new)))
        title_new[t] = names

    # 字幕：优先匹配同原始序号的视频，否则用首视频
    for s in subs:
        t = title_of(s)
        ext = os.path.splitext(s)[1].lower()
        if t not in title_new:
            print(f"  !! 字幕 {s} 找不到对应标题，跳过")
            continue
        # 找同序号
        si = parse_idx(s)
        target = None
        for f in groups[t]:
            if parse_idx(f) == si:
                target = f
                break
        base = os.path.splitext(title_new[t][0])[0] if not target else None
        if target:
            # 该视频的新名（在 title_new[t] 中按序对应）
            idx_in_group = sorted(groups[t], key=parse_idx).index(target)
            base = os.path.splitext(title_new[t][idx_in_group])[0]
        new = base + ext
        moves.append((os.path.join(SRC, s), os.path.join(SRC, t, new)))

    return groups, title_new, moves


def main():
    mode = sys.argv[1] if len(sys.argv) > 1 else "--plan"
    groups, title_new, moves = build()

    if mode == "--plan":
        json.dump(
            {"n_folders": len(groups), "n_moves": len(moves),
             "groups": {k: len(v) for k, v in groups.items()},
             "sample": [(a, b) for a, b in moves[:8]]},
            open(PLAN, "w", encoding="utf-8"), ensure_ascii=False, indent=2)
        print(f"将创建 {len(groups)} 个标题目录，移动 {len(moves)} 个文件")
        print("多文件系列:")
        for t, fl in sorted(groups.items(), key=lambda x: -len(x[1])):
            if len(fl) > 1:
                print(f"  {len(fl):>2}集  {t}")
        print(f"单集电影: {sum(1 for t,fl in groups.items() if len(fl)==1)} 部")
        print("样例:")
        for a, b in moves[:6]:
            print(f"  {os.path.basename(a)}  ->  {b.split(chr(92))[-2]}/{os.path.basename(b)}")
        return

    if mode == "--apply":
        for t in groups:
            os.makedirs(os.path.join(SRC, t), exist_ok=True)
        for src, dst in moves:
            shutil.move(src, dst)
        poster = os.path.join(SRC, "poster.jpg")
        if os.path.exists(poster):
            os.remove(poster)
            print("删除旧父级 poster.jpg")
        # 校验：根目录应只剩子目录
        leftover = [f for f in os.listdir(SRC) if os.path.isfile(os.path.join(SRC, f))]
        print(f"创建目录 {len(groups)} 个，移动 {len(moves)} 文件")
        print(f"根目录剩余文件(应为0): {leftover}")
        return

    print("用法: --plan | --apply")


if __name__ == "__main__":
    main()
