#!/usr/bin/env bash
# ============================================================================
# KidsTVPlayer 命令行工具链一键安装（无需 Android Studio）
#
#   安装内容：JDK 17 + Android SDK(platform-tools / android-34 / build-tools 34.0.0)
#             + Gradle 8.4
#   安装位置：工程内 ./tools ，不写注册表、不改系统环境变量、不碰系统目录
#   卸载方式：rm -rf tools/  即彻底移除
#
# 用法：bash scripts/setup-env.sh
# 全部走国内镜像；已存在的组件自动跳过，可反复执行。
# ============================================================================
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TOOLS="$ROOT/tools"
mkdir -p "$TOOLS"

JDK_DIR="$TOOLS/jdk17"
SDK_DIR="$TOOLS/android-sdk"
GRADLE_DIR="$TOOLS/gradle-8.4"

# --- 下载源（已实测可达） ---------------------------------------------------
# JDK：清华 Adoptium 镜像优先，华为云 openjdk 兜底
JDK_URLS=(
    "https://mirrors.tuna.tsinghua.edu.cn/Adoptium/17/jdk/x64/windows/OpenJDK17U-jdk_x64_windows_hotspot_17.0.20.1_1.zip"
    "https://mirrors.huaweicloud.com/openjdk/17.0.2/openjdk-17.0.2_windows-x64_bin.zip"
)
# Android cmdline-tools：Google 官方（实测 TTFB 0.5s）
SDK_URL="https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip"
# Gradle：腾讯镜像（官方 services.gradle.org 实测超时不可用）
GRADLE_URL="https://mirrors.cloud.tencent.com/gradle/gradle-8.4-bin.zip"

SDK_PACKAGES=(
    "platform-tools"
    "platforms;android-34"
    "build-tools;34.0.0"
)

say() { printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }
ok()  { printf '    \033[32m[ok]\033[0m %s\n' "$*"; }
warn(){ printf '    \033[33m[!]\033[0m %s\n' "$*"; }
die() { printf '\n\033[31m[x] %s\033[0m\n' "$*" >&2; exit 1; }

winpath() {
    if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else printf '%s' "$1"; fi
}

# 用 Python 解压（Git Bash 不保证有 unzip；本机 Python 已验证可用）
unzip_to() {
    python -c "import sys,zipfile,os
zipfile.ZipFile(sys.argv[1]).extractall(sys.argv[2])" "$1" "$2"
}

# 带重试的下载；已有完整文件则复用（中断后重跑不必重新下几百 MB）
fetch() {
    local url="$1" out="$2" i
    if [ -f "$out" ] && [ "$(stat -c%s "$out" 2>/dev/null || echo 0)" -gt 1048576 ]; then
        warn "复用已下载文件 $(basename "$out")（$(du -h "$out" | cut -f1)）"
        return 0
    fi
    for i in 1 2 3; do
        if curl -L --fail --retry 3 --retry-delay 2 --connect-timeout 20 \
                --speed-time 60 --speed-limit 1024 -sS -o "$out" "$url"; then
            return 0
        fi
        warn "下载失败（第 $i 次），重试中…"
        sleep 2
    done
    return 1
}

# ---------------------------------------------------------------------------
# 1. JDK 17
# ---------------------------------------------------------------------------
say "1/4 JDK 17"
if [ -x "$JDK_DIR/bin/java.exe" ] || [ -x "$JDK_DIR/bin/java" ]; then
    ok "已安装，跳过"
else
    TMPZIP="$TOOLS/_jdk.zip"; rm -f "$TMPZIP"
    got=0
    for u in "${JDK_URLS[@]}"; do
        echo "    尝试：$u"
        if fetch "$u" "$TMPZIP"; then got=1; break; fi
        warn "该源不可用，切换下一个"
    done
    [ "$got" -eq 1 ] || die "JDK 下载全部失败，请检查网络或手动把 JDK17 解压到 $JDK_DIR"

    if find "$TOOLS/_jdk_x" -maxdepth 4 -type f \( -name java.exe -o -name java \) -path '*/bin/*' 2>/dev/null | grep -q .; then
        warn "复用已解压目录"
    else
        echo "    解压中…"
        rm -rf "$TOOLS/_jdk_x"; mkdir -p "$TOOLS/_jdk_x"
        unzip_to "$TMPZIP" "$TOOLS/_jdk_x"
    fi

    # 压缩包内层目录名随版本变化（jdk-17.0.20.1+1 / jdk-17.0.2），动态定位。
    # 注意深度：_jdk_x/<jdk-dir>/bin/java.exe 是 3 层，maxdepth 不能小于 4
    SRC="$(find "$TOOLS/_jdk_x" -maxdepth 4 -type f \( -name java.exe -o -name java \) -path '*/bin/*' 2>/dev/null | head -1)"
    [ -n "$SRC" ] || die "JDK 压缩包结构异常，未找到 bin/java（请检查 $TOOLS/_jdk_x）"
    SRC="$(dirname "$(dirname "$SRC")")"
    mv "$SRC" "$JDK_DIR"
    rm -rf "$TOOLS/_jdk_x" "$TMPZIP"
    ok "完成：$JDK_DIR"
fi
"$JDK_DIR/bin/java.exe" -version 2>&1 | head -1 | sed 's/^/    /' || true

# ---------------------------------------------------------------------------
# 2. Android cmdline-tools
# ---------------------------------------------------------------------------
say "2/4 Android cmdline-tools"
SDKMANAGER="$SDK_DIR/cmdline-tools/latest/bin/sdkmanager.bat"
if [ -f "$SDKMANAGER" ]; then
    ok "已安装，跳过"
else
    TMPZIP="$TOOLS/_cmdline.zip"; rm -f "$TMPZIP"
    fetch "$SDK_URL" "$TMPZIP" || die "cmdline-tools 下载失败"

    echo "    解压中…"
    rm -rf "$TOOLS/_cmdline_x"; mkdir -p "$TOOLS/_cmdline_x"
    unzip_to "$TMPZIP" "$TOOLS/_cmdline_x"
    mkdir -p "$SDK_DIR/cmdline-tools"
    rm -rf "$SDK_DIR/cmdline-tools/latest"
    mv "$TOOLS/_cmdline_x/cmdline-tools" "$SDK_DIR/cmdline-tools/latest"
    rm -rf "$TOOLS/_cmdline_x" "$TMPZIP"
    ok "完成：$SDKMANAGER"
fi

# ---------------------------------------------------------------------------
# 3. SDK 组件（platform-34 / build-tools / platform-tools）
# ---------------------------------------------------------------------------
say "3/4 Android SDK 组件"
export JAVA_HOME="$(winpath "$JDK_DIR")"
export PATH="$JDK_DIR/bin:$PATH"

# 许可证需先接受，否则 install 会静默失败
printf 'y\n%.0s' $(seq 1 60) | "$SDKMANAGER" --licenses >/dev/null 2>&1 || true
ok "许可协议已接受"

for pkg in "${SDK_PACKAGES[@]}"; do
    printf '    安装 %s … ' "$pkg"
    if "$SDKMANAGER" "$pkg" >/dev/null 2>&1; then
        printf '\033[32mok\033[0m\n'
    else
        printf '\033[31m失败\033[0m\n'; die "组件 $pkg 安装失败，可手动执行：$SDKMANAGER $pkg"
    fi
done

# ---------------------------------------------------------------------------
# 4. Gradle 8.4
# ---------------------------------------------------------------------------
say "4/4 Gradle 8.4"
if [ -x "$GRADLE_DIR/bin/gradle" ]; then
    ok "已安装，跳过"
else
    TMPZIP="$TOOLS/_gradle.zip"; rm -f "$TMPZIP"
    fetch "$GRADLE_URL" "$TMPZIP" || die "Gradle 下载失败"
    echo "    解压中…"
    unzip_to "$TMPZIP" "$TOOLS"
    rm -f "$TMPZIP"
    [ -x "$GRADLE_DIR/bin/gradle" ] || die "Gradle 解压后目录异常"
    ok "完成：$GRADLE_DIR"
fi

# ---------------------------------------------------------------------------
# 收尾：写入 local.properties
# ---------------------------------------------------------------------------
say "写入 local.properties"
SDK_FOR_PROPS="$(winpath "$SDK_DIR" | sed 's#\\#/#g; s#:#\\:#')"
printf 'sdk.dir=%s\n' "$SDK_FOR_PROPS" > "$ROOT/local.properties"
ok "sdk.dir=$SDK_FOR_PROPS"

say "环境就绪"
cat <<EOF
    JDK     : $JDK_DIR
    SDK     : $SDK_DIR
    Gradle  : $GRADLE_DIR
    下一步  : bash scripts/build.sh release
EOF
