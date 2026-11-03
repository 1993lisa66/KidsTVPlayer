#!/usr/bin/env bash
# ============================================================================
# adb 网络调试：连接电视、安装 APK、抓 logcat
#
# 前置（电视端一次性设置）：
#   设置 → 关于 → 产品型号，连续按「确认」键 5~8 次 → 提示"已进入开发者模式"
#   返回 → 设置 → 更多设置 → 开发者选项
#       ✔ USB 调试
#       ✔ ADB 网络调试（部分机型叫「网络调试」/「ADB over network」）
#   设置 → 账号与安全 → 允许安装未知来源应用（执行 .bat / 允许本机安装）
#
# 用法：
#   bash scripts/adb-install.sh 192.168.1.50            # 连接 + 安装 release
#   bash scripts/adb-install.sh 192.168.1.50 debug      # 安装 debug 包
#   bash scripts/adb-install.sh 192.168.1.50 --logcat   # 只连上并实时看日志
#   bash scripts/adb-install.sh 192.168.1.50 --uninstall
# ============================================================================
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=./env.sh
source "$ROOT/scripts/env.sh"

say() { printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }
warn(){ printf '    \033[33m[!]\033[0m %s\n' "$*"; }
die() { printf '\n\033[31m[x] %s\033[0m\n' "$*" >&2; exit 1; }

[ -x "$KIDSTV_ADB" ] || die "adb 未安装，请先运行 bash scripts/setup-env.sh"

IP="${1:-}"
[ -n "$IP" ] || die "用法：bash scripts/adb-install.sh <电视IP> [debug|--logcat|--uninstall]"
shift || true
ARG="${1:-}"

# ---------------------------------------------------------------------------
# 连接
# ---------------------------------------------------------------------------
say "连接电视 $IP:5555"
"$KIDSTV_ADB" connect "$IP:5555" 2>&1 | sed 's/^/    /'

STATE="$("$KIDSTV_ADB" -s "$IP:5555" get-state 2>/dev/null || echo unknown)"
if [ "$STATE" != "device" ]; then
    die "连接失败。排查顺序：
    1) 电视是否与电脑同一局域网（ping $IP）
    2) 电视开发者选项里是否打开「ADB 网络调试」
    3) 部分小米电视首次连接需在电视弹窗点「允许」，遥控器确认
    4) 端口可能不是 5555，可试：adb connect $IP:5555 后看电视端提示"
fi

MODEL="$("$KIDSTV_ADB" -s "$IP:5555" shell getprop ro.product.model 2>/dev/null | tr -d '\r')"
ANDROID_V="$("$KIDSTV_ADB" -s "$IP:5555" shell getprop ro.build.version.release 2>/dev/null | tr -d '\r')"
ABI="$("$KIDSTV_ADB" -s "$IP:5555" shell getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r')"
printf '    \033[32m[ok]\033[0m %s / Android %s / %s\n' "$MODEL" "$ANDROID_V" "$ABI"

case "$ARG" in
    --uninstall)
        say "卸载"
        "$KIDSTV_ADB" -s "$IP:5555" uninstall com.kidstv.player 2>&1 | sed 's/^/    /' || true
        "$KIDSTV_ADB" -s "$IP:5555" uninstall com.kidstv.player.debug 2>&1 | sed 's/^/    /' || true
        exit 0
        ;;
    --logcat)
        say "实时日志（Ctrl+C 退出）"
        echo "    过滤：KidsTV 业务日志 + AndroidRuntime 崩溃栈"
        "$KIDSTV_ADB" -s "$IP:5555" logcat -v time KidsTV:V AndroidRuntime:E System.err:W '*:S'
        exit 0
        ;;
esac

# ---------------------------------------------------------------------------
# 安装
# ---------------------------------------------------------------------------
MODE="${ARG:-release}"
case "$MODE" in
    release) APK_DIR="$ROOT/app/build/outputs/apk/release"; PKG="com.kidstv.player" ;;
    debug)   APK_DIR="$ROOT/app/build/outputs/apk/debug";   PKG="com.kidstv.player.debug" ;;
    *)       die "未知参数：$MODE（可用：debug / --logcat / --uninstall）" ;;
esac

APK="$(find "$APK_DIR" -maxdepth 1 -name '*.apk' ! -name '*unsigned*' 2>/dev/null | head -1)"
if [ -z "$APK" ]; then
    warn "未找到 $MODE 包，先执行打包…"
    bash "$ROOT/scripts/build.sh" "$MODE"
    APK="$(find "$APK_DIR" -maxdepth 1 -name '*.apk' ! -name '*unsigned*' | head -1)"
fi
[ -n "$APK" ] || die "仍未找到 apk"

say "安装 $(basename "$APK")（$(du -h "$APK" | cut -f1)）"
# -r 覆盖安装保留数据；首次安装遇到 INSTALL_FAILED_UPDATE_INCOMPATIBLE 需先 --uninstall
"$KIDSTV_ADB" -s "$IP:5555" install -r "$APK" 2>&1 | sed 's/^/    /'

say "启动"
"$KIDSTV_ADB" -s "$IP:5555" shell monkey -p "$PKG" -c android.intent.category.LEANBACK_LAUNCHER 1 \
    2>&1 | tail -2 | sed 's/^/    /'

say "完成"
echo "    看日志：bash scripts/adb-install.sh $IP --logcat"
echo "    截图  ：$KIDSTV_ADB -s $IP:5555 exec-out screencap -p > screen.png"
