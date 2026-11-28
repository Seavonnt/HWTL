#!/usr/bin/env bash
# ThunderLauncher 构建/运行脚本
#
# 用法:
#   ./build.sh                 编译并运行（:HMCL:run）
#   ./build.sh :HMCL:classes   只编译
#   ./build.sh :HMCL:package   打包
#
# 为什么不用 ./gradlew:
#   HMCL 的 wrapper 指定 gradle-9.8.0，需要访问 services.gradle.org，
#   国内经常连不通。本脚本优先复用本机 ~/.gradle 里已下载完整的发行版。

set -euo pipefail

cd "$(dirname "$0")/hmcl-src"

# 找一个已完整解压的 Gradle 发行版（版本号最大的那个）
GRADLE_BIN="$(find "$HOME/.gradle/wrapper/dists" -maxdepth 5 -path '*/bin/gradle' -type f 2>/dev/null \
              | sort -V | tail -1)"

if [ -n "$GRADLE_BIN" ]; then
    echo "Gradle: $GRADLE_BIN"
    GRADLE=("$GRADLE_BIN")
else
    echo "本机没有可用的 Gradle 发行版，回退到 ./gradlew（需要网络）"
    GRADLE=("./gradlew")
fi

TASK="${1:-:HMCL:run}"
shift || true

# JAVA_TOOL_OPTIONS 里如果带了代理/自定义 trustStore，可能会干扰 Gradle
exec env -u JAVA_TOOL_OPTIONS "${GRADLE[@]}" "$TASK" --no-daemon --console=plain "$@"
