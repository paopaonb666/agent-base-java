#!/usr/bin/env bash
# 预发布 staging 消费者 Gate（v3 §8.3 / docs/releasing.md）：
#  1) 以 release profile 安装两模块到临时本地仓库（不触网 deploy，GPG 默认跳过）；
#  2) 校验 jar/sources/javadoc 存在、flattened POM 无 ${...} 残留；
#  3) 空目录消费者 POM 仅指向 file:// stage 仓库，独立本地仓库解析依赖；
#  4) java -cp agent-base.jar Version 输出 == REV（tag 剥 v 前缀后的版本）。
# 用法：scripts/release/staging_gate.sh [REV]；REV 省略时读根 pom <revision>。
# 环境：MVN_BIN（默认 mvn）、JAVA_BIN（默认 java）、STAGE_KEEP=1 保留临时目录。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

MVN_BIN="${MVN_BIN:-mvn}"
JAVA_BIN="${JAVA_BIN:-java}"
PYTHON_BIN="${PYTHON_BIN:-python3}"
POM_REV="$("$PYTHON_BIN" - <<'PY'
import re, pathlib
text = pathlib.Path("pom.xml").read_text(encoding="utf-8")
m = re.search(r"<revision>([^<]+)</revision>", text)
print(m.group(1).strip() if m else "")
PY
)"
if [ -z "$POM_REV" ]; then
  echo "[staging-gate] 无法从 pom.xml 读取 <revision>" >&2
  exit 2
fi
REV="${1:-$POM_REV}"
if [ "$REV" != "$POM_REV" ]; then
  echo "[staging-gate] REV=$REV 与 pom revision=$POM_REV 不一致" >&2
  exit 2
fi

TMP_BASE="${TMPDIR:-/tmp}"
WORK="$(mktemp -d "$TMP_BASE/agent-base-stage.XXXXXX")"
STAGE_REPO="${STAGE_REPO_DIR:-$WORK/stage-repo}"
CONSUMER_DIR="$WORK/consumer"
CONSUMER_REPO="${CONSUMER_REPO_DIR:-$WORK/consumer-repo}"
cleanup() {
  if [ "${STAGE_KEEP:-0}" = "1" ]; then
    echo "[staging-gate] 保留临时目录：$WORK"
  else
    rm -rf "$WORK"
  fi
}
trap cleanup EXIT

echo "[staging-gate] REV=$REV stage-repo=$STAGE_REPO"
"$MVN_BIN" -B -Prelease -Drevision="$REV" -DskipTests -Dgpg.skip=true \
  install -Dmaven.repo.local="$STAGE_REPO"

BASE_DIR="$STAGE_REPO/io/github/paopaonb666/agent-base/$REV"
MEM_DIR="$STAGE_REPO/io/github/paopaonb666/agent-base-memory/$REV"
for f in \
  "$BASE_DIR/agent-base-$REV.jar" \
  "$BASE_DIR/agent-base-$REV-sources.jar" \
  "$BASE_DIR/agent-base-$REV-javadoc.jar" \
  "$MEM_DIR/agent-base-memory-$REV.jar" \
  "$MEM_DIR/agent-base-memory-$REV-sources.jar" \
  "$MEM_DIR/agent-base-memory-$REV-javadoc.jar"; do
  if [ ! -f "$f" ]; then
    echo "[staging-gate] 缺失制品：$f" >&2
    exit 1
  fi
done
if grep -R -n '\${' "$BASE_DIR"/*.pom "$MEM_DIR"/*.pom; then
  echo "[staging-gate] installed 模块 POM 存在未展开占位符" >&2
  exit 1
fi
ROOT_DIR="$STAGE_REPO/io/github/paopaonb666/agent-base-java/$REV"
if [ -d "$ROOT_DIR" ] && grep -R -n -E '\$\{(revision|sha1|changelist|project\.version)\}' "$ROOT_DIR"/*.pom; then
  echo "[staging-gate] installed 父 POM 存在 CI-friendly/project.version 占位符残留" >&2
  exit 1
fi
echo "[staging-gate] 制品与 flattened POM 检查通过"

case "$STAGE_REPO" in
  [A-Za-z]:/*) REPO_URL="file:///$STAGE_REPO" ;;
  *) REPO_URL="file://$STAGE_REPO" ;;
esac
mkdir -p "$CONSUMER_DIR"
cat > "$CONSUMER_DIR/pom.xml" <<POM
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>
  <groupId>io.github.paopaonb666.staging</groupId>
  <artifactId>staging-consumer</artifactId>
  <version>1.0.0</version>
  <packaging>pom</packaging>
  <properties><maven.compiler.release>21</maven.compiler.release></properties>
  <repositories>
    <repository>
      <id>staging-local</id>
      <url>$REPO_URL</url>
    </repository>
  </repositories>
  <dependencies>
    <dependency>
      <groupId>io.github.paopaonb666</groupId>
      <artifactId>agent-base</artifactId>
      <version>$REV</version>
    </dependency>
    <dependency>
      <groupId>io.github.paopaonb666</groupId>
      <artifactId>agent-base-memory</artifactId>
      <version>$REV</version>
    </dependency>
  </dependencies>
</project>
POM
"$MVN_BIN" -B -q -f "$CONSUMER_DIR/pom.xml" -Dmaven.repo.local="$CONSUMER_REPO" \
  dependency:resolve
echo "[staging-gate] 空目录消费者依赖解析通过"

VERSION_OUT="$("$JAVA_BIN" -cp "$BASE_DIR/agent-base-$REV.jar" \
  io.github.paopaonb666.agentbase.Version | tr -d '\r\n')"
if [ "$VERSION_OUT" != "$REV" ]; then
  echo "[staging-gate] Version 输出 '$VERSION_OUT' != REV '$REV'" >&2
  exit 1
fi
echo "[staging-gate] java -cp Version == $REV；GATE PASS"
