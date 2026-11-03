#!/usr/bin/env bash
# ============================================================================
# 环境变量导出（由其他脚本 source，不单独执行）
# 全部指向工程内 tools/，不依赖系统已装的 JDK / Android SDK。
# ============================================================================

# 本文件所在目录的上一级 = 工程根
_kidstv_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

KIDSTV_ROOT="$_kidstv_root"
KIDSTV_TOOLS="$_kidstv_root/tools"
KIDSTV_JDK="$KIDSTV_TOOLS/jdk17"
KIDSTV_SDK="$KIDSTV_TOOLS/android-sdk"
KIDSTV_GRADLE="$KIDSTV_TOOLS/gradle-8.4"
KIDSTV_ADB="$KIDSTV_SDK/platform-tools/adb.exe"

# Git Bash 的 /d/xxx 路径 Java 系工具不认，统一转 Windows 路径
_kidstv_win() {
    if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else printf '%s' "$1"; fi
}

export JAVA_HOME="$(_kidstv_win "$KIDSTV_JDK")"
export ANDROID_HOME="$(_kidstv_win "$KIDSTV_SDK")"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export GRADLE_USER_HOME="$(_kidstv_win "$KIDSTV_TOOLS/gradle-home")"

# 让 java / adb / gradle 可直接调用
export PATH="$KIDSTV_JDK/bin:$KIDSTV_SDK/platform-tools:$KIDSTV_GRADLE/bin:$PATH"

# 统一 UTF-8，避免 Windows 下中文资源编译乱码
export LANG="${LANG:-zh_CN.UTF-8}"

_kidstv_check() {
    local ok=1
    if [ ! -x "$KIDSTV_JDK/bin/java.exe" ] && [ ! -x "$KIDSTV_JDK/bin/java" ]; then
        echo "[x] 缺少 JDK：$KIDSTV_JDK"; ok=0
    fi
    if [ ! -d "$KIDSTV_SDK/platforms/android-34" ]; then
        echo "[x] 缺少 Android SDK platform 34：$KIDSTV_SDK"; ok=0
    fi
    if [ ! -x "$KIDSTV_GRADLE/bin/gradle" ]; then
        echo "[x] 缺少 Gradle：$KIDSTV_GRADLE"; ok=0
    fi
    if [ "$ok" -eq 0 ]; then
        echo "    请先运行： bash scripts/setup-env.sh"
        return 1
    fi
    return 0
}
