#!/usr/bin/env bash
# End-to-end tests on a headless emulator on another host. See tools/emulator/README.md.
#
#   tools/emulator/run-e2e.sh --smoke             connect tests and the harness self-tests, no model run
#   tools/emulator/run-e2e.sh --full              every e2e test: smoke, self-tests and the seven survival scenarios
#   tools/emulator/run-e2e.sh --scenario <name>   one survival scenario, e.g. stopDuringRun
#   tools/emulator/run-e2e.sh --test <Class[#method]>   any test in the e2e module (a push or model method: its row)
#   tools/emulator/run-e2e.sh --push              the push scenarios with a local fake ntfy, no model run
#   tools/emulator/run-e2e.sh --push-model        the three model scenarios of Milestone 3 (at most 3 model starts)
#   tools/emulator/run-e2e.sh --m4                the Milestone 4 share and temporary chat scenarios, no live transport, no model run
#   tools/emulator/run-e2e.sh --m4-model          the four model scenarios of Milestone 4 (at most 4 model starts)
#   tools/emulator/run-e2e.sh --m5-model          the one picture method of Milestone 5: one model start, its own ledger, the add-on READY first
#
# Runs on the build host; it calls itself on the emulator host with --remote and --in-shell (internal). Every entry is refused (README.md, "Real-server runs are off"); the self-test drives the dormant body, run_selection.
# tools/emulator/run-e2e-selftest.sh sources it (APOFIS_E2E_LIB=1) to test its safeguards without any host.
set -euo pipefail

REFUSED_EXIT=6
usage() { echo "usage: $0 --smoke | --full | --scenario <name> | --test <Class[#method]> | --push | --push-model | --m4 | --m4-model | --m5-model" >&2; exit 2; }

# The app can list chats this install did not create. A real-server run could carry other clients' titles and
# previews into screenshots, UI trees and logs, and neither a filename allowlist nor a
# key pattern can clean pixels. Every entry, the emulator host's internal --remote and --in-shell included, is refused
# here, before any read, lock, ledger, command, host contact or export, and before the configuration below is processed;
# there is no switch. A future run needs a separately reviewed isolation and evidence policy first (README.md,
# "Real-server runs are off").
main() {
  case ${1:-} in
    --smoke | --full | --scenario | --test | --push | --push-model | --m4 | --m4-model | --m5-model | --remote | --in-shell) ;;
    *) usage ;;
  esac
  printf '%s\n' "REFUSED: real-server runs are off (tools/emulator/README.md); nothing was read, locked or contacted" >&2
  exit "$REFUSED_EXIT"
}
# The library (every line below) only for a shell that sources this file with APOFIS_E2E_LIB=1 (run-e2e-selftest.sh);
# an execution reaches main whatever its environment. "return" succeeds only in a sourced file; 2>&- opens nothing.
{ (return 0 2>&-) && [ -n "${APOFIS_E2E_LIB:-}" ]; } || main "$@"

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
AVD=apofis-e2e
IMAGE="system-images;android-37.0;default;x86_64"
UUID_RE='[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}'
SESSION_RE="apofis-(tmp-)?$UUID_RE" # an app chat; apofis-tmp-: a temporary chat (Milestone 4)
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
  terminalCommandsComeFromToolCallArguments interruptedResultMustBelongToTheCommandsOwnCall steerRowsAreUnwrapped
  pushIdentityCountsOnlyWhenReadBackWhole pushIntentsAreJournaledOrMissingForEveryInstall pushDiagnosticsNeverCarryTheBytesRead
  distributorLogsOnlyKnownActionsFromTheApp
  quietDeliveriesNeedANewPushCheckThatTookNoRun wakePreconditionPassesTheStoredRunsSendingRowOnly
  pushProofNeedsOnePushSettlementAfterTheDelivery recordMatchesTheAppsOwnIntentExactly revealScrollsFirstAndJudgesProgressByWhatIsShown
  anObservationFinishingAfterTheDeadlineDoesNotCount anEvidenceFailureInsideTheDeadlineWaitEscapes settingsRowValueIsAWholeSegment
  leaveNeedsEveryDeletedIdProvedThisRuns modelChoiceOutcomeNeedsItsEvidence storedImageRowIsReducedToItsStructure drawerPagesMergeOnTheirOverlap
  quietWaitNamesItsStepOnly aRunRecordAnsweredAfterTheLimitDoesNotCount attachmentRowIsItsReplysItem)
EVIDENCE=(2-airplane-offline 5-offline-waiting) # interruption screenshots, required with their scenarios
# Milestone 3. The push scenarios (PushE2eTest) get push provisioning: a host-minted install id each, a fake ntfy and its
# tunnel. Gate 1's start no model run.
PUSH_TESTS=(connectorLifecycle hostilePushes permissionAndTestPush)
PUSH_ALL=("${PUSH_TESTS[@]}" pushWakesKilledApp)
# The methods that start model runs selectable here, each with its proved upper bound of model starts: each sends exactly
# one message and no steer. A method without a proved bound is not listed (steerDuringRun: a refused steer can become a
# fresh run). Their selections reserve the bound in the shared ledger before instrumentation.
PUSH_MODEL=(PushE2eTest#pushWakesKilledApp SurvivalE2eTest#connectAndChat SurvivalE2eTest#replySurvivesProcessDeath)
declare -A MODEL_BOUND=([PushE2eTest#pushWakesKilledApp]=1 [SurvivalE2eTest#connectAndChat]=1 [SurvivalE2eTest#replySurvivesProcessDeath]=1
  [ImageE2eTest#imageSendConfirms]=1 [M4E2eTest#temporaryChatGoneAfterLeaving]=1 [M4E2eTest#modelChoiceReachesRun]=1
  [PictureE2eTest#agentPictureShows]=1)
# Milestone 4: every model method reserves here (Milestone 3's ledger, model-budget-m3, is closed and stays untouched).
LEDGER=$HOME/.local/state/apofis-e2e/model-budget-m4 # shared by every worktree, outside any checkout
LEDGER_LIMIT=10
# Milestone 5: --m5-model has its own ledger beside it (model-budget-m5, limit 1; ledger_for picks it for that mode alone).
M5_MODEL=(PictureE2eTest#agentPictureShows)
# Milestone 4. --m4 runs these with no live transport (0 model starts); --m4-model these, in the table's order.
M4_TESTS=(ShareE2eTest#shareTextAndImageOpensNewChat ShareE2eTest#pixelCapJustOverRefused M4E2eTest#temporaryToggleMarks)
M4_MODEL=(ImageE2eTest#imageSendConfirms M4E2eTest#temporaryChatGoneAfterLeaving M4E2eTest#modelChoiceReachesRun SurvivalE2eTest#replySurvivesProcessDeath)
# The keys of GET /api/model/options whose presence --m4 records (top level or on a provider row), never their values.
M4_KEYS=(providers model provider slug models capabilities usage limit warning)
LIVE_DB="${HERMES_HOME:-$HOME/.hermes}/state.db" # opened only by the per-install listing (push_listing), read-only
PUSH_SCRIPT=server/apofis-push/apofis_push.py
PUSHID_RE="apofis-push-$UUID_RE-[1-9][0-9]{0,5}"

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
  for t in "${SMOKE[@]}" "${SCENARIOS[@]}" "${PUSH_ALL[@]}"; do printf '%s.png\nfailed-%s.png\n' "$t" "$t"; done
  for t in "${EVIDENCE[@]}"; do printf '%s.png\n' "$t"; done
}
allowed() { allowlist | grep -qxF -- "$1"; }

# The session journal's line forms: "send <key> <scenario>" (written before each send in chat <key>), one
# "chat <scenario> <key> <ids>|none" per scenario that sent (written at its end: the chat's server ids, current first,
# or none when the app never had one), and "run <run id> <key>" (the run the app followed in chat <key>). Push
# scenarios add "pushintent <record id> <title>" (a create intent the app committed before its request; the title is
# "<record id> op-<marker> e2e-<nonce>") and "pushintent-missing <scenario>" (the intents could not be read).
journal_line_ok() {
  [[ $1 =~ ^send\ $SESSION_RE\ [A-Za-z]{1,40}$ || $1 =~ ^chat\ [A-Za-z]{1,40}\ $SESSION_RE\ (none|$SESSION_RE(,$SESSION_RE){0,7})$ ||
    $1 =~ ^run\ $RUN_RE\ $SESSION_RE$ || $1 =~ ^pushintent-missing\ [A-Za-z]{1,40}$ ]] && return 0
  [[ $1 =~ ^pushintent\ ($PUSHID_RE)\ ($PUSHID_RE)\ op-[0-9a-f]{16}\ e2e-[A-Za-z0-9]{1,20}$ ]] && [ "${BASH_REMATCH[1]}" = "${BASH_REMATCH[2]}" ]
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

# The am instrument filter of a selection. --full (all) never runs the push scenarios (they need push provisioning), the
# Milestone 4 classes (their model methods need a reservation, their share methods no live transport) nor the Milestone 5
# class (its one method needs the readiness gate and its own reservation).
instrument_filter() {
  local f
  case $1 in
    all) echo "-e package $PKG -e notClass $PKG.PushE2eTest,$PKG.ImageE2eTest,$PKG.M4E2eTest,$PKG.ShareE2eTest,$PKG.PictureE2eTest" ;;
    smoke) echo "-e class $PKG.SmokeE2eTest,$PKG.HarnessSelfTest" ;;
    push) f=$(printf "$PKG.PushE2eTest#%s," "${PUSH_TESTS[@]}"); echo "-e class ${f%,}" ;;
    push-model) f=$(printf "$PKG.%s," "${PUSH_MODEL[@]}"); echo "-e class ${f%,}" ;;
    m4) f=$(printf "$PKG.%s," "${M4_TESTS[@]}"); echo "-e class ${f%,}" ;;
    m4-model) f=$(printf "$PKG.%s," "${M4_MODEL[@]}"); echo "-e class ${f%,}" ;;
    m5-model) echo "-e class $PKG.PictureE2eTest#agentPictureShows" ;;
    *) echo "-e class $PKG.$1" ;;
  esac
}

# The push values are "-" when the selection has no push scenario.
push_args_ok() {
  [[ $1 == - && $2 == - && $3 == - ]] ||
    [[ $1 =~ ^18[0-9]{3}$ && $2 =~ ^up[A-Za-z0-9]{12}$ && $3 =~ ^[A-Za-z]{1,40}=$UUID_RE(,[A-Za-z]{1,40}=$UUID_RE){0,3}$ ]]
}

remote() {
  local tests=$1 tunnel_port=$2 run_id=$3 nonce=$4 push_port=$5 push_topic=$6 push_installs=$7 d
  no_core_dumps || rdie core
  [[ $tests =~ ^(all|smoke|push|push-model|m4|m4-model|m5-model|[A-Za-z0-9_#]+)$ && $tunnel_port =~ ^[0-9]+$ && $run_id =~ ^$RUNID_RE$ && $nonce =~ ^[0-9a-f]{8}$ ]] ||
    rdie args
  push_args_ok "$push_port" "$push_topic" "$push_installs" || rdie args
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
  cd "$root"
  exec nix develop .#emulator -c env HOME="$state/home" XDG_CONFIG_HOME="$state/xdg/config" XDG_CACHE_HOME="$state/xdg/cache" \
    XDG_DATA_HOME="$state/xdg/data" XDG_STATE_HOME="$state/xdg/state" XDG_RUNTIME_DIR="$state/xdg/runtime" \
    "$root/tools/emulator/run-e2e.sh" --in-shell "$tests" "$tunnel_port" "$out" "$nonce" "$push_port" "$push_topic" "$push_installs"
}

# Writes a heartbeat to the build host every 5 s; when the connection is gone the write fails and the run is stopped.
heartbeat() {
  local main=$1
  trap '' PIPE
  while sleep 5; do printf '@@HB@@\n' 2>/dev/null || { kill -TERM "$main" 2>/dev/null; exit 0; }; done
}

in_shell() {
  local tests=$1 tunnel_port=$2 nonce=$4 push_port=$5 push_topic=$6 push_installs=$7 p filter start push_e=''

  out=$3
  state=${out%/runs/*}
  root=${state%/.state}
  rid=${out##*/}
  no_core_dumps || rdie core
  [[ $rid =~ ^$RUNID_RE$ ]] || rdie args
  push_args_ok "$push_port" "$push_topic" "$push_installs" || rdie args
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
  filter=$(instrument_filter "$tests")

  rmsg build
  bg bounded "$BUILD_TIMEOUT" ./gradlew --no-daemon --no-configuration-cache --console=plain \
    -Pkotlin.compiler.execution.strategy=in-process :app:assembleDebug :e2e:assembleDebug >"$out/gradle.log" 2>&1 ||
    rdie build-failed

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
  # hide_error_dialogs: another app's "not responding" dialog (the launcher, just after boot) would cover the app for the
  # whole run; hidden, the system restarts that app instead. App crashes still reach the crash log the tests read.
  [ "$(adb shell 'setprop log.tag.adbd S; settings put global hide_error_dialogs 1; settings put global window_animation_scale 0; settings put global transition_animation_scale 0;
    settings put global animator_duration_scale 0; settings put system screen_off_timeout 1800000;
    input keyevent 82; mkdir -p '"$DEVICE_OUT"' && : > '"$DEVICE_OUT/sessions.txt"' && [ -f '"$DEVICE_OUT/sessions.txt"' ] && echo ready' |
    tr -d '\r')" = ready ] || rdie device-failed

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
  if [ "$push_port" != - ]; then
    # The fake ntfy on the build host, through its own tunnel: the app's endpoint and the tests' poll use the loopback.
    adb reverse "tcp:$push_port" "tcp:$push_port" >/dev/null 2>&1 || rdie reverse-failed
    push_e="-e apofisPushInstalls $push_installs -e apofisPushTopic $push_topic -e apofisPushPort $push_port"
  fi
  ADB_TIMEOUT=180 adb install -r -t app/build/outputs/apk/debug/app-debug.apk >"$out/install.log" 2>&1 || rdie install-failed
  ADB_TIMEOUT=180 adb install -r -t e2e/build/outputs/apk/debug/e2e-debug.apk >>"$out/install.log" 2>&1 || rdie install-failed

  rmsg instrument
  key_sent=1 # from here on the app may have created sessions: the journal must come back
  ask KEY
  # The key is read only inside this pipeline's first element, a subshell that hands it to adb's stdin and exits; the
  # device's shell reads it into a variable and passes it to am instrument. It is never on a host command line, in
  # an environment, in a file, or in this shell's own variables.
  { IFS= read -r -t 120 -u "$proto" k && [ -n "$k" ] && printf '%s\n' "$k"; } |
    bounded "$TEST_TIMEOUT" "$ADB_BIN" shell "IFS= read -r k && [ -n \"\$k\" ] && exec am instrument -w -r -e apofisKey \"\$k\" \
-e apofisUrl $hermes_url -e apofisDirectUrl $direct_url -e apofisNonce $nonce $push_e $filter $RUNNER || echo 'no key: instrumentation not started'" \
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
    if ADB_TIMEOUT=60 adb logcat -d -v threadtime ApofisE2e:V ApofisWake:I ApofisShare:I TestRunner:V AndroidRuntime:E ActivityManager:E '*:S' >"$out/logcat.txt" 2>/dev/null &&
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
    for t in "${SMOKE[@]}" "${SCENARIOS[@]}" "${PUSH_ALL[@]}" "${EVIDENCE[@]}" "${SMOKE[@]/#/failed-}" "${SCENARIOS[@]/#/failed-}" \
      "${PUSH_ALL[@]/#/failed-}"; do
      copy "$out/device/$t.png" "$t.png" || return 1
    done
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
push=() models=() owned=() model_capable='' keep_push='' push_port='' push_topic='' push_installs='' push_dir='' fake_pid=''
declare -A install_of=()

# Every SSH call: output captured by the caller (never printed), stderr discarded by the caller.
rsh() { bounded "${RSH_TIMEOUT:-60}" ssh -o BatchMode=yes "$HOST" "$@"; }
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
  [ "${#APOFIS_E2E_CANARY}" -lt 16 ] || p+=("$APOFIS_E2E_CANARY")
  printf '%s\n' "${#p[@]}" "${p[@]}"
}

# hermes <method> <path> <body-file>: calls the Hermes API on the build host; prints the HTTP status. In --m5-model it
# uses none of the user's curl configuration (-q, which must come first) and no proxy: either could send the key off this
# host. Every other selection's call is unchanged.
hermes() {
  local own=()
  [ "$mode" != m5-model ] || own=(-q --noproxy '*')
  bounded 30 curl "${own[@]}" -s -m 20 -o "$3" -w '%{http_code}' -X "$1" -H @<(printf 'Authorization: Bearer %s\n' "$key") \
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
# --m5-model alone keeps: its journal must be exactly its one scenario's complete entry, nothing is deleted, and every
# verified id of that chat is logged as kept for the owner's phone check.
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
    passed=$(sed -nE 's/^(SurvivalE2eTest\.([A-Za-z]*)|PushE2eTest\.(pushWakesKilledApp)|ImageE2eTest\.(imageSendConfirms)|M4E2eTest\.(temporaryChatGoneAfterLeaving|modelChoiceReachesRun)|PictureE2eTest\.(agentPictureShows)) PASS$/\2\3\4\5\6/p' "$rf") ||
      { passed=''; bad=1; }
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
  # --m4's methods run with no live transport: any journal line means one of their requests may have reached the server.
  if [ "$mode" = m4 ] && [ "${#journal[@]}" != 0 ]; then log "FAILED: --m4 runs with no live transport, yet its journal names a server session"; ok=1; fi
  # --m5-model keeps its one chat (below): its journal must be exactly that scenario's complete entry, an empty one
  # included. After the key was handed over, a failed method does not prove that it failed before it sent.
  if [ "$mode" = m5-model ] &&
    { [ "${#journal[@]}" != 2 ] || [ "${#entries[@]}" != 1 ] || [ "${entries[0]%% *}" != agentPictureShows ]; }; then bad=1; fi
  if [ -n "$bad" ]; then
    log "FAILED: the session journal is missing a line, or a line is incomplete or unmatched; sessions this run created may remain on the server (only complete entries are checked and deleted)"
    ok=1
  elif [ "${#journal[@]}" = 0 ]; then
    log "sessions: the journal is complete and empty (nothing was sent)"
  fi
  # --m5-model verifies, keeps and deletes only on that one complete entry: after any other journal nothing is touched.
  if [ "$mode" = m5-model ]; then [ -z "$bad" ] || return 1; fi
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
  if [ "$mode" = m5-model ]; then
    # The run's one chat stays for the owner's phone check: every verified id of it is named, nothing is deleted. With
    # no verified id (all gone, or none answered with this run's identity) the run fails: no chat is kept.
    if [ "${#verified[@]}" = 0 ]; then
      log "FAILED: sessions: no verified chat is kept for the phone check (every id of the chat was gone or not this run's); nothing deleted"
      ok=1
    fi
    for id in "${verified[@]}"; do log "sessions: $id kept for the phone check"; done
    rm -f "$body"
    return "$ok"
  fi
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

# ---------------------------------------------------------------- Milestone 3: selections, ledger, push records

# A test class of the e2e module, or one of its test methods: "<Class>" or "<Class>#<method>", by its source file.
known_test() {
  local src c=${1%%#*} m=${1#*#} f
  src=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/e2e/src/main/kotlin/xyz/rycerz/apofis/e2e || return 1
  [[ $1 =~ ^[A-Z][A-Za-z0-9]*(#[a-z][A-Za-z0-9]*)?$ ]] && f=$src/$c.kt && [ -f "$f" ] && grep -q '^ *@Test' "$f" || return 1
  [[ $1 != *'#'* ]] || grep -A1 '^ *@Test' "$f" | grep -qE "^ *fun $m\("
}

# The selection matrix. Sets tests (what the emulator host runs: a suite name, or a class or method shown to exist),
# push (the PushE2eTest methods: they get push provisioning), models (the model-starting methods, whose bounds the
# ledger reserves) and model_capable (anything that can start a model run, ledgered or not, prints the hook warning).
# --smoke, --full, --scenario and --test of the other tests keep their behaviour; --full never selects a push test; a
# suite name is never a --test argument. Fails for anything else, before any side effect. --m5-model is the only way
# into the picture method.
select_tests() {
  local m=$1 a=${2:-} t
  push=() models=() model_capable=1 tests=
  case $m in
    smoke) tests=smoke model_capable='' ;;
    full) tests=all ;;
    scenario)
      for t in "${SCENARIOS[@]}"; do [ "$a" != "$t" ] || tests=SurvivalE2eTest#$a; done # literal equality only
      [ -n "$tests" ] || return 1 ;;
    push) tests=push push=("${PUSH_TESTS[@]}") model_capable='' ;;
    push-model) tests=push-model push=(pushWakesKilledApp) models=("${PUSH_MODEL[@]}") ;;
    m4) tests=m4 model_capable='' ;;
    m4-model) tests=m4-model models=("${M4_MODEL[@]}") ;;
    m5-model) tests=m5-model models=("${M5_MODEL[@]}") ;; # Milestone 5: its readiness gate runs before the reservation
    test)
      known_test "$a" || return 1
      tests=$a
      case $a in
        PushE2eTest#*) push=("${a#PushE2eTest#}") ;;
        PushE2eTest | ImageE2eTest | M4E2eTest) return 1 ;; # the class would run a model method without its reservation
        PictureE2eTest | PictureE2eTest#*) return 1 ;; # entered through --m5-model only: its readiness gate runs first
      esac
      [ -z "${MODEL_BOUND[$a]+x}" ] || models=("$a")
      case $a in SmokeE2eTest | SmokeE2eTest#* | HarnessSelfTest | HarnessSelfTest#* | PushE2eTest#connectorLifecycle | \
        PushE2eTest#hostilePushes | PushE2eTest#permissionAndTestPush | ShareE2eTest | ShareE2eTest#* | M4E2eTest#temporaryToggleMarks | \
        M4E2eTest#modelPickIsReachable) model_capable='' ;; esac ;;
    *) return 1 ;;
  esac
  [[ $tests =~ ^[A-Za-z0-9_#-]+$ ]] # the strict token check, before any remote command is built from it
}

# <n> random letters and digits.
rand_alnum() {
  local c=ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789 s='' b
  for b in $(od -An -N"$1" -tu1 /dev/urandom); do s+=${c:b%62:1}; done
  [ "${#s}" = "$1" ] && printf '%s' "$s"
}

# The model-start ledger, one per milestone (path and limit are arguments; Milestone 4 has its own). Lines:
# "reserve <run id> <method> <bound>" before a run's instrumentation, and "observed <run id> <method> 0" only to release
# a reservation of an invocation that never handed the key to the device. A reservation counts its bound until
# released.
# ledger_check <ledger> [<run id> <method>...]: the one parser of the ledger. Every line must be exactly one of the two
# forms (single spaces, a line break at the end of the file), no run and method reserved twice, no observation without
# its reservation or twice; with a proposal, none of its run and methods may repeat or already be reserved. Prints the
# starts the ledger counts; fails on anything else.
ledger_check() {
  local f=$1
  shift
  if [ -e "$f" ] || [ -L "$f" ]; then
    [ -f "$f" ] && [ -r "$f" ] || return 1
    [ ! -s "$f" ] || [ "$(tail -c1 "$f" | od -An -tx1 | tr -d ' ')" = 0a ] || return 1 # a torn last line
  else
    f=/dev/null
  fi
  awk -v line="^(reserve|observed) ${RUNID_RE} [A-Za-z0-9]+#[A-Za-z0-9]+ [0-9]{1,3}\$" -v proposal="$*" '
    $0 !~ line { bad = 1; exit }
    $1 == "reserve" { k = $2 " " $3; if (k in r) { bad = 1; exit } r[k] = $4; next }
    { k = $2 " " $3; if (!(k in r) || (k in o)) { bad = 1; exit } o[k] = $4 }
    END {
      if (bad) exit 1
      n = split(proposal, p, " ")
      for (i = 2; i <= n; i++) { k = p[1] " " p[i]; if ((k in r) || (k in seen)) exit 1; seen[k] = 1 }
      for (k in r) t += (k in o) ? o[k] : r[k]
      print t + 0
    }' "$f"
}

ledger_total() { ledger_check "$1"; }

# True when the ledger reads and already holds a reservation (released or not) of any --m4-model method: the whole mode
# is never reserved again, retries go method by method (--test).
m4_mode_reserved() {
  local m
  ledger_check "$LEDGER" >/dev/null && [ -f "$LEDGER" ] || return 1 # no ledger yet: nothing reserved
  for m in "${M4_MODEL[@]}"; do grep -qE "^reserve $RUNID_RE $m [0-9]+$" "$LEDGER" && return 0; done
  return 1
}

# ledger_reserve <ledger> <limit> <run id> <method>=<bound>...: under flock, appends one reservation per method only when
# the ledger reads and its count plus these bounds stays within <limit>; fails (appending nothing) otherwise.
ledger_reserve() {
  local f=$1 limit=$2 run=$3 p add=0
  shift 3
  for p; do [[ $p =~ ^[A-Za-z0-9]+#[A-Za-z0-9]+=[0-9]{1,3}$ ]] || return 1; add=$((add + ${p#*=})); done
  mkdir -p -- "${f%/*}" || return 1
  (
    flock -w 30 9 || exit 1
    t=$(ledger_check "$f" "$run" "${@%=*}") && [ $((t + add)) -le "$limit" ] || exit 1
    for p; do printf 'reserve %s %s %s\n' "$run" "${p%=*}" "${p#*=}"; done >>"$f"
  ) 9>>"$f.lock"
}

# ledger_release <ledger> <run id> <method>: under flock, releases that reservation ("observed ... 0"); only while it
# is reserved and not yet released, by the same parser.
ledger_release() {
  local f=$1
  (
    flock -w 30 9 || exit 1
    ledger_check "$f" >/dev/null && ! ledger_check "$f" "$2" "$3" >/dev/null || exit 1 # valid, and that one is reserved
    ! grep -qxF "observed $2 $3 0" "$f" || exit 1
    printf 'observed %s %s 0\n' "$2" "$3" >>"$f"
  ) 9>>"$f.lock"
}

# The hook-installation warning of every model-capable run: whether the real hook may be installed (count only).
hook_warning() {
  local f n out=''
  for f in ~/.hermes/config.yaml ~/.hermes/shell-hooks-allowlist.json; do
    n=unknown
    if [ ! -e "$f" ]; then n=0; elif n=$(grep -c -F apofis_push.py -- "$f" 2>/dev/null) || [ "$?" = 1 ]; then :; else n=unknown; fi
    [[ $n =~ ^[0-9]+$ ]] || n=unknown
    out+=" ${f##*/}=$n"
  done
  log "WARNING: hook installation check (counts of apofis_push.py):$out. With the hook installed, each model run here can send one contentless wake naming a test chat to the owner's ntfy endpoint."
}

# push_listing <install>: the ids of every server record under that install, from the live database, read-only, with a
# run-private HERMES_HOME (the one other thing allowed to open it is the named Step 0 check). Fails when the listing
# failed, was incomplete or did not parse: never an empty answer then.
push_listing() {
  local out rc=0 l rows
  out=$(bounded 30 env -i PATH="$PATH" HERMES_HOME="$push_dir/check-home" python3 -I "$PUSH_SCRIPT" check \
    --state-db "$LIVE_DB" --only-install "$1" --ids --log - 2>/dev/null) || rc=$?
  [ "$rc" = 0 ] && [ "$(sed -n 3,4p <<<"$out")" = "$(printf 'origins none\ndb opened read-only')" ] || return 1
  rows=$(sed -n '5,$p' <<<"$out") || return 1
  while IFS= read -r l; do
    [ -n "$l" ] || continue
    [[ ${l%%$'\t'*} =~ ^apofis-push-$1-[[:graph:]]*$ ]] || return 1
    printf '%s\n' "${l%%$'\t'*}"
  done <<<"$rows"
}

# Host-minted push identities: one install per push scenario (so no scenario's ids depend on another's), the topic,
# and the run-private directory. Every install's namespace on the server must be empty, or the run stops here.
provision_push() {
  local m r
  push_dir=$tmp/push
  mkdir -m 700 "$push_dir" "$push_dir/fake" "$push_dir/check-home" || die "could not create $push_dir"
  push_installs=''
  for m in "${push[@]}"; do
    install_of[$m]=$(cat /proc/sys/kernel/random/uuid) && [[ ${install_of[$m]} =~ ^$UUID_RE$ ]] || die "could not mint an install id"
    push_installs+="${push_installs:+,}$m=${install_of[$m]}"
    r=$(push_listing "${install_of[$m]}") || die "push: the listing of $m's new install failed; nothing started"
    [ -z "$r" ] || die "push: $m's new install already has records on the server; nothing started"
  done
  push_topic=up$(rand_alnum 12) && [[ $push_topic =~ ^up[A-Za-z0-9]{12}$ ]] || die "could not mint the push topic"
  log "push: ${#push[@]} install(s) minted, each with an empty namespace on the server"
}

# Starts the fake ntfy on this host (run-private directory, minimal environment, its own session so a terminal signal
# does not reach it before the cleanup) and waits for it to listen.
start_fake() {
  local wake='' i owner
  [[ " ${push[*]} " == *" pushWakesKilledApp "* ]] && wake=${install_of[pushWakesKilledApp]}
  # Started directly by this shell (setsid does not fork here: a background job of a non-interactive shell leads no
  # group), which names itself as the owner: the fake starts only as this shell's child, and stops when reparented.
  # The pid is read here: the arguments of a background command are expanded after the fork, in the child.
  owner=$BASHPID
  setsid env -i PATH="$PATH" python3 -I tools/emulator/fake_ntfy.py --run-dir "$push_dir/fake" --port "$push_port" \
    --topic "$push_topic" --script "$PUSH_SCRIPT" ${wake:+--wake-install "$wake"} --owner-pid "$owner" \
    </dev/null >"$push_dir/fake.log" 2>&1 7>&- &
  fake_pid=$!
  for i in $(seq 40); do
    [ "$(head -n1 "$push_dir/fake.log" 2>/dev/null)" = READY ] && return 0
    alive "$fake_pid" || return 1
    sleep 0.25
  done
  return 1
}

# Stops the fake (it accounts for any hook child) and checks that it said so and that its port is closed here.
stop_fake() {
  local rc=0 o
  [ -n "$fake_pid" ] || return 0
  kill -TERM "$fake_pid" 2>/dev/null
  wait_gone 40 alive "$fake_pid" || { kill -KILL "$fake_pid" 2>/dev/null; rc=1; }
  wait "$fake_pid" 2>/dev/null || rc=1
  alive "$fake_pid" || fake_pid=''
  grep -qxE 'stopped: child (released|killed)' "$push_dir/fake.log" 2>/dev/null || rc=1
  o=$(ss -Hltn "sport = :$push_port") && [ -z "$o" ] || rc=1
  if [ "$rc" = 0 ]; then log "fake ntfy stopped, every hook child accounted for, its port $push_port closed"
  else
    keep_push=1 # the evidence stays: the fake's log, its run directory and any child's files
    log "FAILED: the fake ntfy did not stop cleanly (a hook child unaccounted for, or its port $push_port still open); kept for inspection: $push_dir"
  fi
  return "$rc"
}

# Push records, rule C3. A record is deleted only when a journaled create intent of this run names it, its id is of
# that intent's install (this run's), its title ends with this run's nonce, and the server's row is api_server with
# exactly that title; then it must be gone. A missing intent never licenses a delete; an install whose intents could
# not be read is not cleaned at all. Then every install is listed again: any record left fails the run, unremoved.
check_push() {
  local ok=0 l id title inst m code gone body refused=' ' left
  # Nothing minted: nothing of this run can exist on the server, and no path is touched.
  [ "${#push[@]}" -gt 0 ] && [ "${#install_of[@]}" -gt 0 ] || return 0
  # Every file of this check lives in the run's own private directory, created by this run.
  if [ -z "$push_dir" ] || [ ! -d "$push_dir" ] || [ -L "$push_dir" ] || [ ! -O "$push_dir" ] ||
    ! body=$(mktemp "$push_dir/body.XXXXXX"); then
    log "FAILED: push: no private directory to work in; push records may remain under the installs ${install_of[*]}"
    return 1
  fi
  if [ -n "$key_sent_local" ] && [ "$sessions_state" != ok ]; then
    log "FAILED: push: the journal is missing or unreadable, so no create intent is known; no push record is deleted"
    ok=1
  fi
  [ "$sessions_state" = ok ] || journal=()
  for l in "${journal[@]}"; do
    [[ $l == pushintent-missing\ * ]] || continue
    m=${l#pushintent-missing }
    log "FAILED: push: the create intents of $m could not be read; its install is not cleaned"
    refused+="${install_of[$m]:-?} "
    ok=1
  done
  for l in "${journal[@]}"; do
    [[ $l == pushintent\ * ]] || continue
    read -r _ id title <<<"$l"
    inst=${id#apofis-push-} inst=${inst%-*}
    if ! printf '%s\n' "${install_of[@]}" | grep -qxF -- "$inst" || ! [[ $id =~ ^apofis-push-$inst-[1-9][0-9]{0,5}$ ]] ||
      [[ $title != *" e2e-$nonce" ]]; then
      log "FAILED: push: a journaled intent is not of this run's installs or nonce; no request for it"
      ok=1
      continue
    fi
    if [[ $refused == *" $inst "* ]]; then continue; fi
    code=$(hermes GET "api/sessions/$id" "$body") || code=error
    if [ "$code" = 404 ]; then log "push: $id not on the server (never created)"; continue; fi
    if [ "$code" != 200 ] || ! jq -e --arg id "$id" --arg t "$title" \
      '.session | .id == $id and .source == "api_server" and .title == $t' "$body" >/dev/null 2>&1; then
      log "FAILED: push: $id answered $code without its journaled title and source; left alone"
      ok=1
      continue
    fi
    code=$(hermes DELETE "api/sessions/$id" "$body") || code=error
    if [ "$code" = 200 ] && jq -e --arg id "$id" '.id == $id and .deleted == true' "$body" >/dev/null 2>&1 &&
      gone=$(hermes GET "api/sessions/$id" "$body") && [ "$gone" = 404 ]; then # the transfer's own exit counts too
      log "push: $id (title with nonce $nonce) deleted and verified gone"
    else
      log "FAILED: push: deleting $id answered $code; it may remain"
      ok=1
    fi
  done
  rm -f -- "$body" # the file mktemp made above, nothing else
  for m in "${push[@]}"; do
    [ -n "${install_of[$m]:-}" ] || continue # never minted (the run stopped before): nothing of it can exist
    if ! left=$(push_listing "${install_of[$m]}"); then
      log "FAILED: push records may remain: the listing of $m's install failed"
      ok=1
    elif [ -n "$left" ]; then
      log "FAILED: push records may remain (not deleted): $(paste -sd' ' <<<"$left")"
      ok=1
    else
      log "push: no record left under $m's install"
    fi
  done
  return "$ok"
}

# After the run: a reservation belongs to the invocation that made it (owned, filled only after a successful
# reservation) and only it may change one. Released only when the key was never handed to the device; once it was,
# the reservation stays at its bound whatever was observed.
observe_starts() {
  local m
  for m in "${owned[@]}"; do
    if [ -n "$key_sent_local" ]; then log "ledger: $m stays at its reserved ${MODEL_BOUND[$m]} (the key was handed to the device)"
    elif quiet_m5 ledger_release "$LEDGER" "$run_id" "$m"; then log "ledger: $m released (the key never left this host)"
    else log "FAILED: ledger: could not release the reservation of $m"; return 1; fi
  done
  [ "${#owned[@]}" = 0 ] || log "ledger: $(quiet_m5 ledger_total "$LEDGER" || echo unknown) of $LEDGER_LIMIT model starts counted for $(ledger_milestone "$mode")"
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
# Fails when the incoming directory could not be removed (drop_incoming names it), and in --m5-model also when the run's
# temp directory stays although nothing of it is kept on purpose (a fixed line). The directory's name is never printed.
end_local() {
  local r=0
  drop_incoming || r=1
  if [ -n "$wd_pid" ]; then
    kill -KILL "$wd_pid" 2>/dev/null # one signal that cannot be caught or lost; the watchdog has no child
    wait "$wd_pid" 2>/dev/null
    wd_pid=''
  fi
  # The push directory (the fake's run directory, its log, the run-private homes) goes once the fake is gone.
  if [ -n "$push_dir" ] && [ -z "$fake_pid" ] && [ -z "$keep_push" ]; then remove_tree "$push_dir" || { log "FAILED: could not remove $push_dir"; r=1; }; push_dir=''; fi
  if [ -n "$tmp" ]; then
    # The gate's body file and header dump are among them (still here when the gate could not remove them). Nothing of
    # this removal prints: a helper's diagnostic names the path.
    rm -f "$tmp/in" "$tmp/out" "$tmp/wd" "$tmp/before.txt" "$tmp/after.txt" "$tmp/files" "$tmp/m4-read.json" "$tmp/ping" \
      "$tmp/ping.headers" 2>/dev/null
    if ! rmdir "$tmp" 2>/dev/null && [ "$mode" = m5-model ] && [ -z "$keep_push" ]; then
      # Kept push evidence keeps the directory too: that was said when the fake stopped.
      log "FAILED: could not remove the run's temp directory (its name is not printed): a file of this run is still in it; remove the directory by hand"
      r=1
    fi
    tmp=''
  fi
  return "$r"
}

cleanup_overrun() {
  log "FAILED: the cleanup did not finish within ${TRAP_LIMIT}s and stopped there; sessions or emulator host checks may be incomplete"
  [ "${#install_of[@]}" = 0 ] || log "FAILED: push records may remain under the installs ${install_of[*]}"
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
  stop_fake || bad=1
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
  [ -z "$key" ] || check_push || bad=1
  observe_starts || bad=1
  [ -z "$model_capable" ] || hook_warning
  if [ -n "$locked" ]; then
    if listing >"$tmp/after.txt"; then
      new=$(comm -13 <(sort "$tmp/before.txt") <(sort "$tmp/after.txt") | grep -c .)
      if [ "$new" != 0 ]; then log "FAILED: $new new entries in ~, ~/.android, ~/.config, ~/.cache, ~/.local or the user's /tmp entries on $HOST"; bad=1
      else log "verified on $HOST: no new entries in ~, ~/.android, ~/.config, ~/.cache, ~/.local or the user's /tmp entries"; fi
    else
      log "FAILED: could not list the emulator host's home after the run"; bad=1
    fi
  fi
  for r in "$tunnel_pid" "$remote_pid" "$fake_pid"; do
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
  bounded "$REMOTE_TIMEOUT" ssh -o BatchMode=yes -o ServerAliveInterval=15 \
    -o ServerAliveCountMax=4 "$HOST" "cd ~/$REMOTE_DIR && exec tools/emulator/run-e2e.sh --remote $tests $tunnel_port $run_id $nonce ${push_port:--} ${push_topic:--} ${push_installs:--}" \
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
        '@@KEY@@') if [ -z "$interrupted" ]; then key_sent_local=1; printf '%s\n' "$key" >&"$rin" || true; else printf '\n' >&"$rin" || true; fi ;;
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
  bounded 600 rsync --times --chmod=Fu+rw --temp-dir="$(cd "$incoming" && pwd)" --files-from="$tmp/files" "$src" "$incoming/" >/dev/null 2>&1 || fail="copy"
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
  local dir=$1 res expected=() t c bad=0 m n
  [ -f "$dir/instrument.txt" ] || { log "  missing instrument.txt"; return 1; }
  res=$(results "$dir/instrument.txt")
  case $mode in
    smoke) for t in "${SMOKE[@]}"; do expected+=("SmokeE2eTest#$t"); done ;;
    full) for t in "${SMOKE[@]}"; do expected+=("SmokeE2eTest#$t"); done
          for t in "${SCENARIOS[@]}"; do expected+=("SurvivalE2eTest#$t"); done ;;
    scenario) expected=("SurvivalE2eTest#$arg") ;;
    test) [[ $arg != *'#'* ]] || expected=("$arg") ;;
    push) for t in "${PUSH_TESTS[@]}"; do expected+=("PushE2eTest#$t"); done ;;
    push-model) expected=("${PUSH_MODEL[@]}") ;;
    m4) expected=("${M4_TESTS[@]}") ;;
    m4-model) expected=("${M4_MODEL[@]}") ;;
    m5-model) expected=("${M5_MODEL[@]}") ;;
  esac
  if [[ $mode == smoke || $mode == full ]]; then for t in "${SELFTESTS[@]}"; do expected+=("HarnessSelfTest#$t"); done; fi
  log "results:"
  while read -r t c; do
    [ "$t" = INSTRUMENTATION_CODE ] && continue
    case $c in 0) log "  pass  $t" ;; -3) log "  SKIP  $t"; bad=1 ;; *) log "  FAIL  $t (code $c)"; bad=1 ;; esac
  done <<<"$res"
  # --m5-model runs exactly its one method: the instrumentation reports exactly one test row, and it is that method's
  # pass. Any other test fails the run, passed or not, and so does the one method reported twice.
  if [ "$mode" = m5-model ]; then
    n=$(grep -v '^INSTRUMENTATION_CODE ' <<<"$res" | grep -c .) || n=0
    [ "$n" = 1 ] || { log "  FAIL  $n test rows where --m5-model runs exactly one"; bad=1; }
    while read -r t _; do
      [ "$t" = INSTRUMENTATION_CODE ] || [ "$t" = "${expected[0]}" ] || { log "  FAIL  $t: not the one method --m5-model selects"; bad=1; }
    done <<<"$res"
  fi
  grep -qx 'INSTRUMENTATION_CODE -1' <<<"$res" || { log "  the instrumentation did not complete (no INSTRUMENTATION_CODE: -1)"; bad=1; }
  grep -qv INSTRUMENTATION_CODE <<<"$res" || { log "  no test ran"; bad=1; }
  for t in "${expected[@]}"; do
    m=${t#*#}
    grep -qx "$t 0" <<<"$res" || { log "  MISSING or not passed: $t"; bad=1; }
    [[ $t == SmokeE2eTest#* || $t == SurvivalE2eTest#* || $t == PushE2eTest#* ]] || continue # only these save evidence
    [ -s "$dir/$m.png" ] || { log "  missing screenshot $m.png"; bad=1; }
    grep -qx "${t/\#/.} PASS" "$dir/results.txt" 2>/dev/null || { log "  missing PASS in results.txt for $t"; bad=1; }
    case $m in
      replySurvivesAirplaneMode) [ -s "$dir/2-airplane-offline.png" ] || { log "  missing interruption evidence 2-airplane-offline.png"; bad=1; } ;;
      offlineMessageSendsItself) [ -s "$dir/5-offline-waiting.png" ] || { log "  missing interruption evidence 5-offline-waiting.png"; bad=1; } ;;
    esac
  done
  [ -s "$dir/logcat.txt" ] || { log "  missing logcat.txt (logcat retrieval failed)"; bad=1; }
  # The device hides error dialogs (hide_error_dialogs): an error of the app is judged from the system's own lines.
  if [ -s "$dir/logcat.txt" ]; then
    m=0
    app_error_logged "$dir/logcat.txt" || m=$?
    case $m in
      0) log "  FAILED: the system logged a crash or a not-responding of the app or its test process"; bad=1 ;;
      1) ;;
      *) log "  FAILED: the log could not be scanned for errors of the app"; bad=1 ;;
    esac
  fi
  if [ "$mode" = m4 ]; then
    if share_log_ok "$dir/logcat.txt"; then log "  share log: exactly one ApofisShare image TOO_LARGE line"
    else log "  FAILED: share log: not exactly one ApofisShare image line naming TOO_LARGE"; bad=1; fi
  fi
  if [ "$bad" != 0 ]; then
    # From the verified copy (checksums matched, key absent): the test failures' stack traces.
    grep -A12 '^INSTRUMENTATION_STATUS: stack=' "$dir/instrument.txt" | head -60 >&2
    return 1
  fi
}

# The app's processes, by the names the system logs: the app, the e2e test process, and any named process of either.
APP_PROCS='xyz\.rycerz\.apofis(\.e2e)?(:[A-Za-z0-9_.]+)?'

# app_error_logged <logcat>: 0 when the system logged a fatal exception ("Process: <name>, PID: <n>" of AndroidRuntime)
# or a not-responding ("ANR in <name>" of ActivityManager) of one of the app's processes, 1 when it logged none, else
# the log could not be read. Another app's (the launcher's) does not count; a force-stop or a kill logs neither. One
# grep on the file, no pipe: its own status is the verdict (a pipe under pipefail turned an early match into "none").
# adb's lines may end in a carriage return. Prints nothing.
app_error_logged() {
  grep -qE " E AndroidRuntime: Process: $APP_PROCS, PID: [0-9]+"$'\r'"?\$| E ActivityManager: ANR in $APP_PROCS( |"$'\r'"?\$)" -- "$1"
}

# share_log_ok <logcat>: exactly one ApofisShare image line (one per refused image), and it names TOO_LARGE: the one
# refusal --m4 expects, the 8001 x 8000 share's pixel cap. Prints nothing.
share_log_ok() {
  local l
  l=$(grep -E " I ApofisShare: image [A-Z_]+"$'\r'"?\$" -- "$1") || return 1 # one grep on the file, no pipe
  l=${l%$'\r'}
  [ "$(grep -c . <<<"$l")" = 1 ] && [[ $l == *' image TOO_LARGE' ]]
}

# --m4's two authenticated reads, each reduced at once to fixed booleans: whether an enabled toolset offers
# image_generate, and which keys of M4_KEYS GET /api/model/options holds. Logs only <key>=true|false|unknown (unknown on
# a non-200 answer or a body that does not parse); never a body, a value or the status. The body file is removed here.
m4_server_reads() {
  local f=$tmp/m4-read.json v='' code k line='' allow
  code=$(hermes GET v1/toolsets "$f") || code=error
  [ "$code" != 200 ] || v=$(jq '[.data[] | select(.enabled == true and ((.tools // []) | index("image_generate")))] | length > 0' "$f" 2>/dev/null) || v=''
  rm -f "$f"
  [[ $v =~ ^(true|false)$ ]] || v=unknown
  log "server read v1/toolsets: image_gen_enabled=$v"
  allow=$(printf '"%s",' "${M4_KEYS[@]}")
  v=''
  code=$(hermes GET api/model/options "$f") || code=error
  # shellcheck disable=SC2016 # jq code
  [ "$code" != 200 ] || v=$(jq -r --argjson allow "[${allow%,}]" '(keys + [.providers[]? | keys[]]) | unique as $s
    | $allow | map(. as $k | "\($k)=\($s | index($k) != null)") | join(" ")' "$f" 2>/dev/null) || v=''
  rm -f "$f"
  for k in "${M4_KEYS[@]}"; do line+=" $k=(true|false)"; done
  [[ " $v" =~ ^${line}$ ]] || { v=''; for k in "${M4_KEYS[@]}"; do v+=" $k=unknown"; done; v=${v# }; }
  log "server read api/model/options: $v"
}

# ---------------------------------------------------------------- Milestone 5: the ledger of --m5-model, its readiness gate

# ledger_for <mode>: the ledger of a selection. m5-model alone has its own (model-budget-m5 beside the current ledger
# file, limit 1); every other mode leaves LEDGER and LEDGER_LIMIT as they are, also the ones a test injected.
ledger_for() {
  [ "$1" = m5-model ] || return 0
  LEDGER=${LEDGER%/*}/model-budget-m5
  LEDGER_LIMIT=1
}

# ledger_milestone <mode>: the milestone the selected ledger counts for (the summary line of the cleanup).
ledger_milestone() { [ "$1" = m5-model ] && echo "Milestone 5" || echo "Milestone 4"; }

# The READY rules of the add-on's ping, the app's own (HermesApi.pingOf), read by python3 -I from the body the shell
# has counted. First the text: strict UTF-8, and by the scanner of the app (HermesApi.isJson) exactly one RFC 8259
# JSON value at most 400 containers deep (the outer one counted). A byte order mark is not JSON and an invalid sequence
# is not UTF-8; NaN, Infinity and -Infinity are no JSON numbers, also in a member the rules below ignore; and nesting
# past the bound is refused also inside a duplicate member that a later one overwrites. (The decoder of Python alone
# would accept all of that.) Then the tree, where a duplicate member keeps its last value, as in the app: a JSON
# object; name the string "apofis-media"; protocol the integer 1; ready the literal true; max_bytes an integer above
# 0; types an array of strings that holds "png". type(x) is int refuses a boolean (true), a float (1.0, 1e0) and a
# string ("1"); an integer too large for 64 bits is still an integer. Prints the class and nothing else.
# Before the body, the answer's headers (argument 1; the body is argument 2), as curl dumped them with -D. The app asks
# for the body unencoded and refuses a 200 whose Content-Encoding is anything but identity before it reads the body
# (HermesApi.mediaPing: Response.encoded); the gate's curl asks for the same. The reader takes a dump only when all of
# it, at most 256 KiB, has one grammar, and refuses everything else: zero or more informational blocks (status 1xx, but
# not 101), then exactly one final block, a 200, then nothing (no second final status, no trailer block, no
# unterminated line). A block is a status line (its version spelled HTTP/1.0, HTTP/1.1, HTTP/2 or HTTP/3), field lines
# and one empty line; every line ends in LF, a CR before it allowed; a field line is a name of token characters,
# directly a colon, then printable ASCII and tabs (so no folded line, no blank before the colon and no byte above
# 0x7E). Every Content-Encoding line of the final block (the name
# without regard to case, the value without the blanks around it) must say identity, each on its own: a list in one
# value is no identity. The headers are never printed.
# shellcheck disable=SC2016 # python code
PING_RULES='
import json, re, sys

MAX_DEPTH = 400  # containers, the outer one counted: the bound of the app
HEAD_MAX = 256 * 1024  # bytes of the dumped headers read at most
# The grammar of the dumped headers. TEXT: printable ASCII and tabs. FIELDS: lines of a token name, a colon and TEXT.
TEXT = rb"[\t -~]*"
EOL = rb"\r?\n"
VERSION = rb"HTTP/(?:1\.[01]|[23]) "  # as curl writes the versions the app speaks
REASON = rb"(?: " + TEXT + rb")?" + EOL
FIELDS = rb"(?:[-!#$%&\x27*+.^_`|~0-9A-Za-z]+:" + TEXT + EOL + rb")*"
# The whole dump: informational blocks (1xx, not 101), the one final block, a 200 (group 1: its field lines), the end.
DUMP = re.compile(rb"(?:" + VERSION + rb"(?!101)1[0-9]{2}" + REASON + FIELDS + EOL + rb")*"
                  + VERSION + rb"200" + REASON + rb"(" + FIELDS + rb")" + EOL)


def is_json(s):
    """The scanner of the app (HermesApi.isJson): True when s is exactly one RFC 8259 JSON value at most MAX_DEPTH
    containers deep. It recurses at most MAX_DEPTH times: the bound is checked before a container is entered."""
    i = 0
    end = len(s)

    def at(c):
        return i < end and s[i] == c

    def eat(c):
        nonlocal i
        if at(c):
            i += 1
            return True
        return False

    def ws():
        nonlocal i
        while i < end and s[i] in " \t\n\r":
            i += 1

    def digits():
        nonlocal i
        start = i
        while i < end and "0" <= s[i] <= "9":
            i += 1
        return i > start

    def hex_digit(c):
        return "0" <= c <= "9" or "a" <= c <= "f" or "A" <= c <= "F"

    def string():
        nonlocal i
        if not eat("\""):
            return False
        while i < end:
            c = s[i]
            i += 1
            if c == "\"":
                return True
            if c < " ":
                return False
            if c == "\\":
                if eat("u"):
                    if i + 4 <= end and all(hex_digit(s[k]) for k in range(i, i + 4)):
                        i += 4
                    else:
                        return False
                elif i < end and s[i] in "\"\\/bfnrt":
                    i += 1
                else:
                    return False
        return False

    def number():
        eat("-")
        if not eat("0") and not digits():
            return False
        if eat(".") and not digits():
            return False
        if eat("e") or eat("E"):
            if not eat("+"):
                eat("-")
            if not digits():
                return False
        return True

    def literal(word):
        nonlocal i
        if s.startswith(word, i):
            i += len(word)
            return True
        return False

    def value(depth):
        nonlocal i
        ws()
        if at("{") or at("["):
            if depth >= MAX_DEPTH:
                return False
            if eat("{"):
                close = "}"
            else:
                i += 1
                close = "]"
            ws()
            if eat(close):
                ws()
                return True
            while True:
                ws()
                if close == "}":
                    if not string():
                        return False
                    ws()
                    if not eat(":"):
                        return False
                if not value(depth + 1):
                    return False
                if not eat(","):
                    break
            ok = eat(close)
        elif at("\""):
            ok = string()
        elif at("t"):
            ok = literal("true")
        elif at("f"):
            ok = literal("false")
        elif at("n"):
            ok = literal("null")
        else:
            ok = number()
        ws()
        return ok

    return value(0) and i == end


def encoded(path):
    """The rule of the app for a 200 (HermesApi: Response.encoded) on the headers curl dumped with -D: True unless they
    were read whole, are one DUMP from the first byte to the last, and every Content-Encoding value of its final block
    is "identity"."""
    try:
        with open(path, "rb") as f:
            data = f.read(HEAD_MAX + 1)
    except Exception:
        return True
    dump = DUMP.fullmatch(data) if len(data) <= HEAD_MAX else None
    if dump is None:
        return True
    fields = (line.partition(b":") for line in dump[1].split(b"\n"))
    return any(v.strip().lower() != b"identity" for name, _, v in fields if name.lower() == b"content-encoding")


try:
    plain = not encoded(sys.argv[1])
    with open(sys.argv[2], "rb") as f:
        text = f.read(4097).decode("utf-8")  # strict; a byte order mark stays and is no JSON
    o = json.loads(text) if is_json(text) else None
    ok = plain and (type(o) is dict and o.get("name") == "apofis-media"
          and type(o.get("protocol")) is int and o["protocol"] == 1
          and o.get("ready") is True
          and type(o.get("max_bytes")) is int and o["max_bytes"] > 0
          and type(o.get("types")) is list and all(type(t) is str for t in o["types"]) and "png" in o["types"])
except Exception:
    ok = False
print("READY" if ok else "not ready or incompatible")
'
gate_class='' # the readiness gate's class of this run, named in its one log line

# readiness_class: asks the add-on once, with none of the user's curl configuration (-q first) and no proxy (the request
# goes to this host's loopback; hermes() does the same in --m5-model), the body asked for unencoded (as the app asks) and
# curl asked to stop it at 4,097 bytes (before curl 8.4.0 a body of unannounced size is bounded by the transfer time
# alone), and the response's headers dumped to a second private file (the app reads them first);
# and decides the class, in this order: a curl that failed is "ping failed" whatever status it printed (exit 63: a
# body past --max-filesize; 28: a timeout); a body file whose size does not read as a number is "ping failed" too, and
# one over 4,096 bytes is "not ready or incompatible" whatever the status; 404 and 405 "add-on absent"; 401 "key
# refused"; a 200 is READY only by every rule of PING_RULES (its headers, then its body), else "not ready or
# incompatible"; any other status "ping failed". A body file that a curl which exited 0 did not leave is an empty body:
# 0 bytes, classed by its status like any small body. No class is final, READY included, before both files are removed:
# a removal that fails is "ping failed". No path is ever printed: the shell's own diagnostic and a helper's standard
# error are discarded around the count (the opening of the file included) and around the removal, so a size that cannot
# be read and a file that cannot be removed say "ping failed" and nothing else. Answers 0 for READY, 1 otherwise.
# Neither the headers, the body nor the status is ever printed or logged.
readiness_class() {
  local code='' class='ping failed' f=$tmp/ping h=$tmp/ping.headers size=''
  code=$(bounded 30 curl -q -s -m 20 --noproxy '*' --max-filesize 4097 -o "$f" -D "$h" -w '%{http_code}' \
    -H @<(printf 'Authorization: Bearer %s\n' "$key") -H 'Accept-Encoding: identity' \
    "http://127.0.0.1:$HERMES_PORT/apofis-media/v1/ping") || code=error
  if [ "$code" != error ] && size=$({ [ -e "$f" ] && wc -c <"$f" || { [ ! -e "$f" ] && echo 0; }; } 2>/dev/null) &&
    [[ $size =~ ^[0-9]+$ ]]; then
    if [ "$size" -gt 4096 ]; then
      class='not ready or incompatible'
    else
      case $code in
        404 | 405) class='add-on absent' ;;
        401) class='key refused' ;;
        200) class=$(bounded 30 python3 -I -c "$PING_RULES" "$h" "$f" 2>/dev/null) || class=''
          [ "$class" = READY ] || class='not ready or incompatible' ;;
      esac
    fi
  fi
  rm -f "$f" "$h" 2>/dev/null || class='ping failed'
  gate_class=$class
  [ "$class" = READY ]
}

# quiet_m5 <command...>: runs it, in --m5-model without its standard error: a diagnostic there names the ledger's path.
quiet_m5() { if [ "$mode" = m5-model ]; then "$@" 2>/dev/null; else "$@"; fi; }

# gate_and_reserve: what main runs under the build host's lock once the key is read, before anything else happens.
# --m5-model first asks the add-on (readiness_class), and the run ends here for every class but READY, before anything
# is reserved; one line names the class. Then every mode reserves its ledgered methods, as main did before; --m5-model
# names its ledger by the file name alone and prints no diagnostic of the reservation.
gate_and_reserve() {
  local m bounds=() ledger_name=$LEDGER
  if [ "$mode" = m5-model ]; then
    readiness_class || die "readiness gate: $gate_class, nothing reserved, no model started"
    log "readiness gate: $gate_class"
  fi
  if [ "${#models[@]}" -gt 0 ]; then
    for m in "${models[@]}"; do bounds+=("$m=${MODEL_BOUND[$m]}"); done
    [ "$mode" != m5-model ] || ledger_name=${LEDGER##*/}
    quiet_m5 ledger_reserve "$LEDGER" "$LEDGER_LIMIT" "$run_id" "${bounds[@]}" ||
      die "ledger: reserving ${bounds[*]} would pass $LEDGER_LIMIT model starts, or $ledger_name is unreadable or ambiguous; nothing started"
    owned=("${models[@]}") # only now: the cleanup may change only what this invocation reserved
    # A count that cannot be read: "unknown" in --m5-model; the other selections keep the empty place.
    log "ledger: reserved ${bounds[*]} ($(quiet_m5 ledger_total "$LEDGER" || [ "$mode" != m5-model ] || echo unknown) of $LEDGER_LIMIT counted)"
  fi
}

# The body of a run, dormant: no entry of this script calls it; run-e2e-selftest.sh drives it offline.
# shellcheck disable=SC2329
run_selection() {
  local tests='' r free p
  case ${1:-} in
    --smoke) mode=smoke ;;
    --full) mode=full ;;
    --scenario) arg=${2:?scenario name} mode=scenario ;;
    --test) arg=${2:?test class} mode=test ;;
    --push) mode=push ;;
    --push-model) mode='push-model' ;;
    --m4) mode=m4 ;;
    --m4-model) mode=m4-model ;;
    --m5-model) mode=m5-model ;;
    *) usage ;;
  esac
  [ -n "$HOST" ] || die "Set APOFIS_E2E_HOST to the emulator SSH destination"
  # The whole command line is checked before anything happens: one option, and its one argument where it takes one.
  [ "$#" = "$([ -n "$arg" ] && echo 2 || echo 1)" ] || die "bad arguments: one selection, with its one argument"
  select_tests "$mode" "$arg" || die "not a selection of this harness: ${1} ${arg}"
  # --m5-model's gate sends the key to a URL that holds the port: anything but a port number could move it to another host.
  [ "$mode" != m5-model ] || { [[ $HERMES_PORT =~ ^[0123456789]{1,5}$ ]] && ((10#$HERMES_PORT >= 1 && 10#$HERMES_PORT <= 65535)); } ||
    die "APOFIS_HERMES_PORT is not a port number from 1 to 65535 (its value is not shown); nothing reserved, no model started"
  ledger_for "$mode" # --m5-model's own ledger (model-budget-m5, limit 1): before the host lock and any ledger is read
  no_core_dumps || die "could not disable core dumps"
  # The first action: this host's lock, before anything else is touched here or on the emulator host.
  exec 7>"${XDG_RUNTIME_DIR:-/tmp}/apofis-e2e.lock"
  flock -n 7 || die "another run-e2e.sh is active on this host"
  # Under this lock, which every invocation by this user takes before it reserves: nothing can reserve or release
  # between this check and this invocation's own reservation.
  if [ "$mode" = m4-model ] && m4_mode_reserved; then
    die "ledger: --m4-model was reserved before in $LEDGER; retry single methods with --test, in the table's order; nothing started"
  fi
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
  key=$(grep -E '^API_SERVER_KEY=' "${HERMES_HOME:-$HOME/.hermes}/.env" | cut -d= -f2- | tr -d "\"'")
  [ "${#key}" -ge 16 ] || die "API_SERVER_KEY not found in the profile environment file"
  log "run $run_id, nonce $nonce"
  [ -z "$model_capable" ] || hook_warning
  gate_and_reserve # --m5-model: the readiness gate first, READY or nothing reserved; then the reservation of every mode
  [ "${#push[@]}" = 0 ] || provision_push

  log "stage 0: the emulator host's lock"
  take_lock
  listing >"$tmp/before.txt" || die "could not list the emulator host's home"
  r=$(RSH_TIMEOUT=30 rsh_fn listeners_now "$PORT_RANGES" 2>/dev/null) || r=''
  [[ $r =~ ^LISTENERS=(none|[0-9]+(,[0-9]+)*)$ ]] || die "could not list the emulator host's listeners"
  ports_before=${r#LISTENERS=}

  log "stage 1: rsync to $HOST:~/$REMOTE_DIR"
  # shellcheck disable=SC2029
  rsh "cd ~/$REMOTE_DIR && { [ -d .git ] || git init -q; } && echo /.state/ > .git/info/exclude" >/dev/null 2>&1 || die "could not prepare $HOST"
  bounded 600 rsync -a --delete --filter=':- .gitignore' --exclude=/.git --exclude=/.state/ ./ "$HOST:$REMOTE_DIR/" >/dev/null 2>&1 ||
    die "rsync failed"
  # The flake only sees files git knows about; .gitignore keeps build output out of the Nix store copy.
  # shellcheck disable=SC2029
  RSH_TIMEOUT=120 rsh "cd ~/$REMOTE_DIR && git add -A" >/dev/null 2>&1 || die "git add failed on $HOST"

  log "stage 2: reverse tunnel to Hermes"
  # shellcheck disable=SC2016
  free=$(rsh 'for p in $(seq 18642 18662); do o=$(ss -Hltn "sport = :$p") || exit 1; [ -n "$o" ] || echo "$p"; done' 2>/dev/null) ||
    free=''
  tunnel_port=$(head -n1 <<<"$free")
  [[ $tunnel_port =~ ^18[0-9]{3}$ ]] || die "no free tunnel port on $HOST"
  local fwd=(-R "127.0.0.1:$tunnel_port:127.0.0.1:$HERMES_PORT") ports=("$tunnel_port")
  if [ "${#push[@]}" -gt 0 ]; then
    # The fake ntfy's port: free on both hosts, inside the postcheck's port range on the emulator host.
    for p in $(tail -n +2 <<<"$free"); do
      [[ $p =~ ^18[0-9]{3}$ ]] && r=$(ss -Hltn "sport = :$p") && [ -z "$r" ] && { push_port=$p; break; }
    done
    [ -n "$push_port" ] || die "no port free on both hosts for the fake ntfy"
    start_fake || die "the fake ntfy did not start"
    log "fake ntfy listening on 127.0.0.1:$push_port here (run-private, synthetic database only)"
    fwd+=(-R "127.0.0.1:$push_port:127.0.0.1:$push_port") ports+=("$push_port")
  fi
  # Its stdin is held by this script: when this script dies for any reason, the remote cat ends and the tunnel closes.
  exec {tun_fd}> >(exec ssh -o BatchMode=yes -o ExitOnForwardFailure=yes -o ServerAliveInterval=15 \
    "${fwd[@]}" "$HOST" 'exec cat >/dev/null' >/dev/null 2>&1)
  tunnel_pid=$!
  local listen=''
  for p in "${ports[@]}"; do
    listen=''
    for _ in $(seq 20); do
      # shellcheck disable=SC2029
      listen=$(RSH_TIMEOUT=20 rsh "ss -Hltn 'sport = :$p'" 2>/dev/null | awk '{print $4}' | sort -u) || listen=''
      [ -z "$listen" ] || break
      alive "$tunnel_pid" || die "the tunnel exited"
      sleep 1
    done
    # The requested bind is not enough: the server's SSH policy could widen it, so the actual listener is checked.
    [ "$listen" = "127.0.0.1:$p" ] || die "the tunnel does not listen on 127.0.0.1:$p only"
  done
  log "tunnel up: $HOST 127.0.0.1:$tunnel_port -> 127.0.0.1:$HERMES_PORT${push_port:+, 127.0.0.1:$push_port -> the fake ntfy} (verified loopback only)"

  local rc=0
  run_remote "$tests" || rc=$?
  if [ -n "$interrupted" ]; then log "interrupted: nothing copied back from $HOST"; exit "$interrupted"; fi
  remote_complete "$rc" ||
    die "stage remote run: exit $rc without this run's completion token after a valid manifest; nothing copied back"
  log "copying the ${#export_files[@]} scanned files to $E2E_OUT/$run_id"
  import_export "$HOST:$REMOTE_DIR/.state/runs/$run_id/export/" || exit "$SCANFAIL_EXIT"
  log "copied and verified (checksums match, key absent from the copy)"
  evaluate "$E2E_OUT/$run_id" || die "tests failed or evidence is missing; files in $E2E_OUT/$run_id"
  [ "$mode" != m4 ] || m4_server_reads
  log "PASSED; files in $E2E_OUT/$run_id (server checks and cleanup follow)"
}
