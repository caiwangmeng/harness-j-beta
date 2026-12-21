#!/bin/bash
# harness-j 一键入口：读 config/harness.conf（模型密钥 / ASR 等非模型项）后直接起 CLI。
# 与 bin/harness-j.sh 的区别：本文件是"轻量直起"（不做自动重打包、不管 pid），
# 常规使用请优先 bin/harness-j.sh（它带 serve 常驻、日志轮转、进程探测）。
#
# 工程位置一律由脚本自身位置推导（$HERE），不含任何机器/账号专有的绝对路径。
HERE="$(cd "$(dirname "$0")" && pwd -P)"
# 与 bin/harness-j.sh 同口径导出这两个变量：conf 里可以写 $HARNESS_REPO_ROOT / $HOME，
# 少了它们，`HARNESS_WORK_DIR=$HARNESS_REPO_ROOT` 会被 source 成空串（工作区就变成 "/"）。
export HARNESS_J_HOME="${HARNESS_J_HOME:-$(cd "$HERE/.." && pwd -P)}"
export HARNESS_REPO_ROOT="${HARNESS_REPO_ROOT:-$(cd "$HARNESS_J_HOME/.." && pwd -P)}"
set -a
source "$HERE/harness.conf"
set +a
. "$HERE/../bin/resolve-jdk.sh"   # 定位 JDK 21（conf 里 JAVA_HOME 过期/缺失时自动回退）
. "$HERE/../bin/jvm-opts.sh"      # JVM 参数档位（默认按本机 2核/8GB 定档），覆盖项见该文件头
JAR="$HARNESS_J_HOME/harness-cli/target/harness-cli-0.1.0-SNAPSHOT.jar"
if [ ! -f "$JAR" ]; then
  echo "harness.sh: 找不到可执行 jar：$JAR" >&2
  echo "           先构建：cd \"$HARNESS_J_HOME\" && mvn -q clean package -DskipTests" >&2
  exit 1
fi
if [ "${1:-}" = serve ]; then harness_jvm_opts serve; else harness_jvm_opts cli; fi
exec "$JAVA_BIN" "${HARNESS_JVM_OPTS[@]}" -jar "$JAR" "$@"
