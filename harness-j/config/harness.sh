#!/bin/bash
# harness-j 一键入口：读 config/harness.conf（Java21 路径 + 模型密钥）
HERE="$(cd "$(dirname "$0")" && pwd)"
set -a
source "$HERE/harness.conf"
set +a
. "$HERE/../bin/resolve-jdk.sh"   # 定位 JDK 21（conf 里 JAVA_HOME 过期/缺失时自动回退）
. "$HERE/../bin/jvm-opts.sh"      # JVM 参数档位（本机 2核4线程/8GB），覆盖项见该文件头
JAR="$HERE/../harness-cli/target/harness-cli-0.1.0-SNAPSHOT.jar"
if [ "${1:-}" = serve ]; then harness_jvm_opts serve; else harness_jvm_opts cli; fi
exec "$JAVA_BIN" "${HARNESS_JVM_OPTS[@]}" -jar "$JAR" "$@"
