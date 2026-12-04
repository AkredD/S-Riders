#!/bin/sh
set -eu
cd "$(dirname "$0")"

if [ "$#" -lt 1 ] || [ "$#" -gt 2 ]; then
    printf 'Usage: %s emulator-SERIAL [simulator-port]\n' "$0" >&2
    exit 2
fi

serial=$1
port=${2:-15104}
case "$serial" in
    emulator-[0-9]*) ;;
    *) printf 'Use an Android Emulator serial.\n' >&2; exit 2 ;;
esac
case "$port" in
    ''|0*|*[!0-9]*|??????*) printf 'Invalid simulator port.\n' >&2; exit 2 ;;
esac
if [ "$port" -gt 65535 ]; then
    printf 'Invalid simulator port.\n' >&2
    exit 2
fi

adb=${SRIDERS_ADB:-adb}
apk=app/build/outputs/apk/bridgeDebug/app-bridgeDebug.apk
if [ ! -f "$apk" ]; then
    printf 'Build the bridge APK with ./gradlew :app:assembleBridgeDebug first.\n' >&2
    exit 2
fi

device() {
    "$adb" -s "$serial" "$@"
}

if [ "$(device shell getprop ro.kernel.qemu | tr -d '\r')" != 1 ]; then
    printf 'The selected device is not an emulator.\n' >&2
    exit 2
fi

run_id="bridge-$(date -u +%Y%m%dT%H%M%SZ)-$$"
results="build/s510-bridge-results/$run_id"
mkdir -p "$results"

device reverse --no-rebind "tcp:$port" "tcp:$port"
trap 'device reverse --remove "tcp:$port" >/dev/null 2>&1 || true' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

device install -r "$apk"
device shell am force-stop io.sriders.app.bridge
device shell am start -W -n io.sriders.app.bridge/io.sriders.bridge.BridgeActivity \
    --ei io.sriders.bridge.PORT "$port" --ez io.sriders.bridge.AUTORUN true \
    --es io.sriders.bridge.RUN_ID "$run_id" > "$results/launch.txt"
if ! grep -Fxq 'Status: ok' "$results/launch.txt"; then
    cat "$results/launch.txt"
    exit 1
fi

capture_log() {
    device logcat -d -v brief -s 'SRidersBridge:I' '*:S' > "$results/all-bridge.log"
    awk -v run=" $run_id " 'index($0, run)' "$results/all-bridge.log" > "$results/smoke.log"
    rm "$results/all-bridge.log"
}

# The slow-link course uses more than 500 separate requests against the model.
remaining=600
while [ "$remaining" -gt 0 ]; do
    capture_log
    if grep -Fq " $run_id FAIL" "$results/smoke.log"; then
        cat "$results/smoke.log"
        exit 1
    fi
    if grep -Fq " $run_id PASS" "$results/smoke.log"; then
        device exec-out run-as io.sriders.app.bridge cat files/bridge-recorded.fit \
            > "$results/bridge-recorded.fit"
        test -s "$results/bridge-recorded.fit"
        cat "$results/smoke.log"
        printf 'Evidence: %s\n' "$results"
        exit 0
    fi
    sleep 1
    remaining=$((remaining - 1))
done

cat "$results/smoke.log"
printf 'No smoke result before the deadline. Evidence: %s\n' "$results" >&2
exit 1
