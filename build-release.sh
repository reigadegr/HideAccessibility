#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"

# ============================================================
# 路径解析：不依赖 local.properties 或 Android Studio 配置。
# 家目录从脚本位置推导（<home>/project/hide_accessibility 向上两级），
# 也可用 HA_HOME 显式覆盖；SDK 固定取 $HOME/Android/Sdk。
# ============================================================

# 后台/非登录 shell 下 gradlew 会解析到 /root/.gradle 并因无法创建
# 锁文件目录而失败，因此必须显式固定 HOME 与 Gradle 用户目录。
: "${HA_HOME:=$(cd "$PWD/../.." && pwd)}"
export HOME="$HA_HOME"
export GRADLE_USER_HOME="$HOME/.gradle"

# JDK 21（AGP 9.x 要求）。这一行不能省，也不能靠系统默认 java：
# /usr/bin/java 指向 /usr/lib/jvm/java-25-openjdk-amd64，那台上装的是
# openjdk-25-**jre**，bin/ 里只有 java/jpackage/keytool/rmiregistry。
# Gradle 会把它当 Current JVM 去解析 toolchain，然后报：
#   Toolchain installation '.../java-25-openjdk-amd64' does not provide
#   the required capabilities: [JAVA_COMPILER]
# 固定成完整的 21 之后，Current JVM 就是带 javac 的 JDK。
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export PATH="$JAVA_HOME/bin:$PATH"

# 当前 shell 的 HOME 可能是 /root，AGP 的 analytics 会尝试写 /root/.android
# 而失败（仅告警，但会污染输出）。固定到真实用户目录。
export ANDROID_USER_HOME="$HOME/.android"

if [[ ! -x "$JAVA_HOME/bin/javac" ]]; then
    echo "未找到 $JAVA_HOME/bin/javac：请确认装的是 openjdk-21-jdk 而不是 openjdk-21-jre。" >&2
    exit 1
fi

# Android SDK 绝对路径
SDK_DIR="$HOME/Android/Sdk"
if [[ ! -d "$SDK_DIR" ]]; then
    echo "未找到 Android SDK：$SDK_DIR" >&2
    exit 1
fi
# local.properties 由本脚本按硬编码路径生成，不依赖外部文件
printf 'sdk.dir=%s\n' "$SDK_DIR" > local.properties

# ------------------------------------------------------------
# 签名：直接复用 ColorOSToolbox 的那把 key，同机不再生成第二份 keystore。
# 与那个项目的差别只在于本项目签名走 -P 属性（见 app/build.gradle.kts），
# 而不是把 signingConfigs 写死在 build.gradle.kts 里。
#
# 共用一把 key 签另一个包名（app.hide.accessibility）不影响安装和运行：
# Android 只要求「同一包名的更新必须用同一把 key」，跨包名共用是合法的。
# ------------------------------------------------------------
KEYSTORE="$HA_HOME/project/lycky/ColorOSToolbox/keystore/colorostoolbox.jks"
STORE_PASS="54c500360e1fee0377c267b11e653468"
KEY_ALIAS="ctoolbox"

if [[ ! -f "$KEYSTORE" ]]; then
    echo "缺少 keystore：$KEYSTORE" >&2
    exit 1
fi

# 本地构建的 versionCode：这个仓库是浅克隆（describe 拿不到 tag），
# build.gradle.kts 会退化成返回「提交数」——可能比手机上已装的版本还小。
# 那等于给系统装了个降级包：ColorOS 会把它当非法降级在开机时直接回滚删除，
# 模块连数据目录一起消失（表现为"模块被卸载了"）。
# 所以本地构建默认改用随时间单调递增的 versionCode（epoch 分钟数），
# 需要精确控制时照旧用 -Phideaccessibility.versionCode=... 覆盖。
if [[ "$*" != *"hideaccessibility.versionCode"* ]]; then
    set -- "$@" "-Phideaccessibility.versionCode=$(( $(date +%s) / 60 ))"
fi

# Extra arguments are forwarded, e.g. ./build-release.sh --offline
./gradlew :app:assembleRelease --no-daemon \
    "-Phideaccessibility.storeFile=$KEYSTORE" \
    "-Phideaccessibility.storePassword=$STORE_PASS" \
    "-Phideaccessibility.keyAlias=$KEY_ALIAS" \
    "$@"

APK="app/build/outputs/apk/release/app-release.apk"
if [[ ! -f "$APK" ]]; then
    echo "构建完成，但没有找到 $APK" >&2
    echo "（若产物是 app-release-unsigned.apk，说明 -P 签名参数没有生效）" >&2
    exit 1
fi

# 版本号：本项目的 versionName/versionCode 是 build.gradle.kts 从 git 推导的，
# 脚本里没有字面量可以 sed，所以改读 AGP 生成的 output-metadata.json。
META="app/build/outputs/apk/release/output-metadata.json"
VERSION="$(sed -n 's/.*"versionName"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$META" 2>/dev/null | head -n 1)"
VERSION="${VERSION:-unknown}"
mkdir -p dist
OUT="dist/HideAccessibility-${VERSION}.apk"
cp -f "$APK" "$OUT"

# Verify with the apksigner from the hardcoded SDK build-tools path.
APKSIGNER="$SDK_DIR/build-tools/37.0.0/apksigner"
if [[ -x "$APKSIGNER" ]]; then
    "$APKSIGNER" verify "$OUT" >/dev/null
    echo "签名校验通过"
fi

# 本项目 release 没开 R8（isMinifyEnabled = false），通常不会有 mapping.txt。
# 一旦以后打开混淆，映射表必须随版本号一起存档，否则崩溃栈还原不回来。
MAPPING="app/build/outputs/mapping/release/mapping.txt"
if [[ -f "$MAPPING" ]]; then
    cp -f "$MAPPING" "dist/mapping-${VERSION}.txt"
    echo "混淆映射表: $PWD/dist/mapping-${VERSION}.txt"
else
    echo "提示：没有 $MAPPING（本项目未启用 R8，属预期情况）。"
fi

echo
echo "Release APK: $PWD/$OUT"
sha256sum "$OUT"
