#!/usr/bin/env bash
set -Eeuo pipefail
# Performance-only entry point. Never inject test-only strictness into production.
for name in JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS; do
    [[ -z ${!name:-} ]] || { echo "Unset $name; pass JVM options explicitly" >&2; exit 2; }
done
args=("$@")
skip=0
for arg in "${args[@]}"; do
    if (( skip )); then skip=0; continue; fi
    case "$arg" in
        -cp|-classpath|--class-path|-p|--module-path|--add-modules|--add-exports|--add-opens)
            skip=1; continue ;;
        -jar|-m|--module|--) break ;;
        @*) echo 'JVM argument files are not allowed in a measured launch' >&2; exit 2 ;;
        -XX:*JITServer*|-Xjit:*|-Xnojit|-Xint)
            echo "Conflicting JIT option: $arg" >&2; exit 2 ;;
        -*) ;;
        *) break ;;
    esac
done
mode=${JITSERVER_MODE:-local}
options=()
address=none
port=none
case "$mode" in
    remote-strict)
        address=${JITSERVER_ADDRESS:?JITSERVER_ADDRESS is required}
        port=${JITSERVER_PORT:-38400}
        [[ $address =~ ^[a-zA-Z0-9.-]+$ && $port =~ ^[0-9]+$ && ${#port} -le 5 ]] || exit 2
        (( 10#$port > 0 && 10#$port < 65536 )) || exit 2
        options=(-XX:+UseJITServer "-XX:JITServerAddress=$address" "-XX:JITServerPort=$port"
            -XX:+RequireJITServer -XX:-JITServerLocalSyncCompiles
            -XX:-JITServerUseAOTCache -XX:+JITServerLogConnections)
        ;;
    local|local-calibration)
        options=(-XX:-UseJITServer)
        ;;
    *) echo "Unknown JITSERVER_MODE: $mode" >&2; exit 2 ;;
esac
printf 'PERF_JIT_MODE=%s address=%s port=%s\n' "$mode" "$address" "$port" >&2
exec "${JAVA_HOME:?JAVA_HOME is required}/bin/java" "${options[@]}" "$@"
