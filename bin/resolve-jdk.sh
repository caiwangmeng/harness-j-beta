# 定位 JDK 21（source 后可用 $JAVA_BIN；需要 21 见 pom.xml 的 maven.compiler.release）
# 不能只信 JAVA_HOME：本机系统默认 java 是 1.8，conf 又是 gitignore 的，
# 版本不够时 javac 只报「不是语句 / 孤立的 case」这类看不懂的语法错。
# 依次尝试 JAVA_HOME → /usr/libexec/java_home -v 21 → PATH 里的 java。
NEED_JDK="${NEED_JDK:-21}"

java_major() {   # 1.8.0_151 → 8；21.0.13 → 21；拿不到返回非 0
  [ -x "${1:-}" ] || return 1
  v=$("$1" -version 2>&1 | awk -F'"' 'NR==1{print $2}' | awk -F. '{print ($1=="1")?$2:$1}')
  case "$v" in ''|*[!0-9]*) return 1 ;; esac
  printf '%s' "$v"
}
jdk_ok() { m=$(java_major "${1:-}") && [ "$m" -ge "$NEED_JDK" ]; }

JAVA_BIN=""
if jdk_ok "${JAVA_HOME:-}/bin/java"; then
  JAVA_BIN="$JAVA_HOME/bin/java"
else
  H=$(/usr/libexec/java_home -v "$NEED_JDK" 2>/dev/null || true)   # 非 macOS 无此命令，直接落到下一级
  if jdk_ok "${H:-/none}/bin/java"; then
    export JAVA_HOME="$H"; JAVA_BIN="$H/bin/java"
  elif jdk_ok "$(command -v java 2>/dev/null || true)"; then
    JAVA_BIN="$(command -v java)"
    unset JAVA_HOME   # 走到这里说明 JAVA_HOME 已不合格，别让 mvn 继续沿用
  fi
fi
if [ -z "$JAVA_BIN" ]; then
  echo "需要 JDK ${NEED_JDK}+（当前 JAVA_HOME=${JAVA_HOME:-未设置}，且未找到 ${NEED_JDK}）：安装 temurin-21 或在 ${CONF:-config/harness.conf} 写 JAVA_HOME" >&2
  exit 1
fi
export JAVA_BIN
