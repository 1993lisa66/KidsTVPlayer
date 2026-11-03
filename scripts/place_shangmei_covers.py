#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
把已生成的 AI 封面 PNG 裁成 16:9、缩到 768x432，写入对应标题目录的 poster.jpg。
映射通过命令行按提交顺序传入： python place_shangmei_covers.py <png1> <title1> <png2> <title2> ...
裁掉顶部 80px + 底部 80px（去除生成器水印），再缩放到 768x432 / q4(~q82)。
"""
import os, sys, subprocess

ROOT = r"F:\mv\动画卡通\上美动画4k修复系列"


def place(png: str, title: str) -> str:
    dstdir = os.path.join(ROOT, title)
    if not os.path.isdir(dstdir):
        return f"MISSING_DIR {title}"
    dst = os.path.join(dstdir, "poster.jpg")
    r = subprocess.run(
        ["ffmpeg", "-y", "-loglevel", "error", "-i", png,
         "-vf", "crop=1536:864:0:80,scale=768:432", "-q:v", "4", dst],
        capture_output=True, text=True)
    if r.returncode != 0:
        return f"FAIL {title}: {r.stderr[:100]}"
    sz = os.path.getsize(dst)
    return f"OK {title} {sz//1024}KB" if sz > 3000 else f"SMALL {title} {sz}"


def main():
    args = sys.argv[1:]
    if len(args) % 2 != 0:
        print("用法: place_shangmei_covers.py <png1> <title1> ...")
        return
    ok = 0
    for i in range(0, len(args), 2):
        png, title = args[i], args[i + 1]
        res = place(png, title)
        print(res)
        if res.startswith("OK"):
            ok += 1
    print(f"成功 {ok}/{len(args)//2}")


if __name__ == "__main__":
    main()
