#!/bin/sh
set -eu
cd "$(dirname "$0")"

if [ "$#" -ne 2 ] || [ "$1" = "$2" ]; then
    printf 'Usage: %s client-emulator-serial peer-emulator-serial\n' "$0" >&2
    exit 2
fi

adb=${SRIDERS_ADB:-adb}
client_serial=$1
peer_serial=$2
client_apk=app/build/outputs/apk/gattDebug/app-gattDebug.apk
peer_apk=app/build/outputs/apk/gattPeerDebug/app-gattPeerDebug.apk
client_id=io.sriders.app.gatt
peer_id=io.sriders.app.gattpeer

for serial in "$client_serial" "$peer_serial"; do
    if ! printf '%s\n' "$serial" | grep -Eq '^emulator-[0-9]+$' ||
            [ "$("$adb" -s "$serial" shell getprop ro.kernel.qemu | tr -d '\r')" != 1 ]; then
        printf 'Use two Android Emulator serials.\n' >&2
        exit 2
    fi
done

if [ ! -f "$client_apk" ] || [ ! -f "$peer_apk" ]; then
    printf 'Build both APKs with ./gradlew :app:assembleGattDebug :app:assembleGattPeerDebug.\n' >&2
    exit 2
fi

central() { "$adb" -s "$client_serial" "$@"; }
peripheral() { "$adb" -s "$peer_serial" "$@"; }

run_id="gatt-$(date -u +%Y%m%dT%H%M%SZ)-$$"
results="build/s510-gatt-results/$run_id"
mkdir -p "$results"
printf 'Run %s\nClient %s API %s\nPeer %s API %s\n' "$run_id" \
    "$client_serial" "$(central shell getprop ro.build.version.sdk | tr -d '\r')" \
    "$peer_serial" "$(peripheral shell getprop ro.build.version.sdk | tr -d '\r')" > "$results/devices.txt"

peripheral install -r -g "$peer_apk"
central install -r -g "$client_apk"
central shell svc bluetooth enable
peripheral shell svc bluetooth enable
central shell am force-stop "$client_id"
peripheral shell am force-stop "$peer_id"
peripheral shell am start -W -n "$peer_id/io.sriders.bridge.GattPeerActivity" > "$results/launch-peer.txt"
grep -Fx 'Status: ok' "$results/launch-peer.txt"
peer_pid=$(peripheral shell pidof "$peer_id" | tr -d '\r')
test -n "$peer_pid"

capture_peer() {
    peripheral logcat -d --pid="$peer_pid" -v brief -s 'SRidersGattPeer:I' '*:S' > "$results/peer.log"
}

remaining=20
while [ "$remaining" -gt 0 ]; do
    capture_peer
    if grep -Fq 'READY S510-Test' "$results/peer.log"; then break; fi
    if grep -Fq 'FAIL ' "$results/peer.log"; then remaining=0; break; fi
    sleep 1
    remaining=$((remaining - 1))
done
if [ "$remaining" -eq 0 ]; then
    cat "$results/peer.log"
    printf 'The peer did not start advertising. Evidence: %s\n' "$results" >&2
    exit 1
fi

printf 'Confirm Android Bluetooth pairing on the test emulators if prompted.\n'
peripheral shell am start -W -a android.settings.BLUETOOTH_SETTINGS > "$results/pairing-peer.txt"
central shell am start -W -n "$client_id/io.sriders.bridge.GattActivity" \
    --ez io.sriders.gatt.AUTORUN true --es io.sriders.gatt.RUN_ID "$run_id" > "$results/launch-client.txt"
grep -Fx 'Status: ok' "$results/launch-client.txt"

capture_client() {
    central logcat -d -v brief -s 'SRidersGatt:I' '*:S' |
        awk -v run=" $run_id " 'index($0, run)' > "$results/client.log"
}

remaining=150
while [ "$remaining" -gt 0 ]; do
    capture_client
    if grep -Fq " $run_id FAIL" "$results/client.log"; then break; fi
    if grep -Fq " $run_id PASS" "$results/client.log"; then
        capture_peer
        if [ "$(grep -c 'CCCD enabled on encrypted link' "$results/peer.log")" -ge 2 ] &&
                grep -Fq 'LIST Courses returned BUSY' "$results/peer.log" &&
                awk '/DROP before Data at 4096/ { cut = 1 }
                    cut && /: DISCONNECTED$/ { dropped = 1 }
                    dropped && /: CONNECTED$/ { reconnected = 1 }
                    reconnected && /CCCD enabled on encrypted link/ { subscribed = 1 }
                    subscribed && /READ offset 4096, window 3069/ { resumed = 1 }
                    END { exit !resumed }' "$results/peer.log" &&
                ! grep -Fq 'FAIL ' "$results/peer.log"; then
            cat "$results/client.log" "$results/peer.log"
            printf 'Evidence: %s\n' "$results"
            exit 0
        fi
        break
    fi
    sleep 1
    remaining=$((remaining - 1))
done

capture_peer
cat "$results/client.log" "$results/peer.log"
printf 'GATT smoke did not pass. Evidence: %s\n' "$results" >&2
exit 1
