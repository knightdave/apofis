#!/usr/bin/env bash
# The emulator tests (:e2e) on a Linux machine with KVM, against a private Hermes that this script starts itself:
#   HERMES_DIR=<hermes-agent checkout> nix develop .#emulator -c tools/emulator/run.sh [Class[#method]]
# It takes no server URL, key or Hermes home from outside, so it cannot reach a real server. See README.md.
set -euo pipefail

die() { echo "FAILED: $*" >&2; exit 1; }
[ $# -le 1 ] && [[ ${1:-} =~ ^([A-Za-z0-9]+(#[A-Za-z0-9]+)?)?$ ]] || die "usage: $0 [Class[#method]]"
HERMES_DIR=$(cd "${HERMES_DIR:?set HERMES_DIR to a hermes-agent checkout}" && pwd)
PY=${HERMES_PYTHON:-$HERMES_DIR/venv/bin/python}
[ -x "$PY" ] || die "no Python at $PY (set HERMES_PYTHON to the interpreter of the Hermes environment)"
HERMES_PORT=${HERMES_PORT:-18750} MODEL_PORT=${MODEL_PORT:-18751} NTFY_PORT=${NTFY_PORT:-18752} EMU_PORT=${EMU_PORT:-5640}
export ANDROID_ADB_SERVER_PORT=${ANDROID_ADB_SERVER_PORT:-5041} ANDROID_SERIAL=emulator-$EMU_PORT
cd "$(dirname "$0")/../.."

# A port in use would mean talking to somebody else's server or emulator.
for p in "$HERMES_PORT" "$MODEL_PORT" "$NTFY_PORT" "$EMU_PORT" $((EMU_PORT + 1)) "$ANDROID_ADB_SERVER_PORT"; do
  ! (exec 3<>"/dev/tcp/127.0.0.1/$p") 2>/dev/null || die "port $p is in use"
done

W=$PWD/build/emulator # logs, screenshots, the server's home and the AVD; kept until the next run
export ANDROID_AVD_HOME=$W/avd
rm -rf "$W"
mkdir -p "$W"/{avd,home,tmp,cwd,hermes/agent-hooks,hermes/plugins}

pids=()
start() { setsid "$@" </dev/null & pids+=($!); } # each in its own process group, so its children go with it
cleanup() {
  adb emu kill >/dev/null 2>&1 || true
  for p in "${pids[@]}"; do
    kill -- "-$p" 2>/dev/null || true
    for _ in $(seq 40); do kill -0 -- "-$p" 2>/dev/null || continue 2; sleep 0.5; done
    kill -KILL -- "-$p" 2>/dev/null || true
  done
  adb kill-server >/dev/null 2>&1 || true
  rm -rf "$W/avd"
}

echo "building"
./gradlew --console=plain :app:assembleDebug :e2e:assembleDebug >"$W/build.log" 2>&1 || { tail -40 "$W/build.log"; die "the build ($W/build.log)"; }
trap cleanup EXIT

# The server: its own home, database and random key, a scripted model, the real add-on, the real push hook against a fake
# ntfy, and outside connections sent to a closed port.
key=$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')
printf 'API_SERVER_KEY=%s\nAPI_SERVER_HOST=127.0.0.1\nAPI_SERVER_PORT=%s\n' "$key" "$HERMES_PORT" >"$W/hermes/.env"
cp server/apofis-push/apofis_push.py "$W/hermes/agent-hooks/"
cp -r server/apofis-media "$W/hermes/plugins/"
# Hears the same words in every recording, but only in an Ogg file with sound in it.
cat >"$W/stt.sh" <<'EOF'
#!/bin/sh
[ "$(head -c 4 "$1")" = OggS ] && [ "$(wc -c <"$1")" -gt 1000 ] && printf 'Reply with exactly: apofis-e2e-9' >"$2"
EOF
chmod +x "$W/stt.sh"
# What it reads aloud, whatever the text: five seconds of a tone.
"$PY" -I -c 'import math, sys, wave
with wave.open(sys.argv[1], "wb") as w:
    w.setparams((1, 2, 16000, 0, "NONE", ""))
    w.writeframes(b"".join(int(9000 * math.sin(i / 6)).to_bytes(2, "little", signed=True) for i in range(80000)))' "$W/tone.wav"
hook="$PY -I $W/hermes/agent-hooks/apofis_push.py hook --allow-http-origin http://127.0.0.1:$NTFY_PORT"
cat >"$W/hermes/config.yaml" <<EOF
model: {default: stand-in-a, provider: standin}
providers:
  standin:
    name: Stand-in
    api: http://127.0.0.1:$MODEL_PORT/v1
    api_key: stand-in-key
    transport: chat_completions
    default_model: stand-in-a
    context_length: 200000
    models:
      stand-in-a: {context_length: 200000}
      stand-in-b: {context_length: 200000}
      stand-in-c: {context_length: 200000}
platform_toolsets:
  api_server: [terminal]
terminal: {backend: local, cwd: $W/cwd}
plugins: {enabled: [apofis-media]}
stt:
  enabled: true
  provider: standin
  providers:
    standin: {type: command, command: "$W/stt.sh {input_path} {output_path}", format: txt}
tts:
  provider: standin
  providers:
    standin: {type: command, command: "cp $W/tone.wav {output_path}", format: wav}
hooks:
EOF
approvals=()
for event in on_session_end on_human_input_request on_session_open; do
  printf '  %s: [{command: "%s", timeout: 5}]\n' "$event" "$hook" >>"$W/hermes/config.yaml"
  approvals+=("{\"event\": \"$event\", \"command\": \"$hook\"}")
done
(IFS=,; echo "{\"approvals\": [${approvals[*]}]}") >"$W/hermes/shell-hooks-allowlist.json"

private=(env -i --chdir="$W/cwd" PATH="$(dirname "$PY"):$PATH" HOME="$W/home" HERMES_HOME="$W/hermes" TMPDIR="$W/tmp" LANG=C.UTF-8 TZ=UTC
  HTTP_PROXY=http://127.0.0.1:9 HTTPS_PROXY=http://127.0.0.1:9 http_proxy=http://127.0.0.1:9 https_proxy=http://127.0.0.1:9
  NO_PROXY=127.0.0.1,localhost no_proxy=127.0.0.1,localhost)
start "${private[@]}" "$PY" -I "$PWD/tools/emulator/stub_model.py" "$MODEL_PORT" >"$W/model.log" 2>&1
start "${private[@]}" "$PY" -I "$PWD/tools/emulator/fake_ntfy.py" "$NTFY_PORT" >"$W/ntfy.log" 2>&1
start "${private[@]}" "$PY" "$HERMES_DIR/hermes" gateway run >"$W/gateway.log" 2>&1
for i in $(seq 90); do
  curl -fs -m 2 "http://127.0.0.1:$HERMES_PORT/health" >/dev/null && break
  [ "$i" != 90 ] || die "Hermes did not start ($W/gateway.log)"
  sleep 1
done

echo "starting the emulator"
echo no | avdmanager create avd -n apofis-e2e -k "system-images;android-37.0;default;x86_64" -d pixel_7 >"$W/avd.log" 2>&1 ||
  die "avdmanager ($W/avd.log)"
adb start-server >/dev/null 2>&1
start emulator -avd apofis-e2e -port "$EMU_PORT" -no-window -no-audio -no-snapshot -wipe-data -no-boot-anim -no-metrics \
  -accel on -gpu swiftshader_indirect -cores 4 -memory 4096 >"$W/emulator.log" 2>&1
for i in $(seq 150); do # asked anew each time: a connection can drop while the system starts
  [ "$(timeout 10 adb shell getprop sys.boot_completed </dev/null 2>/dev/null | tr -d '\r')" != 1 ] || break
  [ "$i" != 150 ] || die "the emulator did not boot ($W/emulator.log)"
  sleep 2
done
# hide_error_dialogs: the launcher's "not responding" dialog right after boot would cover the app for the whole run.
adb shell 'settings put global hide_error_dialogs 1; settings put global window_animation_scale 0
  settings put global transition_animation_scale 0; settings put global animator_duration_scale 0
  settings put system screen_off_timeout 1800000; input keyevent 82; mkdir -p /data/local/tmp/apofis-e2e' </dev/null
adb reverse "tcp:$HERMES_PORT" "tcp:$HERMES_PORT" >/dev/null
adb reverse "tcp:$NTFY_PORT" "tcp:$NTFY_PORT" >/dev/null
adb install -r -t app/build/outputs/apk/debug/app-debug.apk >"$W/install.log" 2>&1
adb install -r -t e2e/build/outputs/apk/debug/e2e-debug.apk >>"$W/install.log" 2>&1
start adb logcat -v threadtime >"$W/logcat.txt" 2>&1 # streamed: the device's buffer does not hold a whole run

echo "testing"
# 10.0.2.2 is a private address (the app needs local network access for it); the loopback goes through adb reverse.
timeout 1800 adb shell am instrument -w -r -e apofisKey "$key" -e apofisUrl "http://127.0.0.1:$HERMES_PORT" \
  -e apofisDirectUrl "http://10.0.2.2:$HERMES_PORT" -e apofisPushPort "$NTFY_PORT" ${1:+-e class "pl.rycerz.apofis.e2e.$1"} \
  pl.rycerz.apofis.e2e/androidx.test.runner.AndroidJUnitRunner </dev/null | tr -d '\r' >"$W/instrument.txt" || true
adb pull /data/local/tmp/apofis-e2e "$W/screens" >/dev/null 2>&1 || true

# Green only when the instrumentation ended normally and every test it started (at least one) passed.
rc=0
awk '
  /^INSTRUMENTATION_STATUS: class=/ { class = $2; sub(/.*\./, "", class) }
  /^INSTRUMENTATION_STATUS: test=/ { test = $2; sub(/^test=/, "", test) }
  /^INSTRUMENTATION_STATUS_CODE: / {
    if ($2 == 1) started++
    else if ($2 == 0) { passed++; print "pass", class "#" test }
    else { bad = 1; print "FAIL", class "#" test }
  }
  /^INSTRUMENTATION_CODE: -1/ { ended = 1 }
  END { print passed + 0, "of", started + 0, "passed"; exit !(ended && !bad && passed > 0 && passed == started) }
' "$W/instrument.txt" || rc=1
[ $rc = 0 ] || grep -A8 -E '^INSTRUMENTATION_(STATUS: stack|RESULT: (stream|shortMsg|longMsg))=' "$W/instrument.txt" | head -60
# A crash or a not-responding of one of the app's processes, also one that no test noticed.
grep -q ' I TestRunner: finished: ' "$W/logcat.txt" || { echo "no device log, so crashes were not checked"; rc=1; }
app='pl\.rycerz\.apofis(\.e2e)?(:[A-Za-z0-9_.]+)?'
if grep -E " E AndroidRuntime: Process: $app, PID: [0-9]+| E ActivityManager: ANR in $app( |\$)" "$W/logcat.txt"; then
  echo "the app crashed or stopped responding ($W/logcat.txt)"
  rc=1
fi
[ $rc = 0 ] && echo PASSED || echo "FAILED (files in $W)"
exit $rc
