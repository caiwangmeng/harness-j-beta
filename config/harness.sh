#!/bin/bash
# harness-j 一键入口：读 config/harness.conf（Java21 路径 + 模型密钥）
set -a
source "$(dirname "$0")/harness.conf"
set +a
JAR="$(cd "$(dirname "$0")/.." && pwd)/harness-cli/target/harness-cli-0.1.0-SNAPSHOT.jar"
exec "$JAVA_HOME/bin/java" -jar "$JAR" "$@"
