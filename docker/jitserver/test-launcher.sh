#!/usr/bin/env bash
set -Eeuo pipefail
source_dir=$(cd "$(dirname "$0")" && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mkdir "$tmp/bin"
printf '#!/usr/bin/env bash\nprintf "%%s\\n" "$@"\n' >"$tmp/bin/java"
chmod +x "$tmp/bin/java"
unset JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS
unset JITSERVER_MODE
export JAVA_HOME="$tmp" JITSERVER_ADDRESS=perf-jitserver JITSERVER_PORT=38400
launch() { bash "$source_dir/run-java.sh" "$@"; }
reject() { if launch "$@" >"$tmp/rejected" 2>&1; then echo "Unexpected acceptance: $*" >&2; exit 1; fi; }
launch -Xmx96m -cp /app/classes com.example.Main >"$tmp/default"
grep -qx -- -XX:-UseJITServer "$tmp/default"
! grep -Eq -- 'RequireJITServer|^-Xnojit$|^-Xint$|JITServerAddress' "$tmp/default"
JITSERVER_MODE=local launch -cp /app/classes com.example.Main >"$tmp/local-explicit"
grep -qx -- -XX:-UseJITServer "$tmp/local-explicit"
JITSERVER_MODE=remote-strict launch -Xmx96m -cp /app/classes com.example.Main >"$tmp/remote"
for expected in -XX:+UseJITServer -XX:+RequireJITServer -XX:-JITServerLocalSyncCompiles -XX:-JITServerUseAOTCache; do
    grep -qx -- "$expected" "$tmp/remote"
done
JITSERVER_MODE=local-calibration launch -cp /app/classes com.example.Main >"$tmp/local"
grep -qx -- -XX:-UseJITServer "$tmp/local"
! grep -q -- RequireJITServer "$tmp/local"
reject -XX:-UseJITServer -cp /app/classes com.example.Main
reject -cp /app/classes -XX:-UseJITServer com.example.Main
reject -Xnojit com.example.Main
reject -Xint com.example.Main
reject @hidden.options com.example.Main
JAVA_TOOL_OPTIONS=-Xnojit reject com.example.Main
JDK_JAVA_OPTIONS=-Xnojit reject com.example.Main
_JAVA_OPTIONS=-Xnojit reject com.example.Main
JITSERVER_MODE=unknown reject com.example.Main
JITSERVER_MODE=remote-strict JITSERVER_PORT=0 reject com.example.Main
JITSERVER_MODE=remote-strict JITSERVER_PORT=65536 reject com.example.Main
JITSERVER_MODE=remote-strict JITSERVER_PORT=abc reject com.example.Main
JITSERVER_MODE=remote-strict JITSERVER_ADDRESS='bad;host' reject com.example.Main
launch -jar /app/example.jar -Xnojit >"$tmp/app-args"
grep -qx -- -Xnojit "$tmp/app-args"
echo 'JITSERVER_LAUNCHER_TESTS=18 PASS'
