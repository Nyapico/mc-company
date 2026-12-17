#!/usr/bin/env bash
# domcompany のビルド（Gradle 不使用。paper-api に対して直接コンパイルする）
#
# 使い方:
#   bash build.sh
#
# 出力:
#   dist/domcompany-<version>.jar   （version は src/main/resources/plugin.yml から読む）
#
# 必要なもの:
#   - JDK 21 以上（javac / jar）
#   - paper-api / Vault / PlaceholderAPI の jar
#
# 依存 jar は次の順で探す:
#   1. 環境変数 LIBS に jar を置いたディレクトリを指定
#   2. このリポジトリ直下の libs/
#   3. ../NationSystem/libs/（同じ作業ツリーに置いてある前提）
#   4. ~/.gradle/caches 以下（PlaceholderAPI はここに落ちていることが多い）
set -e

ROOT="$(cd "$(dirname "$0")" && pwd)"
MODULE="$ROOT/domcompany"
SRC="$MODULE/src/main/java"
RES="$MODULE/src/main/resources"
OUT="$ROOT/build"
DIST="$ROOT/dist"

# plugin.yml は CRLF で保存されている。tr で CR を落とさないと、
# バージョン文字列に \r が混ざってファイル名が壊れる（ls では見えるのに開けない jar ができる）。
VERSION="$(grep -E '^version:' "$RES/plugin.yml" | head -1 | tr -d '\r' | awk '{print $2}')"
[ -n "$VERSION" ] || { echo "plugin.yml から version を読めませんでした" >&2; exit 1; }

# --- 依存 jar を集める -------------------------------------------------------
CP=""
add_dir() {
  [ -d "$1" ] || return 0
  for j in "$1"/*.jar; do
    [ -e "$j" ] || continue
    CP="$CP:$j"
  done
}

add_dir "${LIBS:-}"
add_dir "$ROOT/libs"
add_dir "$ROOT/../NationSystem/libs"

[ -f "$ROOT/build.local.sh" ] && . "$ROOT/build.local.sh"
add_dir "${EXTRA_LIBS:-}"


# PlaceholderAPI は libs に無ければ Gradle のキャッシュから拾う
case "$CP" in
  *placeholderapi*) ;;
  *)
    PAPI="$(find "$HOME/.gradle/caches" -iname 'placeholderapi-*.jar' 2>/dev/null | head -1)"
    [ -n "$PAPI" ] && CP="$CP:$PAPI"
    ;;
esac

# paper-api の Material 等は guava の型に依存する。無いと
# 「Cannot attach type annotations ... Multimap not found」でコンパイルが落ちる
case "$CP" in
  *guava*) ;;
  *)
    GUAVA="$(find "$HOME/.gradle/caches" /opt/minecraft/libraries -iname 'guava-*-jre.jar' 2>/dev/null | sort -V | tail -1)"
    [ -n "$GUAVA" ] && CP="$CP:$GUAVA"
    ;;
esac

CP="${CP#:}"
[ -n "$CP" ] || { echo "依存 jar が見つかりません。LIBS を指定してください" >&2; exit 1; }

case "$CP" in
  *[Vv]ault*) ;;
  *) echo "Vault.jar が見つかりません（経済のコンパイルに要ります）" >&2; exit 1 ;;
esac

case "$CP" in
  *paper-api*) ;;
  *) echo "paper-api が見つかりません。libs/ に置くか LIBS を指定してください" >&2; exit 1 ;;
esac


# --- コンパイル --------------------------------------------------------------
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$DIST"

echo "== version: $VERSION"
echo "== compile: $SRC"
find "$SRC" -name '*.java' > "$OUT/sources.txt"
javac -nowarn -encoding UTF-8 --release 21 -cp "$CP" -d "$OUT/classes" @"$OUT/sources.txt"

# --- パッケージング ----------------------------------------------------------
cp -r "$RES/." "$OUT/classes/"
JAR="$DIST/domcompany-$VERSION.jar"
rm -f "$JAR"
(cd "$OUT/classes" && jar --create --file "$JAR" .)

echo "== built: $JAR"
echo "OK"
