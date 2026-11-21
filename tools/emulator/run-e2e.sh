#!/usr/bin/env bash
# End-to-end tests on a headless emulator on another host. See tools/emulator/README.md.
#
#   tools/emulator/run-e2e.sh --smoke             connect tests and the harness self-tests, no model run
#   tools/emulator/run-e2e.sh --full              every e2e test: smoke, self-tests and the seven survival scenarios
#   tools/emulator/run-e2e.sh --scenario <name>   one survival scenario, e.g. stopDuringRun
#   tools/emulator/run-e2e.sh --test <Class[#method]>   any test in the e2e module
#   tools/emulator/run-e2e.sh --app-test <Class>  an instrumented test of the app itself (e.g. BlurCostTest): no tunnel,
#                                                 the key never leaves this host, no server and no model run
#
# Runs on the build host; it calls itself on the emulator host with --remote and --in-shell (internal).
# tools/emulator/run-e2e-selftest.sh sources it (APOFIS_E2E_LIB=1) to test its safeguards without any host.
set -euo pipefail

HOST=${APOFIS_E2E_HOST:-}
REMOTE_DIR=tmp/apofis-e2e          # relative to the remote home
HERMES_PORT=${APOFIS_HERMES_PORT:-8642}
APOFIS_E2E_CANARY=${APOFIS_E2E_CANARY:-}
BUILD_TIMEOUT=${APOFIS_BUILD_TIMEOUT:-1200}
BOOT_TIMEOUT=${APOFIS_BOOT_TIMEOUT:-300}
TEST_TIMEOUT=${APOFIS_TEST_TIMEOUT:-1800}
REMOTE_TIMEOUT=$((BUILD_TIMEOUT + BOOT_TIMEOUT + TEST_TIMEOUT + 900)) # the whole remote stage, its cleanup included
SHUTDOWN_LIMIT=240                 # stopping and verifying the emulator host, in the build host's cleanup
TRAP_LIMIT=900                     # the build host's whole cleanup; past it, it reports failure and exits
LEAK_EXIT=3
SCANFAIL_EXIT=4
CLEANUP_EXIT=5
E2E_ROOT=.                         # the repository (main runs from its top)
E2E_OUT=$E2E_ROOT/build/e2e        # verified copies
DEVICE_OUT=/data/local/tmp/apofis-e2e
PKG=xyz.rycerz.apofis.e2e
RUNNER=$PKG/androidx.test.runner.AndroidJUnitRunner
APP_PKG=xyz.rycerz.apofis                   # --app-test: the app's own instrumented tests (app/src/androidTest)
APP_RUNNER=$APP_PKG.test/androidx.test.runner.AndroidJUnitRunner
APP_OUT=/sdcard/Android/data/$APP_PKG/files/blur # where they write their files (the app's own storage)
APP_FILES=(blur-cost.txt blur-on.png blur-off.png blur-on-keyboard.png blur-off-keyboard.png) # BlurCostTest's files
AVD=apofis-e2e
IMAGE="system-images;android-37.0;default;x86_64"
SESSION_RE='apofis-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}'
RUN_RE='run_[0-9a-f]{32}'
RUNID_RE='[0-9]{8}-[0-9]{6}-[0-9a-f]{4}'
# The processes of an e2e run on the emulator host: the emulator, our adb server, either remote mode of this script.
EMU_RE='-avd apofis-e2e'
ADB_RE='adb -P 5037 nodaemon'
SCRIPT_RE='run-e2e\.sh --(remote|in-shell)'
# The same, written so that it does not match the command line of the shell that runs it (for the manual check).
MANUAL_RE='[-]avd apofis-e2e|run-e2e[.]sh --(remote|in-shell)|adb -P 503[7] nodaemon'
PORT_RANGES='5037 5037 5554 5585 18642 18662' # adb server, emulator console/adb pairs, tunnel
SMOKE=(connectViaLoopback connectViaPrivateAddress privateAddressAsksForLocalNetwork)
SCENARIOS=(connectAndChat replySurvivesAirplaneMode replySurvivesScreenOff replySurvivesProcessDeath
  offlineMessageSendsItself steerDuringRun stopDuringRun)
SELFTESTS=(approvalBlockIsDetectedByItsHeadingOnly replyIsTheItemRightAfterThePromptsUserItem
  replyOfAnotherTurnOrWithoutTheMarkerDoesNotCount replyTextJoinsOnlyThatReplysRows
  stepMustBeOfThatReplyRunningAndShowExactlyTheCommand chatKeyIsReadFromTheChatScreensTagOnly
  steerReplyIsTheFinalReplyOfThisTurnOnly steeredTurnOnTheServerMustBeInOrderAndAlone
  terminalCommandsComeFromToolCallArguments interruptedResultMustBelongToTheCommandsOwnCall steerRowsAreUnwrapped)
EVIDENCE=(2-airplane-offline 5-offline-waiting) # interruption screenshots, required with their scenarios

# The emulator host never prints anything to the build host's terminal. It reports progress and failures as codes;
# the build host prints its own text for each known code and a fixed notice for anything else.
declare -A REMOTE_MSG=(
  [core]="FAILED: could not disable core dumps"
  [args]="FAILED: bad arguments"
  [not-locked]="FAILED: the emulator host lock is not this run's"
  [leftover]="FAILED: could not remove a leftover run directory"
  [ss]="FAILED: could not list listening ports"
  [build]="stage 3: building the app and test APKs (no key exists on the emulator host)"
  [build-failed]="FAILED: the build failed"
  [adb-port]="FAILED: port 5037 is in use (another adb server?); not sharing it"
  [emu-port]="FAILED: no free emulator port pair"
  [emulator]="stage 4: starting the emulator"
  [no-kvm]="FAILED: no KVM acceleration"
  [avd-old]="deleting the AVD a previous run left behind"
  [avd-old-failed]="FAILED: could not delete the old AVD"
  [avd-failed]="FAILED: avdmanager could not create the AVD"
  [adb-failed]="FAILED: the adb server did not start"
  [boot-exited]="FAILED: the emulator exited during boot"
  [boot-timeout]="FAILED: the emulator did not boot in time"
  [booted]="emulator booted"
  [device-failed]="FAILED: could not prepare the device"
  [reverse-failed]="FAILED: adb reverse failed"
  [hermes-failed]="FAILED: Hermes is not reachable from the emulator"
  [hermes-ok]="the emulator reaches Hermes through the tunnel"
  [install-failed]="FAILED: installing the APKs failed"
  [instrument]="stage 5: instrumentation"
  [instrument-failed]="FAILED: am instrument did not end normally (or timed out)"
  [instrument-done]="instrumentation finished"
  [logcat-failed]="FAILED: logcat could not be retrieved"
  [journal-unreadable]="FAILED: the session journal could not be retrieved"
  [journal-cut]="FAILED: the session journal is cut off"
  [journal-malformed]="FAILED: the session journal has a malformed line"
  [emu-stopped]="emulator stopped"
  [emu-remains]="FAILED: emulator processes remain"
  [adb-remains]="FAILED: the adb server remains"
  [avd-deleted]="AVD deleted (the app's storage with it)"
  [avd-delete-failed]="FAILED: could not delete the AVD"
  [writers-remain]="FAILED: emulator or adb processes remain; nothing is exported"
  [export-failed]="FAILED: stage export: could not stage the files"
  [scan-no-patterns]="FAILED: stage scan: no scan patterns from the build host; staged files deleted"
  [scan-bad-patterns]="FAILED: stage scan: bad scan patterns; staged files deleted"
  [scan-leak]="FAILED: stage scan: the key was found in the staged files; all staged files deleted"
  [scan-error]="FAILED: stage scan: the scan could not complete; all staged files deleted"
  [seal-failed]="FAILED: stage seal: unexpected staged entry, checksum or permission error; all staged files deleted"
  [sealed]="staged files scanned (key absent) and sealed"
  [raw-remove-failed]="FAILED: could not remove the run's raw files"
)

# The only files ever copied back: the instrumentation output, the result file, the filtered logcat and the
# screenshots of the named tests (their final and their failure screenshots) and the interruption evidence.
allowlist() {
  local t
  printf '%s\n' instrument.txt results.txt logcat.txt
  for t in "${SMOKE[@]}" "${SCENARIOS[@]}"; do printf '%s.png\nfailed-%s.png\n' "$t" "$t"; done
  for t in "${EVIDENCE[@]}"; do printf '%s.png\n' "$t"; done
  printf '%s\n' "${APP_FILES[@]}"
}

# The test names a run accepts: all, smoke, app:<Class> (--app-test) or <Class[#method]> of the e2e module.
tests_ok() { [[ $1 =~ ^(all|smoke|app:[A-Za-z0-9_]+|[A-Za-z0-9_#]+)$ ]]; }

# The am instrument arguments for <tests>: the filter and the runner.
instrument_target() {
  case $1 in
    all) printf '%s' "-e package $PKG $RUNNER" ;;
    smoke) printf '%s' "-e class $PKG.SmokeE2eTest,$PKG.HarnessSelfTest $RUNNER" ;;
    app:*) printf '%s' "-e class $APP_PKG.${1#app:} $APP_RUNNER" ;;
    *) printf '%s' "-e class $PKG.$1 $RUNNER" ;;
  esac
}

# --app-test needs no credential. At mode entry the script runs itself again with an environment built from nothing
# plus this fixed list, so no child it starts (the local build, ssh, rsync, the remote stage) can inherit anything else:
# not a credential under any name, not the test canary. SSH_AUTH_SOCK lets ssh log in here; forwarding it is off.
APP_ENV=(PATH HOME USER LOGNAME LANG LC_ALL TERM TMPDIR XDG_RUNTIME_DIR SSH_AUTH_SOCK
  APOFIS_E2E_HOST APOFIS_HERMES_PORT APOFIS_BUILD_TIMEOUT APOFIS_BOOT_TIMEOUT APOFIS_TEST_TIMEOUT)

# Every ssh (rsync's too): no agent forwarding and no X11 forwarding, whatever the ssh configuration says; in app
# mode no port forwarding at all (it needs no tunnel).
SSH_OPTS=(-o BatchMode=yes -a -x -o ForwardAgent=no -o ForwardX11=no)

# The only files --app-test uploads: the APKs it installs, built here, and the remote stage's own files (tracked): its
# script, and the flake with the version catalog it reads to make the emulator shell. Never a directory walk.
app_upload_list() {
  printf '%s\n' tools/emulator/run-e2e.sh flake.nix flake.lock gradle/libs.versions.toml \
    app/build/outputs/apk/debug/app-debug.apk app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
}

# The credential in $key. --app-test needs none, so the real key is never read in that mode: a disposable per-run
# canary stands in. Everything that answers the emulator host (the key request, the scan patterns) and the local scans
# then use the canary, and nothing derived from the real key can leave this host.
load_key() {
  if [ "$mode" = app ]; then
    key=apofis-app-canary-$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')
    return 0
  fi
  key=$(grep -E '^API_SERVER_KEY=' ~/.hermes/.env 2>/dev/null | cut -d= -f2- | tr -d "\"'") || key=''
  [ "${#key}" -ge 16 ]
}

# The build host answers the emulator host's key request only in modes that need it: never for --app-test.
key_allowed() { [ -z "$interrupted" ] && [ "$mode" != app ]; }
allowed() { allowlist | grep -qxF -- "$1"; }

# The session journal's line forms: "send <key> <scenario>" (written before each send in chat <key>), one
# "chat <scenario> <key> <ids>|none" per scenario that sent (written at its end: the chat's server ids, current first,
# or none when the app never had one), and "run <run id> <key>" (the run the app followed in chat <key>).
journal_line_ok() {
  [[ $1 =~ ^send\ $SESSION_RE\ [A-Za-z]{1,40}$ || $1 =~ ^chat\ [A-Za-z]{1,40}\ $SESSION_RE\ (none|$SESSION_RE(,$SESSION_RE){0,7})$ ||
    $1 =~ ^run\ $RUN_RE\ $SESSION_RE$ ]]
}

log() { printf '[e2e %s] %s\n' "$(date +%H:%M:%S)" "$*" >&2; }
die() { log "FAILED: $*"; exit 1; }

# Every stop and check command runs under bounded: TERM after <seconds>, KILL 5 s later. Nothing can hang.
bounded() { local t=$1; shift; timeout -k 5 "$t" "$@"; }
# True while process $1 exists and is not a zombie.
alive() { local s; s=$(sed 's/.*) //' "/proc/$1/stat" 2>/dev/null) || return 1; [ "${s%% *}" != Z ]; }
group_alive() { local p; for p in $(pgrep -g "$1"); do alive "$p" && return 0; done; return 1; }
# wait_gone <seconds> <test command...>: polls until the test fails (the thing is gone); bounded.
wait_gone() { local n=$(($1 * 2)); shift; while [ "$n" -gt 0 ]; do "$@" || return 0; sleep 0.5; n=$((n - 1)); done; ! "$@"; }
# Stops process $1: TERM, a bounded wait, then KILL. Never hangs.
stop_pid() {
  alive "$1" || return 0
  kill -TERM "$1" 2>/dev/null
  wait_gone 10 alive "$1" && return 0
  kill -KILL "$1" 2>/dev/null
  wait_gone 5 alive "$1"
}

# No process that ever holds key bytes may write a core dump; inherited by every child.
no_core_dumps() { ulimit -c 0 && [ "$(ulimit -c)" = 0 ]; }

# ---------------------------------------------------------------- shared with the emulator host (sent with declare -f)
SHARED_FNS=(remove_tree lock_take lock_release lock_owned path_state listeners_now probe)

# Removes a directory tree without rm -rf: files with rm -f, then the emptied directories with rmdir, deepest first.
remove_tree() {
  [ -e "$1" ] || return 0
  chmod -R u+w -- "$1" 2>/dev/null
  find "$1" -depth ! -type d -exec rm -f -- {} + 2>/dev/null
  find "$1" -depth -type d -exec rmdir -- {} + 2>/dev/null
  [ ! -e "$1" ]
}

# The emulator host's lock: the directory lock.d holding one file, owner, with the run id. It is born complete (a new
# directory renamed into place, which never replaces an existing lock) and taking it again with the same run id
# succeeds, so a lost answer is recovered by asking again. A lock of another run is never taken over.
# lock_take <state dir> <run id>: prints TAKEN, BUSY <owner> or ERROR.
lock_take() {
  local st=$1 id=$2 new=$1/lock.new-$2 oid=''
  mkdir -p "$st" || { echo ERROR; return; }
  if [ ! -e "$st/lock.d" ]; then
    if mkdir -p "$new" && printf '%s\n' "$id" >"$new/owner"; then mv -T "$new" "$st/lock.d" 2>/dev/null; fi
    rm -f "$new/owner"
    rmdir "$new" 2>/dev/null # left only when the rename failed
  fi
  read -r oid <"$st/lock.d/owner" 2>/dev/null
  if [ "$oid" = "$id" ]; then echo TAKEN
  elif [ -n "$oid" ]; then echo "BUSY $oid"
  elif [ -e "$st/lock.d" ]; then echo "BUSY unknown"
  else echo ERROR; fi
}

# lock_release <state dir> <run id>: RELEASED, ABSENT, NOT-OURS or ERROR. Moves the lock away first, so lock.d never
# exists empty.
lock_release() {
  local oid=''
  [ -e "$1/lock.d" ] || { echo ABSENT; return; }
  read -r oid <"$1/lock.d/owner" 2>/dev/null
  [ "$oid" = "$2" ] || { echo NOT-OURS; return; }
  mv -T "$1/lock.d" "$1/lock.old-$2" 2>/dev/null || { echo ERROR; return; }
  rm -f "$1/lock.old-$2/owner"
  if rmdir "$1/lock.old-$2" 2>/dev/null; then echo RELEASED; else echo ERROR; fi
}

lock_owned() { local oid=''; read -r oid <"$1/lock.d/owner" 2>/dev/null && [ "$oid" = "$2" ]; }

# present, absent (the nearest existing ancestor is a searchable directory) or unknown (could not tell).
path_state() {
  local d
  if [ -e "$1" ] || [ -L "$1" ]; then echo present; return; fi
  d=$(dirname -- "$1") && [ -n "$d" ] || { echo unknown; return; }
  while [ ! -e "$d" ]; do
    [ "$d" != . ] && [ "$d" != / ] || { echo unknown; return; }
    d=$(dirname -- "$d") && [ -n "$d" ] || { echo unknown; return; }
  done
  if [ -d "$d" ] && [ -x "$d" ]; then echo absent; else echo unknown; fi
}

# LISTENERS=<comma separated ports in the ranges>, LISTENERS=none, or LISTENERS=unknown when any step failed: the
# listing, its parsing (every local address must end in :<port>), sorting or joining. Each step's own status counts.
listeners_now() {
  local l p
  l=$(ss -Hltn) || { echo LISTENERS=unknown; return; }
  p=$(awk -v r="$1" 'BEGIN { n = split(r, a, " ") }
    NF < 5 || $4 !~ /:[0-9]+$/ { bad = 1; exit }
    { p = $4; sub(/.*:/, "", p); for (i = 1; i < n; i += 2) if (p + 0 >= a[i] && p + 0 <= a[i + 1]) print p + 0 }
    END { exit bad }' <<<"$l") || { echo LISTENERS=unknown; return; }
  p=$(sort -un <<<"$p") || { echo LISTENERS=unknown; return; }
  p=$(paste -sd, - <<<"$p") || { echo LISTENERS=unknown; return; }
  [[ $p =~ ^([0-9]+(,[0-9]+)*)?$ ]] || { echo LISTENERS=unknown; return; }
  echo "LISTENERS=${p:-none}"
}

# What is left on the emulator host, independent of any record the run kept. One token per fact, then DONE:
# EMULATOR, ADB, REMOTE (processes), AVD, RUNDIR = absent|present|unknown; LOCK = released|held|unknown (held: still
# this run's); PORTS = closed|open|unknown (open: a listener in the ranges that was not there before the run). Every
# fact is reported absent, released or closed only when its check ran and its answer was understood.
# probe <state dir> <run id> <ranges> <ports before> <emulator re> <adb re> <script re>
probe() {
  local st=$1 run=$2 before=,$4, r name re a b p l u oid=''
  for name in EMULATOR ADB REMOTE; do
    case $name in EMULATOR) re=$5 ;; ADB) re=$6 ;; *) re=$7 ;; esac
    r=0
    u=$(id -u) && [[ $u =~ ^[0-9]+$ ]] || u=''
    if [ -n "$u" ]; then pgrep -u "$u" -f -- "$re" >/dev/null || r=$?; else r=3; fi
    case $r in 0) echo "$name=present" ;; 1) echo "$name=absent" ;; *) echo "$name=unknown" ;; esac
  done
  a=$(path_state "$st/avd/apofis-e2e.avd") b=$(path_state "$st/avd/apofis-e2e.ini")
  if [ "$a" = absent ] && [ "$b" = absent ]; then echo AVD=absent
  elif [ "$a" = present ] || [ "$b" = present ]; then echo AVD=present
  else echo AVD=unknown; fi
  echo "RUNDIR=$(path_state "$st/runs/$run")"
  case $(path_state "$st/lock.d") in
    absent) echo LOCK=released ;;
    present) read -r oid <"$st/lock.d/owner" 2>/dev/null
      if [ "$oid" = "$run" ]; then echo LOCK=held; elif [ -n "$oid" ]; then echo LOCK=released; else echo LOCK=unknown; fi ;;
    *) echo LOCK=unknown ;;
  esac
  l=$(listeners_now "$3")
  l=${l#LISTENERS=}
  if [[ $l =~ ^(none|[0-9]+(,[0-9]+)*)$ ]]; then
    r=closed
    for p in ${l//,/ }; do [ "$p" = none ] || [[ $before == *",$p,"* ]] || r=open; done
    echo "PORTS=$r"
  else
    echo PORTS=unknown
  fi
  echo DONE
}

# ================================================================ emulator host
proto=''      # fd of the channel to the build host (the SSH session's stdin): the key and the scan patterns arrive here
child=''      # the long step in progress (build, instrumentation), stopped by the cleanup
out='' state='' root='' key_sent='' logcat_ok='' rid='' manifest=()
emu_pgid='' emu_serial='' adb_pid='' booted='' avd_made='' hb_pid=''

# A request or report to the build host, on stdout (the only output the build host reads; stderr is discarded).
ask() { printf '@@%s@@\n' "$*"; }
rmsg() { ask "MSG $1"; }
rdie() { rmsg "$1"; exit 1; }
# Runs a long step in the background without the protocol channel, so a signal can interrupt the wait.
bg() { "$@" </dev/null {proto}<&- & child=$!; local rc=0; wait "$child" || rc=$?; child=''; return "$rc"; }
# adb with a deadline (then KILL) and no stdin (adb shell would otherwise read the protocol channel).
adb() { bounded "${ADB_TIMEOUT:-60}" "$ADB_BIN" "$@" </dev/null; }
free_port() { local o; o=$(ss -Hltn "sport = :$1") || rdie ss; [ -z "$o" ]; }

remote() {
  local tests=$1 tunnel_port=$2 run_id=$3 nonce=$4 d
  no_core_dumps || rdie core
  tests_ok "$tests" && [[ $tunnel_port =~ ^[0-9]+$ && $run_id =~ ^$RUNID_RE$ && $nonce =~ ^[0-9a-f]{8}$ ]] ||
    rdie args
  root=$HOME/$REMOTE_DIR
  state=$root/.state
  lock_owned "$state" "$run_id" || rdie not-locked
  # Leftovers of interrupted runs (and the lock files of older versions of this script) go first.
  for d in "$state"/runs/*/; do [ ! -d "$d" ] || remove_tree "${d%/}" || rdie leftover; done
  rm -f "$state/lock" "$state/run.lock"
  out=$state/runs/$run_id
  mkdir -p "$out" "$state/android" "$state/avd" "$state/gradle" "$state/home" "$state/tmp" "$state/xdg/config" \
    "$state/xdg/cache" "$state/xdg/data" "$state/xdg/state"
  mkdir -p "$state/xdg/runtime"
  chmod 700 "$state/xdg/runtime"
  # Every Android, Gradle, Java and temp location points inside $state (Nix keeps its own cache in the real home).
  export ANDROID_USER_HOME=$state/android ANDROID_EMULATOR_HOME=$state/android ANDROID_AVD_HOME=$state/avd
  export ANDROID_TMP=$state/tmp GRADLE_USER_HOME=$state/gradle TMPDIR=$state/tmp TMP=$state/tmp TEMP=$state/tmp
  # -XX:-UsePerfData: the JVM would otherwise write /tmp/hsperfdata_<user> whatever java.io.tmpdir says.
  export JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=$state/tmp -XX:-UsePerfData"
  # App mode runs from the uploaded list alone (a path flake: no git, nothing else of the tree).
  local src=$root flake=.#emulator
  if [[ $tests == app:* ]]; then src=$root/app-src flake=path:$root/app-src#emulator; fi
  cd "$src"
  exec nix develop "$flake" -c env HOME="$state/home" XDG_CONFIG_HOME="$state/xdg/config" XDG_CACHE_HOME="$state/xdg/cache" \
    XDG_DATA_HOME="$state/xdg/data" XDG_STATE_HOME="$state/xdg/state" XDG_RUNTIME_DIR="$state/xdg/runtime" \
    "$src/tools/emulator/run-e2e.sh" --in-shell "$tests" "$tunnel_port" "$out" "$nonce"
}

# Writes a heartbeat to the build host every 5 s; when the connection is gone the write fails and the run is stopped.
heartbeat() {
  local main=$1
  trap '' PIPE
  while sleep 5; do printf '@@HB@@\n' 2>/dev/null || { kill -TERM "$main" 2>/dev/null; exit 0; }; done
}

in_shell() {
  local tests=$1 tunnel_port=$2 nonce=$4 p target start
  out=$3
  state=${out%/runs/*}
  root=${state%/.state}
  rid=${out##*/}
  no_core_dumps || rdie core
  [[ $rid =~ ^$RUNID_RE$ ]] || rdie args
  exec {proto}<&0 </dev/null
  ADB_BIN=$(command -v adb)
  trap finish EXIT
  trap 'exit 129' HUP
  trap 'exit 130' INT
  trap 'exit 143' TERM
  trap 'exit 141' PIPE
  ask "PID $$"
  heartbeat $$ </dev/null {proto}<&- &
  hb_pid=$!
  target=$(instrument_target "$tests")
  local test_apk=e2e/build/outputs/apk/debug/e2e-debug.apk test_task=:e2e:assembleDebug
  if [[ $tests == app:* ]]; then test_apk=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk test_task=:app:assembleDebugAndroidTest; fi

  if [[ $tests != app:* ]]; then # app mode: the APKs were built on the build host and uploaded
    rmsg build
    bg bounded "$BUILD_TIMEOUT" ./gradlew --no-daemon --no-configuration-cache --console=plain \
      -Pkotlin.compiler.execution.strategy=in-process :app:assembleDebug "$test_task" >"$out/gradle.log" 2>&1 ||
      rdie build-failed
  fi

  # adb's default server port must be free: never share a server.
  free_port 5037 || rdie adb-port
  local ep=''
  for p in $(seq 5554 2 5584); do free_port "$p" && free_port $((p + 1)) && { ep=$p; break; }; done
  [ -n "$ep" ] || rdie emu-port
  emu_serial=emulator-$ep
  export ANDROID_SERIAL=$emu_serial

  rmsg emulator
  bounded 60 emulator -accel-check >"$out/accel-check.txt" 2>&1 </dev/null || rdie no-kvm
  if [ -e "$ANDROID_AVD_HOME/$AVD.ini" ] || [ -e "$ANDROID_AVD_HOME/$AVD.avd" ]; then
    rmsg avd-old
    delete_avd || rdie avd-old-failed
  fi
  avd_made=1
  echo no | bounded 300 avdmanager create avd -n "$AVD" -k "$IMAGE" -d pixel_7 >"$out/avdmanager.log" 2>&1 || rdie avd-failed
  # Our own adb server in the foreground, so it is stopped by its pid.
  setsid "$ADB_BIN" -P 5037 nodaemon server </dev/null >"$out/adb-server.log" 2>&1 {proto}<&- &
  adb_pid=$!
  wait_gone 15 free_port 5037 || rdie adb-failed
  # A clean environment: no inherited variables, every writable location inside $state, no crash reports, no
  # metrics and no core dumps (inherited from this shell). It starts long before the key exists in this shell.
  local envs=() v
  for v in PATH HOME ANDROID_HOME ANDROID_SDK_ROOT ANDROID_USER_HOME ANDROID_EMULATOR_HOME ANDROID_AVD_HOME ANDROID_TMP \
    TMPDIR TMP TEMP XDG_CONFIG_HOME XDG_CACHE_HOME XDG_DATA_HOME XDG_STATE_HOME XDG_RUNTIME_DIR; do
    [ -z "${!v-}" ] || envs+=("$v=${!v}")
  done
  start=$SECONDS
  setsid env -i "${envs[@]}" emulator -avd "$AVD" -port "$ep" -no-window -no-audio -no-snapshot \
    -wipe-data -no-boot-anim -no-metrics -crash-report-mode disabled -accel on -gpu swiftshader_indirect -cores 4 \
    -memory 4096 </dev/null >"$out/emulator.log" 2>&1 {proto}<&- &
  emu_pgid=$!
  while [ $((SECONDS - start)) -lt "$BOOT_TIMEOUT" ]; do
    group_alive "$emu_pgid" || rdie boot-exited
    [ "$(ADB_TIMEOUT=10 adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && { booted=1; break; }
    sleep 3
  done
  [ -n "$booted" ] || rdie boot-timeout
  rmsg booted
  # adbd logs every shell command line: silenced before anything else runs (the key never is on one, but still).
  # The session journal starts empty here: a missing journal at the end means it was lost, never "no sessions".
  [ "$(adb shell 'setprop log.tag.adbd S; settings put global window_animation_scale 0; settings put global transition_animation_scale 0;
    settings put global animator_duration_scale 0; settings put system screen_off_timeout 1800000;
    input keyevent 82; mkdir -p '"$DEVICE_OUT"' && : > '"$DEVICE_OUT/sessions.txt"' && [ -f '"$DEVICE_OUT/sessions.txt"' ] && echo ready' |
    tr -d '\r')" = ready ] || rdie device-failed

  if [[ $tests == app:* ]]; then
    # The app's own test: no server, no tunnel, no key. Its files are pulled with the device files at the end.
    ADB_TIMEOUT=180 adb install -r -t app/build/outputs/apk/debug/app-debug.apk >"$out/install.log" 2>&1 || rdie install-failed
    ADB_TIMEOUT=180 adb install -r -t "$test_apk" >>"$out/install.log" 2>&1 || rdie install-failed
    rmsg instrument
    # shellcheck disable=SC2086 # the target is split into its words on purpose
    bounded "$TEST_TIMEOUT" "$ADB_BIN" shell am instrument -w -r $target </dev/null >"$out/instrument.txt" 2>&1 {proto}<&- &
    child=$!
    local arc=0
    wait "$child" || arc=$?
    child=''
    [ "$arc" = 0 ] || rdie instrument-failed
    rmsg instrument-done
    return
  fi

  # Two ways in: the emulator's host alias 10.0.2.2 (a private address: the app needs local network access on
  # API 37), and the device's loopback, which adb reverse maps to the tunnel (needs no permission; also used by
  # the tests' own API calls).
  adb reverse "tcp:$tunnel_port" "tcp:$tunnel_port" >/dev/null 2>&1 || rdie reverse-failed
  local hermes_url=http://127.0.0.1:$tunnel_port direct_url=http://10.0.2.2:$tunnel_port health=''
  for _ in $(seq 30); do
    # The sleep keeps nc's write side open: adb reverse drops the connection on a half-close.
    health=$(adb shell "(printf 'GET /health HTTP/1.0\\r\\n\\r\\n'; sleep 2) | nc -w 5 127.0.0.1 $tunnel_port | head -1" 2>/dev/null | tr -d '\r')
    [[ $health == *" 200 "* ]] && break
    sleep 2
  done
  [[ $health == *" 200 "* ]] || rdie hermes-failed
  rmsg hermes-ok
  ADB_TIMEOUT=180 adb install -r -t app/build/outputs/apk/debug/app-debug.apk >"$out/install.log" 2>&1 || rdie install-failed
  ADB_TIMEOUT=180 adb install -r -t "$test_apk" >>"$out/install.log" 2>&1 || rdie install-failed

  rmsg instrument
  key_sent=1 # from here on the app may have created sessions: the journal must come back
  ask KEY
  # The key is read only inside this pipeline's first element, a subshell that hands it to adb's stdin and exits; the
  # device's shell reads it into a variable and passes it to am instrument. It is never on a host command line, in
  # an environment, in a file, or in this shell's own variables.
  { IFS= read -r -t 120 -u "$proto" k && [ -n "$k" ] && printf '%s\n' "$k"; } |
    bounded "$TEST_TIMEOUT" "$ADB_BIN" shell "IFS= read -r k && [ -n \"\$k\" ] && exec am instrument -w -r -e apofisKey \"\$k\" \
-e apofisUrl $hermes_url -e apofisDirectUrl $direct_url -e apofisNonce $nonce $target || echo 'no key: instrumentation not started'" \
    >"$out/instrument.txt" 2>&1 {proto}<&- &
  child=$!
  local irc=0
  wait "$child" || irc=$?
  child=''
  [ "$irc" = 0 ] || rdie instrument-failed
  rmsg instrument-done
}

# Collects the device files, logcat and the session journal; stops every writer; deletes the AVD (and with it the
# app's storage, the only place the key may rest); stages the allowlisted files, deletes everything else of this
# run, and scans and seals the staged files. Only when all of that succeeded it reports their checksums, and then,
# as its very last output line, the completion token "COMPLETE <run id> <file count>".
finish() {
  local rc=$? pull_rc=1 s
  set +e
  trap '' HUP INT TERM PIPE
  [ -z "$child" ] || stop_pid "$child"
  if [ -n "$booted" ]; then
    ADB_TIMEOUT=90 adb pull "$DEVICE_OUT" "$out/device" >/dev/null 2>&1
    pull_rc=$?
    # The app's own test files (absent in the other modes, so a failed pull is ignored).
    [ "$pull_rc" != 0 ] || ADB_TIMEOUT=90 adb pull "$APP_OUT" "$out/device/app" >/dev/null 2>&1
    if ADB_TIMEOUT=60 adb logcat -d -v threadtime ApofisE2e:V TestRunner:V AndroidRuntime:E '*:S' >"$out/logcat.txt" 2>/dev/null &&
      [ -s "$out/logcat.txt" ]; then logcat_ok=1; else rmsg logcat-failed; rc=$CLEANUP_EXIT; fi
  fi
  report_sessions "$pull_rc"
  local writers_gone=1
  stop_emulator || { writers_gone=''; rc=$CLEANUP_EXIT; }
  if [ -n "$avd_made" ]; then
    if delete_avd; then rmsg avd-deleted; else rmsg avd-delete-failed; rc=$CLEANUP_EXIT; fi
  fi
  [ -z "$hb_pid" ] || stop_pid "$hb_pid" # no heartbeat from here on: the completion token must be the last line
  if [ -n "$writers_gone" ]; then
    export_run
    s=$?
    [ "$s" = 0 ] || rc=$s
  else
    rmsg writers-remain
  fi
  # Everything but the sealed export goes; the build host's postcheck removes the run directory after copying.
  for s in "$out"/* "$out"/.[!.]*; do
    [ "$s" = "$out/export" ] || [ ! -e "$s" ] || remove_tree "$s" || { rmsg raw-remove-failed; rc=$CLEANUP_EXIT; }
  done
  if [ "$rc" = 0 ] && [ "${#manifest[@]}" -gt 0 ]; then
    for s in "${manifest[@]}"; do ask "$s"; done
    ask "COMPLETE $rid ${#manifest[@]}"
  else
    remove_tree "$out/export"
  fi
  exit "$rc"
}

# Reports the session journal. Only lines of the exact journal forms are passed on, and only when every line is one
# and the file ends with a line break, so nothing else from the device can reach the build host this way.
report_sessions() {
  local f=$out/device/sessions.txt line lines=()
  if [ -z "$key_sent" ]; then ask SESSIONS-NONE; return; fi # the key never left the build host: no app session can exist
  if [ "$1" != 0 ] || [ ! -f "$f" ] || [ -L "$f" ]; then rmsg journal-unreadable; ask SESSIONS-UNKNOWN; return; fi
  if [ -s "$f" ] && [ "$(tail -c1 "$f" | od -An -tx1 | tr -d ' ')" != 0a ]; then rmsg journal-cut; ask SESSIONS-UNKNOWN; return; fi
  while IFS= read -r line; do
    if journal_line_ok "$line"; then lines+=("$line"); else rmsg journal-malformed; ask SESSIONS-UNKNOWN; return; fi
  done <"$f"
  for line in "${lines[@]}"; do ask "J $line"; done
  ask "SESSIONS-END ${#lines[@]}"
}

stop_emulator() {
  local ok=0
  if [ -n "$emu_pgid" ]; then
    ADB_TIMEOUT=10 adb -s "$emu_serial" emu kill >/dev/null 2>&1
    if ! wait_gone 30 group_alive "$emu_pgid"; then
      kill -TERM -- "-$emu_pgid" 2>/dev/null
      wait_gone 10 group_alive "$emu_pgid" || { kill -KILL -- "-$emu_pgid" 2>/dev/null; wait_gone 5 group_alive "$emu_pgid"; }
    fi
    if group_alive "$emu_pgid"; then rmsg emu-remains; ok=1; else rmsg emu-stopped; fi
  fi
  if [ -n "$adb_pid" ]; then
    ADB_TIMEOUT=10 adb kill-server >/dev/null 2>&1
    wait_gone 10 alive "$adb_pid" || stop_pid "$adb_pid"
    if alive "$adb_pid"; then rmsg adb-remains; ok=1; fi
  fi
  return "$ok"
}

delete_avd() {
  bounded 120 avdmanager delete avd -n "$AVD" >>"$out/avdmanager.log" 2>&1 </dev/null
  [ ! -e "$ANDROID_AVD_HOME/$AVD.avd" ] && [ ! -e "$ANDROID_AVD_HOME/$AVD.ini" ]
}

# Stages the allowlisted files in $out/export, scans them and seals them; the checksums go to $manifest.
export_run() {
  local exp=$out/export
  mkdir "$exp" || { rmsg export-failed; return "$SCANFAIL_EXIT"; }
  stage "$exp" || { rmsg export-failed; remove_tree "$exp"; return "$SCANFAIL_EXIT"; }
  scan_seal "$exp"
}

# Copies the allowlisted files into $1: regular files only, never links.
stage() {
  local exp=$1 f b v t
  copy() { [ -f "$1" ] && [ ! -L "$1" ] || return 0; cp -- "$1" "$exp/$2"; }
  copy "$out/instrument.txt" instrument.txt || return 1
  [ -z "$logcat_ok" ] || copy "$out/logcat.txt" logcat.txt || return 1
  if [ -d "$out/device" ]; then
    for t in "${SMOKE[@]}" "${SCENARIOS[@]}" "${EVIDENCE[@]}" "${SMOKE[@]/#/failed-}" "${SCENARIOS[@]/#/failed-}"; do
      copy "$out/device/$t.png" "$t.png" || return 1
    done
    for t in "${APP_FILES[@]}"; do copy "$out/device/app/$t" "$t" || return 1; done
    # One result file from the tests' own: "<Class>.<test> PASS|FAIL" for each well-formed one.
    for f in "$out"/device/results/*.txt; do
      b=${f##*/}
      b=${b%.txt}
      [[ $b =~ ^[A-Za-z0-9]+\.[A-Za-z0-9]+$ ]] && [ -f "$f" ] && [ ! -L "$f" ] || continue
      v=$(head -c 8 "$f" | tr -d '\n')
      case $v in PASS | FAIL) printf '%s %s\n' "$b" "$v" ;; esac
    done | sort >"$exp/results.txt" || return 1
  fi
}

# Scans every staged file for the key (patterns from the build host, read now), then hashes them and makes them and
# their directory read-only; "FILE <sha256> <name>" lines go to $manifest. Any failure deletes the staged files and
# reports only a fixed code.
scan_seal() {
  local exp=$1 n p pats=() rc=0 i lines=() files=() h f
  manifest=()
  ask PATTERNS
  IFS= read -r -t 60 -u "$proto" n && [[ $n =~ ^[1-9][0-9]?$ ]] || { rmsg scan-no-patterns; remove_tree "$exp"; return "$SCANFAIL_EXIT"; }
  for ((i = 0; i < n; i++)); do
    IFS= read -r -t 10 -u "$proto" p && [ "${#p}" -ge 16 ] || { rmsg scan-bad-patterns; remove_tree "$exp"; return "$SCANFAIL_EXIT"; }
    pats+=("$p")
  done
  scan_dir "$exp" "${pats[@]}" || rc=$?
  pats=()
  case $rc in
    1) ;;
    0) rmsg scan-leak; remove_tree "$exp"; return "$LEAK_EXIT" ;;
    *) rmsg scan-error; remove_tree "$exp"; return "$SCANFAIL_EXIT" ;;
  esac
  for f in "$exp"/*; do
    [ -e "$f" ] || continue
    if [ ! -f "$f" ] || [ -L "$f" ] || ! allowed "${f##*/}" || ! h=$(sha256sum "$f" 2>/dev/null); then
      rmsg seal-failed; remove_tree "$exp"; return "$SCANFAIL_EXIT"
    fi
    lines+=("FILE ${h%% *} ${f##*/}")
    files+=("$f")
  done
  chmod a-w -- "${files[@]}" "$exp" 2>/dev/null || { rmsg seal-failed; remove_tree "$exp"; return "$SCANFAIL_EXIT"; }
  manifest=("${lines[@]}")
  rmsg sealed
}

# scan_dir <dir> <patterns...>: grep's own exit (0 found, 1 clean, else error); prints nothing, ever.
scan_dir() {
  local d=$1
  shift
  grep -rlaF -f <(printf '%s\n' "$@") -- "$d" >/dev/null 2>&1
}

# ================================================================ build host
key='' nonce='' run_id='' tmp='' interrupted='' key_sent_local='' mode='' arg=''
tun_fd='' tunnel_pid='' tunnel_port='' rin='' rout='' remote_pid='' remote_shell_pid='' last_line=''
sessions_state='' journal=() published='' export_files=() export_state='' lock_tried='' locked='' released='' ports_before=''
incoming='' wd_pid='' orig_out='' orig_err=''

# Every SSH call: output captured by the caller (never printed), stderr discarded by the caller.
rsh() { bounded "${RSH_TIMEOUT:-60}" ssh "${SSH_OPTS[@]}" "$HOST" "$@"; }
# Runs one of the shared functions on the emulator host: rsh_fn <function> <args...>.
rsh_fn() { { declare -f "${SHARED_FNS[@]}"; printf '%q ' "$@"; echo; } | rsh bash -s; }

# The scan patterns: a count, then the key raw, URL-encoded, and base64 (standard and URL alphabet) at the three
# byte alignments, without the edge characters that depend on surrounding bytes.
key_patterns() {
  local p=() i b f=xx enc='' c
  p+=("$key")
  for ((i = 0; i < ${#key}; i++)); do
    c=${key:i:1}
    case $c in [A-Za-z0-9._~-]) enc+=$c ;; *) enc+=$(printf '%%%02X' "'$c") ;; esac
  done
  [ "$enc" = "$key" ] || p+=("$enc")
  for i in 0 1 2; do
    b=$(printf '%s%s' "${f:0:i}" "$key" | base64 -w0)
    [ "$i" = 0 ] || b=${b:4}
    b=${b:0:${#b}-4}
    p+=("$b" "$(printf '%s' "$b" | tr '+/' '-_')")
  done
  # For testing the leak path with a disposable canary instead of the key (see the README).
  [ "$mode" = app ] || [ "${#APOFIS_E2E_CANARY}" -lt 16 ] || p+=("$APOFIS_E2E_CANARY") # never in app mode (not even set there)
  printf '%s\n' "${#p[@]}" "${p[@]}"
}

# hermes <method> <path> <body-file>: calls the Hermes API on the build host; prints the HTTP status.
hermes() {
  bounded 30 curl -s -m 20 -o "$3" -w '%{http_code}' -X "$1" -H @<(printf 'Authorization: Bearer %s\n' "$key") \
    "http://127.0.0.1:$HERMES_PORT/$2"
}

steering_text() { printf 'Test %s-6 steer: end your reply with the word BANANA' "$nonce"; }

# The steered session's record on the server: exactly one steer row of exactly the steering text, every ordinary
# user row before it, and after it the last final answer, ending with the word BANANA.
# shellcheck disable=SC2016 # jq code
STEER_JQ='
  def unwrap: sub("^\\[OUT-OF-BAND USER MESSAGE[^\\]\n]*\\]\n"; "") | rtrimstr($end);
  (.data | to_entries) as $e
  | [$e[] | select(.value.role == "user" and .value.display_kind == "steer")] as $s
  | [$e[] | select(.value.role == "assistant" and .value.finish_reason == "stop" and ((.value.content // "") != ""))] as $f
  | .session_id == $id and ($s | length) == 1
    and ($s[0].value.content | test("^\\[OUT-OF-BAND USER MESSAGE[^\\]\n]*\\]\n")) and ($s[0].value.content | endswith($end))
    and ($s[0].value.content | unwrap) == $text
    and ([$e[] | select(.value.role == "user" and .value.display_kind != "steer") | .key] | all(. < $s[0].key))
    and ($f | length) > 0 and ($f | last | .key) > $s[0].key and ($f | last | .value.content | test("\\bBANANA\\W*$"))'
steer_ok_json() { jq -e --arg id "$1" --arg text "$2" --arg end $'\n[/OUT-OF-BAND USER MESSAGE]' "$STEER_JQ" "$3" >/dev/null 2>&1; }

# Checks and deletes the sessions the journal names; reads nothing on the server that is not a complete, matched
# journal entry. Completeness is decided first: the verified results file must exist, list the tests and match the
# instrumentation's own report; every
# scenario that passed must have sent; every scenario that sent
# (one chat key) must have exactly one chat line for that key with server ids; a chat line needs its send. Anything
# else fails the run with "sessions may remain", and only the complete entries are checked and deleted. Each of their
# ids is first proved to be this run's (a GET on that id returns that id, an app id, with this run's nonce in its
# title). Then, for the steer scenario, its record must show the steered turn; for a journaled run of a complete
# entry's chat, its status must name that session and be cancelled. Then the session is deleted and checked gone.
check_sessions() {
  local l k id ids scen run body ok=0 n code steer_ok='' stop_ok='' verified=() v bad='' entries=() keys=' ' s sends chats
  if [ -z "$key_sent_local" ]; then log "sessions: the key never left this host, so the app created none"; return 0; fi
  if [ "$sessions_state" != ok ]; then
    log "FAILED: the session journal is missing or unreadable; sessions this run created may remain on the server"
    return 1
  fi
  jlines() { [ "${#journal[@]}" = 0 ] || printf '%s\n' "${journal[@]}"; }
  # Positive evidence of what ran: the verified copy's results file, non-empty and readable, every line a result. Without
  # it nothing proves which scenarios sent, whatever the journal says.
  local rf=$E2E_OUT/$run_id/results.txt passed=''
  if [ -n "$published" ] && [ -f "$rf" ] && [ -r "$rf" ] && [ -s "$rf" ] &&
    { grep -qvE '^[A-Za-z0-9]+\.[A-Za-z0-9]+ (PASS|FAIL)$' "$rf"; [ "$?" = 1 ]; }; then # 1: no malformed row; 2: grep failed
    passed=$(sed -n 's/^SurvivalE2eTest\.\([A-Za-z]*\) PASS$/\1/p' "$rf") || { passed=''; bad=1; }
    # The list must be exactly what the instrumentation itself reported, from the same verified copy: a list that
    # disagrees proves nothing about which scenarios sent. No server id is ever inferred from a test name.
    if ! reported_rows "$E2E_OUT/$run_id/instrument.txt" | cmp -s - <(sort -u "$rf"); then
      log "FAILED: the results file does not match what the instrumentation reported, so it is unknown which scenarios sent"
      passed='' bad=1
    fi
  else
    log "FAILED: no verified results file, so it is unknown which scenarios sent"
    bad=1
  fi
  for s in $passed; do jlines | grep -Eq "^send [^ ]+ $s$" || bad=1; done
  for s in $(jlines | awk '$1 == "send" { print $3 } $1 == "chat" { print $2 }' | sort -u); do
    sends=$(jlines | awk -v s="$s" '$1 == "send" && $3 == s { print $2 }' | sort -u)
    chats=$(jlines | awk -v s="$s" '$1 == "chat" && $2 == s')
    if [ "$(grep -c . <<<"$sends")" = 1 ] && [ "$(grep -c . <<<"$chats")" = 1 ]; then
      read -r _ _ k ids <<<"$chats"
      if [ "$k" = "$sends" ] && [ "$ids" != none ]; then entries+=("$s $k $ids"); keys+="$k "; continue; fi
    fi
    bad=1
  done
  if [ -n "$bad" ]; then
    log "FAILED: the session journal is missing a line, or a line is incomplete or unmatched; sessions this run created may remain on the server (only complete entries are checked and deleted)"
    ok=1
  elif [ "${#journal[@]}" = 0 ]; then
    log "sessions: the journal is complete and empty (nothing was sent)"
  fi
  body=$(mktemp)
  for l in "${entries[@]}"; do
    read -r scen k ids <<<"$l"
    for id in ${ids//,/ }; do
      [[ $id =~ ^$SESSION_RE$ ]] || { log "FAILED: sessions: a malformed id; left alone"; ok=1; continue; }
      for v in "${verified[@]}"; do [ "$v" != "$id" ] || continue 2; done
      code=$(hermes GET "api/sessions/$id" "$body") || code=error
      if [ "$code" = 404 ]; then log "sessions: $id not on the server (already gone)"; continue; fi
      if [ "$code" != 200 ] || ! jq -e --arg id "$id" --arg n "$nonce" \
        '.session | .id == $id and (.id | startswith("apofis-")) and ((.title // "") | contains($n))' "$body" >/dev/null 2>&1; then
        log "FAILED: sessions: $id answered $code without this run's identity; left alone"
        ok=1
        continue
      fi
      verified+=("$id")
      if [ "$scen" = steerDuringRun ]; then
        code=$(hermes GET "api/sessions/$id/messages?order=oldest&include_compacted=true" "$body") || code=error
        if [ "$code" = 200 ] && steer_ok_json "$id" "$(steering_text)" "$body"; then
          log "server: $id holds one steer row of exactly the steering text, then the final answer ending with BANANA"
          steer_ok=1
        else
          log "FAILED: server: $id does not show the steered turn in order (HTTP $code)"
          ok=1
        fi
      fi
    done
  done
  for l in "${journal[@]}"; do
    [ "${l%% *}" = run ] || continue
    read -r run id <<<"${l#run }"
    [[ $run =~ ^$RUN_RE$ ]] || { ok=1; continue; }
    [[ $keys == *" $id "* ]] || { log "FAILED: server: a journaled run names a chat without a complete entry; not read"; ok=1; continue; }
    for v in "${verified[@]}"; do
      [ "$v" = "$id" ] || continue
      code=$(hermes GET "v1/runs/$run" "$body") || code=error
      if [ "$code" = 200 ] && jq -e --arg r "$run" --arg id "$id" '.run_id == $r and .session_id == $id and .status == "cancelled"' "$body" >/dev/null 2>&1; then
        log "server: the stopped run of $id is cancelled"
        stop_ok=1
      else
        log "FAILED: server: the journaled run of $id is not cancelled (HTTP $code)"
        ok=1
      fi
      continue 2
    done
    log "FAILED: server: a journaled run names a session that is not this run's; not read"
    ok=1
  done
  for id in "${verified[@]}"; do
    for n in 1 2 3 4 5 6; do
      code=$(hermes DELETE "api/sessions/$id" "$body") || code=error
      [ "$code" = 409 ] || break # 409: a turn is still active; it ends shortly after a stop
      sleep 10
    done
    if [ "$code" = 200 ] && jq -e --arg id "$id" '.id == $id and .deleted == true' "$body" >/dev/null 2>&1 &&
      [ "$(hermes GET "api/sessions/$id" "$body")" = 404 ]; then
      log "sessions: $id (title with nonce $nonce) deleted and verified gone"
    else
      log "FAILED: sessions: deleting $id answered $code; it may remain"
      ok=1
    fi
  done
  rm -f "$body"
  # The scenarios that must have left these server records.
  if [[ $mode == full || ($mode == scenario && $arg == steerDuringRun) ]] && [ -z "$steer_ok" ]; then log "FAILED: server: no checked steer turn"; ok=1; fi
  if [[ $mode == full || ($mode == scenario && $arg == stopDuringRun) ]] && [ -z "$stop_ok" ]; then log "FAILED: server: no checked cancelled run"; ok=1; fi
  return "$ok"
}

# Lists the user's home and config entries and /tmp entries owned by the user on the emulator host (never printed).
listing() {
  # shellcheck disable=SC2016
  rsh 'set -e; u=$(id -u)
    echo "## ~"; ls -A ~
    for d in .android .config .cache .local .local/share .local/state; do echo "## ~/$d"; [ ! -d ~/$d ] || ls -A ~/$d; done
    echo "## /tmp owned by the user"; find /tmp -mindepth 1 -maxdepth 1 -user "$u" -printf "%f\n" | sort' 2>/dev/null
}

lock_help() {
  log "FAILED: the emulator host lock $1. This script never takes a lock over or removes another run's lock."
  log "  If that run is dead, check that none of its processes is alive (this must print nothing):"
  log "    ssh $HOST \"pgrep -u \\\$(id -u) -af -- '$MANUAL_RE'\""
  log "  then remove the lock (one file and its directory):"
  log "    ssh $HOST 'rm -f ~/$REMOTE_DIR/.state/lock.d/owner && rmdir ~/$REMOTE_DIR/.state/lock.d'"
}

# Stage 0: takes the emulator host lock for this run id. Asking twice is safe (the same id gets TAKEN again), so a
# lost answer is retried. A lock of another run stops the run here, before anything is changed.
take_lock() {
  local r='' o _
  lock_tried=1
  for _ in 1 2; do
    r=$(rsh_fn lock_take "$REMOTE_DIR/.state" "$run_id" 2>/dev/null) || r=''
    [ -z "$r" ] || break
  done
  case $r in
    TAKEN) locked=1 ;;
    BUSY\ *) o=${r#BUSY }; [[ $o =~ ^$RUNID_RE$ ]] || o=unknown; lock_help "is held by run $o"; exit 1 ;;
    *) die "stage 0: no valid answer from $HOST when taking its lock" ;;
  esac
}

# The postcheck's expected report, token by token.
PROBE_EXPECTED=(EMULATOR=absent ADB=absent REMOTE=absent AVD=absent RUNDIR=absent LOCK=released PORTS=closed DONE)

# verify_probe <report>: the report must be exactly the expected tokens; names the facts it could not confirm.
verify_probe() {
  local t missing=''
  [ "$1" = "$(printf '%s\n' "${PROBE_EXPECTED[@]}")" ] && return 0
  for t in "${PROBE_EXPECTED[@]}"; do grep -qxF -- "$t" <<<"$1" || missing+=" $t"; done
  log "FAILED: postcheck on $HOST: not confirmed:${missing:- (unexpected extra output)}"
  return 1
}
procs_gone() { grep -qx EMULATOR=absent <<<"$1" && grep -qx ADB=absent <<<"$1" && grep -qx REMOTE=absent <<<"$1"; }
probe_remote() {
  RSH_TIMEOUT=$1 rsh_fn probe "$REMOTE_DIR/.state" "$run_id" "$PORT_RANGES" "$ports_before" "$EMU_RE" "$ADB_RE" "$SCRIPT_RE" 2>/dev/null
}

# Within one deadline: waits until no e2e process is left on the emulator host, removes this run's directory,
# releases the lock (only when it holds this run's id), and verifies every expected token. Running out of time,
# a missing token or an unexpected value is a failure.
postcheck() {
  local deadline=$((SECONDS + SHUTDOWN_LIMIT)) report='' r t
  budget() { local l=$((deadline - SECONDS)); [ "$l" -le 30 ] || l=30; [ "$l" -gt 0 ] && echo "$l"; }
  while t=$(budget); do
    report=$(probe_remote "$t") || report=''
    procs_gone "$report" && break
    sleep 3
  done
  if procs_gone "$report"; then
    t=$(budget) && RSH_TIMEOUT=$t rsh_fn remove_tree "$REMOTE_DIR/.state/runs/$run_id" >/dev/null 2>&1
    if t=$(budget); then
      r=$(RSH_TIMEOUT=$t rsh_fn lock_release "$REMOTE_DIR/.state" "$run_id" 2>/dev/null) || r=''
      if [ "$r" = RELEASED ]; then released=1; log "emulator host lock released"; fi
    fi
    while t=$(budget); do
      report=$(probe_remote "$t") || report=''
      verify_probe "$report" 2>/dev/null && break
      sleep 3
    done
  fi
  if ! verify_probe "$report"; then
    [ -n "$released" ] || lock_help "may still be held by this run ($run_id): its processes could not be verified gone"
    return 1
  fi
  log "verified on $HOST: no e2e process, AVD, run directory or new listener left, lock released"
}

# Removes what this run left in build/e2e unverified and its temp files, and stops the cleanup's watchdog.
# Fails when the incoming directory could not be removed (drop_incoming names it).
end_local() {
  local r=0
  drop_incoming || r=1
  if [ -n "$wd_pid" ]; then
    kill -KILL "$wd_pid" 2>/dev/null # one signal that cannot be caught or lost; the watchdog has no child
    wait "$wd_pid" 2>/dev/null
    wd_pid=''
  fi
  if [ -n "$tmp" ]; then rm -f "$tmp/in" "$tmp/out" "$tmp/wd" "$tmp/before.txt" "$tmp/after.txt" "$tmp/files"; rmdir "$tmp"; tmp=''; fi
  return "$r"
}

cleanup_overrun() {
  log "FAILED: the cleanup did not finish within ${TRAP_LIMIT}s and stopped there; sessions or emulator host checks may be incomplete"
  [ -z "$lock_tried" ] || [ -n "$released" ] || lock_help "may still be held by this run ($run_id)"
  end_local
  key=''
  exit 1
}

local_cleanup() {
  local rc=$? bad='' r new
  # No further INT, TERM or HUP can abort the cleanup.
  trap '' INT TERM HUP
  set +e
  # A signal can end the run inside a function call whose output is redirected (to /dev/null): the cleanup's own
  # messages go to the original terminal.
  [ -z "$orig_err" ] || exec 1>&"$orig_out" 2>&"$orig_err"
  # The whole cleanup is bounded: a watchdog interrupts it after TRAP_LIMIT seconds. It waits with the read builtin on
  # a FIFO nobody writes, so it never has a child (no sleep to leave behind), and end_local cancels it with KILL, which
  # no state of it can catch or lose (a catchable signal can be swallowed between its fork and exec). It alarms only on
  # its timeout: if it cannot be armed, it warns and the whole cleanup runs without a limit (never a false overrun
  # that would skip the lock release and the session cleanup).
  trap cleanup_overrun ALRM
  local wd_warn="WARNING: could not arm the cleanup's ${TRAP_LIMIT}s limit; cleaning up without one"
  if [ -n "$tmp" ] && mkfifo -m 600 "$tmp/wd" 2>/dev/null; then
    # shellcheck disable=SC2016 # expanded by the inner bash
    bash -c "$(declare -f log)"'
      exec 9<>"$3" || { log "$4"; exit 0; }
      read -r -t "$1" -u 9 _
      if [ "$?" -gt 128 ]; then kill -ALRM "$2"; else log "$4"; fi' _ "$TRAP_LIMIT" $$ "$tmp/wd" "$wd_warn" </dev/null >/dev/null &
    wd_pid=$!
  else
    log "$wd_warn"
  fi
  if [ -n "$remote_pid" ]; then stop_pid "$remote_pid" && wait "$remote_pid" 2>/dev/null; fi
  [ -z "$rin" ] || exec {rin}>&-
  [ -z "$rout" ] || exec {rout}<&-
  if [ -n "$tun_fd" ]; then exec {tun_fd}>&-; wait_gone 10 alive "$tunnel_pid" || stop_pid "$tunnel_pid"; fi
  if [ -n "$locked" ]; then
    postcheck || bad=1
  elif [ -n "$lock_tried" ]; then
    # The lock answer was lost or refused: remove the lock only if it holds this run's id.
    r=$(RSH_TIMEOUT=30 rsh_fn lock_release "$REMOTE_DIR/.state" "$run_id" 2>/dev/null) || r=''
    case $r in
      RELEASED) released=1; log "emulator host lock (taken before its answer was lost) released" ;;
      NOT-OURS | ABSENT) released=1 ;;
      *) lock_help "may be held by this run ($run_id)"; bad=1 ;;
    esac
  fi
  [ -z "$key" ] || check_sessions || bad=1
  if [ -n "$locked" ]; then
    if listing >"$tmp/after.txt"; then
      new=$(comm -13 <(sort "$tmp/before.txt") <(sort "$tmp/after.txt") | grep -c .)
      if [ "$new" != 0 ]; then log "FAILED: $new new entries in ~, ~/.android, ~/.config, ~/.cache, ~/.local or the user's /tmp entries on $HOST"; bad=1
      else log "verified on $HOST: no new entries in ~, ~/.android, ~/.config, ~/.cache, ~/.local or the user's /tmp entries"; fi
    else
      log "FAILED: could not list the emulator host's home after the run"; bad=1
    fi
  fi
  for r in "$tunnel_pid" "$remote_pid"; do
    [ -z "$r" ] || ! alive "$r" || { log "FAILED: local process $r is still running"; bad=1; }
  done
  end_local || bad=1
  key=''
  [ -z "$bad" ] || { [ "$rc" != 0 ] || rc=1; }
  exit "$rc"
}

on_signal() {
  if [ -n "$remote_pid" ] && [ -z "$interrupted" ] && alive "$remote_pid"; then
    interrupted=$1
    log "interrupted: stopping the run on $HOST; nothing will be copied back"
    if [ -n "$remote_shell_pid" ]; then
      # shellcheck disable=SC2029 # the pid is meant to expand here
      RSH_TIMEOUT=20 rsh "grep -qa -- --in-shell /proc/$remote_shell_pid/cmdline && kill -TERM $remote_shell_pid" >/dev/null 2>&1 ||
        { log "could not signal the remote run; closing the connection instead"; stop_pid "$remote_pid"; }
    else
      stop_pid "$remote_pid" # not started yet: its first write fails and it cleans up
    fi
  else
    exit "$1"
  fi
}

remote_msg() {
  if [[ $1 =~ ^[a-z0-9-]{1,30}$ ]] && [ -n "${REMOTE_MSG[$1]+x}" ]; then log "$HOST: ${REMOTE_MSG[$1]}"
  else log "an unexpected line from $HOST (not shown)"; fi
}

# Runs the remote part and serves its requests. Only its stdout is read, as protocol lines; its stderr is discarded.
run_remote() {
  local tests=$1 line='' partial='' r deadline='' n
  mkfifo -m 600 "$tmp/in" "$tmp/out"
  # shellcheck disable=SC2029 # the arguments are meant to expand here
  local dir=$REMOTE_DIR
  [[ $tests != app:* ]] || dir=$REMOTE_DIR/app-src # app mode: only the uploaded list lives there
  bounded "$REMOTE_TIMEOUT" ssh "${SSH_OPTS[@]}" -o ServerAliveInterval=15 \
    -o ServerAliveCountMax=4 "$HOST" "cd ~/$dir && exec tools/emulator/run-e2e.sh --remote $tests $tunnel_port $run_id $nonce" \
    <"$tmp/in" >"$tmp/out" 2>/dev/null &
  remote_pid=$!
  exec {rin}>"$tmp/in" {rout}<"$tmp/out"
  while :; do
    if [ -n "$interrupted" ]; then
      [ -n "$deadline" ] || deadline=$((SECONDS + 300))
      [ "$SECONDS" -lt "$deadline" ] || { log "the remote cleanup did not finish in time"; break; }
    fi
    if IFS= read -r -t 5 -u "$rout" line; then
      line=$partial$line
      partial=''
      last_line=$line
      case $line in
        '@@HB@@') ;;
        '@@MSG '*'@@') r=${line#@@MSG }; remote_msg "${r%@@}" ;;
        '@@PID '*'@@') r=${line#@@PID }; r=${r%@@}; [[ $r =~ ^[0-9]+$ ]] && remote_shell_pid=$r ;;
        '@@KEY@@') if key_allowed; then key_sent_local=1; printf '%s\n' "$key" >&"$rin" || true; else printf '\n' >&"$rin" || true; fi ;;
        '@@PATTERNS@@') key_patterns >&"$rin" || true ;;
        '@@J '*'@@')
          r=${line#@@J }; r=${r%@@}
          if journal_line_ok "$r"; then journal+=("$r"); else sessions_state=bad; fi ;;
        '@@SESSIONS-END '*'@@')
          n=${line#@@SESSIONS-END }; n=${n%@@}
          if [ "$sessions_state" != bad ] && [ "$n" = "${#journal[@]}" ]; then sessions_state=ok; else sessions_state=bad; fi ;;
        '@@SESSIONS-NONE@@') sessions_state=none ;;
        '@@SESSIONS-UNKNOWN@@') sessions_state=unknown ;;
        '@@FILE '*'@@')
          r=${line#@@FILE }; r=${r%@@}
          if [ -z "$export_state" ] && [[ $r =~ ^[0-9a-f]{64}\ [A-Za-z0-9.-]+$ ]] && allowed "${r#* }"; then export_files+=("$r"); else export_state=bad; fi ;;
        '@@COMPLETE '*'@@')
          r=${line#@@COMPLETE }; r=${r%@@}
          if [ -z "$export_state" ] && [ "$r" = "$run_id ${#export_files[@]}" ]; then export_state=ok; else export_state=bad; fi ;;
        *) log "an unexpected line from $HOST (not shown)" ;;
      esac
    else
      r=$?
      # A 5 s tick or a signal whose trap has run; read keeps what it got of a line so far, so nothing is lost.
      [ "$r" -gt 128 ] && { partial+=$line; continue; }
      partial+=$line
      [ -z "$partial" ] || last_line=$partial # an unfinished last line: never the completion token
      break # end of the remote output
    fi
  done
  exec {rin}>&- {rout}<&-
  rin='' rout=''
  r=0
  wait "$remote_pid" 2>/dev/null || r=$?
  remote_pid=''
  return "$r"
}

# The export may be copied only when the remote stage exited 0, its last output line was exactly this run's
# completion token, and the manifest before it parsed. A timeout, a dropped connection or anything else copies nothing.
remote_complete() {
  [ "$1" = 0 ] && [ "$export_state" = ok ] && [ "$last_line" = "@@COMPLETE $run_id ${#export_files[@]}@@" ]
}

# True only when the repository's build and build/e2e and <dir> are real directories (no symbolic links) and <dir>'s
# canonical path is exactly <canonical repository>/build/e2e/.incoming-<this run id>.
incoming_safe() {
  local c root
  [ "$E2E_OUT" = "$E2E_ROOT/build/e2e" ] && [ "$1" = "$E2E_OUT/.incoming-$run_id" ] || return 1
  for c in "$E2E_ROOT/build" "$E2E_OUT" "$1"; do [ -d "$c" ] && [ ! -L "$c" ] || return 1; done
  root=$(realpath -e -- "$E2E_ROOT") && c=$(realpath -e -- "$1") && [ "$c" = "$root/build/e2e/.incoming-$run_id" ]
}

# real_dir <dir> <canonical path>: <dir> is a real directory (no symbolic link) at exactly that canonical path; if it is
# missing and its intended canonical path is that one, it is created first. Its parent must have been checked.
real_dir() {
  [ -e "$1" ] || [ -L "$1" ] || { [ "$(realpath -m -- "$1")" = "$2" ] && mkdir -- "$1"; } || return 1
  [ -d "$1" ] && [ ! -L "$1" ] && [ "$(realpath -e -- "$1")" = "$2" ]
}

# Positive evidence that <path> does not exist: its parent is a readable real directory, find listed it without any
# error and found no entry of that literal name (incoming names hold no pattern characters). Any error is not absence.
listed_absent() {
  local par=${1%/*} l
  [ -d "$par" ] && [ ! -L "$par" ] && [ -r "$par" ] && [ -x "$par" ] &&
    l=$(find "$par" -mindepth 1 -maxdepth 1 -name "${1##*/}" -print 2>/dev/null) && [ -z "$l" ]
}

# Removes everything inside this run's incoming directory, whatever its name (partial and temporary files of the copy
# included), then the directory: the one place where deleting by pattern is right, because nothing in it is verified.
# Only after incoming_safe. $incoming is cleared only once the directory is verified gone; otherwise this fails with a
# message naming the directory to remove by hand.
drop_incoming() {
  local d=$incoming
  [ -n "$d" ] || return 0
  if ! listed_absent "$d"; then
    if ! incoming_safe "$d"; then
      log "FAILED: refusing to delete $d: build, build/e2e or it is not a real directory of this repository (a symbolic link?); check it and remove it by hand"
      return 1
    fi
    chmod -R u+w -- "$d" 2>/dev/null
    find "$d" -mindepth 1 -delete 2>/dev/null
    if ! rmdir -- "$d" 2>/dev/null && ! listed_absent "$d"; then
      log "FAILED: could not delete $d (unverified files, maybe the key); remove it by hand"
      return 1
    fi
  fi
  incoming=''
}

# import_export <source>: copies exactly the reported files into $E2E_OUT/.incoming-<run id> (new, never descending
# into directories, temporary files only inside it), verifies each checksum, that nothing else arrived, and scans the
# copy; then publishes it with one rename as $E2E_OUT/<run id>. On any failure or interrupt the incoming directory and
# everything in it are deleted (here or in the cleanup).
import_export() {
  local src=$1 final=$E2E_OUT/$run_id e h f fail='' root
  # Before each create: the canonical repository path, then build and build/e2e, each a real directory at exactly its
  # canonical path (created if missing, and checked again after).
  if ! root=$(realpath -e -- "$E2E_ROOT") || [ "$E2E_OUT" != "$E2E_ROOT/build/e2e" ] ||
    ! real_dir "$E2E_ROOT/build" "$root/build" || ! real_dir "$E2E_OUT" "$root/build/e2e"; then
    log "FAILED: stage copy: build or build/e2e is not a real directory of this repository (a symbolic link?); nothing copied"
    return 1
  fi
  if [ -e "$final" ] || [ -L "$final" ] || [ -e "$E2E_OUT/.incoming-$run_id" ] || [ -L "$E2E_OUT/.incoming-$run_id" ] ||
    [ "$(realpath -m -- "$E2E_OUT/.incoming-$run_id")" != "$root/build/e2e/.incoming-$run_id" ] ||
    ! mkdir -- "$E2E_OUT/.incoming-$run_id"; then
    log "FAILED: stage copy: could not create a new incoming directory in $E2E_OUT; nothing copied"
    return 1
  fi
  incoming=$E2E_OUT/.incoming-$run_id
  if ! incoming_safe "$incoming"; then
    log "FAILED: stage copy: build, build/e2e or the incoming directory is not a real directory of this repository (a symbolic link?); nothing copied, nothing deleted"
    return 1
  fi
  for e in "${export_files[@]}"; do printf '%s\n' "${e#* }"; done >"$tmp/files"
  bounded 600 rsync -e "ssh ${SSH_OPTS[*]}" --times --chmod=Fu+rw --temp-dir="$(cd "$incoming" && pwd)" --files-from="$tmp/files" "$src" "$incoming/" >/dev/null 2>&1 || fail="copy"
  if [ -z "$fail" ]; then
    for e in "${export_files[@]}"; do
      h=${e%% *} f=${e#* }
      [ -f "$incoming/$f" ] && [ ! -L "$incoming/$f" ] && [ "$(sha256sum "$incoming/$f" | cut -d' ' -f1)" = "$h" ] || { fail="checksum"; break; }
    done
  fi
  [ -n "$fail" ] || [ "$(find "$incoming" -mindepth 1 | wc -l)" = "${#export_files[@]}" ] || fail="checksum"
  if [ -z "$fail" ]; then
    local src_rc=0
    scan_dir "$incoming" "$(key_patterns | tail -n +2)" || src_rc=$?
    case $src_rc in 1) ;; 0) fail="local scan (key found)" ;; *) fail="local scan (could not complete)" ;; esac
  fi
  # The same check guards the rename into the final directory.
  if [ -z "$fail" ] && incoming_safe "$incoming" && [ ! -e "$final" ] && [ ! -L "$final" ] && mv -T -- "$incoming" "$final"; then
    incoming=''
    published=1
    return 0
  fi
  if drop_incoming; then
    log "FAILED: stage ${fail:-publish}: the copied files were deleted; nothing kept in $E2E_OUT"
  else
    log "FAILED: stage ${fail:-publish}" # drop_incoming named the directory left to remove by hand
  fi
  return 1
}

# The results as "Class#method code" lines from am instrument -r output (0 passed; -1, -2, -4 failed; -3 ignored).
results() {
  tr -d '\r' <"$1" | awk '
    /^INSTRUMENTATION_STATUS: class=/ { c = substr($0, index($0, "=") + 1); sub(/.*\./, "", c) }
    /^INSTRUMENTATION_STATUS: test=/ { t = substr($0, index($0, "=") + 1) }
    /^INSTRUMENTATION_STATUS_CODE: / { if ($2 != 1) print c "#" t, $2 }
    /^INSTRUMENTATION_CODE: / { print "INSTRUMENTATION_CODE", $2 }'
}

# The result rows the tests should have written, from the instrumentation's own report: "Class.method PASS|FAIL" for
# every test that passed (0) or failed (-1, -2); an ignored test (-3) or a failed assumption (-4) writes none.
reported_rows() {
  [ -f "$1" ] && [ -r "$1" ] || return 1
  results "$1" | awk '$1 != "INSTRUMENTATION_CODE" && ($2 == 0 || $2 == -1 || $2 == -2) {
    sub("#", ".", $1); print $1, ($2 == 0 ? "PASS" : "FAIL") }' | sort -u
}

# Requires every expected test to have run and passed with its evidence, and every test that ran to have passed.
evaluate() {
  local dir=$1 res expected=() t c bad=0 m
  [ -f "$dir/instrument.txt" ] || { log "  missing instrument.txt"; return 1; }
  res=$(results "$dir/instrument.txt")
  case $mode in
    smoke) for t in "${SMOKE[@]}"; do expected+=("SmokeE2eTest#$t"); done ;;
    full) for t in "${SMOKE[@]}"; do expected+=("SmokeE2eTest#$t"); done
          for t in "${SCENARIOS[@]}"; do expected+=("SurvivalE2eTest#$t"); done ;;
    scenario) expected=("SurvivalE2eTest#$arg") ;;
    test) [[ $arg != *'#'* ]] || expected=("$arg") ;;
    app) [ "$arg" != BlurCostTest ] || expected=("BlurCostTest#measure") ;;
  esac
  if [[ $mode == smoke || $mode == full ]]; then for t in "${SELFTESTS[@]}"; do expected+=("HarnessSelfTest#$t"); done; fi
  log "results:"
  while read -r t c; do
    [ "$t" = INSTRUMENTATION_CODE ] && continue
    case $c in 0) log "  pass  $t" ;; -3) log "  SKIP  $t"; bad=1 ;; *) log "  FAIL  $t (code $c)"; bad=1 ;; esac
  done <<<"$res"
  grep -qx 'INSTRUMENTATION_CODE -1' <<<"$res" || { log "  the instrumentation did not complete (no INSTRUMENTATION_CODE: -1)"; bad=1; }
  grep -qv INSTRUMENTATION_CODE <<<"$res" || { log "  no test ran"; bad=1; }
  for t in "${expected[@]}"; do
    m=${t#*#}
    grep -qx "$t 0" <<<"$res" || { log "  MISSING or not passed: $t"; bad=1; }
    [[ $t == SmokeE2eTest#* || $t == SurvivalE2eTest#* ]] || continue # only these save evidence
    [ -s "$dir/$m.png" ] || { log "  missing screenshot $m.png"; bad=1; }
    grep -qx "${t/\#/.} PASS" "$dir/results.txt" 2>/dev/null || { log "  missing PASS in results.txt for $t"; bad=1; }
    case $m in
      replySurvivesAirplaneMode) [ -s "$dir/2-airplane-offline.png" ] || { log "  missing interruption evidence 2-airplane-offline.png"; bad=1; } ;;
      offlineMessageSendsItself) [ -s "$dir/5-offline-waiting.png" ] || { log "  missing interruption evidence 5-offline-waiting.png"; bad=1; } ;;
    esac
  done
  [ -s "$dir/logcat.txt" ] || { log "  missing logcat.txt (logcat retrieval failed)"; bad=1; }
  if [ "$mode" = app ] && [ "$arg" = BlurCostTest ]; then
    for t in "${APP_FILES[@]}"; do [ -s "$dir/$t" ] || { log "  missing $t"; bad=1; }; done
    # From the verified copy: the measured numbers, lines of the test's own fixed form only.
    [ ! -f "$dir/blur-cost.txt" ] || grep -E '^(hardware|blur|p95_delta_ms)=[A-Za-z0-9_.=%() ,-]*$' "$dir/blur-cost.txt" | while IFS= read -r t; do log "  $t"; done
  fi
  if [ "$bad" != 0 ]; then
    # From the verified copy (checksums matched, key absent): the test failures' stack traces.
    grep -A12 '^INSTRUMENTATION_STATUS: stack=' "$dir/instrument.txt" | head -60 >&2
    return 1
  fi
}

main() {
  local tests='' r
  case ${1:-} in
    --smoke) tests=smoke mode=smoke ;;
    --full) tests=all mode=full ;;
    --scenario) arg=${2:?scenario name} tests=SurvivalE2eTest#$arg mode=scenario ;;
    --test) arg=${2:?test class} tests=$arg mode=test ;;
    --app-test) arg=${2:?test class} tests=app:$arg mode=app ;;
    --remote) shift; remote "$@"; return ;;
    --in-shell) shift; in_shell "$@"; return ;;
    *) echo "usage: $0 --smoke | --full | --scenario <name> | --test <Class[#method]> | --app-test <Class>" >&2; exit 2 ;;
  esac
  [ -n "$HOST" ] || die "Set APOFIS_E2E_HOST to the emulator SSH destination"
  if [ "$mode" = app ]; then # first, before anything is started: a clean environment, then no forwarding of any kind
    if [ -z "${APOFIS_E2E_CLEAN_ENV:-}" ]; then
      local keep=() v
      for v in "${APP_ENV[@]}"; do [ -z "${!v+x}" ] || keep+=("$v=${!v}"); done
      exec env -i "${keep[@]}" APOFIS_E2E_CLEAN_ENV=1 bash "$0" "$@"
    fi
    SSH_OPTS+=(-o ClearAllForwardings=yes)
  fi
  [[ $tests =~ ^[A-Za-z0-9_#]+$ || ($mode == app && $tests =~ ^app:[A-Za-z0-9_]+$) ]] || die "bad test name: $tests"
  no_core_dumps || die "could not disable core dumps"
  # The first action: this host's lock, before anything else is touched here or on the emulator host.
  exec 7>"${XDG_RUNTIME_DIR:-/tmp}/apofis-e2e.lock"
  flock -n 7 || die "another run-e2e.sh is active on this host"
  cd "$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"
  run_id=$(date +%Y%m%d-%H%M%S)-$(od -An -N2 -tx1 /dev/urandom | tr -d ' \n')
  nonce=$(od -An -N4 -tx1 /dev/urandom | tr -d ' \n')
  tmp=$(mktemp -d)
  exec {orig_out}>&1 {orig_err}>&2
  trap local_cleanup EXIT
  trap 'on_signal 130' INT
  trap 'on_signal 143' TERM
  trap 'on_signal 129' HUP
  trap ':' PIPE
  load_key || die "API_SERVER_KEY not found in the profile environment file"
  log "run $run_id, nonce $nonce"

  log "stage 0: the emulator host's lock"
  take_lock
  listing >"$tmp/before.txt" || die "could not list the emulator host's home"
  r=$(RSH_TIMEOUT=30 rsh_fn listeners_now "$PORT_RANGES" 2>/dev/null) || r=''
  [[ $r =~ ^LISTENERS=(none|[0-9]+(,[0-9]+)*)$ ]] || die "could not list the emulator host's listeners"
  ports_before=${r#LISTENERS=}

  if [ "$mode" = app ]; then
    log "stage 1: building the APKs here; uploading only them and the remote stage's own files to $HOST:~/$REMOTE_DIR/app-src"
    bounded "$BUILD_TIMEOUT" nix develop -c ./gradlew --console=plain :app:assembleDebug :app:assembleDebugAndroidTest \
      >"$tmp/gradle.log" 2>&1 || die "the local build failed"
    app_upload_list >"$tmp/upload"
    while IFS= read -r f; do [ -f "$f" ] && [ ! -L "$f" ] || die "missing upload file $f"; done <"$tmp/upload"
    git ls-files --error-unmatch tools/emulator/run-e2e.sh flake.nix flake.lock gradle/libs.versions.toml >/dev/null 2>&1 ||
      die "the remote stage's files must be tracked"
    rsh_fn remove_tree "$REMOTE_DIR/app-src" >/dev/null 2>&1 || die "could not clear $HOST:~/$REMOTE_DIR/app-src"
    bounded 600 rsync -e "ssh ${SSH_OPTS[*]}" --times --files-from="$tmp/upload" ./ "$HOST:$REMOTE_DIR/app-src/" >/dev/null 2>&1 ||
      die "upload failed"
  else
    log "stage 1: rsync to $HOST:~/$REMOTE_DIR"
    # shellcheck disable=SC2029
    rsh "cd ~/$REMOTE_DIR && { [ -d .git ] || git init -q; } && printf \"/.state/\\n/app-src/\\n\" > .git/info/exclude" >/dev/null 2>&1 || die "could not prepare $HOST"
    bounded 600 rsync -e "ssh ${SSH_OPTS[*]}" -a --delete --filter=':- .gitignore' --exclude=/.git --exclude=/.state/ --exclude=/app-src/ ./ "$HOST:$REMOTE_DIR/" >/dev/null 2>&1 ||
      die "rsync failed"
    # The flake only sees files git knows about; .gitignore keeps build output out of the Nix store copy.
    # shellcheck disable=SC2029
    RSH_TIMEOUT=120 rsh "cd ~/$REMOTE_DIR && git add -A" >/dev/null 2>&1 || die "git add failed on $HOST"
  fi

  if [ "$mode" = app ]; then
    tunnel_port=0 # the app's own test needs no server: no tunnel
    log "stage 2: no tunnel (--app-test: no server, the key stays on this host)"
  else
    log "stage 2: reverse tunnel to Hermes"
    # shellcheck disable=SC2016
    tunnel_port=$(rsh 'for p in $(seq 18642 18662); do o=$(ss -Hltn "sport = :$p") || exit 1; [ -n "$o" ] || { echo "$p"; exit 0; }; done; exit 1' 2>/dev/null) ||
      tunnel_port=''
    [[ $tunnel_port =~ ^18[0-9]{3}$ ]] || die "no free tunnel port on $HOST"
    # Its stdin is held by this script: when this script dies for any reason, the remote cat ends and the tunnel closes.
    exec {tun_fd}> >(exec ssh "${SSH_OPTS[@]}" -o ExitOnForwardFailure=yes -o ServerAliveInterval=15 \
      -R "127.0.0.1:$tunnel_port:127.0.0.1:$HERMES_PORT" "$HOST" 'exec cat >/dev/null' >/dev/null 2>&1)
    tunnel_pid=$!
    local listen=''
    for _ in $(seq 20); do
      # shellcheck disable=SC2029
      listen=$(RSH_TIMEOUT=20 rsh "ss -Hltn 'sport = :$tunnel_port'" 2>/dev/null | awk '{print $4}' | sort -u) || listen=''
      [ -z "$listen" ] || break
      alive "$tunnel_pid" || die "the tunnel exited"
      sleep 1
    done
    # The requested bind is not enough: the server's SSH policy could widen it, so the actual listener is checked.
    [ "$listen" = "127.0.0.1:$tunnel_port" ] || die "the tunnel does not listen on 127.0.0.1:$tunnel_port only"
    log "tunnel up: $HOST 127.0.0.1:$tunnel_port -> 127.0.0.1:$HERMES_PORT (verified loopback only)"
  fi

  local rc=0
  run_remote "$tests" || rc=$?
  if [ -n "$interrupted" ]; then log "interrupted: nothing copied back from $HOST"; exit "$interrupted"; fi
  remote_complete "$rc" ||
    die "stage remote run: exit $rc without this run's completion token after a valid manifest; nothing copied back"
  log "copying the ${#export_files[@]} scanned files to $E2E_OUT/$run_id"
  import_export "$HOST:$REMOTE_DIR/.state/runs/$run_id/export/" || exit "$SCANFAIL_EXIT"
  log "copied and verified (checksums match, key absent from the copy)"
  evaluate "$E2E_OUT/$run_id" || die "tests failed or evidence is missing; files in $E2E_OUT/$run_id"
  log "PASSED; files in $E2E_OUT/$run_id (server checks and cleanup follow)"
}

[ -n "${APOFIS_E2E_LIB:-}" ] || main "$@"
