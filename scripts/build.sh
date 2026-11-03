#!/usr/bin/env bash
# ============================================================================
# KidsTVPlayer 命令行打包（无需 Android Studio）
#
# 用法：
#   bash scripts/build.sh              # 打包 release（自动签名，可直接装机）
#   bash scripts/build.sh debug        # 打包 debug（体积大、不混淆，排障用）
#   bash scripts/build.sh release clean# 先 clean 再打包
#
# 产物：app/build/outputs/apk/<mode>/*.apk
# ============================================================================
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=./env.sh
source "$ROOT/scripts/env.sh"

say() { printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }
ok()  { printf '    \033[32m[ok]\033[0m %s\n' "$*"; }
die() { printf '\n\033[31m[x] %s\033[0m\n' "$*" >&2; exit 1; }

MODE="${1:-release}"
DO_CLEAN="${2:-}"

case "$MODE" in
    release) TASK=":app:assembleRelease"; APK_DIR="$ROOT/app/build/outputs/apk/release" ;;
    debug)   TASK=":app:assembleDebug";   APK_DIR="$ROOT/app/build/outputs/apk/debug" ;;
    *)       die "未知模式：$MODE（可用：release / debug）" ;;
esac

_kidstv_check || exit 1

# ---------------------------------------------------------------------------
# local.properties（记录 SDK 路径，缺失会导致 Gradle 直接报错）
# ---------------------------------------------------------------------------
if [ ! -f "$ROOT/local.properties" ]; then
    SDK_FOR_PROPS="$(cygpath -w "$KIDSTV_SDK" 2>/dev/null || echo "$KIDSTV_SDK")"
    SDK_FOR_PROPS="$(printf '%s' "$SDK_FOR_PROPS" | sed 's#\\#/#g; s#:#\\:#')"
    printf 'sdk.dir=%s\n' "$SDK_FOR_PROPS" > "$ROOT/local.properties"
    ok "生成 local.properties"
fi

# ---------------------------------------------------------------------------
# release 签名（未签名的 apk 装不上电视，必须自签名）
# ---------------------------------------------------------------------------
if [ "$MODE" = "release" ]; then
    KS_DIR="$ROOT/keystore"
    KS_FILE="$KS_DIR/kidstv.jks"
    KS_PROPS="$ROOT/keystore.properties"
    STORE_PASS="kidstv2026"
    KEY_ALIAS="kidstv"

    if [ ! -f "$KS_FILE" ]; then
        say "生成签名密钥"
        mkdir -p "$KS_DIR"
        "$KIDSTV_JDK/bin/keytool.exe" -genkeypair -v \
            -keystore "$KS_FILE" \
            -alias "$KEY_ALIAS" \
            -keyalg RSA -keysize 2048 -validity 10950 \
            -storepass "$STORE_PASS" -keypass "$STORE_PASS" \
            -dname "CN=KidsTV Player, OU=Home, O=Home, L=Beijing, ST=Beijing, C=CN" \
            2>&1 | sed 's/^/    /'
        ok "密钥已生成：$KS_FILE（请备份，换签会导致覆盖安装失败）"
    fi

    if [ ! -f "$KS_PROPS" ]; then
        cat > "$KS_PROPS" <<EOF
# 本地签名配置（已在 .gitignore 中排除，勿提交）
storeFile=keystore/kidstv.jks
storePassword=$STORE_PASS
keyAlias=$KEY_ALIAS
keyPassword=$STORE_PASS
EOF
        ok "生成 keystore.properties"
    fi
fi

# ---------------------------------------------------------------------------
# 执行构建
# ---------------------------------------------------------------------------
say "Gradle $MODE 构建中"
echo "    JAVA_HOME = $JAVA_HOME"
echo "    SDK       = $ANDROID_HOME"
echo "    首次构建需下载依赖，约 3-10 分钟；后续增量约 30 秒"
echo

GRADLE_ARGS=(-p "$ROOT" "$TASK" --console=plain --stacktrace)
[ "$DO_CLEAN" = "clean" ] && GRADLE_ARGS+=(--rerun-tasks)

if ! "$KIDSTV_GRADLE/bin/gradle" "${GRADLE_ARGS[@]}"; then
    die "构建失败。常见原因：网络取不到依赖（检查 settings.gradle.kts 镜像）、代码编译错误（看上方 Kotlin 报错行号）"
fi

# ---------------------------------------------------------------------------
# 产物
# ---------------------------------------------------------------------------
APK="$(find "$APK_DIR" -maxdepth 1 -name '*.apk' ! -name '*unsigned*' 2>/dev/null | head -1)"
[ -n "$APK" ] || die "构建成功但未找到 apk，请检查 $APK_DIR"

SIZE="$(du -h "$APK" | cut -f1)"
say "构建完成"
echo "    产物：$APK"
echo "    体积：$SIZE"
echo
echo "    装到电视：bash scripts/adb-install.sh <电视IP>"
echo "    U 盘安装：把上面的 apk 拷到 U 盘，插电视用文件管理器打开安装"
