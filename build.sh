#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}"
API="${SERVER_API:-/opt/minecraft/libraries/org/purpurmc/purpur/purpur-api/1.21.8-R0.1-SNAPSHOT/purpur-api-1.21.8-R0.1-SNAPSHOT.jar}"
TOWNY="${TOWNY_JAR:-$ROOT/../townbank/libs/Towny-0.103.2.0.jar}"
SQLITE="${SQLITE_JAR:-/opt/minecraft/libraries/org/xerial/sqlite-jdbc/3.49.1.0/sqlite-jdbc-3.49.1.0.jar}"
OUT="${BUILD_DIR:-$ROOT/build}"
DIST="${DIST_DIR:-$ROOT/dist}"
exec 9>/tmp/minecraft-build.lock
flock 9
CP="$API:$TOWNY:$SQLITE"
for pattern in 'guava-*-jre.jar' 'adventure-api-*.jar' 'adventure-key-*.jar' 'bungeecord-chat-*.jar' 'annotations-*.jar' 'slf4j-api-*.jar'; do
  dep="$(find /opt/minecraft/libraries -name "$pattern" -print | sort -V | tail -1)"
  if [ -n "$dep" ]; then CP="$CP:$dep"; fi
done
mkdir -p "$OUT/classes" "$OUT/tests" "$DIST"
find "$ROOT/domtowngovernance/src/main/java" -name '*.java' > "$OUT/sources.txt"
"$JAVA_HOME/bin/javac" --release 21 -encoding UTF-8 -cp "$CP" -d "$OUT/classes" @"$OUT/sources.txt"
"$JAVA_HOME/bin/javac" --release 21 -encoding UTF-8 -cp "$CP:$OUT/classes" -d "$OUT/tests" "$ROOT/tests/net/domcraft/towngovernance/GovernanceTest.java"
"$JAVA_HOME/bin/java" -cp "$CP:$OUT/classes:$OUT/tests" net.domcraft.towngovernance.GovernanceTest "$OUT/tests"
# Bundle the exact local driver and its platform native libraries; startup needs no download.
python3 - "$SQLITE" "$OUT/classes" <<'PY'
import sys,zipfile,pathlib
root=pathlib.Path(sys.argv[2])
with zipfile.ZipFile(sys.argv[1]) as z:
 for f in z.infolist():
  if f.is_dir() or f.filename=='module-info.class' or f.filename.startswith('META-INF/versions/') or f.filename.upper().endswith(('.SF','.RSA','.DSA')):continue
  if f.filename=='META-INF/MANIFEST.MF':continue
  p=root/f.filename;p.parent.mkdir(parents=True,exist_ok=True);p.write_bytes(z.read(f))
PY
cp -a "$ROOT/domtowngovernance/src/main/resources/." "$OUT/classes/"
"$JAVA_HOME/bin/jar" --create --file "$DIST/DomTownGovernance-1.0.0.jar" -C "$OUT/classes" .
sha256sum "$DIST/DomTownGovernance-1.0.0.jar"
