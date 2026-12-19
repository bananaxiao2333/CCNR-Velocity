#!/usr/bin/env bash
# Casdoor 直连版门禁：格式、编译、单测、打包。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

if [[ -z "${JAVA_HOME:-}" ]]; then
  for candidate in /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home /usr/lib/jvm/temurin-21-jdk-amd64; do
    if [[ -x "$candidate/bin/javac" ]]; then
      export JAVA_HOME="$candidate"
      break
    fi
  done
fi
if ! command -v java >/dev/null || ! java -version >/dev/null 2>&1; then
  echo "需要 JDK 17+（JAVA_HOME 指向 JDK，而不是 JRE）" >&2
  exit 1
fi

./gradlew --no-daemon spotlessCheck test shadowJar
echo "全部门禁通过。"
