#!/usr/bin/env bash
# shellcheck disable=SC2016 # each check's condition is shell code, evaluated by check
# Tests run-e2e.sh's safeguards on this host alone: no SSH, no emulator, no server and a fake key. Fake ssh and rsync
# commands (small scripts in a temp PATH directory) stand in for the hosts where a check needs them.
#
#   tools/emulator/run-e2e-selftest.sh
#
# Isolation comes first, before any line of run-e2e.sh runs (read on a host where a real Hermes listens: that script
# reads a key file under $HOME and its default ledger lives there). This script's temp directory is made before the
# script is sourced, HOME is a new empty directory inside it, and recording curl, ssh and adb executables are put first
# in PATH, so a call of any of them reaches a recorder and never a host. Each recorder appends its arguments to its own
# log in the temp directory ($t/<name>.calls). The curl recorder answers from files a check writes there:
# curl.body is written to the -o file (an empty file when none is scripted: curl makes one for an empty body too, but
# with a file curl.nofile there it leaves no output file at all; with a file curl.noread the output file cannot be
# read), curl.status is printed where -w '%{http_code}' asks for it, curl.exit is its exit code (a missing file: an
# empty body, 000 and 0). With -D <file> (where curl dumps the response headers) it writes curl.head there, or, when
# none is scripted, the status line of curl.status alone, as every HTTP answer's dump begins with it; with a file
# curl.nohead it leaves no header file at all. A header file (-H @<file>, a process substitution included) is read and
# dropped, never logged, and neither are the dumped headers. One line per call goes to curl.seen: the bytes written to
# the -o file; key or none for whether the header file was exactly the bearer line of curl.expect (the selftest's fake
# key, written there once it is set) with its one line feed, compared byte for byte; bound or direct for whether the
# harness's own timeout started the call (a stand-in for timeout, first in PATH only for the cases of the gate, of the
# kept chat's request and of the recorder itself, marks the call after checking its own arguments: the command line of
# no other process is read); and ok or other for whether the
# call's argument array is exactly the one a check expects (curl.want: one expected argument per line), compared argument
# by argument, so an argument with a space in it is one argument. On a host with a real Hermes run this script inside
# "unshare -rn" as well (no network at all, loopback included):
# env HOME="$(mktemp -d)" unshare -rn bash tools/emulator/run-e2e-selftest.sh. In CI it runs bare. Check 17 at the end
# asserts what the recorders saw. Run it in the foreground only: started in the background (& from a script or a tool)
# it inherits an ignored SIGINT, which bash cannot undo, and check 11 (an interrupt during the import) then fails on
# correct code.
#
# A process that overrides the permission bits (root, also root inside the user namespace that "unshare -r" makes) cannot
# run several checks below, which make a file or a directory unreadable and expect a refusal. Such a process starts this
# script once more without any capability: none survives an exec into an empty bounding set (setpriv). A user without
# that override, as in CI, runs on directly. Without setpriv the run stops here with a fixed line.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
if [ -z "${APOFIS_SELFTEST_UNPRIV:-}" ]; then
  p=$(mktemp -d "${TMPDIR:-/tmp}/apofis-e2e-selftest-probe.XXXXXX")
  : >"$p/probe" && chmod 000 "$p/probe" && [ ! -r "$p/probe" ] || override=1
  command rm -f "$p/probe"
  rmdir "$p"
  if [ -n "${override:-}" ]; then
    command -v setpriv >/dev/null 2>&1 || { echo "run this selftest as a user without the permission override, or with setpriv to drop it" >&2; exit 1; }
    APOFIS_SELFTEST_UNPRIV=1 exec setpriv --bounding-set=-all --inh-caps=-all bash "$0" "$@"
  fi
fi
t=$(mktemp -d "${TMPDIR:-/tmp}/apofis-e2e-selftest.XXXXXX")
HOME=$t/home
mkdir "$HOME" "$t/rec"
for c in ssh adb; do
  printf '#!/usr/bin/env bash\nprintf "%%s\\n" "$*" >>%q\nexit 255\n' "$t/$c.calls" >"$t/rec/$c"
done
cat >"$t/rec/curl" <<'EOF'
#!/usr/bin/env bash
d=$(cd "$(dirname "$0")/.." && pwd) # the selftest's temp directory
args=("$@") n=$#
printf '%s\n' "${args[*]}" >>"$d/curl.calls" # one line per call: for the count of the calls and their route only
o='' w='' h='' hd='' flag=none bytes=- how=direct form=other i=0
while [ $# -gt 0 ]; do
  case $1 in -o) o=$2; shift ;; -w) w=$2; shift ;; -D) hd=$2; shift ;; -H) if [ $# -ge 2 ] && [ -e "${2#@}" ]; then h=${2#@}; fi ;; esac # -H @<file>: read and drop
  shift
done
if [ -n "$o" ]; then
  if [ -e "$d/curl.nofile" ]; then bytes=0 # scripted: this call leaves no output file at all
  else
    if [ -f "$d/curl.body" ]; then cp -- "$d/curl.body" "$o"; else : >"$o"; fi # no scripted body: the empty file curl makes
    bytes=$(wc -c <"$o")
    [ ! -e "$d/curl.noread" ] || chmod 000 "$o" # scripted: the output file cannot be read
  fi
fi
if [ -n "$hd" ] && [ ! -e "$d/curl.nohead" ]; then # -D <file>: the dumped response headers, unless scripted not to be left
  if [ -f "$d/curl.head" ]; then cp -- "$d/curl.head" "$hd" # the scripted ones
  else printf 'HTTP/1.1 %s X\r\n\r\n' "$(cat "$d/curl.status" 2>/dev/null || echo 000)" >"$hd"; fi # none scripted: the status line alone
fi
# Read and dropped; a fixed flag says whether it was the synthetic key's line and nothing else, byte for byte, its one
# line feed included (a command substitution would strip the line ends).
[ -z "$h" ] || ! cmp -s -- "$h" <(printf 'Authorization: Bearer %s\n' "$(cat "$d/curl.expect" 2>/dev/null)") || flag=key
# The call's form: its real argument array against the list a check wrote (curl.want, one expected argument per line;
# @DEVFD: the key's header file, a process substitution whose descriptor's number is free). ok when there are as many
# arguments as lines and each equals its line, else other (with no list too). Nothing is split on blanks: an argument
# with a space in it is one argument.
if [ -f "$d/curl.want" ]; then
  form=ok
  while IFS= read -r want; do
    a=${args[i]:-}
    i=$((i + 1))
    case $want in @DEVFD) [[ $a =~ ^@/dev/fd/[0-9]+$ ]] || form=other ;; *) [ "$a" = "$want" ] || form=other ;; esac
  done <"$d/curl.want"
  [ "$i" = "$n" ] || form=other
fi
[ -z "${APOFIS_SELFTEST_BOUND:-}" ] || how=bound # set by the timeout stand-in alone, for the one call it starts
printf '%s %s %s %s\n' "$bytes" "$flag" "$how" "$form" >>"$d/curl.seen"
if [ -n "$w" ]; then
  status=$(cat "$d/curl.status" 2>/dev/null || echo 000)
  ph='%{http_code}'
  printf '%s' "${w//"$ph"/${status:-000}}"
fi
x=$(cat "$d/curl.exit" 2>/dev/null || echo 0)
exit "${x:-0}"
EOF
chmod +x "$t/rec/curl" "$t/rec/ssh" "$t/rec/adb"
PATH=$t/rec:$PATH
export HOME PATH
unset APOFIS_SELFTEST_BOUND # only the timeout stand-in sets it, for the one call it starts

# shellcheck source=SCRIPTDIR/run-e2e.sh
APOFIS_E2E_HOST=emulator.example APOFIS_E2E_LIB=1 source "$here/run-e2e.sh"
HERMES_PORT=8642 # a known port for every fixture below: an inherited APOFIS_HERMES_PORT cannot spoil them
real_hermes=$(declare -f hermes) # the script's own helper, for the one case that runs it (stubs replace it elsewhere)

tmp=$t/tmp
mkdir "$tmp"
E2E_ROOT=$t
E2E_OUT=$t/build/e2e
key=SELFTESTfakeKEY0123456789abcdefSELFTESTfakeKEY0123456789abcdef # a fake key, never the real one
printf '%s\n' "$key" >"$t/curl.expect" # what the curl recorder expects in the gate's header file
nonce=0a1b2c3d
passed=0 failed=0
# check <name> <condition as shell code>
check() { if eval "$2"; then passed=$((passed + 1)); echo "ok    $1"; else failed=$((failed + 1)); echo "FAIL  $1"; fi; }
has() { grep -qF -- "$2" <<<"$1"; }
lacks() { ! grep -qF -- "$2" <<<"$1"; }
lines_of() { grep -c . <<<"$1" || true; }
# shellcheck disable=SC2329 # both are invoked by check
rec_calls() { local n; n=$(grep -c . "$t/$1.calls" 2>/dev/null) || true; echo "${n:-0}"; } # a recorder's calls
# shellcheck disable=SC2329 # invoked by check
rec_pings() { local n; n=$(grep -c "/apofis-media/v1/ping" "$t/curl.calls" 2>/dev/null) || true; echo "${n:-0}"; } # to the ping route
# shellcheck disable=SC2329 # invoked by check
rec_lines() { local n; n=$(grep -c . "$1" 2>/dev/null) || true; echo "${n:-0}"; } # the lines of a recorder's log
K1=apofis-0a1b2c3d-0000-4000-8000-000000000001
K9=apofis-0a1b2c3d-0000-4000-8000-000000000009
TMP1=apofis-tmp-0a1b2c3d-0000-4000-8000-000000000001 # temporary chats (Milestone 4)
TMP9=apofis-tmp-0a1b2c3d-0000-4000-8000-000000000009
R1=run_0123456789abcdef0123456789abcdef

# A staged export: three files and their reported checksums.
make_export() {
  mkdir -p "$1"
  printf 'INSTRUMENTATION_CODE: -1\n' >"$1/instrument.txt"
  printf 'SurvivalE2eTest.connectAndChat PASS\n' >"$1/results.txt"
  printf 'I ApofisE2e: ok\n' >"$1/logcat.txt"
  export_files=()
  for f in instrument.txt results.txt logcat.txt; do export_files+=("$(sha256sum "$1/$f" | cut -d' ' -f1) $f"); done
}
nothing_kept() { [ ! -e "$E2E_OUT/$1" ] && [ ! -e "$E2E_OUT/.incoming-$1" ]; }

# shellcheck disable=SC2034 # read by check 17
gate_calls=0 # the readiness gate calls the checks of section 16 script

# 1. A change after the scan (here: after the checksums were reported) leaves nothing in build/e2e.
make_export "$t/src1"
printf 'planted change\n' >>"$t/src1/logcat.txt"
run_id=run1 rc=0
o=$(import_export "$t/src1/" 2>&1) || rc=$?
check "planted change after the scan: copy rejected, nothing kept" '[ "$rc" != 0 ] && nothing_kept run1'
check "planted change after the scan: fixed message only, no content" 'has "$o" "FAILED: stage checksum: the copied files were deleted" && lacks "$o" planted'

# 2. An unchanged export is copied, verified and published by one rename; no incoming directory is left.
make_export "$t/src2"
run_id=run2 rc=0
o=$(import_export "$t/src2/" 2>&1) || rc=$?
check "clean export: published, no incoming directory left" '[ "$rc" = 0 ] && cmp -s "$t/src2/logcat.txt" "$E2E_OUT/run2/logcat.txt" && [ ! -e "$E2E_OUT/.incoming-run2" ]'

# 3. The key in a copied file (checksums matching) is found by the local scan and everything copied is deleted.
make_export "$t/src3"
printf 'leak %s\n' "$key" >"$t/src3/logcat.txt"
export_files[2]="$(sha256sum "$t/src3/logcat.txt" | cut -d' ' -f1) logcat.txt"
run_id=run3 rc=0
o=$(import_export "$t/src3/" 2>&1) || rc=$?
check "key in the copy: deleted, nothing kept" '[ "$rc" != 0 ] && nothing_kept run3'
check "key in the copy: fixed message, no key, no name" 'has "$o" "stage local scan (key found)" && lacks "$o" "$key" && lacks "$o" "logcat.txt"'

# 3b. A listed file that became a directory on the source: never descended into, nothing kept.
make_export "$t/src3b"
rm -f "$t/src3b/logcat.txt"
mkdir "$t/src3b/logcat.txt"
printf 'x %s\n' "$key" >"$t/src3b/logcat.txt/inner"
run_id=run3b rc=0
o=$(import_export "$t/src3b/" 2>&1) || rc=$?
check "type change to a directory: not descended, nothing kept" '[ "$rc" != 0 ] && nothing_kept run3b'

# 4. A scan error on the emulator host reports only the fixed code and deletes the staged files.
mkdir -p "$t/exp4"
printf 'secret-looking name\n' >"$t/exp4/instrument.txt"
chmod 000 "$t/exp4/instrument.txt"
exec {proto}< <(key_patterns)
rc=0; o=$(scan_seal "$t/exp4" 2>&1) || rc=$?
exec {proto}<&-
check "scan error: scan exit, only the request and the fixed code" '[ "$rc" = "$SCANFAIL_EXIT" ] && [ "$o" = "$(printf "@@PATTERNS@@\n@@MSG scan-error@@")" ]'
check "scan error: staged files deleted" '[ ! -e "$t/exp4" ]'
# The same with the key in a staged file, and with no patterns (the build host gone).
mkdir -p "$t/exp5"
printf 'x %s\n' "$key" >"$t/exp5/logcat.txt"
exec {proto}< <(key_patterns)
rc=0; o=$(scan_seal "$t/exp5" 2>&1) || rc=$?
exec {proto}<&-
check "key staged: leak exit, fixed code, nothing kept" '[ "$rc" = "$LEAK_EXIT" ] && [ "$o" = "$(printf "@@PATTERNS@@\n@@MSG scan-leak@@")" ] && [ ! -e "$t/exp5" ]'
mkdir -p "$t/exp6"
printf 'x\n' >"$t/exp6/logcat.txt"
exec {proto}</dev/null
rc=0; o=$(scan_seal "$t/exp6" 2>&1) || rc=$?
exec {proto}<&-
check "no patterns (SSH gone): staged files deleted" '[ "$rc" = "$SCANFAIL_EXIT" ] && [ ! -e "$t/exp6" ] && has "$o" "@@MSG scan-no-patterns@@"'
# A clean export is sealed: read-only, checksums kept for the end (not printed yet).
make_export "$t/exp7"
exec {proto}< <(key_patterns)
scan_seal "$t/exp7" >"$t/exp7.out" 2>&1 && rc=0 || rc=$?
exec {proto}<&-
o=$(cat "$t/exp7.out")
check "clean staging: sealed read-only, 3 checksums kept, none printed yet" '[ "$rc" = 0 ] && [ ! -w "$t/exp7" ] && [ ! -w "$t/exp7/logcat.txt" ] && [ "${#manifest[@]}" = 3 ] && lacks "$o" "@@FILE"'
check "every remote code has a text on the build host" 'for c in $(grep -o "rmsg [a-z0-9-]*\|rdie [a-z0-9-]*" "$here/run-e2e.sh" | cut -d" " -f2 | sort -u); do [ -n "${REMOTE_MSG[$c]+x}" ] || exit 1; done'

# 5. The session journal on the emulator host: only exact lines, complete file, or nothing at all is reported.
out=$t/rs
mkdir -p "$out/device"
key_sent=1
printf 'send %s connectAndChat\nchat connectAndChat %s %s,%s\nrun %s %s\n' "$K1" "$K1" "$K1" "$K9" "$R1" "$K1" >"$out/device/sessions.txt"
o=$(report_sessions 0 2>/dev/null)
check "journal: exact lines reported with their count" 'has "$o" "@@SESSIONS-END 3@@" && [ "$(grep -c "^@@J " <<<"$o")" = 3 ]'
printf 'chat connectAndChat %s %s' "$K1" "$K1" >"$out/device/sessions.txt"
check "journal: a cut-off last line is unknown" '[ "$(report_sessions 0 2>/dev/null)" = "$(printf "@@MSG journal-cut@@\n@@SESSIONS-UNKNOWN@@")" ]'
printf 'session %s connectAndChat\n' "$K1" >"$out/device/sessions.txt"
check "journal: an old-form line is malformed, nothing passed on" '[ "$(report_sessions 0 2>/dev/null)" = "$(printf "@@MSG journal-malformed@@\n@@SESSIONS-UNKNOWN@@")" ]'
rm -f "$out/device/sessions.txt"
check "journal: a missing journal is unknown" 'has "$(report_sessions 0 2>/dev/null)" "@@SESSIONS-UNKNOWN@@"'

# 6. Journal completeness is decided first: no server request for anything that is not a complete, matched entry.
# The stub plays the server for this run's sessions and counts every request.
# shellcheck disable=SC2329 # replaces the real server call
hermes() {
  local id=${2#api/sessions/}
  echo "$1 $2" >>"$t/server-calls"
  case $1 in
    GET) if grep -qx "$id" "$t/deleted" "$t/gone" 2>/dev/null; then echo 404 # gone: removed by another party (the app)
         elif b=$(grep "^$id " "$t/bodies" 2>/dev/null); then printf '%s' "${b#* }" >"$3"; echo 200 # another answer for this id
         else printf '{"session":{"id":"%s","title":"Test %s-1"}}' "$id" "$nonce" >"$3"; echo 200; fi ;;
    DELETE) echo "$id" >>"$t/deleted"; printf '{"id":"%s","deleted":true}' "$id" >"$3"; echo 200 ;;
  esac
}
requests() { [ -e "$t/server-calls" ] && grep -c . "$t/server-calls" || echo 0; }
# The am instrument -r report of the result rows on stdin ("Class.method PASS|FAIL"), ending normally.
instrument_for() {
  local row c m v
  while read -r row v; do
    c=${row%%.*} m=${row#*.}
    printf 'INSTRUMENTATION_STATUS: class=xyz.rycerz.apofis.e2e.%s\nINSTRUMENTATION_STATUS: test=%s\nINSTRUMENTATION_STATUS_CODE: 1\n' "$c" "$m"
    printf 'INSTRUMENTATION_STATUS: class=xyz.rycerz.apofis.e2e.%s\nINSTRUMENTATION_STATUS: test=%s\nINSTRUMENTATION_STATUS_CODE: %s\n' "$c" "$m" "$([ "$v" = PASS ] && echo 0 || echo -2)"
  done
  printf 'INSTRUMENTATION_CODE: -1\n'
}
sessions_case() { # <mode> <passed scenarios> <journal lines...>: a verified results file listing them, the matching
  local sc        # instrumentation report, and the journal
  mode=$1 key_sent_local=1 sessions_state=ok published=1 run_id=sess
  mkdir -p "$E2E_OUT/sess"
  # A bare name is a survival scenario; "Class.method" names any other test.
  { echo SmokeE2eTest.connectViaLoopback PASS; for sc in $2; do [[ $sc == *.* ]] || sc=SurvivalE2eTest.$sc; echo "$sc PASS"; done; } >"$E2E_OUT/sess/results.txt"
  instrument_for <"$E2E_OUT/sess/results.txt" >"$E2E_OUT/sess/instrument.txt"
  shift 2
  journal=("$@")
  rm -f "$t/server-calls" "$t/deleted"
  rc=0; o=$(check_sessions 2>&1) || rc=$?
}
for s in '' unknown bad; do
  sessions_case smoke ''
  sessions_state=$s
  rc=0; o=$(check_sessions 2>&1) || rc=$?
  check "journal state '${s:-missing}': fails with the fixed message, no request" '[ "$rc" = 1 ] && has "$o" "sessions this run created may remain" && [ "$(requests)" = 0 ]'
done
sessions_case scenario connectAndChat
check "empty journal with a passing sending scenario: fails, no server request" '[ "$rc" = 1 ] && has "$o" "may remain" && [ "$(requests)" = 0 ]'
sessions_case scenario '' "send $K1 connectAndChat"
check "a send without its chat line: fails, no server request" '[ "$rc" = 1 ] && has "$o" "may remain" && [ "$(requests)" = 0 ]'
sessions_case scenario connectAndChat "send $K1 connectAndChat" "chat connectAndChat $K1 none"
check "a chat line without an id (none): fails, no server request" '[ "$rc" = 1 ] && [ "$(requests)" = 0 ]'
sessions_case m4-model M4E2eTest.temporaryChatGoneAfterLeaving "send $TMP1 temporaryChatGoneAfterLeaving" "chat temporaryChatGoneAfterLeaving $TMP1 none"
check "a temporary chat whose create failed (none): left alone, fails, no server request" '[ "$rc" = 1 ] && [ "$(requests)" = 0 ]'
sessions_case scenario connectAndChat "send $K1 connectAndChat" "chat connectAndChat $K9 $K9"
check "a chat line for another key (unmatched): fails, no request for it" '[ "$rc" = 1 ] && [ "$(requests)" = 0 ]'
sessions_case full 'connectAndChat stopDuringRun' "send $K1 connectAndChat" "chat connectAndChat $K1 $K1" "send $K9 stopDuringRun" "run $R1 $K9"
check "one complete and one incomplete entry: fails, requests only for the complete one" '[ "$rc" = 1 ] && has "$o" "may remain" && [ "$(requests)" -gt 0 ] && ! grep -q "$K9\|$R1" "$t/server-calls" && grep -qx "DELETE api/sessions/$K1" "$t/server-calls"'
sessions_case scenario connectAndChat "send $K1 connectAndChat" "chat connectAndChat $K1 $K1" "chat connectAndChat $K1 $K1,$K9"
check "two chat lines for one scenario: fails, no request" '[ "$rc" = 1 ] && [ "$(requests)" = 0 ]'
sessions_case m4-model ImageE2eTest.imageSendConfirms "send $TMP1 imageSendConfirms" "chat imageSendConfirms $TMP1 $TMP1" "chat imageSendConfirms $TMP1 $TMP9"
check "two chat lines for one temporary chat (an ambiguous lookup): fails, no request" '[ "$rc" = 1 ] && [ "$(requests)" = 0 ]'
sessions_case scenario connectAndChat "send $K1 connectAndChat" "chat connectAndChat $K1 $K1"
check "a complete, matched entry: proved, deleted and checked gone; passes" '[ "$rc" = 0 ] && [ "$(cat "$t/server-calls")" = "$(printf "GET api/sessions/%s\nDELETE api/sessions/%s\nGET api/sessions/%s" "$K1" "$K1" "$K1")" ]'
sessions_case m4-model ImageE2eTest.imageSendConfirms "send $TMP1 imageSendConfirms" "chat imageSendConfirms $TMP1 $TMP1"
check "a temporary chat's complete entry: proved, deleted and checked gone; passes" '[ "$rc" = 0 ] && [ "$(cat "$t/server-calls")" = "$(printf "GET api/sessions/%s\nDELETE api/sessions/%s\nGET api/sessions/%s" "$TMP1" "$TMP1" "$TMP1")" ]'
# Milestone 4: a journaled id the server does not prove to be this run's is left alone and fails the run.
for c in "foreign|{\"session\":{\"id\":\"$TMP9\",\"title\":\"Test $nonce-1\"}}" "stale|{\"session\":{\"id\":\"$TMP1\",\"title\":\"apofis image check 99999999\"}}" \
  "nonce-less|{\"session\":{\"id\":\"$TMP1\",\"title\":\"apofis image check\"}}"; do
  printf '%s %s\n' "$TMP1" "${c#*|}" >"$t/bodies"
  sessions_case m4-model ImageE2eTest.imageSendConfirms "send $TMP1 imageSendConfirms" "chat imageSendConfirms $TMP1 $TMP1"
  check "a ${c%%|*} answer for a journaled temporary id: one GET, left alone, fails" '[ "$rc" = 1 ] && [ "$(cat "$t/server-calls")" = "GET api/sessions/$TMP1" ] && has "$o" "without this run'"'"'s identity; left alone"'
done
rm -f "$t/bodies"
echo "$TMP1" >"$t/gone"
sessions_case m4-model M4E2eTest.temporaryChatGoneAfterLeaving "send $TMP1 temporaryChatGoneAfterLeaving" "chat temporaryChatGoneAfterLeaving $TMP1 $TMP1"
check "a journaled id already gone (404) at cleanup: one GET, nothing deleted, cleanup passes" '[ "$rc" = 0 ] && [ "$(cat "$t/server-calls")" = "GET api/sessions/$TMP1" ] && has "$o" "already gone"'
rm -f "$t/gone"
for m in "${M4_MODEL[@]}"; do
  [[ $m != SurvivalE2eTest#* ]] || continue # the survival method is under the older rule, tested above
  m=${m/\#/.}
  sessions_case m4-model "$m"
  check "completeness: $m passed without send and chat lines: fails, no request" '[ "$rc" = 1 ] && has "$o" "may remain" && [ "$(requests)" = 0 ]'
done
sessions_case m4 'ShareE2eTest.pixelCapJustOverRefused'
check "--m4 with an empty journal: complete, passes, no request (control)" '[ "$rc" = 0 ] && [ "$(requests)" = 0 ]'
sessions_case m4 'ShareE2eTest.pixelCapJustOverRefused' "send $K1 pixelCapJustOverRefused" "chat pixelCapJustOverRefused $K1 $K1"
check "--m4 with any journal line (a request of its methods reached the server): fails" '[ "$rc" = 1 ] && has "$o" "--m4 runs with no live transport"'
sessions_case m4 'ShareE2eTest.pixelCapJustOverRefused' "pushintent-missing pixelCapJustOverRefused"
check "--m4 with a lone line that is no send (any line, not only a send): fails" '[ "$rc" = 1 ] && has "$o" "--m4 runs with no live transport"'
sessions_case smoke ''
check "nothing sent (smoke): complete and empty journal passes, no request" '[ "$rc" = 0 ] && has "$o" "complete and empty" && [ "$(requests)" = 0 ]'
sessions_case smoke ''
printf 'SmokeE2eTest.connectViaLoopback PASS\nSurvivalE2eTest.connectAndChat PASS\n' | instrument_for >"$E2E_OUT/sess/instrument.txt"
rc=0; o=$(check_sessions 2>&1) || rc=$?
check "results file omits a scenario the instrumentation reported passing, empty journal: fails, no request" '[ "$rc" = 1 ] && has "$o" "does not match what the instrumentation reported" && has "$o" "may remain" && lacks "$o" "complete and empty" && [ "$(requests)" = 0 ]'
sessions_case smoke ''
printf 'SmokeE2eTest.connectViaLoopback FAIL\n' | instrument_for >"$E2E_OUT/sess/instrument.txt"
rc=0; o=$(check_sessions 2>&1) || rc=$?
check "results file says PASS where the instrumentation reported a failure: fails, no request" '[ "$rc" = 1 ] && has "$o" "does not match" && [ "$(requests)" = 0 ]'
sessions_case smoke ''
rm -f "$E2E_OUT/sess/instrument.txt"
rc=0; o=$(check_sessions 2>&1) || rc=$?
check "no instrumentation report to reconcile with: fails, no request" '[ "$rc" = 1 ] && has "$o" "does not match" && [ "$(requests)" = 0 ]'
sessions_case scenario connectAndChat "send $K1 connectAndChat" "chat connectAndChat $K1 $K1"
printf 'SmokeE2eTest.connectViaLoopback PASS\nSurvivalE2eTest.connectAndChat PASS\nSurvivalE2eTest.stopDuringRun PASS\n' | instrument_for >"$E2E_OUT/sess/instrument.txt"
rm -f "$t/server-calls" "$t/deleted"
rc=0; o=$(check_sessions 2>&1) || rc=$?
check "mismatch with a complete entry: fails, still proves and deletes only the journaled session" '[ "$rc" = 1 ] && has "$o" "may remain" && [ "$(cat "$t/server-calls")" = "$(printf "GET api/sessions/%s\nDELETE api/sessions/%s\nGET api/sessions/%s" "$K1" "$K1" "$K1")" ]'
sessions_case scenario ''
published=''
rc=0; o=$(check_sessions 2>&1) || rc=$?
check "results not verified (nothing published), empty journal: fails, no request" '[ "$rc" = 1 ] && has "$o" "may remain" && [ "$(requests)" = 0 ]'
sessions_case scenario ''
rm -f "$E2E_OUT/sess/results.txt"
rc=0; o=$(check_sessions 2>&1) || rc=$?
check "missing results.txt and an empty journal: fails, sessions may remain, no request" '[ "$rc" = 1 ] && has "$o" "may remain" && [ "$(requests)" = 0 ]'
for m in smoke scenario; do
  sessions_case "$m" ''
  : >"$E2E_OUT/sess/results.txt"
  rc=0; o=$(check_sessions 2>&1) || rc=$?
  check "empty results.txt ($m): fails, sessions may remain, no request" '[ "$rc" = 1 ] && has "$o" "may remain" && [ "$(requests)" = 0 ]'
done
sessions_case scenario ''
chmod 000 "$E2E_OUT/sess/results.txt"
rc=0; o=$(check_sessions 2>&1) || rc=$?
chmod 600 "$E2E_OUT/sess/results.txt"
check "unreadable results.txt: fails, no request" '[ "$rc" = 1 ] && [ "$(requests)" = 0 ]'
sessions_case scenario ''
printf 'something else\n' >"$E2E_OUT/sess/results.txt"
rc=0; o=$(check_sessions 2>&1) || rc=$?
check "results.txt that is not a results list: fails, no request" '[ "$rc" = 1 ] && [ "$(requests)" = 0 ]'
sessions_case smoke ''
# shellcheck disable=SC2329 # the row validator fails (exit 2) on a well-formed file; every other grep is real
rc=0; o=$(grep() { if [ "$1" = -qvE ]; then return 2; fi; command grep "$@"; }; check_sessions 2>&1) || rc=$?
check "results validator error (grep exit 2): fails, no verified results, no request" '[ "$rc" = 1 ] && has "$o" "no verified results file" && [ "$(requests)" = 0 ]'
rm -f "$E2E_OUT/sess/results.txt" "$E2E_OUT/sess/instrument.txt"
rmdir "$E2E_OUT/sess"
key_sent_local='' sessions_state='' journal=() published=''
rm -f "$t/server-calls"
check "key never sent: no sessions possible, no request" 'check_sessions 2>/dev/null && [ "$(requests)" = 0 ]'
unset -f hermes
mode=smoke

# 6b. The steered turn on the server, from canned records (the build host's jq check).
steer=$(steering_text)
w=$'[OUT-OF-BAND USER MESSAGE - a direct message from the user]\n'"$steer"$'\n[/OUT-OF-BAND USER MESSAGE]'
mkrec() { jq -n --arg id "$K1" --arg w "$w" "{session_id: \$id, data: $1}" >"$t/rec.json"; }
U='{role: "user", content: "Test 0a1b2c3d-6"}' S='{role: "user", display_kind: "steer", content: $w}'
F='{role: "assistant", finish_reason: "stop", content: "Done apofis-e2e-6 BANANA"}' C='{role: "assistant", content: "", tool_calls: []}'
mkrec "[$U, $C, $S, $F]"
check "steer record: prompt, call, steer row, final ending BANANA passes" 'steer_ok_json "$K1" "$steer" "$t/rec.json"'
mkrec "[$U, $C, $F, $S]"
check "steer record: final before the steer fails" '! steer_ok_json "$K1" "$steer" "$t/rec.json"'
mkrec "[$U, $S, $U, $F]"
check "steer record: another user turn after the steer fails" '! steer_ok_json "$K1" "$steer" "$t/rec.json"'
mkrec "[$U, $S, $S, $F]"
check "steer record: two steer rows fail" '! steer_ok_json "$K1" "$steer" "$t/rec.json"'

# 7. The emulator host lock directory, through the same shipping as over SSH (run locally here).
# shellcheck disable=SC2329 # runs the shipped functions locally instead of over SSH
rsh() { echo call >>"$t/rsh-calls"; "$@"; }
st=$t/state
check "lock: free lock taken" '[ "$(rsh_fn lock_take "$st" run-a)" = TAKEN ] && lock_owned "$st" run-a'
check "lock: the same run id takes its own lock again (a lost answer is recovered)" '[ "$(rsh_fn lock_take "$st" run-a)" = TAKEN ] && [ -z "$(ls -A "$st" | grep -v "^lock.d$")" ]'
check "lock: another run id is refused with the owner named" '[ "$(rsh_fn lock_take "$st" run-b)" = "BUSY run-a" ] && lock_owned "$st" run-a'
check "lock: another run cannot release it" '[ "$(rsh_fn lock_release "$st" run-b)" = NOT-OURS ] && lock_owned "$st" run-a'
REMOTE_DIR=$t/rd
mkdir -p "$REMOTE_DIR/.state/lock.d"
printf '20261120-101659-80f8\n' >"$REMOTE_DIR/.state/lock.d/owner"
run_id=20261120-111111-aaaa lock_tried='' locked=''
rm -f "$t/rsh-calls"
rc=0; o=$( (take_lock) 2>&1) || rc=$?
check "lock of another run id: the run stops at stage 0 before any change" '[ "$rc" != 0 ] && [ "$(cat "$REMOTE_DIR/.state/lock.d/owner")" = 20261120-101659-80f8 ] && [ "$(ls -A "$REMOTE_DIR/.state")" = lock.d ] && [ "$(grep -c . "$t/rsh-calls")" = 1 ]'
check "lock of another run id: fixed message with the owner and the manual commands" 'has "$o" "held by run 20261120-101659-80f8" && has "$o" "never takes a lock over" && has "$o" "pgrep -u \\\$(id -u) -af -- '\''[-]avd apofis-e2e|" && has "$o" "rm -f ~/$REMOTE_DIR/.state/lock.d/owner && rmdir ~/$REMOTE_DIR/.state/lock.d"'
rm -f "$REMOTE_DIR/.state/lock.d/owner"
rc=0; o=$( (take_lock) 2>&1) || rc=$?
check "lock directory without an owner: refused as unknown, left alone" '[ "$rc" != 0 ] && has "$o" "held by run unknown" && [ -d "$REMOTE_DIR/.state/lock.d" ]'
rmdir "$REMOTE_DIR/.state/lock.d"
rc=0; (take_lock && lock_owned "$REMOTE_DIR/.state" "$run_id") >/dev/null 2>&1 || rc=$?
check "take_lock: a free lock is taken for this run id" '[ "$rc" = 0 ]'
check "lock: owner releases it, nothing is left" '[ "$(rsh_fn lock_release "$st" run-a)" = RELEASED ] && [ -z "$(ls -A "$st")" ]'
unset -f rsh
REMOTE_DIR=tmp/apofis-e2e

# 8. A hanging stop command is killed by its timeout; a process ignoring TERM is killed by stop_pid.
s=$SECONDS rc=0
bounded 2 bash -c 'trap "" TERM; sleep 60' 2>/dev/null || rc=$?
check "bounded: a command ignoring TERM is killed (exit 137) within 9 s" '[ "$rc" = 137 ] && [ $((SECONDS - s)) -le 9 ]'
bash -c 'trap "" TERM; sleep 60' &
pid=$!
s=$SECONDS
{ stop_pid "$pid" || true; } 2>/dev/null
check "stop_pid: a process ignoring TERM is gone within 17 s" '! alive "$pid" && [ $((SECONDS - s)) -le 17 ]'
{ wait "$pid" || true; } 2>/dev/null

# 9. The postcheck: one token per fact, all required with their expected values.
# A clean host, as a fixed listing stands in for ss (first in PATH for the checks that need the host's own listeners):
# listeners, none of them in the port ranges. Inside a network namespace nothing listens, and an empty listing is
# unknown, as it always was: it proves nothing.
mkdir -p "$t/sshost"
printf '#!/bin/sh\necho "LISTEN 0 4096 127.0.0.1:8642 0.0.0.0:*"\necho "LISTEN 0 128 [::1]:22 [::]:*"\n' >"$t/sshost/ss"
chmod +x "$t/sshost/ss"
r=$(PATH="$t/sshost:$PATH" listeners_now "$PORT_RANGES")
o=$(PATH="$t/sshost:$PATH" probe "$t/nostate" run-x "$PORT_RANGES" "${r#LISTENERS=}" "$EMU_RE" "$ADB_RE" "$SCRIPT_RE")
check "probe: every token on a clean host, accepted" 'verify_probe "$o" 2>/dev/null || { echo "$o" | tr "\n" " "; false; }'
rc=0; m=$(verify_probe "$(grep -v "^RUNDIR=" <<<"$o")" 2>&1) || rc=$?
check "postcheck: a missing token fails and is named" '[ "$rc" = 1 ] && has "$m" "not confirmed: RUNDIR=absent"'
rc=0; m=$(verify_probe "${o/AVD=absent/AVD=unknown}" 2>&1) || rc=$?
check "postcheck: an inaccessible or unexpected value fails" '[ "$rc" = 1 ] && has "$m" "AVD=absent"'
check "postcheck: an empty report (SSH failed) fails" '! verify_probe "" 2>/dev/null'
mkdir -p "$t/st9/lock.d"
printf 'run-x\n' >"$t/st9/lock.d/owner"
o=$(PATH="$t/sshost:$PATH" probe "$t/st9" run-x "$PORT_RANGES" "${r#LISTENERS=}" "$EMU_RE" "$ADB_RE" "$SCRIPT_RE")
check "probe: this run's lock still there is LOCK=held, fails" 'has "$o" LOCK=held && ! verify_probe "$o" 2>/dev/null'
mkdir -p "$t/st9/noaccess"
chmod 000 "$t/st9/noaccess"
check "probe: an unsearchable directory is unknown, not absent" '[ "$(path_state "$t/st9/noaccess/x")" = unknown ]'
chmod 700 "$t/st9/noaccess"
# The port listing: a failing ss, or output that does not parse, gives PORTS=unknown, never closed.
mkdir -p "$t/ssfail" "$t/ssodd"
printf '#!/bin/sh\nexit 1\n' >"$t/ssfail/ss"
printf '#!/bin/sh\necho "LISTEN 0 4096 127.0.0.1:5037 0.0.0.0:*"\necho "LISTEN 0 4096 garbled"\n' >"$t/ssodd/ss"
chmod +x "$t/ssfail/ss" "$t/ssodd/ss"
o=$(PATH="$t/ssfail:$PATH" probe "$t/nostate" run-x "$PORT_RANGES" none "$EMU_RE" "$ADB_RE" "$SCRIPT_RE")
check "probe: a failing port listing gives PORTS=unknown and fails" 'has "$o" PORTS=unknown && lacks "$o" PORTS=closed && ! verify_probe "$o" 2>/dev/null'
o=$(PATH="$t/ssodd:$PATH" probe "$t/nostate" run-x "$PORT_RANGES" none "$EMU_RE" "$ADB_RE" "$SCRIPT_RE")
check "probe: an unparsable port listing gives PORTS=unknown and fails" 'has "$o" PORTS=unknown && ! verify_probe "$o" 2>/dev/null'
mkdir -p "$t/ssok"
printf '#!/bin/sh\necho "LISTEN 0 4096 127.0.0.1:5037 0.0.0.0:*"\n' >"$t/ssok/ss"
chmod +x "$t/ssok/ss"
o=$(PATH="$t/ssok:$PATH" probe "$t/nostate" run-x "$PORT_RANGES" none "$EMU_RE" "$ADB_RE" "$SCRIPT_RE")
check "probe: a parsed listing with a new port in the ranges gives PORTS=open (control)" 'has "$o" PORTS=open && [ "$(PATH="$t/ssok:$PATH" listeners_now "$PORT_RANGES")" = LISTENERS=5037 ]'
# A listing with no listener at all (as inside a network namespace) is unknown, not a complete empty one: nothing proves
# that nothing listens, so PORTS is unknown and the postcheck refuses it.
mkdir -p "$t/ssempty"
printf '#!/bin/sh\nexit 0\n' >"$t/ssempty/ss"
chmod +x "$t/ssempty/ss"
o=$(PATH="$t/ssempty:$PATH" probe "$t/nostate" run-x "$PORT_RANGES" none "$EMU_RE" "$ADB_RE" "$SCRIPT_RE")
check "probe: a listing with no listener at all is LISTENERS=unknown and PORTS=unknown, refused" \
  'has "$o" PORTS=unknown && lacks "$o" PORTS=closed && [ "$(PATH="$t/ssempty:$PATH" listeners_now "$PORT_RANGES")" = LISTENERS=unknown ] && ! verify_probe "$o" 2>/dev/null'
# Each step of each probe failing in turn gives unknown, never absent, released or closed (port 5037 is listening).
for c in awk sort paste dirname id pgrep; do
  mkdir -p "$t/fail-$c"
  printf '#!/bin/sh\nexit 3\n' >"$t/fail-$c/$c"
  chmod +x "$t/fail-$c/$c"
done
for c in awk sort paste; do
  o=$(PATH="$t/fail-$c:$t/ssok:$PATH" probe "$t/nostate" run-x "$PORT_RANGES" 5037 "$EMU_RE" "$ADB_RE" "$SCRIPT_RE")
  check "probe: $c failing in the port listing gives PORTS=unknown, not closed" 'has "$o" PORTS=unknown && ! verify_probe "$o" 2>/dev/null'
done
o=$(PATH="$t/fail-dirname:$PATH" probe "$t/nostate" run-x "$PORT_RANGES" none "$EMU_RE" "$ADB_RE" "$SCRIPT_RE")
check "probe: dirname failing gives AVD, RUNDIR and LOCK unknown, not absent" 'has "$o" AVD=unknown && has "$o" RUNDIR=unknown && has "$o" LOCK=unknown && ! verify_probe "$o" 2>/dev/null'
for c in id pgrep; do
  o=$(PATH="$t/fail-$c:$PATH" probe "$t/nostate" run-x "$PORT_RANGES" none "$EMU_RE" "$ADB_RE" "$SCRIPT_RE")
  check "probe: $c failing gives the process facts unknown, not absent" 'has "$o" EMULATOR=unknown && has "$o" ADB=unknown && has "$o" REMOTE=unknown && ! verify_probe "$o" 2>/dev/null'
done

# 10. The remote stage: the export is copied only after exit 0 with this run's completion token as the last line,
# after a valid manifest. A fake ssh plays the emulator host.
mkdir -p "$t/bin"
cat >"$t/bin/ssh" <<'EOF'
#!/usr/bin/env bash
h=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
echo "@@FILE $h instrument.txt@@"
case $FAKE in
  ok) echo "@@COMPLETE $FAKE_RUN 1@@" ;;
  notoken) ;;
  othertoken) echo "@@COMPLETE 20261120-000000-0000 1@@" ;;
  after) echo "@@COMPLETE $FAKE_RUN 1@@"; echo "@@HB@@" ;;
  partial) echo "@@COMPLETE $FAKE_RUN 1@@"; printf '@@HB' ;;
  timeout) echo "@@COMPLETE $FAKE_RUN 1@@"; exec sleep 30 ;;
  drop) echo "@@COMPLETE $FAKE_RUN 1@@"; exit 255 ;;
  fail) echo "@@COMPLETE $FAKE_RUN 1@@"; exit 5 ;;
esac
exit 0
EOF
chmod +x "$t/bin/ssh"
remote_case() {
  rm -f "$tmp/in" "$tmp/out"
  export_files=() export_state='' last_line='' remote_pid='' remote_shell_pid=''
  run_id=20261120-121212-abcd
  rc=0
  FAKE=$1 FAKE_RUN=$run_id PATH="$t/bin:$PATH" run_remote smoke >/dev/null 2>&1 || rc=$?
  remote_complete "$rc"
}
REMOTE_TIMEOUT=2
check "remote stage: exit 0, manifest and this run's token last: copy allowed (control)" 'remote_case ok'
check "remote stage: exit 0 but no completion token: nothing copied" '! remote_case notoken'
check "remote stage: another run id in the token: nothing copied" '! remote_case othertoken'
check "remote stage: a line after the token: nothing copied" '! remote_case after'
check "remote stage: an unfinished line after the token: nothing copied" '! remote_case partial'
check "remote stage: timeout after the token: nothing copied" '! remote_case timeout && [ "$rc" = 124 ]'
check "remote stage: dropped connection after the token: nothing copied" '! remote_case drop'
check "remote stage: failure exit after the token: nothing copied" '! remote_case fail'
REMOTE_TIMEOUT=60

# 11. An interrupt (SIGINT) during the import: the real traps leave no final directory and no incoming files.
cat >"$t/bin/rsync" <<'EOF'
#!/usr/bin/env bash
# Copies the listed files like the real one and leaves a temporary file holding the key in its --temp-dir, then
# stays busy (or, with FAKE_KILL, kills itself) so the import is cut off mid-copy.
for a in "$@"; do case $a in --files-from=*) list=${a#*=} ;; --temp-dir=*) td=${a#*=} ;; esac; done
src=${*: -2:1} dst=${*: -1}
while IFS= read -r f; do cp -- "$src/$f" "$dst/$f"; done <"$list"
printf 'partial %s\n' "$FAKE_KEY" >"${td:?no --temp-dir}/.logcat.txt.Ab12Cd"
[ -z "${FAKE_KILL:-}" ] || kill -KILL $$
sleep 3
EOF
chmod +x "$t/bin/rsync"
make_export "$t/src11"
printf '%s\n' "${export_files[@]}" >"$t/files11"
set -m # job control: the child gets SIGINT like a foreground run would
FAKE_KEY=$key PATH="$t/bin:$PATH" APOFIS_E2E_LIB=1 bash -c '
  source "$1/run-e2e.sh"
  set +e
  tmp=$(mktemp -d) E2E_ROOT=${2%/build/e2e} E2E_OUT=$2 run_id=run11 key=$3
  mapfile -t export_files <"$4"
  exec {orig_out}>&1 {orig_err}>&2 # as main does
  trap local_cleanup EXIT
  trap "on_signal 130" INT
  import_export "$5/"
  echo "import returned" >&2' _ "$here" "$E2E_OUT" "$key" "$t/files11" "$t/src11" >"$t/out11" 2>&1 &
pid=$!
set +m
sleep 1.5
check "interrupt during import: the incoming files (and a temporary file) exist mid-import" '[ -e "$E2E_OUT/.incoming-run11/logcat.txt" ] && [ -e "$E2E_OUT/.incoming-run11/.logcat.txt.Ab12Cd" ]'
kill -INT "$pid"
rc=0; wait "$pid" || rc=$?
check "interrupt during import: exit 130, no final directory, no incoming files" '[ "$rc" = 130 ] && nothing_kept run11 && lacks "$(cat "$t/out11")" "import returned"'
check "interrupt inside a redirected call: the cleanup's messages still reach the terminal" 'has "$(cat "$t/out11")" "the key never left this host"'

# 11b. A killed copy (the receiver dies mid-file, leaving a temporary file with the key): the incoming directory is gone.
make_export "$t/src11b"
run_id=run11b rc=0
o=$(FAKE_KILL=1 FAKE_KEY=$key PATH="$t/bin:$PATH" import_export "$t/src11b/" 2>&1) || rc=$?
check "killed copy: fails, the incoming directory with its temporary file is absent, nothing kept" '[ "$rc" != 0 ] && nothing_kept run11b && has "$o" "stage copy"'
# The pattern delete refuses anything but an incoming directory directly inside build/e2e.
mkdir -p "$t/other/.incoming-x" "$E2E_OUT/notincoming"
touch "$t/other/.incoming-x/keep" "$E2E_OUT/notincoming/keep"
incoming=$t/other/.incoming-x rc=0; drop_incoming 2>/dev/null || rc=$?
check "incoming cleanup: refuses a directory outside build/e2e" '[ "$rc" = 1 ] && [ -e "$t/other/.incoming-x/keep" ]'
incoming=$E2E_OUT/notincoming rc=0; drop_incoming 2>/dev/null || rc=$?
check "incoming cleanup: refuses a name without .incoming-" '[ "$rc" = 1 ] && [ -e "$E2E_OUT/notincoming/keep" ]'

# 11c. TERM while the incoming directory is being deleted: it ends up gone, or left and reported; never silently left.
real_find=$(command -v find)
mkdir -p "$t/slowfind"
printf '#!/bin/sh\nsleep 1.5\nexec %s "$@"\n' "$real_find" >"$t/slowfind/find"
chmod +x "$t/slowfind/find"
term_case() { # <name> <how the child reaches drop_incoming: direct|cleanup>
  mkdir -p "$E2E_OUT/.incoming-$1"
  printf 'partial %s\n' "$key" >"$E2E_OUT/.incoming-$1/.logcat.txt.Ab12Cd"
  PATH="$t/slowfind:$PATH" APOFIS_E2E_LIB=1 bash -c '
    source "$1/run-e2e.sh"
    set +e
    tmp=$(mktemp -d) E2E_ROOT=$2 E2E_OUT=$2/build/e2e run_id=$3 incoming=$2/build/e2e/.incoming-$3
    exec {orig_out}>&1 {orig_err}>&2
    trap local_cleanup EXIT
    trap "on_signal 143" TERM
    case $4 in direct) drop_incoming; echo "drop returned" >&2 ;; cleanup) exit 0 ;; esac' _ "$here" "$t" "$1" "$2" >"$t/out-$1" 2>&1 &
  pid=$!
  sleep 0.7
  kill -TERM "$pid"
  rc=0; wait "$pid" || rc=$?
}
term_case runT1 direct
check "TERM during the import's delete: exit 143, the incoming directory is gone" '[ "$rc" = 143 ] && [ ! -e "$E2E_OUT/.incoming-runT1" ]'
term_case runT2 cleanup
check "TERM during the cleanup's delete: ignored, the incoming directory is gone" '[ "$rc" = 0 ] && [ ! -e "$E2E_OUT/.incoming-runT2" ]'
# A delete that cannot complete is reported with the directory's name and fails the run.
mkdir -p "$E2E_OUT/.incoming-runT3/sub"
touch "$E2E_OUT/.incoming-runT3/sub/x"
chmod 500 "$E2E_OUT/.incoming-runT3/sub"
run_id=runT3 incoming=$E2E_OUT/.incoming-runT3 rc=0
o=$(chmod() { :; }; drop_incoming 2>&1) || rc=$?
command chmod 700 "$E2E_OUT/.incoming-runT3/sub"
check "a delete that fails: non-zero, names the directory to remove by hand, keeps the record" '[ "$rc" = 1 ] && has "$o" "could not delete $E2E_OUT/.incoming-runT3" && has "$o" "by hand"'
incoming=$E2E_OUT/.incoming-runT3
drop_incoming
check "the kept record lets a retry delete it" '[ ! -e "$E2E_OUT/.incoming-runT3" ] && [ -z "$incoming" ]'

# 11d. build/e2e replaced by a symbolic link: refused, nothing outside the repository touched.
mkdir -p "$t/sym/build" "$t/elsewhere/.incoming-runS"
ln -s "$t/elsewhere" "$t/sym/build/e2e"
touch "$t/elsewhere/.incoming-runS/keep"
saved_root=$E2E_ROOT saved_out=$E2E_OUT
E2E_ROOT=$t/sym E2E_OUT=$t/sym/build/e2e run_id=runS incoming=$t/sym/build/e2e/.incoming-runS rc=0
o=$(drop_incoming 2>&1) || rc=$?
check "symlinked build/e2e: the delete is refused with a fixed message, nothing outside touched" '[ "$rc" = 1 ] && has "$o" "refusing to delete" && [ -e "$t/elsewhere/.incoming-runS/keep" ]'
make_export "$t/srcS"
run_id=runS2 incoming='' rc=0
o=$(import_export "$t/srcS/" 2>&1) || rc=$?
check "symlinked build/e2e: the import is refused, nothing created outside" '[ "$rc" = 1 ] && has "$o" "not a real directory" && [ "$(ls -A "$t/elsewhere")" = .incoming-runS ]'
E2E_ROOT=$saved_root E2E_OUT=$saved_out incoming=''
rm -f "$t/sym/build/e2e"

# 11e. A lookup error is not absence: with build/e2e unsearchable the incoming directory cannot be seen, so nothing
# proves it gone; the delete fails, names it and keeps the record.
mkdir -p "$t/eacc/build/e2e/.incoming-runE"
touch "$t/eacc/build/e2e/.incoming-runE/.logcat.txt.Ab12Cd"
command chmod 000 "$t/eacc/build/e2e"
E2E_ROOT=$t/eacc E2E_OUT=$t/eacc/build/e2e run_id=runE incoming=$t/eacc/build/e2e/.incoming-runE rc=0
drop_incoming >"$t/outE" 2>&1 || rc=$? # in this shell, so a cleared record would show
command chmod 700 "$t/eacc/build/e2e"
o=$(cat "$t/outE")
check "lookup error during the delete: fails, names the directory, keeps the record" '[ "$rc" = 1 ] && has "$o" ".incoming-runE" && has "$o" "by hand" && [ "$incoming" = "$t/eacc/build/e2e/.incoming-runE" ] && [ -e "$t/eacc/build/e2e/.incoming-runE/.logcat.txt.Ab12Cd" ]'
E2E_ROOT=$saved_root E2E_OUT=$saved_out incoming=''
# Absence needs a successful listing that lacks the literal name: not formatted ls output, not a failed listing.
mkdir -p "$E2E_OUT/.incoming-runQ"
touch "$E2E_OUT/.incoming-runQ/.logcat.txt.Ab12Cd"
check "a present entry under QUOTING_STYLE=shell-always is not reported gone" '! QUOTING_STYLE=shell-always listed_absent "$E2E_OUT/.incoming-runQ"'
# shellcheck disable=SC2329 # listings that fail
check "a failing listing is not reported gone" '! (find() { return 1; }; ls() { return 2; }; listed_absent "$E2E_OUT/.incoming-runQ") && ! (find() { return 1; }; ls() { return 2; }; listed_absent "$E2E_OUT/.incoming-none")'
run_id=runQ incoming=$E2E_OUT/.incoming-runQ rc=0
export QUOTING_STYLE=shell-always
drop_incoming >/dev/null 2>&1 || rc=$?
unset QUOTING_STYLE
check "QUOTING_STYLE=shell-always: the incoming directory is still deleted" '[ "$rc" = 0 ] && [ -z "$incoming" ] && [ ! -e "$E2E_OUT/.incoming-runQ" ]'
check "absence proved by a listing that lacks the name" 'listed_absent "$E2E_OUT/.incoming-runQ"'
# An import whose delete fails never claims that nothing was kept.
make_export "$t/srcE"
printf 'planted change\n' >>"$t/srcE/logcat.txt"
run_id=runE2 rc=0
# shellcheck disable=SC2329 # a delete that fails
o=$(drop_incoming() { log "FAILED: could not delete it; remove it by hand"; return 1; }; import_export "$t/srcE/" 2>&1) || rc=$?
check "failed delete after a failed import: no claim that nothing was kept" '[ "$rc" = 1 ] && has "$o" "by hand" && lacks "$o" "nothing kept"'
remove_tree "$E2E_OUT/.incoming-runE2"

# 11f. Checks before create: a repository path that cannot be resolved refuses before anything is created.
mkdir "$t/rp"
E2E_ROOT=$t/rp E2E_OUT=$t/rp/build/e2e run_id=runR incoming='' rc=0
# shellcheck disable=SC2329 # canonical paths unavailable
o=$(realpath() { return 1; }; import_export "$t/srcS/" 2>&1) || rc=$?
check "unresolvable repository path: refused, nothing created" '[ "$rc" = 1 ] && [ -z "$(ls -A "$t/rp")" ]'
E2E_ROOT=$t/gone E2E_OUT=$t/gone/build/e2e run_id=runR rc=0
o=$(import_export "$t/srcS/" 2>&1) || rc=$?
check "missing repository directory: refused, nothing created" '[ "$rc" = 1 ] && [ ! -e "$t/gone" ]'
E2E_ROOT=$saved_root E2E_OUT=$saved_out incoming=''

# 12. The cleanup has an overall limit: a hanging step ends in a reported failure, not a hang.
s=$SECONDS rc=0
APOFIS_E2E_LIB=1 bash -c '
  source "$1/run-e2e.sh"
  set +e
  TRAP_LIMIT=2 tmp=$(mktemp -d) key=x
  check_sessions() { while :; do sleep 0.2; done; }
  trap local_cleanup EXIT
  exit 0' _ "$here" >"$t/out12" 2>&1 || rc=$?
check "cleanup over its limit: exit 1 with the fixed message within 10 s" '[ "$rc" = 1 ] && has "$(cat "$t/out12")" "did not finish within 2s" && [ $((SECONDS - s)) -le 10 ]'
# 12b. The watchdog's cancel works and leaves no sleep behind, whatever the interleaving. Fakes: a sleep that records
# its pid (the only processes this test signals), a bash that starts late (the cancel arrives before the watchdog
# runs), a setsid that acts late, and a kill that delivers each target separately, 1 s apart (as if the cleanup were
# descheduled between them: the earlier group-then-pid cancel left the sleep running here).
real_bash=$(command -v bash) real_sleep=$(command -v sleep) real_setsid=$(command -v setsid)
mkdir -p "$t/wdbin" "$t/wdlate"
mkfifo "$t/wdfifo"
printf '#!/bin/sh\necho $$ >>"$WD_PIDS"\nexec %s "$@"\n' "$real_sleep" >"$t/wdbin/sleep"
printf '#!%s\nexec 9<>"$WD_FIFO"; read -r -t 1.5 -u 9 _; exec %s "$@"\n' "$real_bash" "$real_setsid" >"$t/wdbin/setsid"
printf '#!%s\nexec 9<>"$WD_FIFO"; read -r -t 1.5 -u 9 _; exec %s "$@"\n' "$real_bash" "$real_bash" >"$t/wdlate/bash"
chmod +x "$t/wdbin/sleep" "$t/wdbin/setsid" "$t/wdlate/bash"
wd_case() { # <name> <extra PATH dir or ""> <split kill: 1 or "">
  : >"$t/wdpids-$1"
  s=$SECONDS rc=0
  WD_PIDS=$t/wdpids-$1 WD_FIFO=$t/wdfifo APOFIS_E2E_LIB=1 bash -c '
    source "$1/run-e2e.sh"
    set +e
    TRAP_LIMIT=6 tmp=$(mktemp -d)
    PATH=$2$3:$PATH
    if [ -n "$4" ]; then
      exec 9<>"$WD_FIFO"
      kill() { local sig=$1 a; shift; [ "$1" != -- ] || shift; for a; do read -r -t 1 -u 9 _; builtin kill "$sig" -- "$a"; done; }
    fi
    trap local_cleanup EXIT
    exit 0' _ "$here" "${2:+$2:}" "$t/wdbin" "$3" >"$t/out-$1" 2>&1 || rc=$?
  # shellcheck disable=SC2034 # read by check
  el=$((SECONDS - s))
  read -r -t 2.5 -u 8 _ 8<>"$t/wdfifo" || true # past every fake delay: a surviving watchdog would have started its sleep
  alive_sleeps=''
  while read -r p; do if kill -0 "$p" 2>/dev/null; then alive_sleeps+=" $p"; kill -KILL "$p"; fi; done <"$t/wdpids-$1"
}
wd_case wd-late "$t/wdlate" ''
check "watchdog cancelled before it starts: exit 0 at once, no sleep ever left" '[ "$rc" = 0 ] && [ "$el" -lt 3 ] && [ -z "$alive_sleeps" ]'
wd_case wd-split '' 1
check "watchdog cancel delayed past its start (split signals, late setsid): exit 0, no sleep left" '[ "$rc" = 0 ] && [ "$el" -lt 5 ] && [ -z "$alive_sleeps" ]'

# 12c. A watchdog that cannot be armed (no FIFO) warns and the whole cleanup still runs, without a limit: the lock is
# released and the sessions step runs. The lock release takes 1 s, so an alarm from a failed watchdog would cut it.
rc=0
STEPS=$t/steps12c APOFIS_E2E_LIB=1 bash -c '
  source "$1/run-e2e.sh"
  set +e
  TRAP_LIMIT=30 tmp=$(mktemp -d) key=x lock_tried=1 run_id=runW
  mkfifo() { return 1; }
  rsh_fn() { sleep 1; echo lock >>"$STEPS"; echo RELEASED; }
  check_sessions() { echo sessions >>"$STEPS"; }
  trap local_cleanup EXIT
  exit 0' _ "$here" >"$t/out12c" 2>&1 || rc=$?
check "watchdog FIFO cannot be made: warns, releases the lock and runs the sessions step, exit 0" '[ "$rc" = 0 ] && has "$(cat "$t/out12c")" "WARNING: could not arm" && lacks "$(cat "$t/out12c")" "did not finish" && [ "$(cat "$t/steps12c" 2>/dev/null)" = "$(printf "lock\nsessions")" ]'

# 13. Every instrumentation test class writes its own result rows (Evidence), which the cleanup requires.
for f in "$here"/../../e2e/src/main/kotlin/xyz/rycerz/apofis/e2e/*.kt; do
  grep -q '^ *@Test' "$f" || continue
  check "$(basename "$f" .kt) writes result rows (Evidence rule)" 'grep -q "@get:Rule val evidence = Evidence(" "$f"'
done

# 14. Milestone 3: the selection matrix, the model-start ledger, push provisioning and push record cleanup (rule C3).
sel() { push=() models=() tests=''; select_tests "$@"; }
check "selection: an unknown selection is refused" '! sel bogus && ! sel test PushE2eTest && ! sel test PushE2eTest#nope && ! sel test PushE2eTestX#connectorLifecycle && ! sel test ImageE2eTest && ! sel test M4E2eTest && ! sel m4x && ! sel test ShareE2eTest#nope'
check "selection: --full never selects a push test nor a ledgered method, and its filter excludes PushE2eTest and the M4 classes" \
  'sel full && [ "$tests" = all ] && [ "${#push[@]}" = 0 ] && [ "${#models[@]}" = 0 ] && [ "$(instrument_filter all)" = "-e package $PKG -e notClass $PKG.PushE2eTest,$PKG.ImageE2eTest,$PKG.M4E2eTest,$PKG.ShareE2eTest,$PKG.PictureE2eTest" ]'
check "selection: --push provisions the three gate 1 scenarios, no model start" \
  'sel push && [ "${push[*]}" = "connectorLifecycle hostilePushes permissionAndTestPush" ] && [ "${#models[@]}" = 0 ] && [ "$(instrument_filter push)" = "-e class $PKG.PushE2eTest#connectorLifecycle,$PKG.PushE2eTest#hostilePushes,$PKG.PushE2eTest#permissionAndTestPush" ]'
check "selection: --push-model reserves the three model methods and provisions only the push one" \
  'sel push-model && [ "${models[*]}" = "${PUSH_MODEL[*]}" ] && [ "${push[*]}" = pushWakesKilledApp ] && [ "$(instrument_filter push-model)" = "-e class $PKG.PushE2eTest#pushWakesKilledApp,$PKG.SurvivalE2eTest#connectAndChat,$PKG.SurvivalE2eTest#replySurvivesProcessDeath" ]'
check "selection: --test PushE2eTest#x provisions like its row" \
  'sel test PushE2eTest#hostilePushes && [ "${push[*]}" = hostilePushes ] && [ "${#models[@]}" = 0 ] && sel test PushE2eTest#pushWakesKilledApp && [ "${push[*]}" = pushWakesKilledApp ] && [ "${models[*]}" = PushE2eTest#pushWakesKilledApp ]'
check "selection: --test of a model method of the survival suite is ledgered, without push" \
  'sel test SurvivalE2eTest#replySurvivesProcessDeath && [ "${models[*]}" = SurvivalE2eTest#replySurvivesProcessDeath ] && [ "${#push[@]}" = 0 ]'
check "selection: suite names are never --test arguments" '! sel test push-model && ! sel test push && ! sel test all && ! sel test smoke && ! sel test m4 && ! sel test m4-model'
check "selection: an unknown class, method or scenario is refused" '! sel test FooE2eTest && ! sel test SurvivalE2eTest#nope && ! sel test survivalE2eTest && ! sel scenario bogus && ! sel scenario "connectAndChat x"'
check "selection: the legacy survival selections keep working, unledgered but model-capable, with their filters" \
  'sel test SurvivalE2eTest && [ -n "$model_capable" ] && [ "${#models[@]}" = 0 ] && [ "$(instrument_filter "$tests")" = "-e class $PKG.SurvivalE2eTest" ] && sel scenario steerDuringRun && [ -n "$model_capable" ] && [ "${#models[@]}" = 0 ] && [ "$(instrument_filter "$tests")" = "-e class $PKG.SurvivalE2eTest#steerDuringRun" ] && sel test SurvivalE2eTest#steerDuringRun && [ -n "$model_capable" ] && [ "${#models[@]}" = 0 ]'
check "selection: --full is model-capable; smoke, push and their methods are not" \
  'sel full && [ -n "$model_capable" ] && sel smoke && [ -z "$model_capable" ] && sel push && [ -z "$model_capable" ] && sel test SmokeE2eTest#connectViaLoopback && [ -z "$model_capable" ] && sel test PushE2eTest#hostilePushes && [ -z "$model_capable" ] && sel test HarnessSelfTest && [ -z "$model_capable" ]'
check "selection: gate 2 (--test PushE2eTest#pushWakesKilledApp) reserves 1, provisions push, and runs only that method" \
  'sel test PushE2eTest#pushWakesKilledApp && [ "${models[*]}" = PushE2eTest#pushWakesKilledApp ] && [ "${MODEL_BOUND[${models[0]}]}" = 1 ] && [ "${push[*]}" = pushWakesKilledApp ] && [ -n "$model_capable" ] && [ "$(instrument_filter "$tests")" = "-e class $PKG.PushE2eTest#pushWakesKilledApp" ]'
check "selection: a multi-line scenario with one valid line is refused, selecting nothing" '! sel scenario "$(printf "connectAndChat\nbogus")" && [ -z "$tests" ] && ! sel test "$(printf "SurvivalE2eTest#connectAndChat\nX")"'
# shellcheck disable=SC2329 # the class lookup accepts anything here: the token check alone must refuse
check "selection: the strict token check refuses a multi-line name even past the class lookup" '! (known_test() { return 0; }; sel test "$(printf "SurvivalE2eTest\nX")")'
rc=0; o=$( (no_core_dumps() { echo "PASSED THE CHECKS"; return 1; }; run_selection --scenario "$(printf 'connectAndChat\nconnectAndChat x')") 2>&1) || rc=$?
check "run_selection: a multi-line scenario is refused before the lock" '[ "$rc" != 0 ] && lacks "$o" "PASSED THE CHECKS"'
for a in "--test push-model" "--test m4-model" "--m4 extra" "--push extra" "--test" "--test SurvivalE2eTest#connectAndChat extra" "--scenario bogus" "--m5-model extra" "--test m5-model"; do
  read -ra words <<<"$a"
  # The first step after the checks is stubbed to stop: a refusal that failed ends there, before any lock or the key.
  # shellcheck disable=SC2329
  rc=0; o=$( (no_core_dumps() { echo "PASSED THE CHECKS"; return 1; }; run_selection "${words[@]}") 2>&1) || rc=$?
  check "run_selection: '$a' refused before any side effect" '[ "$rc" != 0 ] && lacks "$o" "PASSED THE CHECKS"'
done
mkdir -p "$t/hw/.hermes"
printf 'x apofis_push.py\ny apofis_push.py\n' >"$t/hw/.hermes/config.yaml"
o=$(HOME=$t/hw hook_warning 2>&1)
check "hook warning: counts, and 0 for a missing file" 'has "$o" "config.yaml=2" && has "$o" "shell-hooks-allowlist.json=0"'
chmod 000 "$t/hw/.hermes/config.yaml"
o=$(HOME=$t/hw hook_warning 2>&1)
chmod 600 "$t/hw/.hermes/config.yaml"
check "hook warning: an unreadable file is unknown, not 0" 'has "$o" "config.yaml=unknown"'
# (The loop runs in a subshell: a method without the bound fails this check instead of ending the selftest.)
check "selection: every ledgered method has a proved bound of 1" '(for m in "${PUSH_MODEL[@]}" "${M4_MODEL[@]}" PictureE2eTest#agentPictureShows; do [ "${MODEL_BOUND[$m]:-}" = 1 ] || exit 1; done) && [ "${#MODEL_BOUND[@]}" = 7 ]'

L=$t/ledger/model-budget
# shellcheck disable=SC2034 # read by check
R1=20261123-120000-aaaa R2=20261123-130000-bbbb R3=20261123-140000-cccc
check "ledger: a first reservation creates the ledger and records it" \
  'ledger_reserve "$L" 8 $R1 PushE2eTest#pushWakesKilledApp=1 SurvivalE2eTest#connectAndChat=1 SurvivalE2eTest#replySurvivesProcessDeath=1 && [ "$(grep -c "^reserve $R1 " "$L")" = 3 ] && [ "$(ledger_total "$L")" = 3 ]'
check "ledger: a release is recorded apart from the reservation and ends its count" \
  'ledger_release "$L" $R1 SurvivalE2eTest#connectAndChat && grep -qx "reserve $R1 SurvivalE2eTest#connectAndChat 1" "$L" && grep -qx "observed $R1 SurvivalE2eTest#connectAndChat 0" "$L" && [ "$(ledger_total "$L")" = 2 ]'
check "ledger: a reservation is released once, never one that does not exist" \
  '! ledger_release "$L" $R1 SurvivalE2eTest#connectAndChat && ! ledger_release "$L" $R2 SurvivalE2eTest#connectAndChat && [ "$(ledger_total "$L")" = 2 ]'
cp "$L" "$t/ledger.tab"
printf 'reserve\t%s\tX#y\t1\n' $R3 >>"$t/ledger.tab" # parseable by a whitespace parser, not one of the two forms
check "ledger: an entry with tab separators is refused alike by the total and by a proposal collision check" \
  '! ledger_total "$t/ledger.tab" >/dev/null && ! ledger_reserve "$t/ledger.tab" 8 $R3 X#y=1 && ! ledger_reserve "$t/ledger.tab" 8 $R2 X#z=1'
cp "$L" "$t/ledger.before"
check "ledger: a reservation that would pass 8 is refused and appends nothing" \
  'ledger_reserve "$L" 8 $R2 PushE2eTest#pushWakesKilledApp=6 && ! ledger_reserve "$L" 8 $R3 SurvivalE2eTest#connectAndChat=1 && [ "$(ledger_total "$L")" = 8 ] && ! grep -q $R3 "$L"'
cp "$t/ledger.before" "$L"
printf 'reserve %s X#y 1\nsomething else\n' $R3 >>"$L"
check "ledger: a malformed line refuses every reservation" '! ledger_total "$L" >/dev/null && ! ledger_reserve "$L" 8 $R2 X#y=1 && ! grep -q $R2 "$L"'
cp "$t/ledger.before" "$L"
printf 'spent %s X#y 1\n' $R3 >>"$L"
check "ledger: a well-formed line of another kind refuses too" '! ledger_reserve "$L" 8 $R2 X#y=1'
cp "$t/ledger.before" "$L"
printf 'reserve %s PushE2eTest#pushWakesKilledApp 1\n' $R1 >>"$L"
check "ledger: a second reservation of one run's method is ambiguous: refused" '! ledger_reserve "$L" 8 $R2 X#y=1'
cp "$t/ledger.before" "$L"
printf 'observed %s X#y 1\n' $R3 >>"$L"
check "ledger: an observation without its reservation is ambiguous: refused" '! ledger_reserve "$L" 8 $R2 X#y=1'
cp "$t/ledger.before" "$L"
chmod 000 "$L"
check "ledger: an unreadable ledger refuses" '! ledger_reserve "$L" 8 $R2 X#y=1'
chmod 600 "$L"
cp "$t/ledger.before" "$L"
printf 'reserve %s X#y 1' $R3 >>"$L" # torn: no line break
check "ledger: a torn last line refuses, appending nothing" '! ledger_total "$L" >/dev/null && ! ledger_reserve "$L" 8 $R2 X#y=1 && ! grep -q $R2 "$L"'
cp "$t/ledger.before" "$L"
check "ledger: a proposal that repeats a run and method, or one already reserved, is refused" \
  '! ledger_reserve "$L" 8 $R2 X#y=1 X#y=1 && ! ledger_reserve "$L" 8 $R1 SurvivalE2eTest#connectAndChat=1 && cmp -s "$L" "$t/ledger.before"' 
check "ledger: a method without a proved bound cannot be reserved" '! ledger_reserve "$L" 8 $R2 SurvivalE2eTest#steerDuringRun= && ! ledger_reserve "$L" 8 $R2 SurvivalE2eTest#steerDuringRun'
mkfifo "$t/held" "$t/release"
( flock 9; echo held >"$t/held"; read -r _ <"$t/release" ) 9>>"$L.lock" &
holder=$!
read -r _ <"$t/held" # the holder has the lock now
( sleep 2; echo go >"$t/release" ) &
s=$SECONDS
check "ledger: appends wait for the shared flock" 'ledger_reserve "$L" 8 $R2 X#y=1 && [ $((SECONDS - s)) -ge 1 ]'
wait "$holder"
check "ledger: the shared path is outside any checkout: Milestone 4's, limit 10" '[ "$LEDGER" = "$HOME/.local/state/apofis-e2e/model-budget-m4" ] && [ "$LEDGER_LIMIT" = 10 ]'

# Push records: a synthetic database stands in for the live one, read by the real listing (the real script).
PUSH_SCRIPT=$here/../../server/apofis-push/apofis_push.py
LIVE_DB=$t/live/state.db
mkdir -p "$t/live"
python3 -I - "$LIVE_DB" <<'EOF'
import sqlite3, sys
c = sqlite3.connect(sys.argv[1])
c.executescript("""CREATE TABLE system_prompts (hash TEXT PRIMARY KEY, prompt TEXT NOT NULL);
CREATE TABLE sessions (id TEXT PRIMARY KEY, source TEXT NOT NULL, model_config TEXT, system_prompt TEXT,
  system_prompt_hash TEXT, parent_session_id TEXT, started_at REAL NOT NULL, end_reason TEXT, title TEXT,
  hidden INTEGER NOT NULL DEFAULT 0);""")
c.close()
EOF
row() { python3 -I -c 'import sqlite3, sys; c = sqlite3.connect(sys.argv[1]); c.execute("INSERT INTO sessions (id, source, hidden, started_at, title) VALUES (?, ?, 1, 0, ?)", sys.argv[2:5]); c.commit()' "$LIVE_DB" "$@"; }
IA=0a1b2c3d-0000-4000-8000-00000000000a IB=0a1b2c3d-0000-4000-8000-00000000000b IF=0a1b2c3d-0000-4000-8000-0000000000ff
push_dir=$t/pushdir
mkdir -p "$push_dir/check-home"
check "listing: an empty namespace lists nothing" 'o=$(push_listing $IA) && [ -z "$o" ]'
row "apofis-push-$IA-1" api_server "apofis-push-$IA-1 op-0123456789abcdef e2e-$nonce"
check "listing: a record under the install is listed by id only" 'o=$(push_listing $IA) && [ "$o" = "apofis-push-$IA-1" ] && o=$(push_listing $IB) && [ -z "$o" ]'
check "listing: a failed listing (no database) fails, never empty" '! (LIVE_DB=$t/live/missing.db push_listing $IA)'
python3 -I -c 'import sqlite3, sys; c = sqlite3.connect(sys.argv[1]); c.executemany("INSERT INTO sessions (id, source, hidden, started_at) VALUES (?, ?, 1, 0)", [("apofis-push-%s-%d" % (sys.argv[2], i), "api_server") for i in range(1, 34)]); c.commit()' "$LIVE_DB" "$IB"
check "listing: an incomplete listing (more than 32 records, exit 4) fails" '! push_listing $IB >/dev/null'
printf 'print("apofis-push-%s-1\\tt\\tapi_server\\t1")\n' "$IA" >"$t/noheader.py"
check "listing: output without the read-only header fails, whatever the exit" '! (PUSH_SCRIPT=$t/noheader.py push_listing $IA)'
printf 'import sys\nprint("python 3\\nSSL_CERT_FILE unset\\norigins none\\ndb opened read-only")\nsys.exit(3)\n' >"$t/badexit.py"
check "listing: a failing exit fails, even after a complete-looking header" '! (PUSH_SCRIPT=$t/badexit.py push_listing $IA)'
check "listing: the run-private home stays empty" '[ -z "$(ls -A "$push_dir/check-home")" ]'
# shellcheck disable=SC2329 # the namespace check before launch, with a listing that finds a record
nonempty_case() { push=(connectorLifecycle hostilePushes); tmp=$t/prov; mkdir -p "$tmp"; push_listing() { [ "$1" != "${install_of[hostilePushes]:-}" ] || echo "apofis-push-$1-1"; }; provision_push; }
rc=0; o=$( (nonempty_case) 2>&1) || rc=$?
check "provisioning: a namespace that is not empty stops the run before launch" '[ "$rc" != 0 ] && has "$o" "already has records on the server; nothing started"'
# shellcheck disable=SC2329
failing_case() { push=(connectorLifecycle); tmp=$t/prov2; mkdir -p "$tmp"; push_listing() { return 1; }; provision_push; }
rc=0; o=$( (failing_case) 2>&1) || rc=$?
check "provisioning: a failed listing stops the run before launch" '[ "$rc" != 0 ] && has "$o" "listing of connectorLifecycle'"'"'s new install failed"'
# shellcheck disable=SC2329
three_case() { push=("${PUSH_TESTS[@]}"); tmp=$t/prov3; mkdir -p "$tmp"; push_listing() { :; }; provision_push >/dev/null 2>&1; printf '%s\n' "$push_installs" "$push_topic"; }
o=$(three_case)
check "provisioning: one distinct install per scenario (no retired id is ever expected again) and a topic" \
  '[ "$(head -1 <<<"$o" | tr , "\n" | cut -d= -f2 | sort -u | grep -cE "^$UUID_RE$")" = 3 ] && [[ $(tail -1 <<<"$o") =~ ^up[A-Za-z0-9]{12}$ ]] && push_args_ok 18650 "$(tail -1 <<<"$o")" "$(head -1 <<<"$o")"'
check "push arguments: anything but the exact forms is refused" '! push_args_ok 18650 up123 "a=$IA" && ! push_args_ok 18650 upAbC123xyz09q "a=$IA;x" && ! push_args_ok - upAbC123xyz09q - && push_args_ok - - -'

T1="apofis-push-$IA-1 op-0123456789abcdef e2e-$nonce"
check "journal: a push intent and a missing export are journal lines" \
  'journal_line_ok "pushintent apofis-push-$IA-1 $T1" && journal_line_ok "pushintent-missing hostilePushes"'
check "journal: an intent whose title names another id, or without the marker, is malformed" \
  '! journal_line_ok "pushintent apofis-push-$IA-2 $T1" && ! journal_line_ok "pushintent apofis-push-$IA-1 apofis-push-$IA-1 e2e-$nonce" && ! journal_line_ok "pushintent apofis-push-$IA-01 apofis-push-$IA-01 op-0123456789abcdef e2e-$nonce"'

# The cleanup against a stub server holding rows by id (title and source), counting every request.
# shellcheck disable=SC2329 # replaces the real server call
hermes() {
  local id=${2#api/sessions/}
  echo "$1 $2" >>"$t/server-calls"
  case $1 in
    GET) if grep -q "^$id	" "$t/server-rows" 2>/dev/null; then
           jq -n --arg id "$id" --arg s "$(grep "^$id	" "$t/server-rows" | cut -f2)" --arg t "$(grep "^$id	" "$t/server-rows" | cut -f3)" \
             '{session: {id: $id, source: $s, title: $t}}' >"$3"; echo 200; else echo 404; fi ;;
    DELETE) grep -v "^$id	" "$t/server-rows" >"$t/rows.new"; mv "$t/rows.new" "$t/server-rows"; printf '{"id":"%s","deleted":true}' "$id" >"$3"; echo 200
            [ "${CONFIRM_FAILS:-}" != 1 ] || { echo 1 >"$t/confirm-fails"; } ;;
  esac
  # A transfer that fails after the status was printed (the confirming GET after a DELETE, when asked).
  if [ "$1" = GET ] && [ -e "$t/confirm-fails" ] && grep -q "^DELETE api/sessions/$id$" "$t/server-calls"; then rm -f "$t/confirm-fails"; return 28; fi
}
# shellcheck disable=SC2329 # the listing, from the stub server's rows
push_listing() { [ "${LISTING_FAILS:-}" != 1 ] || return 1; grep "^apofis-push-$1-" "$t/server-rows" | cut -f1 || true; }
push_case() { # <journal lines...>: two installs (A for connectorLifecycle, B for hostilePushes), the rows as set up
  push=(connectorLifecycle hostilePushes) install_of=([connectorLifecycle]=$IA [hostilePushes]=$IB)
  key_sent_local=1 sessions_state=ok journal=("$@")
  rm -f "$t/server-calls"
  rc=0; o=$(check_push 2>&1) || rc=$?
}
srow() { printf '%s\t%s\t%s\n' "$1" "${2:-api_server}" "${3:-$1 op-0123456789abcdef e2e-$nonce}" >>"$t/server-rows"; }
calls() { cat "$t/server-calls" 2>/dev/null; }
: >"$t/server-rows"; srow "apofis-push-$IA-1"; srow "apofis-push-$IB-1"
push_case "pushintent apofis-push-$IB-1 apofis-push-$IB-1 op-0123456789abcdef e2e-$nonce" "pushintent apofis-push-$IA-1 $T1"
check "cleanup: scenarios in reversed order: each one's own -1 is proved, deleted and checked gone; passes" \
  '[ "$rc" = 0 ] && [ "$(calls)" = "$(printf "GET api/sessions/%s\nDELETE api/sessions/%s\nGET api/sessions/%s\n" apofis-push-$IB-1 apofis-push-$IB-1 apofis-push-$IB-1 apofis-push-$IA-1 apofis-push-$IA-1 apofis-push-$IA-1 | head -c -1)" ] && [ ! -s "$t/server-rows" ]'
: >"$t/server-rows"; srow "apofis-push-$IF-1"
push_case "pushintent apofis-push-$IF-1 apofis-push-$IF-1 op-0123456789abcdef e2e-$nonce"
check "cleanup: a forged intent naming a valid hidden record under another install: zero requests" '[ "$rc" = 1 ] && [ -z "$(calls)" ] && grep -q "apofis-push-$IF-1" "$t/server-rows"'
: >"$t/server-rows"; srow "apofis-push-$IA-3" api_server "apofis-push-$IA-3"
push_case
check "cleanup: a canonical row under this run's install without an intent and marker: reported, not deleted" \
  '[ "$rc" = 1 ] && has "$o" "push records may remain (not deleted): apofis-push-$IA-3" && ! grep -q DELETE <<<"$(calls)" && grep -q "apofis-push-$IA-3" "$t/server-rows"'
: >"$t/server-rows"; srow "apofis-push-$IA-1" api_server "apofis-push-$IA-1 op-ffffffffffffffff e2e-$nonce"
push_case "pushintent apofis-push-$IA-1 $T1"
check "cleanup: a journaled id whose server title is not the journaled one: left alone, reported" \
  '[ "$rc" = 1 ] && [ "$(calls)" = "GET api/sessions/apofis-push-$IA-1" ] && has "$o" "may remain (not deleted): apofis-push-$IA-1"'
: >"$t/server-rows"; srow "apofis-push-$IA-1" cli
push_case "pushintent apofis-push-$IA-1 $T1"
check "cleanup: a journaled id whose server row is not api_server: left alone" '[ "$rc" = 1 ] && ! grep -q DELETE <<<"$(calls)"'
: >"$t/server-rows"; srow "apofis-push-$IA-01"
push_case
check "cleanup: a malformed suffix row: reported, not deleted" '[ "$rc" = 1 ] && has "$o" "apofis-push-$IA-01" && [ -z "$(calls)" ]'
: >"$t/server-rows"; srow "apofis-push-$IA-1"
push_case "pushintent apofis-push-$IA-1 apofis-push-$IA-1 op-0123456789abcdef e2e-00000000"
check "cleanup: an intent with another run's nonce: zero requests, reported" '[ "$rc" = 1 ] && [ -z "$(calls)" ] && has "$o" "apofis-push-$IA-1"'
: >"$t/server-rows"; srow "apofis-push-$IA-1"
push_case "pushintent-missing connectorLifecycle" "pushintent apofis-push-$IA-1 $T1"
check "cleanup: an install whose export failed is not cleaned at all, and reported" \
  '[ "$rc" = 1 ] && [ -z "$(calls)" ] && has "$o" "intents of connectorLifecycle could not be read" && has "$o" "may remain (not deleted): apofis-push-$IA-1"'
: >"$t/server-rows"; srow "apofis-push-$IA-1"
push=(connectorLifecycle hostilePushes) install_of=([connectorLifecycle]=$IA [hostilePushes]=$IB)
key_sent_local=1 sessions_state=unknown journal=("pushintent apofis-push-$IA-1 $T1")
rm -f "$t/server-calls"
rc=0; o=$(check_push 2>&1) || rc=$?
check "cleanup: an unknown journal deletes nothing and still lists" '[ "$rc" = 1 ] && [ -z "$(calls)" ] && has "$o" "no push record is deleted" && has "$o" "may remain (not deleted): apofis-push-$IA-1"'
: >"$t/server-rows"
push_case "pushintent apofis-push-$IA-1 $T1"
check "cleanup: an intent whose record was never created: one GET, nothing else; passes" '[ "$rc" = 0 ] && [ "$(calls)" = "GET api/sessions/apofis-push-$IA-1" ]'
: >"$t/server-rows"; srow "apofis-push-$IA-1"
CONFIRM_FAILS=1 push_case "pushintent apofis-push-$IA-1 $T1"
check "cleanup: a confirming GET whose transfer failed after printing 404 is not taken as gone" '[ "$rc" = 1 ] && has "$o" "deleting apofis-push-$IA-1 answered" && lacks "$o" "deleted and verified gone"'
: >"$t/server-rows"
push=(connectorLifecycle hostilePushes) install_of=([connectorLifecycle]=$IA) key_sent_local=1 sessions_state=ok journal=()
rc=0; o=$(check_push 2>&1) || rc=$?
check "cleanup: an install never minted (the run stopped before) is not listed nor reported" '[ "$rc" = 0 ] && lacks "$o" hostilePushes && has "$o" "no record left under connectorLifecycle"'
LISTING_FAILS=1 push_case
check "cleanup: a failed final listing fails the run and is never taken as empty" '[ "$rc" = 1 ] && has "$o" "push records may remain: the listing" && lacks "$o" "no record left"'
unset -f hermes push_listing

# pushWakesKilledApp is under the same send/chat completeness rule as the survival scenarios.
mkdir -p "$E2E_OUT/sess"
printf 'PushE2eTest.pushWakesKilledApp PASS\n' >"$E2E_OUT/sess/results.txt"
instrument_for <"$E2E_OUT/sess/results.txt" >"$E2E_OUT/sess/instrument.txt"
mode=push-model key_sent_local=1 sessions_state=ok published=1 run_id=sess journal=()
# shellcheck disable=SC2329
hermes() { echo "$1 $2" >>"$t/server-calls"; echo 404; }
rm -f "$t/server-calls"
rc=0; o=$(check_sessions 2>&1) || rc=$?
check "completeness: pushWakesKilledApp passed without send and chat lines: fails, no request" '[ "$rc" = 1 ] && has "$o" "sessions this run created may remain" && [ ! -e "$t/server-calls" ]'
unset -f hermes
rm -f "$E2E_OUT/sess/results.txt" "$E2E_OUT/sess/instrument.txt"
rmdir "$E2E_OUT/sess"

# The ledger after a run: a reservation belongs to the invocation that made it; once the key was handed to the device
# it stays at its bound whatever was observed; it is released only when the key never left this host.
mkdir -p "$E2E_OUT/$R1"
printf 'SurvivalE2eTest.connectAndChat FAIL\n' >"$E2E_OUT/$R1/results.txt"
instrument_for <"$E2E_OUT/$R1/results.txt" >"$E2E_OUT/$R1/instrument.txt"
LEDGER=$t/ledger-cap models=(SurvivalE2eTest#connectAndChat) mode=test key_sent_local=1 sessions_state=ok published=1 run_id=$R1 journal=()
ledger_reserve "$LEDGER" 8 20261123-100000-0000 X#y=7
ledger_reserve "$LEDGER" 8 "$R1" SurvivalE2eTest#connectAndChat=1 && owned=("${models[@]}")
# shellcheck disable=SC2329
hermes() { echo "$1 $2" >>"$t/server-calls"; echo 404; }
(check_sessions; observe_starts) >"$t/ledger-run.out" 2>&1 || true
check "ledger: a method that failed after the hand-over, its journal without send lines, keeps its place; the cap then refuses" \
  'has "$(cat "$t/ledger-run.out")" "stays at its reserved 1" && ! grep -q "^observed" "$LEDGER" && [ "$(ledger_total "$LEDGER")" = 8 ] && ! ledger_reserve "$LEDGER" 8 $R2 SurvivalE2eTest#connectAndChat=1'
unset -f hermes
rm -f "$E2E_OUT/$R1/results.txt" "$E2E_OUT/$R1/instrument.txt"
rmdir "$E2E_OUT/$R1"
# A refused collision: the run id and method are already reserved (by another invocation). Nothing is owned, so the real
# cleanup path changes nothing, byte for byte.
LEDGER=$t/ledger-collide owned=() key_sent_local='' run_id=$R1
ledger_reserve "$LEDGER" 8 "$R1" SurvivalE2eTest#connectAndChat=1
cp "$LEDGER" "$t/collide.before"
if ledger_reserve "$LEDGER" 8 "$R1" SurvivalE2eTest#connectAndChat=1; then owned=("${models[@]}"); fi
observe_starts >"$t/collide.out" 2>&1
check "ledger: a refused collision followed by the cleanup leaves the ledger byte for byte unchanged" '[ "${#owned[@]}" = 0 ] && cmp -s "$LEDGER" "$t/collide.before"'
# The key never handed off: the invocation's own reservation is released.
LEDGER=$t/ledger-release owned=() key_sent_local=''
ledger_reserve "$LEDGER" 8 "$R1" SurvivalE2eTest#connectAndChat=1 PushE2eTest#pushWakesKilledApp=1 &&
  owned=(SurvivalE2eTest#connectAndChat PushE2eTest#pushWakesKilledApp)
observe_starts >/dev/null 2>&1
check "ledger: with the key never handed off, each reservation of this invocation is released" \
  '[ "$(grep -c "^observed $R1 .* 0$" "$LEDGER")" = 2 ] && [ "$(ledger_total "$LEDGER")" = 0 ]'
LEDGER=$HOME/.local/state/apofis-e2e/model-budget-m4 models=() owned=() key_sent_local='' sessions_state='' journal=() mode=smoke

# A push check with nothing minted or no private directory touches no path (a recording seam for every file operation).
# shellcheck disable=SC2329,SC2032 # the recorders replace the real commands inside the subshells below
seam_case() { # <push_dir> <installs: "" or one>
  (
    # Record every call and refuse it without executing anything, except the one fixture: a file made from the exact
    # template inside this test's own owned directory, and the removal of exactly the file so made.
    mktemp() {
      echo "mktemp $*" >>"$t/fileops"
      [ "$*" = "$t/owned-push/body.XXXXXX" ] || return 1
      command mktemp "$@" | tee "$t/made"
    }
    rm() {
      echo "rm $*" >>"$t/fileops"
      [ -s "$t/made" ] && [ "$*" = "-f -- $(cat "$t/made")" ] || return 1
      command rm -f -- "$(cat "$t/made")"
    }
    push_listing() { :; }
    push=(connectorLifecycle) push_dir=$1 key_sent_local='' sessions_state=ok journal=()
    if [ -n "$2" ]; then install_of=([connectorLifecycle]=$2); else install_of=(); fi
    check_push
  ) >/dev/null 2>&1 && echo 0 >"$t/seam-rc" || echo 1 >"$t/seam-rc"
}
: >"$t/fileops"
seam_case '' ''
check "push check: nothing minted and no private directory (a refused reservation): passes, no file operation at all" '[ ! -s "$t/fileops" ] && [ "$(cat "$t/seam-rc")" = 0 ]'
: >"$t/fileops"
seam_case '' "$IA"
check "push check: installs but no private directory: refused (exit 1), still no file operation" '[ ! -s "$t/fileops" ] && [ "$(cat "$t/seam-rc")" = 1 ]'
mkdir -p "$t/owned-push"
: >"$t/fileops"
seam_case "$t/owned-push" "$IA"
check "push check: the response file is made inside the owned private directory and only that file is removed" \
  '[ "$(grep -c "^mktemp $t/owned-push/body\.XXXXXX$" "$t/fileops")" = 1 ] && [ "$(grep -c "^rm " "$t/fileops")" = 1 ] && grep -qE "^rm -f -- $t/owned-push/body\.[A-Za-z0-9]{6}$" "$t/fileops" && [ -z "$(ls -A "$t/owned-push")" ]'

# The fake ntfy as the harness starts and stops it: listening, then its port closed.
push=(connectorLifecycle) install_of=([connectorLifecycle]=$IA) push_dir=$t/fakerun push_topic=upAbC123xyz09q
mkdir -p "$push_dir/fake"
push_port=$(python3 -I -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')
cd "$here/../.."
start_fake || true
cd - >/dev/null
check "fake: started by the harness, listening on its port" '[ -n "$fake_pid" ] && [ -n "$(ss -Hltn "sport = :$push_port")" ]'
stop_fake >"$t/stop.out" 2>&1 && rc=0 || rc=$? # in this shell: the fake is its child
o=$(cat "$t/stop.out")
check "fake: stopped, every child accounted for, its port closed" '[ "$rc" = 0 ] && has "$o" "port $push_port closed" && [ -z "$(ss -Hltn "sport = :$push_port")" ] && [ -z "$fake_pid" ]'
# The harness dying without its cleanup: the fake it started stops when reparented, even while another child that
# inherited the harness's descriptors (as the tunnel's ssh does) stays alive.
(
  cd "$here/../.."
  start_fake >/dev/null 2>&1
  echo "$fake_pid" >"$t/owner.fake"
  sleep 300 &
  echo $! >"$t/owner.sibling"
  exec sleep 300
) &
owner=$!
wait_gone 20 eval '[ ! -s "$t/owner.sibling" ]'
# shellcheck disable=SC2034 # read by check
gone_pid=$(cat "$t/owner.fake") sibling=$(cat "$t/owner.sibling")
kill -KILL "$owner"
wait "$owner" 2>/dev/null || true
check "fake: when the harness that started it dies, it stops and closes its port though another child holds the harness's descriptors" \
  'wait_gone 10 alive "$gone_pid" && alive "$sibling" && [ -z "$(ss -Hltn "sport = :$push_port")" ] && grep -qx "stopped: child released, owner gone" "$push_dir/fake.log"'
stop_pid "$gone_pid" # only if that check failed: never leave a fake behind
kill -KILL "$sibling" 2>/dev/null || true
fake_pid=''
python3 -I -c 'import socket, time; s = socket.socket(); s.bind(("127.0.0.1", int(__import__("sys").argv[1]))); s.listen(); time.sleep(30)' "$push_port" &
squatter=$!
wait_gone 10 eval '[ -z "$(ss -Hltn "sport = :$push_port")" ]' # until it listens
bash -c 'trap "" TERM; echo stopped: child released; sleep 1' >"$push_dir/fake.log" &
fake_pid=$!
stop_fake >"$t/stop.out" 2>&1 && rc=0 || rc=$?
o=$(cat "$t/stop.out")
check "fake: a port still open after the stop fails" '[ "$rc" = 1 ] && has "$o" "did not stop cleanly"'
kill "$squatter" 2>/dev/null; wait "$squatter" 2>/dev/null || true
keep_push=''
bash -c 'echo stopped: child unaccounted; exit 1' >"$push_dir/fake.log" &
fake_pid=$!
stop_fake >"$t/stop.out" 2>&1 && rc=0 || rc=$?
o=$(cat "$t/stop.out")
check "fake: a child unaccounted for fails and keeps the evidence for inspection" '[ "$rc" = 1 ] && has "$o" "kept for inspection: $push_dir" && [ -n "$keep_push" ]'
tmp=$t/endlocal
mkdir -p "$tmp"
end_local
check "fake: the kept evidence survives the end of the run" '[ -e "$push_dir/fake.log" ]'
push=() install_of=() push_dir='' push_port='' fake_pid='' keep_push=''
rc=0
APOFIS_E2E_LIB=1 bash -c '
  source "$1/run-e2e.sh"
  set +e
  TRAP_LIMIT=2 tmp=$(mktemp -d) key=x
  install_of=([connectorLifecycle]=0a1b2c3d-0000-4000-8000-00000000000a)
  check_sessions() { while :; do sleep 0.2; done; }
  trap local_cleanup EXIT
  exit 0' _ "$here" >"$t/out-overrun" 2>&1 || rc=$?
check "cleanup over its limit with push installs: says push records may remain, naming the installs" \
  '[ "$rc" = 1 ] && has "$(cat "$t/out-overrun")" "push records may remain under the installs 0a1b2c3d-0000-4000-8000-00000000000a"'

# 15. Milestone 4: the modes --m4 and --m4-model, their ledger, the share log check, the two reads and the fixtures.
e2e=$here/../../e2e/src/main
check "selection: --m4 runs its three 0-start methods: no reservation, no hook warning" \
  'sel m4 && [ "$tests" = m4 ] && [ "${#models[@]}" = 0 ] && [ -z "$model_capable" ] && [ "$(instrument_filter m4)" = "-e class $PKG.ShareE2eTest#shareTextAndImageOpensNewChat,$PKG.ShareE2eTest#pixelCapJustOverRefused,$PKG.M4E2eTest#temporaryToggleMarks" ]'
check "selection: --m4-model reserves its four methods in the table's order" \
  'sel m4-model && [ "${models[*]}" = "ImageE2eTest#imageSendConfirms M4E2eTest#temporaryChatGoneAfterLeaving M4E2eTest#modelChoiceReachesRun SurvivalE2eTest#replySurvivesProcessDeath" ] && [ -n "$model_capable" ] && [ "$(instrument_filter m4-model)" = "-e class $PKG.ImageE2eTest#imageSendConfirms,$PKG.M4E2eTest#temporaryChatGoneAfterLeaving,$PKG.M4E2eTest#modelChoiceReachesRun,$PKG.SurvivalE2eTest#replySurvivesProcessDeath" ]'
check "selection: a single M4 model method reserves its bound; the 0-start ones and ShareE2eTest reserve nothing and warn not" \
  '(for m in "${M4_MODEL[@]}"; do sel test "$m" && [ "${models[*]}" = "$m" ] && [ -n "$model_capable" ] || exit 1; done; for m in "${M4_TESTS[@]}" ShareE2eTest; do sel test "$m" && [ "${#models[@]}" = 0 ] && [ -z "$model_capable" ] || exit 1; done)'
check "selection: --test M4E2eTest#modelPickIsReachable (zero starts) reserves nothing, warns not, and is in neither suite" \
  'sel test M4E2eTest#modelPickIsReachable && [ "${#models[@]}" = 0 ] && [ -z "$model_capable" ] && [ "$(instrument_filter "$tests")" = "-e class $PKG.M4E2eTest#modelPickIsReachable" ] && [[ " ${M4_TESTS[*]} ${M4_MODEL[*]} " != *modelPickIsReachable* ]]'
check "selection: --test SurvivalE2eTest#replySurvivesProcessDeath reserves in the Milestone 4 ledger" \
  'sel test SurvivalE2eTest#replySurvivesProcessDeath && [ "${models[*]}" = SurvivalE2eTest#replySurvivesProcessDeath ] && [ "${LEDGER##*/}" = model-budget-m4 ]'
# shellcheck disable=SC2329 # the emulator host's argument check, stopped right after it
remote_args() { (no_core_dumps() { return 0; }; rdie() { echo "DIE $1"; exit 1; }; lock_owned() { echo PASSED; exit 0; }; remote "$1" 18642 20261124-120000-abcd 0a1b2c3d - - -); }
check "remote: both suite names pass the emulator host's argument check, a bad one does not" '[ "$(remote_args m4)" = PASSED ] && [ "$(remote_args m4-model)" = PASSED ] && [ "$(remote_args "m4 x")" = "DIE args" ]'

check "device setup: error dialogs of other apps are hidden before the tests (a launcher ANR dialog covered every test once)" \
  'grep -q "adb shell .setprop log.tag.adbd S; settings put global hide_error_dialogs 1;" "$here/run-e2e.sh"'

# The ids: a temporary chat's id is an app id; a push record or any other prefix is not, here and in AppDriver.
kre=$(sed -nE 's/^private val SESSION_ID = Regex\("([^"]*)"\).*/\1/p' "$e2e/kotlin/xyz/rycerz/apofis/e2e/AppDriver.kt")
U=0a1b2c3d-0000-4000-8000-000000000001
check "ids: apofis-tmp-<uuid> accepted, apofis-push-<uuid>-1 and other prefixes refused, by the harness and by AppDriver" \
  '[ -n "$kre" ] && (for re in "$SESSION_RE" "$kre"; do [[ $TMP1 =~ ^$re$ && $K1 =~ ^$re$ ]] || exit 1; for x in "apofis-push-$U-1" "apofis-tmp-push-$U" "apofis-probe-$U" "apofis-tmp-$U-1" "apofis-TMP-$U"; do ! [[ $x =~ ^$re$ ]] || exit 1; done; done) &&
   journal_line_ok "send $TMP1 imageSendConfirms" && journal_line_ok "chat imageSendConfirms $TMP1 $TMP1,$K1" && journal_line_ok "run run_0123456789abcdef0123456789abcdef $TMP1" && ! journal_line_ok "send apofis-push-$U-1 imageSendConfirms"'

# The ledger: --m4-model's four bounds within 10; past 10 refused.
b4=()
for m in "${M4_MODEL[@]}"; do b4+=("$m=${MODEL_BOUND[$m]}"); done
check "ledger: --m4-model's four bounds fit when 6 are counted, and are refused (nothing appended) when 7 are" \
  'ledger_reserve "$t/l4a" "$LEDGER_LIMIT" $R1 X#y=6 && ledger_reserve "$t/l4a" "$LEDGER_LIMIT" $R2 "${b4[@]}" && [ "$(ledger_total "$t/l4a")" = 10 ] &&
   ledger_reserve "$t/l4b" "$LEDGER_LIMIT" $R1 X#y=7 && ! ledger_reserve "$t/l4b" "$LEDGER_LIMIT" $R2 "${b4[@]}" && [ "$(ledger_total "$t/l4b")" = 7 ] && ! grep -q $R2 "$t/l4b"'
# A whole-mode retry is refused under the build host's lock, before any reservation; single methods are not. main runs
# with a private lock directory and stops at its first step after the lock and the check (the cd into the repository).
mkdir -p "$t/xdg"
m4_main() { # <ledger> <arguments...>
  local l=$1
  shift
  # shellcheck disable=SC2329
  rc=0; o=$( (LEDGER=$l arg='' mode='' XDG_RUNTIME_DIR=$t/xdg; cd() { if [ "${FUNCNAME[1]}" = run_selection ]; then echo "PASSED THE CHECKS"; exit 1; fi; builtin cd "$@"; }; run_selection "$@") 2>&1) || rc=$?
}
m4_main "$t/l4none" --m4-model
check "whole mode: --m4-model with no ledger yet passes the checks, without an error line (control)" 'has "$o" "PASSED THE CHECKS" && [ ! -e "$t/l4none" ] && lacks "$o" "No such file"'
printf 'reserve %s PushE2eTest#pushWakesKilledApp 1\n' $R1 >"$t/l4m3"
m4_main "$t/l4m3" --m4-model
check "whole mode: a reservation of another mode's method does not refuse --m4-model" 'has "$o" "PASSED THE CHECKS"'
printf 'reserve %s M4E2eTest#modelChoiceReachesRun 1\n' $R1 >"$t/l4r"
cp "$t/l4r" "$t/l4r.before"
m4_main "$t/l4r" --m4-model
check "whole mode: --m4-model after an earlier reservation of one of its methods: refused, nothing appended" '[ "$rc" != 0 ] && lacks "$o" "PASSED THE CHECKS" && has "$o" "retry single methods with --test" && cmp -s "$t/l4r" "$t/l4r.before"'
printf 'reserve %s ImageE2eTest#imageSendConfirms 1\nobserved %s ImageE2eTest#imageSendConfirms 0\n' $R1 $R1 >"$t/l4rel"
m4_main "$t/l4rel" --m4-model
check "whole mode: refused also after a released reservation" '[ "$rc" != 0 ] && lacks "$o" "PASSED THE CHECKS" && has "$o" "retry single methods"'
m4_main "$t/l4r" --test SurvivalE2eTest#replySurvivesProcessDeath
check "whole mode: a single-method retry is not refused by it" 'has "$o" "PASSED THE CHECKS"'
m4_main "$t/l4r" --m4
check "whole mode: --m4 (no model method) is not refused by it" 'has "$o" "PASSED THE CHECKS"'
m4_main "$t/l4r" --test M4E2eTest#modelPickIsReachable
check "whole mode: the zero-start picker check is not refused by it" 'has "$o" "PASSED THE CHECKS"'
# The interleaving of review I1: invocation B holds the build host's lock, reserves one overlapping method and releases
# it; A, started meanwhile, stops at the lock (it never read the ledger: its ledger refusal is absent), and A again
# after B is gone is refused on B's released reservation. The ledger holds B's two lines and nothing of A.
mkfifo "$t/lheld" "$t/lrel"
(
  flock 7
  ledger_reserve "$t/l4race" "$LEDGER_LIMIT" $R3 SurvivalE2eTest#replySurvivesProcessDeath=1
  echo held >"$t/lheld"
  read -r _ <"$t/lrel"
  ledger_release "$t/l4race" $R3 SurvivalE2eTest#replySurvivesProcessDeath
) 7>"$t/xdg/apofis-e2e.lock" &
lholder=$!
read -r _ <"$t/lheld"
m4_main "$t/l4race" --m4-model
race_first=$o
echo go >"$t/lrel"
wait "$lholder"
m4_main "$t/l4race" --m4-model
check "whole mode: an invocation that reserves and releases an overlapping method meanwhile: A stops at the lock, then is refused; nothing of A appended" \
  'has "$race_first" "another run-e2e.sh is active" && lacks "$race_first" "retry single methods" && [ "$rc" != 0 ] && has "$o" "retry single methods" &&
   [ "$(cat "$t/l4race")" = "$(printf "reserve %s SurvivalE2eTest#replySurvivesProcessDeath 1\nobserved %s SurvivalE2eTest#replySurvivesProcessDeath 0" $R3 $R3)" ]'

# Settlement: once the key was handed to the device, a crash, a 404 at counting and a refusal before admission all
# leave the reservation of this very run id at its bound; observe_starts itself succeeds, twice, and writes nothing.
RS=20261124-100000-0000
mkdir -p "$E2E_OUT/$RS"
printf 'M4E2eTest.modelChoiceReachesRun PASS\n' >"$E2E_OUT/$RS/results.txt"
instrument_for <"$E2E_OUT/$RS/results.txt" >"$E2E_OUT/$RS/instrument.txt"
# shellcheck disable=SC2329
hermes() { echo 404; }
for c in crash 404 refused; do
  LEDGER=$t/l4-$c owned=() mode=m4-model key_sent_local=1 published=1 run_id=$RS sessions_state=ok journal=()
  case $c in
    crash) sessions_state=unknown ;;
    404) journal=("send $TMP1 modelChoiceReachesRun" "chat modelChoiceReachesRun $TMP1 $TMP1") ;;
    refused) journal=("send $K1 modelChoiceReachesRun" "chat modelChoiceReachesRun $K1 none") ;; # the chat exists only on the phone
  esac
  ledger_reserve "$LEDGER" "$LEDGER_LIMIT" "$RS" "${b4[@]}" && owned=("${M4_MODEL[@]}")
  (check_sessions) >/dev/null 2>&1 || true # its own verdict is checked elsewhere
  settle_rc=0
  (observe_starts && observe_starts) >"$t/settle.out" 2>&1 || settle_rc=$?
  check "ledger: after a $c with the key handed over, this run's reservations stay at their bound (4 of 10); settlement succeeds and writes nothing" \
    '[ "$settle_rc" = 0 ] && [ "$(ledger_total "$LEDGER")" = 4 ] && [ "$(grep -c "^reserve $RS " "$LEDGER")" = 4 ] && ! grep -q "^observed" "$LEDGER" && has "$(cat "$t/settle.out")" "4 of 10 model starts counted for Milestone 4"'
done
unset -f hermes
remove_tree "$E2E_OUT/$RS"
LEDGER=$HOME/.local/state/apofis-e2e/model-budget-m4 owned=() key_sent_local='' sessions_state='' journal=() published='' mode=smoke

# The share log check: exactly one ApofisShare image line, and it names TOO_LARGE.
S='11-24 10:00:00.123  1234  1256 I ApofisShare: image'
lc() { printf '%s\r\n' "$@" >"$t/lc.txt"; }
lc "11-24 10:00:00.100  1234  1256 I ApofisE2e: ok"
check "share log: no ApofisShare line fails" '! share_log_ok "$t/lc.txt"'
lc "$S UNREADABLE"
check "share log: a line of another reason fails" '! share_log_ok "$t/lc.txt"'
lc "$S TOO_LARGE" "$S UNREADABLE"
check "share log: TOO_LARGE with another reason fails" '! share_log_ok "$t/lc.txt"'
lc "$S TOO_LARGE" "$S TOO_LARGE"
check "share log: two TOO_LARGE lines fail" '! share_log_ok "$t/lc.txt"'
lc "11-24 10:00:00.100  1234  1256 I ApofisE2e: ok" "$S TOO_LARGE"
check "share log: exactly one TOO_LARGE line passes (CRLF as adb gives it)" 'share_log_ok "$t/lc.txt"'
# evaluate runs it for --m4, on the verified copy.
mkdir -p "$t/ev"
for m in "${M4_TESTS[@]}"; do echo "${m/\#/.} PASS"; done >"$t/ev/results.txt"
instrument_for <"$t/ev/results.txt" >"$t/ev/instrument.txt"
cp "$t/lc.txt" "$t/ev/logcat.txt"
rc=0; ev_ok=$( (mode=m4; evaluate "$t/ev") 2>&1) || rc=$?
check "evaluate --m4: the three methods passed and one TOO_LARGE line: passes" '[ "$rc" = 0 ] && has "$ev_ok" "share log: exactly one ApofisShare image TOO_LARGE line"'
printf '%s\n' "11-24 10:00:00.100  1234  1256 I ApofisE2e: ok" >"$t/ev/logcat.txt"
rc=0; o=$( (mode=m4; evaluate "$t/ev") 2>&1) || rc=$?
check "evaluate --m4: without the TOO_LARGE line: fails" '[ "$rc" = 1 ] && has "$o" "FAILED: share log"'
grep -v pixelCap "$t/ev/results.txt" | instrument_for >"$t/ev/instrument.txt"
cp "$t/lc.txt" "$t/ev/logcat.txt"
rc=0; o=$( (mode=m4; evaluate "$t/ev") 2>&1) || rc=$?
check "evaluate --m4: a method missing: fails" '[ "$rc" = 1 ] && has "$o" "MISSING or not passed: ShareE2eTest#pixelCapJustOverRefused"'

# The verdict on errors of the app from the system's own lines (the device hides error dialogs).
T0='11-25 01:00:00.000  1234  1234'
lc "$T0 E AndroidRuntime: FATAL EXCEPTION: main" "$T0 E AndroidRuntime: Process: xyz.rycerz.apofis, PID: 1234" "$T0 E AndroidRuntime: java.lang.IllegalStateException: boom"
check "app errors: a crash of the app is found" 'app_error_logged "$t/lc.txt"'
lc "$T0 E AndroidRuntime: FATAL EXCEPTION: Instr: androidx.test.runner.AndroidJUnitRunner" "$T0 E AndroidRuntime: Process: xyz.rycerz.apofis.e2e, PID: 1240"
check "app errors: a crash of the test process is found" 'app_error_logged "$t/lc.txt"'
lc "$T0 E ActivityManager: ANR in xyz.rycerz.apofis (xyz.rycerz.apofis/.MainActivity)" "$T0 E ActivityManager: PID: 1234"
check "app errors: a not-responding of the app is found" 'app_error_logged "$t/lc.txt"'
lc "$T0 E ActivityManager: ANR in com.google.android.apps.nexuslauncher (com.google.android.apps.nexuslauncher/.NexusLauncherActivity)" \
  "$T0 E AndroidRuntime: Process: xyz.rycerz.apofisx, PID: 1300" "$T0 E AndroidRuntime: Process: com.example.other, PID: 1301"
check "app errors: the launcher's not-responding and other apps' crashes (a longer name too) are not the app's" '! app_error_logged "$t/lc.txt"'
lc "$T0 I ApofisE2e: scenario starts" "$T0 I ApofisE2e: scenario ends"
check "app errors: a clean log passes" '! app_error_logged "$t/lc.txt"'
# A match on the FIRST line, then more than a pipe buffer (128 KiB here) of ordinary lines: the verdict must still see it.
long_tail() { { printf '%s\r\n' "$@"; for i in $(seq 3000); do printf '%s I ApofisE2e: an ordinary line of the run, number %05d\r\n' "$T0" "$i"; done; } >"$t/long.txt"; }
long_tail "$T0 E AndroidRuntime: Process: xyz.rycerz.apofis, PID: 1234"
check "app errors: a crash on the first line of a log longer than 128 KiB is found (CRLF lines)" '[ "$(wc -c <"$t/long.txt")" -gt 131072 ] && app_error_logged "$t/long.txt"'
long_tail "$T0 E ActivityManager: ANR in xyz.rycerz.apofis (xyz.rycerz.apofis/.MainActivity)"
check "app errors: a not-responding on the first line of a log longer than 128 KiB is found" 'app_error_logged "$t/long.txt"'
long_tail "$T0 I ApofisE2e: scenario starts"
check "app errors: the same long log with no error passes" '! app_error_logged "$t/long.txt"'
check "app errors: an unreadable log is not taken as clean" '! (app_error_logged "$t/no-such-log.txt"; [ "$?" = 1 ])'
long_tail "$T0 I ApofisShare: image TOO_LARGE"
check "share log: one TOO_LARGE line on the first line of a long log passes" 'share_log_ok "$t/long.txt"'
check "app errors: the exported logcat takes the system's crash and not-responding lines" 'grep -q "adb logcat -d -v threadtime .* AndroidRuntime:E ActivityManager:E .\*:S." "$here/run-e2e.sh"'
cp "$t/ev/instrument.txt" "$t/ev/instrument.keep"
for m in "${M4_TESTS[@]}"; do echo "${m/\#/.} PASS"; done | instrument_for >"$t/ev/instrument.txt"
printf '%s\n' "$S TOO_LARGE" "$T0 E AndroidRuntime: FATAL EXCEPTION: main" "$T0 E AndroidRuntime: Process: xyz.rycerz.apofis, PID: 1234" >"$t/ev/logcat.txt"
rc=0; o=$( (mode=m4; evaluate "$t/ev") 2>&1) || rc=$?
check "evaluate: every method passed but the app crashed: fails with the fixed message, no log text" '[ "$rc" = 1 ] && has "$o" "FAILED: the system logged a crash or a not-responding of the app" && lacks "$o" "FATAL" && lacks "$o" "PID"'
long_tail "$T0 E ActivityManager: ANR in xyz.rycerz.apofis (xyz.rycerz.apofis/.MainActivity)" "$S TOO_LARGE"
cp "$t/long.txt" "$t/ev/logcat.txt"
rc=0; o=$( (mode=m4; evaluate "$t/ev") 2>&1) || rc=$?
check "evaluate: every method passed, an app ANR first in a log longer than 128 KiB: fails" '[ "$rc" = 1 ] && has "$o" "FAILED: the system logged a crash or a not-responding of the app" && lacks "$o" "ANR in"'
cp "$t/ev/instrument.keep" "$t/ev/instrument.txt"

# The two authenticated reads keep only booleans. Stub bodies carry canaries; nothing of them may come out.
CANARIES=(canary-model-7f3a91 canary-provider-2b9c44 canary-caption-5d1e07 canary-title-88aa31 "apofis-tmp-$U" "$key")
mkdir -p "$t/reads"
jq -n --arg m "${CANARIES[0]}" --arg p "${CANARIES[1]}" --arg k "$key" '{object: "list", platform: "api_server", data: [
  {name: $p, label: $m, enabled: false, tools: ["image_generate"]}, {name: "image_gen", enabled: true, configured: true, tools: ["x", "image_generate"]}], note: $k}' >"$t/reads/toolsets"
jq -n --arg m "${CANARIES[0]}" --arg p "${CANARIES[1]}" --arg c "${CANARIES[2]}" --arg ti "${CANARIES[3]}" --arg s "apofis-tmp-$U" --arg k "$key" '{model: $m, provider: $p,
  providers: [{slug: $p, models: [$m], capabilities: {($m): {fast: true}}, limit: $c, warning: $ti, key_env: $k}, {slug: $s, models: []}]}' >"$t/reads/options"
# shellcheck disable=SC2329 # replaces the real server call: the canned body and status of each read
hermes() { case $2 in v1/toolsets) cp "$t/reads/toolsets" "$3"; echo "${TS:-200}" ;; api/model/options) cp "$t/reads/options" "$3"; echo "${MO:-200}" ;; *) echo 500 ;; esac; }
reads() { mkdir -p "$t/rtmp"; rc=0; o=$( (tmp=$t/rtmp; m4_server_reads) 2>&1 | sed 's/^\[e2e [0-9:]*\] //') || rc=$?; }
reads
check "reads: only the fixed boolean lines; usage absent gives usage=false" \
  '[ "$o" = "$(printf "server read v1/toolsets: image_gen_enabled=true\nserver read api/model/options: providers=true model=true provider=true slug=true models=true capabilities=true usage=false limit=true warning=true")" ]'
reads_out=$o
check "reads: no file left in the temp directory" '[ -z "$(ls -A "$t/rtmp")" ]'
jq '.data[1].enabled = false' "$t/reads/toolsets" >"$t/reads/t2" && mv "$t/reads/t2" "$t/reads/toolsets"
jq '.providers[0].usage = {canary: 1} | del(.model)' "$t/reads/options" >"$t/reads/o2" && mv "$t/reads/o2" "$t/reads/options"
reads
check "reads: a disabled image toolset and a body with usage but no model" \
  '[ "$o" = "$(printf "server read v1/toolsets: image_gen_enabled=false\nserver read api/model/options: providers=true model=false provider=true slug=true models=true capabilities=true usage=true limit=true warning=true")" ]'
TS=401 MO=500 reads
check "reads: a non-200 answer gives unknown for every key, and no status" \
  '[ "$o" = "$(printf "server read v1/toolsets: image_gen_enabled=unknown\nserver read api/model/options: providers=unknown model=unknown provider=unknown slug=unknown models=unknown capabilities=unknown usage=unknown limit=unknown warning=unknown")" ] && lacks "$o" 401'
printf '{"providers": "%s"' "${CANARIES[0]}" >"$t/reads/options"
printf '[1, 2]' >"$t/reads/toolsets"
reads
check "reads: a body that does not parse or has another shape gives unknown" 'has "$o" "image_gen_enabled=unknown" && has "$o" "providers=unknown model=unknown" && [ -z "$(ls -A "$t/rtmp")" ]'
unset -f hermes
# Canaries through the new functions' output: the reads, the share check (via evaluate), the whole-mode refusal and
# the ledger lines. None of them may print a canary or the key. (The exported logcat names this run's test texts and
# journaled ids by design; Task 13b needs the ids.)
all_out="$reads_out$o$ev_ok$(cat "$t/settle.out")"
m4_main "$t/l4r" --m4-model
all_out+=$o
reads_canary_free=1
for c in "${CANARIES[@]}"; do lacks "$all_out" "$c" || reads_canary_free=''; done
check "canaries: no caption, title, model id, provider, session id or key in the new harness lines" '[ -n "$reads_canary_free" ] && has "$all_out" image_gen_enabled'

# The fixtures: the e2e copies of the decoder's limits match Decode.kt, and the provider lives only in the e2e APK.
D=$here/../../app/src/main/kotlin/xyz/rycerz/apofis/images/Decode.kt
F=$e2e/kotlin/xyz/rycerz/apofis/e2e/FixtureImageProvider.kt
check "fixtures: MAX_SOURCE_BYTES and MAX_PIXELS in FixtureImageProvider.kt equal Decode.kt's" \
  '(for c in "const val MAX_SOURCE_BYTES = 25L * 1024 * 1024" "const val MAX_PIXELS = 64_000_000L"; do grep -qF -- "$c" "$D" && grep -qF -- "$c" "$F" || exit 1; done)'
check "fixtures: the provider is in the e2e manifest only, not exported, granting URI permissions" \
  'tr -s " \n" "  " <"$e2e/AndroidManifest.xml" | grep -qF "<provider android:name=\".FixtureImageProvider\" android:authorities=\"xyz.rycerz.apofis.e2e.fixtures\" android:exported=\"false\" android:grantUriPermissions=\"true\" />" &&
   ! grep -qE "FixtureImageProvider|apofis\.e2e\.fixtures" "$here"/../../app/src/*/AndroidManifest.xml'

# 16. Milestone 5: --m5-model, its own ledger, the readiness gate, the kept chat and the verdict.
M5=PictureE2eTest#agentPictureShows
CANARY=canary-ping-body-7f3a91 # a body canary: no output of the gate may hold it
check "selection: --m5-model reserves the one picture method" \
  'sel m5-model && [ "$tests" = m5-model ] && [ "${models[*]}" = "$M5" ] && [ "${#push[@]}" = 0 ] && [ -n "$model_capable" ] && [ "${MODEL_BOUND[$M5]}" = 1 ] && [ "$(instrument_filter m5-model)" = "-e class $PKG.$M5" ]'
check "selection: PictureE2eTest is never a --test argument" \
  '! sel test PictureE2eTest && ! sel test PictureE2eTest#agentPictureShows && ! sel test PictureE2eTest#nope && ! sel test m5-model'
check "remote: accepts the m5-model token, and still refuses a space or a newline in it" \
  '[ "$(remote_args m5-model)" = PASSED ] && [ "$(remote_args "m5-model x")" = "DIE args" ] && [ "$(remote_args "$(printf "m5-model\nx")")" = "DIE args" ]'
rc=0; o=$( (main --bogus) 2>&1) || rc=$?
check "main: the usage names --m5-model, and so does the header comment" \
  '[ "$rc" = 2 ] && has "$o" "| --m5-model" && sed -n "1,20p" "$here/run-e2e.sh" | grep -q -- "--m5-model"'
rc=0
# shellcheck disable=SC2329
o=$( (no_core_dumps() { echo "PASSED THE CHECKS"; return 1; }; run_selection --m5-model extra) 2>&1) || rc=$?
check "main: '--m5-model extra' is a bad argument (the option itself is known), refused before any side effect" \
  '[ "$rc" != 0 ] && has "$o" "bad arguments: one selection" && lacks "$o" "PASSED THE CHECKS"'

# The ledger of each selection: only m5-model changes it (its own file beside the current one, limit 1).
ledger_choice_ok() {
  local m
  for m in smoke full scenario test push push-model m4 m4-model; do
    LEDGER=$t/l6/model-budget-m4 LEDGER_LIMIT=10
    ledger_for "$m" || return 1
    [ "$LEDGER" = "$t/l6/model-budget-m4" ] && [ "$LEDGER_LIMIT" = 10 ] || return 1
  done
}
check "ledger: m5-model uses model-budget-m5 with limit 1; other selections keep m4 and 10 (an injected ledger is never reset)" \
  'ledger_choice_ok && LEDGER=$t/l6/model-budget-m4 LEDGER_LIMIT=10 && ledger_for m5-model && [ "$LEDGER" = "$t/l6/model-budget-m5" ] && [ "$LEDGER_LIMIT" = 1 ]'
check "ledger: with the default ledger, --m5-model's lies beside it in the state directory" \
  'LEDGER=$HOME/.local/state/apofis-e2e/model-budget-m4 LEDGER_LIMIT=10 && ledger_for m5-model && [ "$LEDGER" = "$HOME/.local/state/apofis-e2e/model-budget-m5" ] && [ "$LEDGER_LIMIT" = 1 ]'
check "ledger: a second m5-model reservation is refused at limit 1; the Milestone 4 file is never written" \
  'LEDGER=$t/l7/model-budget-m4 LEDGER_LIMIT=10 && ledger_for m5-model && ledger_reserve "$LEDGER" "$LEDGER_LIMIT" $R1 "$M5=1" && [ "$(ledger_total "$LEDGER")" = 1 ] && ! ledger_reserve "$LEDGER" "$LEDGER_LIMIT" $R2 "$M5=1" && [ "$(ledger_total "$LEDGER")" = 1 ] && ! grep -q $R2 "$LEDGER" && [ ! -e "$t/l7/model-budget-m4" ]'
milestone_ok() { local m; for m in smoke full scenario test push push-model m4 m4-model; do [ "$(ledger_milestone "$m")" = "Milestone 4" ] || return 1; done; }
check "summary: names Milestone 5 for m5-model, Milestone 4 otherwise" 'milestone_ok && [ "$(ledger_milestone m5-model)" = "Milestone 5" ]'
rc=0
# shellcheck disable=SC2030,SC2031 # the subshell is the point: the selftest's own variables stay untouched
o=$( (mode=m5-model; LEDGER=$t/l7/model-budget-m5; LEDGER_LIMIT=1; owned=("$M5"); key_sent_local=1; observe_starts) 2>&1 |
  sed 's/^\[e2e [0-9:]*\] //') || rc=$?
check "summary: the ledger line of a handed-over m5-model run counts for Milestone 5" \
  '[ "$o" = "$(printf "ledger: %s stays at its reserved 1 (the key was handed to the device)\nledger: 1 of 1 model starts counted for Milestone 5" "$M5")" ]'

# The readiness gate: readiness_class makes one call through the recording curl and classifies the bounded body with
# exact JSON types, after what the dumped response headers say. One check per case:
# <name>|<curl exit>|<status>|<class>|<body>|<dumped headers>. The body is text, a scripted form of gate_body, - (no
# body) or @NOFILE (no body, and no output file left); @CANARY is the body canary. The last field is the header dump
# (gate_head): empty, the status line alone; @NOHEAD, no header file at all; or header lines, \n between them;
# @HCANARY is the header canary. Every check also holds the recorder to account (gate_saw) and requires both files gone.
READY='{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png","jpeg","gif","webp"]}'
# The harness's own bound around the gate's curl (bounded 30 runs "timeout -k 5 30 <command>") is proven by a stand-in
# for timeout, first in PATH only for the cases that name it: it checks its own arguments (the kill-after delay 5, the bound
# 30, the command curl), marks the call for the recorder when they are exactly those, and always runs the real timeout
# with the same arguments. The command line of no other process is read.
real_timeout=$(command -v timeout)
mkdir -p "$t/bound"
{
  cat <<'EOF'
#!/usr/bin/env bash
# A stand-in for timeout, first in PATH only for the cases that name it. bounded <seconds> runs "timeout -k 5 <seconds>
# <command>": when its own arguments are exactly the harness's bound of the gate's curl (the delay 5, 30 seconds, the
# command curl) it marks the call for the curl recorder; always it runs the real timeout with the same arguments.
[ "$#" -gt 4 ] && [ "$1 $2 $3 $4" = "-k 5 30 curl" ] && export APOFIS_SELFTEST_BOUND=1
EOF
  printf 'exec %q "$@"\n' "$real_timeout"
} >"$t/bound/timeout"
chmod +x "$t/bound/timeout"
GATE_CASES=$(cat <<'EOF'
the exact READY body|0|200|READY|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png","jpeg","gif","webp"]}
READY with a 30-digit max_bytes|0|200|READY|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":123456789012345678901234567890,"types":["png"]}
READY with an unknown field holding a canary|0|200|READY|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"],"note":"@CANARY"}
READY with a duplicate member whose last value is valid|0|200|READY|{"name":"other","name":"apofis-media","protocol":2,"protocol":1,"ready":false,"ready":true,"max_bytes":10485760,"types":["png"]}
READY with an ignored member nested exactly to the app's bound (400 containers)|0|200|READY|@NEST400
a 4,096-byte body (the READY body and spaces) with exit 0|0|200|READY|@4096
404|0|404|add-on absent|-
405|0|405|add-on absent|-
401|0|401|key refused|-
404 with an empty body that left no output file|0|404|add-on absent|@NOFILE
401 with an empty body that left no output file|0|401|key refused|@NOFILE
a 200 with an empty body that left no output file|0|200|not ready or incompatible|@NOFILE
a 4,097-byte body (the READY body and spaces) with exit 0|0|200|not ready or incompatible|@4097
a 4,097-byte body (the READY body and spaces) with status 404: the size is decided before the status|0|404|not ready or incompatible|@4097
the READY body with Content-Encoding: br|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png","jpeg","gif","webp"]}|Content-Encoding: br
the READY body with Content-Encoding: gzip|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png","jpeg","gif","webp"]}|Content-Encoding: gzip
the READY body with an empty Content-Encoding|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|Content-Encoding:
the READY body with Content-Encoding: identity and then br|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|Content-Encoding: identity\nContent-Encoding: br
the READY body with Content-Encoding: gzip, identity (a list is no identity)|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|Content-Encoding: gzip, identity
the READY body with Content-Encoding: br and then identity (every field counts, not the last)|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|Content-Encoding: br\nContent-Encoding: identity
the READY body with Content-Encoding: identity twice|0|200|READY|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|Content-Encoding: identity\nContent-Encoding: identity
the READY body with a Content-Encoding: identity line that br continues|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|Content-Encoding: identity\n\tbr
the READY body with content-encoding: br (the name in lower case)|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|content-encoding: br
the READY body with 256 KiB and more of other headers|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@HUGE
a 200 whose dumped headers are empty|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@EMPTY
a 200 with dumped header lines but no status line|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@NOSTATUS
a 200 with no dumped headers left at all|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@NOHEAD
the READY body with an empty Content-Encoding line that identity continues|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|Content-Encoding:\n identity
the READY body with Content-Encoding: br, a CR CR LF line (no block end) and a status-looking line|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|Content-Encoding: br\n\r\nHTTP/1.1 200 OK
the READY body with Content-Encoding: br, the block's end and a status-looking trailer|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|Content-Encoding: br\n\nHTTP/1.1 200 OK
the READY body with a line continued after another header (a folded dump is not read)|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|X-Other: 1\n\tcontinued\nContent-Encoding: identity
a 200 whose dump holds an informational answer alone|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@ONLYEARLY
a 200 whose dump's final status is not 200|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@OTHER
a 200 whose dump is cut before the blank line|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@CUT
a 200 whose dump is closed by a CR CR LF line alone|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@CRCUT
a 200 whose dump starts with a line that is no status line|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@JUNK
the READY body with Content-Encoding: identity|0|200|READY|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png","jpeg","gif","webp"]}|Content-Encoding: identity
the READY body with Content-Encoding in capitals and blanks around it|0|200|READY|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|Content-Encoding:\tIDENTITY\t
the READY body behind an informational answer that carried Content-Encoding: br (the final one does not)|0|200|READY|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@EARLY
the READY body with other headers whose names hold the words|0|200|READY|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|X-Content-Encoding: br\nContent-Encoding-Of: gzip
the READY body with a header line that looks like a status line after Content-Encoding: br|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|Content-Encoding: br\nHTTP/1.1 200 OK: x
the READY body with 256 KiB of headers exactly (the reader's bound)|0|200|READY|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@BOUND
the READY body with an HTTP/2 style dump (no reason phrase, lower-case names)|0|200|READY|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@HTTP2
the READY body with a dump of LF line ends and no reason phrase|0|200|READY|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@LF
the READY body with an HTTP/1.0 status line|0|200|READY|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@RAW:HTTP/1.0 200 X\r\n\r\n
the READY body with an HTTP/3 status line|0|200|READY|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@RAW:HTTP/3 200 X\r\n\r\n
the READY body with an HTTP/1.2 status line (no spelling curl writes for the app's protocols)|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@RAW:HTTP/1.2 200 X\r\n\r\n
the READY body with an HTTP/2.0 status line (curl writes HTTP/2)|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@RAW:HTTP/2.0 200 X\r\n\r\n
the READY body with a status line whose version has one byte for the dot (HTTP/1x1)|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@RAW:HTTP/1x1 200 X\r\n\r\n
the READY body with a lower-case status line (http/1.1)|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@RAW:http/1.1 200 X\r\n\r\n
the READY body with a Set-Cookie line (the headers are never output)|0|200|READY|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|Set-Cookie: sid=@HCANARY; Path=/\nContent-Type: application/json
the READY body behind two informational answers (100 and 103)|0|200|READY|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@RAW:HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 103 Early Hints\r\n\r\nHTTP/1.1 200 X\r\n\r\n
the READY body with a header name of every kind of token character and a value of tabs and printable ASCII|0|200|READY|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|X-!#$%&'*+.^_`|~09az: a\tb ~!:
a closed plain 200 followed by an unterminated field|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@RAW:HTTP/1.1 200 X\r\n\r\nX-Tail: 1
a closed plain 200 followed by a second status line|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@RAW:HTTP/1.1 200 X\r\n\r\nHTTP/1.1 200 X\r\n
a closed plain 200 followed by a second final block|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@RAW:HTTP/1.1 200 X\r\n\r\nHTTP/1.1 200 X\r\n\r\n
a closed plain 200 followed by a trailer block|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@RAW:HTTP/1.1 200 X\r\n\r\nX-Tail: 1\r\n\r\n
a closed plain 200 followed by one more empty line|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@RAW:HTTP/1.1 200 X\r\n\r\n\r\n
a 101 block before the 200|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@RAW:HTTP/1.1 101 Switching Protocols\r\n\r\nHTTP/1.1 200 X\r\n\r\n
a header name with a non-ASCII letter, a dotless i, before : br|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|Content-Encod\xc4\xb1ng: br
a blank before the colon|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|X-Other : 1
a header line without a colon|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|X-Other
an empty header name|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|: 1
a byte above 0x7E in a value|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|X-Other: \xc3\xa9
a DEL byte in a value|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|X-Other: a\x7fb
a CR inside a value|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|X-Other: a\rb
a byte above 0x7E in the status line|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@RAW:HTTP/1.1 200 \xc3\xa9\r\n\r\n
a line that is no field in an informational block|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}|@RAW:HTTP/1.1 103 X\r\nbad line\r\n\r\nHTTP/1.1 200 X\r\n\r\n
404 with Content-Encoding: br: the encoding is read for a 200 only|0|404|add-on absent|-|Content-Encoding: br
401 with Content-Encoding: br: the encoding is read for a 200 only|0|401|key refused|-|Content-Encoding: br
the READY body behind a UTF-8 byte order mark|0|200|not ready or incompatible|@BOM
the READY body in UTF-16 with its byte order mark|0|200|not ready or incompatible|@UTF16
an invalid UTF-8 byte in an ignored member|0|200|not ready or incompatible|@BADUTF8
NaN in an ignored member|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"],"note":NaN}
Infinity in an ignored member|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"],"note":Infinity}
-Infinity in an ignored member|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"],"note":-Infinity}
an ignored member nested one deeper than the app's bound (401 containers)|0|200|not ready or incompatible|@NEST401
that too deep member inside a duplicate that a later one overwrites|0|200|not ready or incompatible|@DUPDEEP
a non-JSON 200|0|200|not ready or incompatible|<html>@CANARY</html>
a JSON array|0|200|not ready or incompatible|[1,2]
another name|0|200|not ready or incompatible|{"name":"other","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}
"protocol": true|0|200|not ready or incompatible|{"name":"apofis-media","protocol":true,"ready":true,"max_bytes":10485760,"types":["png"]}
"protocol": "1"|0|200|not ready or incompatible|{"name":"apofis-media","protocol":"1","ready":true,"max_bytes":10485760,"types":["png"]}
"protocol": 1.0|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1.0,"ready":true,"max_bytes":10485760,"types":["png"]}
"protocol": 1e0|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1e0,"ready":true,"max_bytes":10485760,"types":["png"]}
a 30-digit protocol|0|200|not ready or incompatible|{"name":"apofis-media","protocol":123456789012345678901234567890,"ready":true,"max_bytes":10485760,"types":["png"]}
"ready": "true"|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":"true","max_bytes":10485760,"types":["png"]}
"ready": 1|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":1,"max_bytes":10485760,"types":["png"]}
"ready": false|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":false,"max_bytes":10485760,"types":["png"]}
"max_bytes": 0|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":0,"types":["png"]}
"max_bytes": 1.0|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":1.0,"types":["png"]}
"max_bytes": true|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":true,"types":["png"]}
"types": "png"|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":"png"}
"types": ["jpeg"]|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["jpeg"]}
"types": ["png", 1]|0|200|not ready or incompatible|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png",1]}
curl exit 63 with a READY body and status 200|63|200|ping failed|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}
curl exit 28 with a READY body and status 200|28|200|ping failed|{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"]}
a 500|0|500|ping failed|-
EOF
)
tmp=$t/gate-tmp
mkdir -p "$tmp"
# gate_body <body or scripted form>: the bytes the recording curl answers with. - : none (an empty body). @4096 and @4097:
# the READY body padded with spaces to exactly that many bytes. @BOM: a UTF-8 byte order mark before it. @UTF16: the
# same object in UTF-16 with its mark. @BADUTF8: an ignored member with a byte that is no UTF-8. @NEST400 and @NEST401:
# an ignored member nested to the app's bound and one deeper (the outer object counted: 400 and 401 containers).
# @DUPDEEP: that too deep member, then a duplicate of it that overwrites it. Anything else: the text, @CANARY replaced.
gate_body() {
  local n=${1#@} deep
  case $1 in
    -) ;;
    @4096 | @4097) printf '%s%*s' "$READY" $((n - ${#READY})) '' ;;
    @BOM) printf '\xef\xbb\xbf%s' "$READY" ;;
    @UTF16) printf '\xff\xfe'; for ((n = 0; n < ${#READY}; n++)); do printf '%s\0' "${READY:n:1}"; done ;;
    @BADUTF8) printf '%s,"x":"\377"}' "${READY%\}}" ;;
    @NEST400 | @NEST401 | @DUPDEEP)
      n=399; [ "$1" = @NEST400 ] || n=400
      printf -v deep '%*s' "$n" ''; deep=${deep// /[}
      printf '%s,"x":%s%s' "${READY%\}}" "$deep" "${deep//[/]}"
      [ "$1" != @DUPDEEP ] || printf ',"x":1'
      printf '}' ;;
    *) printf '%s' "${1//@CANARY/$CANARY}" ;;
  esac
}
# gate_head <status> <dumped headers or scripted form>: what the recording curl dumps with -D for a case's last field
# (empty: the recorder's own, the status line alone). @EMPTY: an empty file. @NOSTATUS: header lines without a status
# line. @EARLY: an informational answer first, carrying Content-Encoding: br, then the final one without it. @HUGE:
# one header of 256 KiB and the lines around it, past the reader's bound of 256 KiB; @BOUND: 256 KiB in all, the bound
# itself; @HTTP2: "HTTP/2 <status> " and a lower-case name; @LF: LF line ends and no reason phrase; @ONLYEARLY: an
# informational answer alone; @OTHER: a 404 block, whatever the status; @CUT: no blank line at the end; @CRCUT: a
# line of two CRs where the blank line belongs; @JUNK: another line and a blank one before the status line;
# @RAW:<text>: that text as the whole dump, nothing added (\r, \n, \t and \x escapes in it). Anything
# else: the status line, then those header lines (\n between them, \t in them), each ending in CRLF and a blank line
# last, as curl writes them; @HCANARY is replaced.
gate_head() {
  local status=$1 x=${2//@HCANARY/$HCANARY}
  case $2 in
    @EMPTY) ;;
    @NOSTATUS) printf 'Content-Type: application/json\r\n\r\n' ;;
    @EARLY) printf 'HTTP/1.1 103 Early Hints\r\nContent-Encoding: br\r\nLink: </x.css>; rel=preload\r\n\r\nHTTP/1.1 %s X\r\n\r\n' "$status" ;;
    @HUGE) printf 'HTTP/1.1 %s X\r\nX-Pad: %s\r\n\r\n' "$status" "$(head -c 262144 /dev/zero | tr '\0' a)" ;;
    @BOUND) printf 'HTTP/1.1 %s X\r\nX-Pad: %s\r\n\r\n' "$status" "$(head -c $((262144 - 24 - ${#status})) /dev/zero | tr '\0' a)" ;;
    @HTTP2) printf 'HTTP/2 %s \r\ncontent-encoding: Identity\r\n\r\n' "$status" ;;
    @LF) printf 'HTTP/1.1 %s\nContent-Encoding: identity\n\n' "$status" ;;
    @ONLYEARLY) printf 'HTTP/1.1 100 Continue\r\n\r\n' ;;
    @OTHER) printf 'HTTP/1.1 404 X\r\n\r\n' ;;
    @CUT) printf 'HTTP/1.1 %s X\r\nContent-Type: application/json\r\n' "$status" ;;
    @CRCUT) printf 'HTTP/1.1 %s X\r\n\r\r\n' "$status" ;;
    @JUNK) printf 'junk\r\n\r\nHTTP/1.1 %s X\r\n\r\n' "$status" ;;
    @RAW:*) printf '%b' "${x#@RAW:}" ;;
    *) printf 'HTTP/1.1 %s X\r\n' "$status"; printf '%b\r\n' "${x//$'\\n'/$'\r\n'}"; printf '\r\n' ;;
  esac
}
# gate_script <curl exit> <status> <body or scripted form> [<dumped headers or scripted form> [<the run's temp directory>]]:
# what the recording curl answers the gate's next call with, and the argument array that call must have (gate_want).
# Sets bytes to the scripted body's size (0 for none).
gate_script() {
  bytes=0
  rm -f "$t/curl.body" "$t/curl.status" "$t/curl.exit" "$t/curl.nofile" "$t/curl.noread" "$t/curl.head" "$t/curl.nohead" "$t/curl.want"
  case $3 in @NOFILE) : >"$t/curl.nofile" ;; -) ;; *) gate_body "$3" >"$t/curl.body"; bytes=$(wc -c <"$t/curl.body") ;; esac
  case ${4:-} in @NOHEAD) : >"$t/curl.nohead" ;; '') ;; *) gate_head "$2" "$4" >"$t/curl.head" ;; esac
  gate_want "${5:-$tmp}" >"$t/curl.want"
  printf '%s' "$2" >"$t/curl.status"
  printf '%s\n' "$1" >"$t/curl.exit"
}
# gate_want <dir>: the one argument array the gate's request must have, one argument per line, its two files in <dir>, the
# run's temp directory: -q first, both time bounds (the harness's own timeout, around curl, and -m 20), the proxy bypass,
# the body bound, the output file, the header dump file, the status format, the key's header file, the request for an
# unencoded body and the loopback URL of the ping route. The key travels in a header file that is a process substitution,
# so its line is @DEVFD: any descriptor's number. The recorder compares a call's real arguments with these lines, one by
# one; nothing splits a flattened line on blanks.
gate_want() {
  printf '%s\n' -q -s -m 20 --noproxy '*' --max-filesize 4097 -o "$1/ping" -D "$1/ping.headers" -w '%{http_code}' -H @DEVFD \
    -H 'Accept-Encoding: identity' "http://127.0.0.1:$HERMES_PORT/apofis-media/v1/ping"
}
# shellcheck disable=SC2329 # invoked by check
gate_gone() { [ ! -e "$tmp/ping" ] && [ ! -e "$tmp/ping.headers" ]; } # the gate removed its body file and its header file
# gate_saw <curl calls before> <bytes>: the recorder saw exactly one more call since, and its line is "<bytes> key
# bound ok": the call wrote the scripted body to the output file; its header file held the fake key (the recorder's
# fixed flag: the key itself is never logged); the harness's own timeout started it (the stand-in's mark); and the
# recorder found its real argument array equal to the gate's one request, line by line of curl.want (gate_want), an
# argument with a space in it being one argument. The comparison is the recorder's: no flattened line is split here.
# shellcheck disable=SC2329 # invoked by check
gate_saw() {
  [ "$(rec_calls curl)" = "$(($1 + 1))" ] && [ "$(rec_lines "$t/curl.seen")" = "$(($1 + 1))" ] && [ "$(tail -n1 "$t/curl.seen")" = "$2 key bound ok" ]
}
# gate_case <name> <curl exit> <status> <class> <body or scripted form> [<dumped headers>]: scripts the recording curl
# and runs the gate once, the timeout stand-in first in PATH. Its whole output is the verdict line (READY answers 0,
# anything else 1); both files are gone; the recorder saw exactly the gate's one request and wrote the scripted body
# (with @NOFILE it left no file).
gate_case() {
  local erc=1
  rm -f "$tmp/ping" "$tmp/ping.headers"
  gate_script "$2" "$3" "$5" "${6:-}"
  before=$(rec_calls curl)
  gate_calls=$((gate_calls + 1))
  [ "$4" != READY ] || erc=0
  rc=0
  # shellcheck disable=SC2030,SC2031 # the subshell is the point: the stand-in is in PATH for the gate's call alone
  o=$( (PATH=$t/bound:$PATH; readiness_class; echo "rc=$? class=$gate_class") 2>&1 | sed 's/^\[e2e [0-9:]*\] //') || rc=$?
  gate_out+=$o$'\n'
  check "gate: $1: $4" "[ \"\$o\" = 'rc=$erc class=$4' ] && gate_gone && gate_saw \"\$before\" $bytes"
}
gate_out=''
HCANARY=canary-head-4e8a2c # a header canary: no output of the gate may hold it
check "fixtures: the @BOUND dump is 256 KiB in all and the @HUGE dump is larger" '[ "$(gate_head 200 @BOUND | wc -c)" = 262144 ] && [ "$(gate_head 200 @HUGE | wc -c)" -gt 262144 ]'
while IFS='|' read -r name xit status class body head; do
  [ -n "$name" ] || continue
  gate_case "$name" "$xit" "$status" "$class" "$body" "$head"
done <<<"$GATE_CASES"
check "gate: every case printed its class alone; no gate output holds a canary or the key" \
  'lacks "$gate_out" "$CANARY" && lacks "$gate_out" "$HCANARY" && lacks "$gate_out" "$key" && [ "$(grep -c "^rc=" <<<"$gate_out")" = "$(grep -c . <<<"$GATE_CASES")" ]'
# A temp directory whose path holds a space: the gate's two files are one argument each still, and the recorder's
# comparison, argument by argument, sees them so (a check that split a flattened line on blanks would fail here).
mkdir "$t/space dir"
tmp="$t/space dir"
gate_case "the exact READY body, the temp directory's path holding a space" 0 200 READY "$READY"
tmp=$t/gate-tmp
rmdir "$t/space dir"

# gate_and_reserve, as main runs it once ledger_for has set the ledger: a spy stands in for the reservation and only
# records its arguments (owned is production's to set). <mode> <curl exit> <status> <class> <body or scripted form>
# [<a helper that fails, or a marker> [<dumped headers>]]. A private fake, for this one call alone: wc answers nothing
# (wc) or what is no number (number); rm fails (rm), fails noisily for both files (noisyrm), or fails noisily for the
# header file alone after removing the body (header); wc fails noisily (noisywc). A noisy fake prints the path canary
# beside a file's name. The marker noread has the recorder leave its output file unreadable.
gate_run() {
  rm -f "$tmp/ping" "$tmp/ping.headers" "$t/spy"
  gate_script "$2" "$3" "$5" "${7:-}"
  # shellcheck disable=SC2034 # read by check
  before=$(rec_calls curl)
  [ "$1" != m5-model ] || gate_calls=$((gate_calls + 1))
  rc=0; o=$( (
    # shellcheck disable=SC2031 # owned is read at the subshell's exit, where it was set
    trap 'echo "owned=${owned[*]} rc=$?"' EXIT
    # shellcheck disable=SC2030,SC2031 # the subshell is the point: main's own variables stay untouched
    mode=$1 LEDGER=$t/gate/model-budget-m4 LEDGER_LIMIT=10 run_id=$R1 gate_class='' PATH=$t/bound:$PATH # the timeout stand-in, for the gate's call
    # shellcheck disable=SC2030,SC2031 # the subshell is the point: main's own variables stay untouched
    if [ "$mode" = m5-model ]; then models=("$M5"); else models=("${M4_MODEL[@]}"); fi
    owned=()
    ledger_for "$mode"
    # shellcheck disable=SC2329 # called by gate_and_reserve
    ledger_reserve() { printf '%s\n' "$*" >>"$t/spy"; } # the spy: it records the call and owns nothing
    # A private failing fake, for this one call alone.
    # shellcheck disable=SC2329 # called by readiness_class
    case ${6:-} in
      wc) wc() { return 1; } ;;
      number) wc() { echo "not a number"; } ;;
      rm) rm() { return 1; } ;;
      header) rm() { echo "rm: cannot remove '$3': $PATH_CANARY" >&2; command rm -f -- "$2"; return 1; } ;;
      noisywc) wc() { echo "wc: cannot open '$tmp/ping': $PATH_CANARY" >&2; return 1; } ;;
      noisyrm) rm() { echo "rm: cannot remove '$*': $PATH_CANARY" >&2; return 1; } ;;
      noread) : >"$t/curl.noread" ;;
    esac
    gate_and_reserve
  ) 2>&1 | sed 's/^\[e2e [0-9:]*\] //') || rc=$?
}
gate_run m5-model 0 200 READY '{"name":"apofis-media","protocol":1,"ready":true,"max_bytes":10485760,"types":["png"],"note":"@CANARY"}'
check "gate order: READY reserves exactly once, with the m5 ledger and limit 1, under one line naming the class" \
  '[ "$rc" = 0 ] && [ "$o" = "$(printf "readiness gate: READY\nledger: reserved %s=1 (0 of 1 counted)\nowned=%s rc=0" "$M5" "$M5")" ] && [ "$(cat "$t/spy")" = "$t/gate/model-budget-m5 1 $R1 $M5=1" ] && gate_gone && lacks "$o" "$CANARY" && lacks "$o" "$HCANARY" && lacks "$o" "$key" && gate_saw "$before" "$bytes"'
while IFS='|' read -r name xit status class body head; do
  [ -n "$name" ] && [ "$class" != READY ] || continue
  gate_run m5-model "$xit" "$status" "$class" "$body" '' "$head"
  want=$(printf 'FAILED: readiness gate: %s, nothing reserved, no model started\nowned= rc=1' "$class")
  check "gate order: $name: the function fails, the reservation is never asked, owned stays empty, both files are gone" \
    "[ \"\$rc\" != 0 ] && [ \"\$o\" = \"\$want\" ] && [ ! -e \"$t/spy\" ] && gate_gone && lacks \"\$o\" \"\$CANARY\" && lacks \"\$o\" \"\$HCANARY\" && lacks \"\$o\" \"\$key\" && gate_saw \"\$before\" \$bytes"
done <<<"$GATE_CASES"
# A size that cannot be read, and a body file or the header file that cannot be removed, are each "ping failed",
# whatever the body and the status say, and reserve nothing. The fakes are private to the one call. Nothing the gate
# prints names a file: a helper that fails noisily (its diagnostic names the file and holds the path canary), a body
# file that cannot be opened (the shell's own diagnostic would name it) and a removal that fails noisily leave neither
# the canary nor the path in the output.
PATH_CANARY=canary-path-6b4c8e # what a noisy helper's diagnostic carries beside the path
want=$(printf 'FAILED: readiness gate: ping failed, nothing reserved, no model started\nowned= rc=1')
gate_run m5-model 0 200 READY "$READY" wc
check "gate order: a size read that fails: ping failed, the reservation is never asked, owned stays empty, both files are gone" \
  '[ "$rc" != 0 ] && [ "$o" = "$want" ] && [ ! -e "$t/spy" ] && gate_gone && gate_saw "$before" "$bytes"'
gate_run m5-model 0 200 READY @4097 wc
check "gate order: a size read that fails on a 4,097-byte body: ping failed, nothing reserved (the reader never sees that body)" \
  '[ "$rc" != 0 ] && [ "$o" = "$want" ] && [ ! -e "$t/spy" ] && gate_gone && gate_saw "$before" "$bytes"'
gate_run m5-model 0 200 READY "$READY" number
check "gate order: a size that is no number: ping failed, nothing reserved" \
  '[ "$rc" != 0 ] && [ "$o" = "$want" ] && [ ! -e "$t/spy" ] && gate_gone && gate_saw "$before" "$bytes"'
gate_run m5-model 0 200 READY "$READY" noisywc
check "gate order: a size read by a helper that fails noisily, naming the body file: ping failed, nothing reserved, no canary and no path in the output" \
  '[ "$rc" != 0 ] && [ "$o" = "$want" ] && [ ! -e "$t/spy" ] && gate_gone && gate_saw "$before" "$bytes" && lacks "$o" "$PATH_CANARY" && lacks "$o" "$tmp"'
gate_run m5-model 0 200 READY "$READY" noread
check "gate order: a body file that cannot be opened (the shell's own diagnostic would name it): ping failed, nothing reserved, no path in the output" \
  '[ "$rc" != 0 ] && [ "$o" = "$want" ] && [ ! -e "$t/spy" ] && gate_gone && gate_saw "$before" "$bytes" && lacks "$o" "$tmp"'
gate_run m5-model 0 200 READY "$READY" rm
check "gate order: a body file and a header file that cannot be removed: ping failed, nothing reserved (both stay for the cleanup)" \
  '[ "$rc" != 0 ] && [ "$o" = "$want" ] && [ ! -e "$t/spy" ] && [ -e "$tmp/ping" ] && [ -e "$tmp/ping.headers" ] && gate_saw "$before" "$bytes"'
command rm -f "$tmp/ping" "$tmp/ping.headers"
gate_run m5-model 0 200 READY "$READY" noisyrm
check "gate order: a removal that fails noisily for both files: ping failed, nothing reserved, no canary and no path in the output" \
  '[ "$rc" != 0 ] && [ "$o" = "$want" ] && [ ! -e "$t/spy" ] && [ -e "$tmp/ping" ] && [ -e "$tmp/ping.headers" ] && gate_saw "$before" "$bytes" && lacks "$o" "$PATH_CANARY" && lacks "$o" "$tmp"'
command rm -f "$tmp/ping" "$tmp/ping.headers"
gate_run m5-model 0 200 READY "$READY" header
check "gate order: a removal that fails for the header file alone: ping failed, nothing reserved, no canary in the output (the body file is gone, the header file stays)" \
  '[ "$rc" != 0 ] && [ "$o" = "$want" ] && [ ! -e "$t/spy" ] && [ ! -e "$tmp/ping" ] && [ -e "$tmp/ping.headers" ] && gate_saw "$before" "$bytes" && lacks "$o" "$PATH_CANARY"'
command rm -f "$tmp/ping.headers"
# The fallback cleanup, as main runs it: the gate's own removal failed, so its two files are still there when the run
# dies at the gate, and the cleanup (main's EXIT trap) removes them. gate_fallback <which rm>: gate fails in the gate
# alone; noisy fails everywhere, printing the canary and every name. The temp directory is the fixture's own; the timeout
# stand-in is first in PATH for the gate's call alone.
gate_fallback() {
  mkdir -p "$t/fallback"
  command rm -f "$t/fallback/ping" "$t/fallback/ping.headers" "$t/fallback/wd"
  gate_script 0 200 "$READY" '' "$t/fallback"
  # shellcheck disable=SC2034 # read by check
  before=$(rec_calls curl)
  gate_calls=$((gate_calls + 1))
  rc=0; o=$( (
    trap local_cleanup EXIT # the run dies at the gate: the cleanup runs as after main
    # shellcheck disable=SC2030,SC2031,SC2034 # the subshell is the point: main's own variables stay untouched; local_cleanup reads them
    mode=m5-model LEDGER=$t/gate/model-budget-m4 LEDGER_LIMIT=10 run_id=$R1 gate_class='' models=("$M5") owned=() model_capable=''
    tmp=$t/fallback
    ledger_for "$mode"
    # shellcheck disable=SC2329 # the spy (never asked: the gate refuses)
    ledger_reserve() { printf '%s\n' "$*" >>"$t/spy"; } # the spy: it records the call and owns nothing
    # shellcheck disable=SC2329 # the private fake, called by the gate and by the cleanup
    case $1 in
      gate) rm() { [ "${FUNCNAME[1]}" != readiness_class ] || return 1; command rm "$@"; } ;;
      noisy) rm() { echo "rm: cannot remove '$*': $PATH_CANARY" >&2; return 1; } ;;
    esac
    # shellcheck disable=SC2030,SC2031 # the subshell is the point: the stand-in is in PATH for the gate's call alone
    (PATH=$t/bound:$PATH; gate_and_reserve)
  ) 2>&1 | sed 's/^\[e2e [0-9:]*\] //') || rc=$?
}
# shellcheck disable=SC2034 # read by check
want=$(printf 'FAILED: readiness gate: ping failed, nothing reserved, no model started\nsessions: the key never left this host, so the app created none')
gate_fallback gate
check "fallback cleanup: the gate could not remove its files, the cleanup does, printing nothing: no path in the output, the temp directory gone, nothing reserved" \
  '[ "$rc" != 0 ] && [ "$o" = "$want" ] && [ ! -e "$t/fallback" ] && [ ! -e "$t/spy" ] && lacks "$o" "$PATH_CANARY" && gate_saw "$before" "$bytes"'
# shellcheck disable=SC2034 # read by check (evaluated)
kept_line="FAILED: could not remove the run's temp directory (its name is not printed): a file of this run is still in it; remove the directory by hand"
gate_fallback noisy
check "fallback cleanup: a removal that fails noisily there too: one fixed line, neither canary nor path in the output, the run fails, the files stay" \
  '[ "$rc" != 0 ] && [ "$o" = "$(printf "%s\n%s" "$want" "$kept_line")" ] && [ -e "$t/fallback/ping" ] && [ -e "$t/fallback/ping.headers" ] && [ ! -e "$t/spy" ] && lacks "$o" "$PATH_CANARY" && lacks "$o" "$t/fallback" && gate_saw "$before" "$bytes"'
command rm -f "$t/fallback/ping" "$t/fallback/ping.headers" "$t/fallback/wd"
rmdir "$t/fallback"
# The cleanup's own verdict (the run above fails at the gate anyway): in --m5-model a temp directory that stays, here for
# a file the cleanup does not know, fails it under the fixed line; kept push evidence is the one reason it may stay. Every
# other selection keeps main's exit status (no failure). No selection prints the temp directory's path any more: main's
# rmdir printed its own diagnostic, which named it.
# end_stays <selection> <keep_push>
end_stays() {
  # shellcheck disable=SC2030,SC2031,SC2034 # the subshell is the point: main's own variables stay untouched; end_local reads them
  rc=0; o=$( (mode=$1 tmp=$t/stays incoming='' wd_pid='' push_dir='' keep_push=$2; end_local) 2>&1 | sed 's/^\[e2e [0-9:]*\] //') || rc=$?
}
mkdir "$t/stays"
: >"$t/stays/other"
end_stays m5-model ''
check "end_local, m5-model: a temp directory that stays fails the cleanup under one fixed line, its name not printed" \
  '[ "$rc" = 1 ] && [ "$o" = "$kept_line" ] && [ -e "$t/stays/other" ]'
end_stays m5-model 1
check "end_local, m5-model: with kept push evidence the temp directory stays without a line or a failure" \
  '[ "$rc" = 0 ] && [ -z "$o" ] && [ -e "$t/stays/other" ]'
# shellcheck disable=SC2329 # invoked by check
others_stay() { local m; for m in smoke full scenario test push push-model m4 m4-model; do end_stays "$m" ''; [ "$rc" = 0 ] && [ -z "$o" ] || return 1; done; }
check "end_local, every other selection: a temp directory that stays changes no exit status and prints nothing" \
  'others_stay && [ -e "$t/stays/other" ]'
command rm -f "$t/stays/other"
rmdir "$t/stays"
# The budget refusal: the real reservation through gate_and_reserve, in a ledger directory whose name is the path canary.
# budget_run <selection> [noisytotal: the count after the reservation fails noisily] [<the ledger's limit before
# ledger_for>: 1 unless given, so that no variable of the environment decides (m5-model sets its own)]
budget_run() {
  gate_script 0 200 "$READY"
  [ "$1" != m5-model ] || gate_calls=$((gate_calls + 1))
  rc=0; o=$( (
    # shellcheck disable=SC2031 # owned is read at the subshell's exit, where it was set
    trap 'echo "owned=${owned[*]} rc=$?"' EXIT
    # shellcheck disable=SC2030,SC2031 # the subshell is the point: main's own variables stay untouched
    mode=$1 LEDGER=$t/$PATH_CANARY/model-budget-m4 LEDGER_LIMIT=${3:-1} run_id=$R2 gate_class='' PATH=$t/bound:$PATH
    # shellcheck disable=SC2030,SC2031 # the subshell is the point: main's own variables stay untouched
    if [ "$mode" = m5-model ]; then models=("$M5"); else models=("${M4_MODEL[@]}"); fi
    owned=()
    ledger_for "$mode"
    # shellcheck disable=SC2329 # called by gate_and_reserve
    [ "${2:-}" != noisytotal ] || ledger_total() { echo "awk: cannot open $LEDGER" >&2; return 1; }
    gate_and_reserve
  ) 2>&1 | sed 's/^\[e2e [0-9:]*\] //') || rc=$?
}
mkdir "$t/$PATH_CANARY"
full="reserve $R1 $M5 1"
printf '%s\n' "$full" >"$t/$PATH_CANARY/model-budget-m5"
# shellcheck disable=SC2034 # read by check
want=$(printf 'readiness gate: READY\nFAILED: ledger: reserving %s=1 would pass 1 model starts, or model-budget-m5 is unreadable or ambiguous; nothing started\nowned= rc=1' "$M5")
budget_run m5-model
check "budget, m5-model: a start already counted: the refusal names the ledger by its file name and the limit, no canary in the output, nothing appended" \
  '[ "$rc" != 0 ] && [ "$o" = "$want" ] && lacks "$o" "$PATH_CANARY" && [ "$(cat "$t/$PATH_CANARY/model-budget-m5")" = "$full" ]'
command rm -f "$t/$PATH_CANARY/model-budget-m5.lock"
mkdir "$t/$PATH_CANARY/model-budget-m5.lock"
budget_run m5-model
check "budget, m5-model: a lock file that cannot be opened (the shell's diagnostic would name it): the same refusal, no canary in the output" \
  '[ "$rc" != 0 ] && [ "$o" = "$want" ] && lacks "$o" "$PATH_CANARY" && [ "$(cat "$t/$PATH_CANARY/model-budget-m5")" = "$full" ]'
rmdir "$t/$PATH_CANARY/model-budget-m5.lock"
command rm -f "$t/$PATH_CANARY/model-budget-m5"
budget_run m5-model noisytotal
check "budget, m5-model: a count after the reservation that fails noisily, naming the ledger: reserved and appended, the count unknown, no canary in the output" \
  '[ "$rc" = 0 ] && [ "$o" = "$(printf "readiness gate: READY\nledger: reserved %s=1 (unknown of 1 counted)\nowned=%s rc=0" "$M5" "$M5")" ] && lacks "$o" "$PATH_CANARY" && [ "$(cat "$t/$PATH_CANARY/model-budget-m5")" = "reserve $R2 $M5 1" ]'
command rm -f "$t/$PATH_CANARY/model-budget-m4" "$t/$PATH_CANARY/model-budget-m4.lock"
budget_run m4-model noisytotal 10
check "budget, m4-model: a count after the reservation that fails keeps main's line, the diagnostic and the empty place (control)" \
  '[ "$rc" = 0 ] && [ "$o" = "$(printf "awk: cannot open %s\nledger: reserved %s ( of 10 counted)\nowned=%s rc=0" "$t/$PATH_CANARY/model-budget-m4" "${b4[*]}" "${M4_MODEL[*]}")" ]'
command rm -f "$t/$PATH_CANARY/model-budget-m4.lock"
printf '%s\n' "$full" >"$t/$PATH_CANARY/model-budget-m4"
budget_run m4-model
check "budget, m4-model: the refusal keeps its text, the ledger's path in it (control)" \
  '[ "$rc" != 0 ] && [ "$o" = "$(printf "FAILED: ledger: reserving %s would pass 1 model starts, or %s is unreadable or ambiguous; nothing started\nowned= rc=1" "${b4[*]}" "$t/$PATH_CANARY/model-budget-m4")" ]'
command rm -f "$t/$PATH_CANARY/model-budget-m4.lock"
mkdir "$t/$PATH_CANARY/model-budget-m4.lock"
budget_run m4-model
check "budget, m4-model: the reservation's own diagnostic still prints (control)" \
  '[ "$rc" != 0 ] && has "$o" "model-budget-m4.lock: " && has "$o" "owned= rc=1"'
rmdir "$t/$PATH_CANARY/model-budget-m4.lock"
# The cleanup's release and count of that ledger, through main's EXIT trap after a reservation whose key never left, in
# the same canary directory. settle_run <selection> <release: the lock path is a directory, so the shell's own diagnostic
# names it | count: the count after the release fails noisily>
settle_run() {
  local f=$t/$PATH_CANARY/model-budget-m4
  [ "$1" != m5-model ] || f=$t/$PATH_CANARY/model-budget-m5
  command rm -f "$f" "$f.lock"
  mkdir -p "$t/settle"
  rc=0; o=$( (
    # shellcheck disable=SC2030,SC2031,SC2034 # the subshell is the point: main's own variables stay untouched; local_cleanup reads them
    mode=$1 LEDGER=$t/$PATH_CANARY/model-budget-m4 LEDGER_LIMIT=10 run_id=$R2 key='' key_sent_local='' model_capable='' tmp=$t/settle
    if [ "$mode" = m5-model ]; then owned=("$M5"); else owned=("${M4_MODEL[0]}"); fi
    ledger_for "$mode"
    ledger_reserve "$LEDGER" "$LEDGER_LIMIT" "$run_id" "${owned[0]}=1"
    # shellcheck disable=SC2329 # the stub is called by the cleanup
    case $2 in
      release) command rm -f "$LEDGER.lock"; mkdir "$LEDGER.lock" ;;
      count) ledger_total() { echo "awk: cannot open $LEDGER" >&2; return 1; } ;;
    esac
    trap local_cleanup EXIT
  ) 2>&1 | sed 's/^\[e2e [0-9:]*\] //') || rc=$?
  [ "$2" != release ] || rmdir "$f.lock"
}
settle_run m5-model release
check "cleanup, m5-model: a release that fails with the shell's own diagnostic (it would name the lock file): the fixed line alone, no canary in the output, the start stays counted" \
  '[ "$rc" = 1 ] && [ "$o" = "FAILED: ledger: could not release the reservation of $M5" ] && lacks "$o" "$PATH_CANARY" && [ "$(ledger_total "$t/$PATH_CANARY/model-budget-m5")" = 1 ]'
settle_run m5-model count
check "cleanup, m5-model: a count after the release that fails noisily, naming the ledger: released, the count unknown, no canary in the output" \
  '[ "$rc" = 0 ] && [ "$o" = "$(printf "ledger: %s released (the key never left this host)\nledger: unknown of 1 model starts counted for Milestone 5" "$M5")" ] && lacks "$o" "$PATH_CANARY" && [ "$(ledger_total "$t/$PATH_CANARY/model-budget-m5")" = 0 ]'
settle_run m4-model release
check "cleanup, m4-model: the release's own diagnostic still prints before the fixed line (control: as on main)" \
  '[ "$rc" = 1 ] && [ "$(lines_of "$o")" = 2 ] && has "$(head -n1 <<<"$o")" "$t/$PATH_CANARY/model-budget-m4.lock: " && [ "$(tail -n1 <<<"$o")" = "FAILED: ledger: could not release the reservation of ${M4_MODEL[0]}" ]'
settle_run m4-model count
check "cleanup, m4-model: the count's own diagnostic still prints (control: as on main)" \
  '[ "$rc" = 0 ] && [ "$o" = "$(printf "ledger: %s released (the key never left this host)\nawk: cannot open %s\nledger: unknown of 10 model starts counted for Milestone 4" "${M4_MODEL[0]}" "$t/$PATH_CANARY/model-budget-m4")" ]'
gate_run m4-model 0 200 READY -
check "gate order: m4-model reserves its four methods once and never asks the gate" \
  '[ "$rc" = 0 ] && [ "$(cat "$t/spy")" = "$t/gate/model-budget-m4 10 $R1 ${b4[*]}" ] && lacks "$o" "readiness gate" && [ "$(rec_calls curl)" = "$gate_calls" ]'

# main itself, in a subshell, up to its first action on the emulator host (stage 0): the ledger is chosen before the
# host lock is taken, the key is read, the gate runs under that lock, then the reservation. A fake key file in the
# private HOME stands in for the real one, with a value other than the fake key the selftest itself holds: main starts
# with no key, and the gate's stand-in notes only whether the key it finds equals the file's (never the value). The
# lock, the gate and the reservation only record their turn; the spy owns nothing: owned is production's to set.
mkdir -p "$HOME/.hermes"
MAIN_KEY=SELFTESTfileKEY0123456789abcdef0123456789abcdef # the fake key file's value: another fake key, never the real one
printf 'API_SERVER_KEY=%s\n' "$MAIN_KEY" >"$HOME/.hermes/.env"
main_order() { # <selection>
  (
    # shellcheck disable=SC2030 # the subshell is the point: the selftest's own variables stay untouched
    LEDGER=$t/main/model-budget-m4 LEDGER_LIMIT=10 mode='' arg='' XDG_RUNTIME_DIR=$t/xdg key=''
    # shellcheck disable=SC2329 # called by main and by the cleanup's ledger locks
    flock() { # main's own call (the host lock, -n) records its turn with the ledger it finds; a ledger lock does not
      local r=0
      command flock "$@" || r=$?
      [ "$1" != -n ] || echo "lock $LEDGER $LEDGER_LIMIT" >>"$t/order"
      return "$r"
    }
    # shellcheck disable=SC2329 # called by main
    readiness_class() {
      local held=yes k=other
      if ( exec 7>"$t/xdg/apofis-e2e.lock"; command flock -n 7 ); then held=no; fi
      [ "$key" != "$MAIN_KEY" ] || k='read'
      echo "gate key=$k lock-held=$held" >>"$t/order"
      gate_class=READY
      return "${GATE_ANSWER:-0}"
    }
    # shellcheck disable=SC2329,SC2030,SC2031 # called by main; the subshell is the point
    ledger_reserve() { # records its turn and, like the real one, writes the ledger the cleanup releases; it owns nothing
      local m
      echo "reserve ${LEDGER##*/} $2" >>"$t/order"
      mkdir -p "${LEDGER%/*}"
      for m in "${models[@]}"; do printf 'reserve %s %s 1\n' "$run_id" "$m" >>"$LEDGER"; done
    }
    # shellcheck disable=SC2329 # called by main
    take_lock() { echo "stage 0" >>"$t/order"; exit 0; }
    run_selection "$1"
  ) >/dev/null 2>&1
}
: >"$t/order"
rc=0; GATE_ANSWER=0 main_order --m5-model || rc=$?
check "main, --m5-model with a READY add-on: the ledger chosen, the host lock taken, the key read, the gate asked under the lock, one reservation, then stage 0" \
  '[ "$rc" = 0 ] && [ "$(cat "$t/order")" = "$(printf "lock %s\n%s\nreserve model-budget-m5 1\nstage 0" "$t/main/model-budget-m5 1" "gate key=read lock-held=yes")" ]'
: >"$t/order"
rc=0; GATE_ANSWER=1 main_order --m5-model || rc=$?
check "main, --m5-model with a refusing add-on: the run ends at the gate, nothing reserved, stage 0 never reached" \
  '[ "$rc" != 0 ] && [ "$(cat "$t/order")" = "$(printf "lock %s\n%s" "$t/main/model-budget-m5 1" "gate key=read lock-held=yes")" ]'
: >"$t/order"
rc=0; main_order --m4-model || rc=$?
check "main, --m4-model: no gate asked; its four methods reserved once, in the injected ledger" \
  '[ "$rc" = 0 ] && [ "$(cat "$t/order")" = "$(printf "lock %s\nreserve model-budget-m4 10\nstage 0" "$t/main/model-budget-m4 10")" ]'
# --m5-model's port: the gate's request carries the key to a URL that holds HERMES_PORT, so a value that is no port number
# could name another host. The public input alone is driven: the script is sourced again with APOFIS_HERMES_PORT set or
# unset, so that its own first lines make HERMES_PORT. Then main itself, with the real gate and the recording curl
# (scripted READY for the port the input should give); the order file notes a read of the key file, a reservation and
# stage 0. main_port <selection> [<value of APOFIS_HERMES_PORT>; none: unset]
main_port() {
  HERMES_PORT=${2:-8642} gate_script 0 200 "$READY" # unset and empty are both the default
  # shellcheck disable=SC2034 # read by check
  before=$(rec_calls curl)
  : >"$t/order"
  command rm -f "$t/port/model-budget-m4" "$t/port/model-budget-m5"
  rc=0; o=$( (
    if [ "$#" -gt 1 ]; then export APOFIS_HERMES_PORT=$2; else unset APOFIS_HERMES_PORT; fi
    # shellcheck source=/dev/null # followed at the top; following it again here would mark all its variables as the subshell's
    APOFIS_E2E_HOST=emulator.example APOFIS_E2E_LIB=1 source "$here/run-e2e.sh"
    # shellcheck disable=SC2030,SC2031 # the subshell is the point: the selftest's own variables stay untouched
    LEDGER=$t/port/model-budget-m4 LEDGER_LIMIT=10 XDG_RUNTIME_DIR=$t/xdg
    # shellcheck disable=SC2329 # called by main for the key
    grep() { case $* in */.hermes/.env) echo "key read" >>"$t/order" ;; esac; command grep "$@"; }
    # shellcheck disable=SC2329,SC2030,SC2031 # called by main; the subshell is the point
    ledger_reserve() { # records its turn and writes the ledger the cleanup releases
      local m
      echo "reserve ${LEDGER##*/} $2" >>"$t/order"
      mkdir -p "${LEDGER%/*}"
      for m in "${models[@]}"; do printf 'reserve %s %s 1\n' "$run_id" "$m" >>"$LEDGER"; done
    }
    # shellcheck disable=SC2329 # called by main
    take_lock() { echo "stage 0" >>"$t/order"; exit 0; }
    run_selection "$1"
  ) 2>&1 | sed 's/^\[e2e [0-9:]*\] //') || rc=$?
}
# shellcheck disable=SC2034 # read by check
port_text='FAILED: APOFIS_HERMES_PORT is not a port number from 1 to 65535 (its value is not shown); nothing reserved, no model started'
# A host in the value, below and above the range, a blank, an embedded line feed, twenty digits that wrap to 8642 in
# 64 bits, and a valid port padded past five digits.
for port in '8642@other.invalid' 0 65536 '8642 ' $'8642\n8642' 18446744073709560258 008642; do
  main_port --m5-model "$port"
  check "port, --m5-model: ${port@Q} is refused under the fixed text: no key read, no call, nothing reserved" \
    '[ "$rc" != 0 ] && [ "$o" = "$port_text" ] && [ "$(rec_calls curl)" = "$before" ] && [ ! -s "$t/order" ] && [ ! -e "$t/port/model-budget-m5" ]'
done
# port_passes <a spelling of the port the input names> [<value of APOFIS_HERMES_PORT>; none: unset]: the key read, one
# ping to the literal loopback host and the ping route, its port the number the input names, spelled as given or as a
# plain decimal (a padded 08642 may reach the URL as 08642 or as 8642), and one reservation.
# shellcheck disable=SC2329 # invoked by check
port_ping() { [[ $1 == *" http://127.0.0.1:$2/apofis-media/v1/ping" || $1 == *" http://127.0.0.1:$3/apofis-media/v1/ping" ]]; } # under either spelling
port_passes() {
  local url=$1 v=unset plain spellings
  plain=$((10#$url))
  shift
  [ "$#" = 0 ] || v=${1@Q}
  spellings=$url
  [ "$url" = "$plain" ] || spellings+=" or $plain"
  main_port --m5-model "$@"
  gate_calls=$((gate_calls + 1))
  check "port, --m5-model: $v passes as $spellings: the key read, one ping to that loopback port, one reservation" \
    '[ "$rc" = 0 ] && [ "$(rec_calls curl)" = "$((before + 1))" ] && port_ping "$(tail -n1 "$t/curl.calls")" "$url" "$plain" && [ "$(cat "$t/order")" = "$(printf "key read\nreserve model-budget-m5 1\nstage 0")" ]'
}
# Unset and empty are the default; 1 and 65535 are the range's ends. The padded 08642 names the default port, so a helper
# that dropped the override and asked the default port would pass it: the padded 08643 (8643) does not.
port_passes 8642
port_passes 8642 ''
for port in 1 8642 08642 08643 65535; do port_passes "$port" "$port"; done
main_port --m4-model '8642@other.invalid'
check "port, --m4-model: no port check is added to another selection (control)" \
  '[ "$rc" = 0 ] && [ "$(rec_calls curl)" = "$before" ] && [ "$(cat "$t/order")" = "$(printf "key read\nreserve model-budget-m4 10\nstage 0")" ]'
# The recorder's flags are not constants: a private copy of the recorder (so that the gate's own counts stay exact), with
# the same expected key, says none when it is called without a header file and with a header file of another content,
# and key only for the one the gate forms. Given the gate's expected list in its own directory (a temp directory with a
# space in its path), its form is ok for the gate's exact argument array, other when one argument is fused into a word
# (--max-filesize 4097 as one) or one more follows the URL, and its bound is bound only under the timeout stand-in's own
# form (-k 5 30 curl), direct under any other caller. The key line counts byte for byte: ended by two line feeds, or by
# none, it is none. None of its logs holds the key.
mkdir -p "$t/neg/rec" "$t/neg/dir with space"
cp "$t/rec/curl" "$t/neg/rec/curl"
cp "$t/curl.expect" "$t/neg/curl.expect"
# shellcheck disable=SC2031 # the selftest's own port is untouched (main_port's subshell set its copy only)
ping_url=http://127.0.0.1:$HERMES_PORT/apofis-media/v1/ping
printf 'Authorization: Bearer another-key-000000000000\n' >"$t/neg/other-header"
"$t/neg/rec/curl" -q -s -o "$t/neg/out" -w '%{http_code}' "$ping_url" >/dev/null
"$t/neg/rec/curl" -q -s -o "$t/neg/out" -w '%{http_code}' -H @"$t/neg/other-header" "$ping_url" >/dev/null
# shellcheck disable=SC2031 # the selftest's own key is untouched (main_order's subshell emptied its copy only)
"$t/neg/rec/curl" -q -s -o "$t/neg/out" -w '%{http_code}' -H @<(printf 'Authorization: Bearer %s\n' "$key") "$ping_url" >/dev/null
# neg_call <seconds of the bound> <the body bound, as one word or two>: the gate's call, made through the timeout stand-in
# and the private recorder. NEG_TAIL: one more argument after the URL. NEG_END: what ends the key line instead of its one
# line feed (printf %b).
neg_call() {
  local d="$t/neg/dir with space"
  # shellcheck disable=SC2031 # the selftest's own key is untouched (main_order's subshell emptied its copy only)
  PATH=$t/neg/rec:$t/bound:$PATH "$t/bound/timeout" -k 5 "$1" curl -q -s -m 20 --noproxy '*' "${@:2}" -o "$d/ping" -D "$d/ping.headers" \
    -w '%{http_code}' -H @<(printf 'Authorization: Bearer %s' "$key"; printf '%b' "${NEG_END-\\n}") -H 'Accept-Encoding: identity' \
    "$ping_url" ${NEG_TAIL:+"$NEG_TAIL"} >/dev/null
}
gate_want "$t/neg/dir with space" >"$t/neg/curl.want"
neg_call 30 --max-filesize 4097
neg_call 30 '--max-filesize 4097'
neg_call 20 --max-filesize 4097
NEG_TAIL=--compressed neg_call 30 --max-filesize 4097
check "recorder control: none without the gate's header file, key only with it; ok only for the gate's exact argument array (a fused argument and one more after the URL are other); bound only under the stand-in's own form" \
  '[ "$(cat "$t/neg/curl.seen")" = "$(printf "0 none direct other\n0 none direct other\n0 key direct other\n0 key bound ok\n0 key bound other\n0 key direct ok\n0 key bound other")" ] && [ "$(grep -c . "$t/neg/curl.calls")" = 7 ] && lacks "$(cat "$t/neg/curl.calls" "$t/neg/curl.seen")" "$key"'
NEG_END='\n\n' neg_call 30 --max-filesize 4097
NEG_END='' neg_call 30 --max-filesize 4097
check "recorder control: the key line is compared byte for byte: ended by two line feeds, and by none, it is a wrong key line (the call is otherwise the gate's own)" \
  '[ "$(tail -n 2 "$t/neg/curl.seen")" = "$(printf "0 none bound ok\n0 none bound ok")" ] && [ "$(grep -c . "$t/neg/curl.calls")" = 9 ] && lacks "$(cat "$t/neg/curl.calls" "$t/neg/curl.seen")" "$key"'
command rm -f "$t/neg/dir with space/ping" "$t/neg/dir with space/ping.headers"
rmdir "$t/neg/dir with space"
command rm -f "$HOME/.hermes/.env"
rmdir "$HOME/.hermes"

# The kept chat: check_sessions as the session cases drive it, with a stub server that counts every request. An id in
# $t/gone answers 404; an id in $t/foreign answers 200 with another run's title.
# shellcheck disable=SC2329 # replaces the real server call
hermes() {
  local id=${2#api/sessions/}
  echo "$1 $2" >>"$t/server-calls"
  case $1 in
    GET) if grep -qxF "$id" "$t/deleted" "$t/gone" 2>/dev/null; then echo 404 # deleted by the stub, or gone
         elif grep -qxF "$id" "$t/foreign" 2>/dev/null; then printf '{"session":{"id":"%s","title":"apofis picture check 99999999"}}' "$id" >"$3"; echo 200
         else printf '{"session":{"id":"%s","title":"Test %s-1"}}' "$id" "$nonce" >"$3"; echo 200; fi ;;
    DELETE) echo "$id" >>"$t/deleted"; printf '{"id":"%s","deleted":true}' "$id" >"$3"; echo 200 ;;
  esac
}
# shellcheck disable=SC2329 # both are invoked by check
dels() { local n; n=$(grep -c "^DELETE " "$t/server-calls" 2>/dev/null) || true; echo "${n:-0}"; }
# shellcheck disable=SC2329 # invoked by check
kepts() { local n; n=$(grep -cE "sessions: [^ ]+ kept for the phone check$" <<<"$o") || true; echo "${n:-0}"; } # a kept line
# shellcheck disable=SC2329 # invoked by check
kept_list() { sed -nE 's/.*sessions: ([^ ]+) kept for the phone check$/\1/p' <<<"$o" | paste -sd' ' -; } # the kept ids, in their order
mkdir -p "$E2E_OUT/sess"
sessions_case m5-model PictureE2eTest.agentPictureShows "send $K1 agentPictureShows" "chat agentPictureShows $K1 $K1"
check "kept chat: m5-model keeps its one verified session and logs it" \
  '[ "$rc" = 0 ] && [ "$(cat "$t/server-calls")" = "GET api/sessions/$K1" ] && [ "$(kepts)" = 1 ] && [ "$(kept_list)" = "$K1" ] && has "$o" "sessions: $K1 kept for the phone check" && [ "$(dels)" = 0 ]'
# The same picture journal under another selection: only the mode differs, so keeping is by the selection, never by the
# scenario of the journal.
sessions_case m4-model PictureE2eTest.agentPictureShows "send $K1 agentPictureShows" "chat agentPictureShows $K1 $K1"
check "kept chat: the same picture journal under m4-model deletes and checks gone, as every other selection does" \
  '[ "$rc" = 0 ] && [ "$(cat "$t/server-calls")" = "$(printf "GET api/sessions/%s\nDELETE api/sessions/%s\nGET api/sessions/%s" "$K1" "$K1" "$K1")" ] && [ "$(kepts)" = 0 ] && [ "$(kept_list)" = "" ] && [ "$(dels)" = 1 ]'
sessions_case m5-model PictureE2eTest.agentPictureShows "send $K1 agentPictureShows" "chat agentPictureShows $K1 $K1,$K9"
check "kept chat: m5-model keeps every verified id of its one chat line, exactly those and no other" \
  '[ "$rc" = 0 ] && [ "$(cat "$t/server-calls")" = "$(printf "GET api/sessions/%s\nGET api/sessions/%s" "$K1" "$K9")" ] && [ "$(kepts)" = 2 ] && [ "$(kept_list)" = "$K1 $K9" ] && has "$o" "sessions: $K9 kept for the phone check" && [ "$(dels)" = 0 ]'
echo "$K9" >"$t/gone"
sessions_case m5-model PictureE2eTest.agentPictureShows "send $K1 agentPictureShows" "chat agentPictureShows $K1 $K1,$K9"
check "kept chat: an id already gone (404) is neither kept nor a failure" \
  '[ "$rc" = 0 ] && [ "$(cat "$t/server-calls")" = "$(printf "GET api/sessions/%s\nGET api/sessions/%s" "$K1" "$K9")" ] && [ "$(kepts)" = 1 ] && [ "$(kept_list)" = "$K1" ] && has "$o" "sessions: $K9 not on the server (already gone)" && [ "$(dels)" = 0 ]'
echo "$K1" >"$t/gone"
sessions_case m5-model PictureE2eTest.agentPictureShows "send $K1 agentPictureShows" "chat agentPictureShows $K1 $K1,$K9"
check "kept chat: a lineage whose first id is gone: only the other id is kept" \
  '[ "$rc" = 0 ] && [ "$(cat "$t/server-calls")" = "$(printf "GET api/sessions/%s\nGET api/sessions/%s" "$K1" "$K9")" ] && [ "$(kept_list)" = "$K9" ] && [ "$(dels)" = 0 ]'
command rm -f "$t/gone"
echo "$K9" >"$t/foreign"
sessions_case m5-model PictureE2eTest.agentPictureShows "send $K1 agentPictureShows" "chat agentPictureShows $K1 $K1,$K9"
check "kept chat: an id that answers without this run's identity is neither kept nor deleted, and fails the run" \
  '[ "$rc" = 1 ] && [ "$(kepts)" = 1 ] && [ "$(kept_list)" = "$K1" ] && has "$o" "sessions: $K9 answered 200 without this run'"'"'s identity; left alone" && [ "$(dels)" = 0 ]'
command rm -f "$t/gone" "$t/foreign"
sessions_case m5-model PictureE2eTest.agentPictureShows
check "kept chat: an empty journal with a PASS row (no journaled send): fails, nothing requested, deleted or kept" \
  '[ "$rc" = 1 ] && has "$o" "may remain" && [ "$(requests)" = 0 ] && [ "$(kepts)" = 0 ] && [ "$(kept_list)" = "" ] && [ "$(dels)" = 0 ]'
sessions_case m5-model PictureE2eTest.agentPictureShows "send $K1 agentPictureShows"
check "kept chat: a send without its chat line: fails, nothing requested, deleted or kept" \
  '[ "$rc" = 1 ] && has "$o" "may remain" && [ "$(requests)" = 0 ] && [ "$(kepts)" = 0 ] && [ "$(kept_list)" = "" ] && [ "$(dels)" = 0 ]'
sessions_case m5-model PictureE2eTest.agentPictureShows "send $K1 agentPictureShows" "chat agentPictureShows $K1 $K1" "send $K9 connectAndChat" "chat connectAndChat $K9 $K9"
check "kept chat: an extra complete entry of another scenario beside the picture entry: fails, every id left alone" \
  '[ "$rc" = 1 ] && has "$o" "may remain" && [ "$(requests)" = 0 ] && [ "$(kepts)" = 0 ] && [ "$(kept_list)" = "" ] && [ "$(dels)" = 0 ]'
# The scenario clause of the m5-model guard alone: a journal that is one complete, matched entry of another scenario (the
# results file agrees with it) has the right length and the right count of entries; only its scenario is wrong. Without
# that clause the entry would be verified (a request) and kept (a kept line).
sessions_case m5-model connectAndChat "send $K1 connectAndChat" "chat connectAndChat $K1 $K1"
check "kept chat: a single complete entry of another scenario, and no picture entry: fails, nothing requested, kept or deleted" \
  '[ "$rc" = 1 ] && has "$o" "may remain" && [ "$(requests)" = 0 ] && [ "$(kepts)" = 0 ] && [ "$(kept_list)" = "" ] && [ "$(dels)" = 0 ]'
# The length clause alone: the picture's complete entry and one more line, a run line that is well formed. Without the
# length clause the entry would be verified (a request), kept (a kept line) and its run read.
RUN1=run_0123456789abcdef0123456789abcdef
sessions_case m5-model PictureE2eTest.agentPictureShows "send $K1 agentPictureShows" "chat agentPictureShows $K1 $K1" "run $RUN1 $K1"
check "kept chat: the picture's two lines and one more line: fails, nothing requested, kept or deleted" \
  '[ "$rc" = 1 ] && has "$o" "may remain" && [ "$(requests)" = 0 ] && [ "$(kepts)" = 0 ] && [ "$(kept_list)" = "" ] && [ "$(dels)" = 0 ]'
echo "$K1" >"$t/gone"
sessions_case m5-model PictureE2eTest.agentPictureShows "send $K1 agentPictureShows" "chat agentPictureShows $K1 $K1"
check "kept chat: every id of the chat gone (404): fails, nothing deleted or kept" \
  '[ "$rc" = 1 ] && [ "$(cat "$t/server-calls")" = "GET api/sessions/$K1" ] && [ "$(dels)" = 0 ] && [ "$(kepts)" = 0 ] && [ "$(kept_list)" = "" ] && has "$o" "no verified chat is kept for the phone check"'
command rm -f "$t/gone"
# The method failed and the journal is empty after the key was handed over: a failed result does not prove that the
# failure came before the send, so nothing is accepted: the missing-entry message, no request, nothing kept or deleted.
sessions_case m5-model ''
printf 'SmokeE2eTest.connectViaLoopback PASS\nPictureE2eTest.agentPictureShows FAIL\n' >"$E2E_OUT/sess/results.txt"
instrument_for <"$E2E_OUT/sess/results.txt" >"$E2E_OUT/sess/instrument.txt"
rc=0; o=$(check_sessions 2>&1) || rc=$?
check "kept chat: the method failed with an empty journal after the key was handed over: fails with the missing-entry message, nothing requested, kept or deleted" \
  '[ "$rc" = 1 ] && has "$o" "the session journal is missing a line, or a line is incomplete or unmatched" && [ "$(requests)" = 0 ] && [ "$(kepts)" = 0 ] && [ "$(kept_list)" = "" ] && [ "$(dels)" = 0 ] && lacks "$o" "complete and empty"'
# Before the handover the key never left this host, so no session can exist: the check ends there without a request.
key_sent_local=''
rc=0; o=$(check_sessions 2>&1) || rc=$?
check "kept chat: the key never handed over: no session is possible, the check passes with no request (control)" \
  '[ "$rc" = 0 ] && has "$o" "the key never left this host" && [ "$(requests)" = 0 ] && [ "$(kepts)" = 0 ] && [ "$(dels)" = 0 ]'
unset -f hermes
# The verification GET's own options, which no stub can see: the real helper runs against a private copy of the recorder
# (the gate's counts stay exact) under the timeout stand-in. In --m5-model its argument array has the gate's policy, -q
# first and no proxy; every other selection's is main's. A stand-in for mktemp names the body file.
mkdir -p "$t/get/rec"
cp "$t/rec/curl" "$t/get/rec/curl"
cp "$t/curl.expect" "$t/get/curl.expect"
printf '{"session":{"id":"%s","title":"Test %s-1"}}' "$K1" "$nonce" >"$t/get/curl.body"
# get_run <selection> <status answered> [<arguments expected before main's>...]: check_sessions on the picture journal;
# true when it made exactly one call, whose recorder line is "<bytes> key bound ok". The port is a known nondefault one,
# for the expected argument array and for the helper under test alike: a helper that ignored the checked port and sent to
# the default one (8642) fails here, where every argument is compared.
get_run() {
  local m=$1 n port=8643
  n=$(rec_lines "$t/get/curl.seen")
  echo "$2" >"$t/get/curl.status"
  shift 2
  printf '%s\n' "$@" -s -m 20 -o "$t/get/body" -w '%{http_code}' -X GET -H @DEVFD "http://127.0.0.1:$port/api/sessions/$K1" >"$t/get/curl.want"
  eval "$real_hermes"
  # shellcheck disable=SC2329 # called by check_sessions
  mktemp() { : >"$t/get/body"; echo "$t/get/body"; }
  # shellcheck disable=SC2031 # the selftest's own PATH and port are untouched (the gate's cases set PATH in their subshells only)
  HERMES_PORT=$port PATH=$t/get/rec:$t/bound:$PATH sessions_case "$m" PictureE2eTest.agentPictureShows "send $K1 agentPictureShows" "chat agentPictureShows $K1 $K1"
  unset -f hermes mktemp
  [ "$(rec_lines "$t/get/curl.seen")" = $((n + 1)) ] && [ "$(tail -n1 "$t/get/curl.seen")" = "$(wc -c <"$t/get/curl.body") key bound ok" ]
}
check "kept chat request, m5-model: the one GET reads no curl configuration (-q first) and uses no proxy, to the loopback port; the chat is kept" \
  'get_run m5-model 200 -q --noproxy "*" && [ "$rc" = 0 ] && [ "$(kept_list)" = "$K1" ]'
# A 404 ends every other selection's check after that one GET.
# shellcheck disable=SC2329 # invoked by check
others_get() { local m; for m in smoke full scenario test push push-model m4 m4-model; do get_run "$m" 404 || return 1; has "$o" "already gone" || return 1; done; }
check "kept chat request, every other selection: the same GET has main's argument array (control)" 'others_get'
command rm -f "$E2E_OUT/sess/results.txt" "$E2E_OUT/sess/instrument.txt"
rmdir "$E2E_OUT/sess"

# evaluate for --m5-model: its one method passed, and nothing else ran.
mkdir -p "$t/ev5"
printf 'I ApofisE2e: ok\n' >"$t/ev5/logcat.txt"
printf 'PictureE2eTest.agentPictureShows PASS\n' >"$t/ev5/results.txt"
instrument_for <"$t/ev5/results.txt" >"$t/ev5/instrument.txt"
rc=0; o=$( (mode=m5-model; evaluate "$t/ev5") 2>&1) || rc=$?
check "evaluate: m5-model with its one method passed: passes" '[ "$rc" = 0 ] && has "$o" "pass  PictureE2eTest#agentPictureShows"'
printf 'SmokeE2eTest.connectViaLoopback PASS\n' | instrument_for >"$t/ev5/instrument.txt"
rc=0; o=$( (mode=m5-model; evaluate "$t/ev5") 2>&1) || rc=$?
check "evaluate: m5-model with its method missing: fails" '[ "$rc" = 1 ] && has "$o" "MISSING or not passed: PictureE2eTest#agentPictureShows"'
printf 'PictureE2eTest.agentPictureShows PASS\nSmokeE2eTest.connectViaLoopback PASS\n' | instrument_for >"$t/ev5/instrument.txt"
rc=0; o=$( (mode=m5-model; evaluate "$t/ev5") 2>&1) || rc=$?
check "evaluate: m5-model with another test run beside its method: fails" \
  '[ "$rc" = 1 ] && has "$o" "FAIL  SmokeE2eTest#connectViaLoopback: not the one method --m5-model selects"'
printf 'PictureE2eTest.agentPictureShows PASS\nPictureE2eTest.agentPictureShows PASS\n' | instrument_for >"$t/ev5/instrument.txt"
rc=0; o=$( (mode=m5-model; evaluate "$t/ev5") 2>&1) || rc=$?
check "evaluate: m5-model with its one method's PASS row twice: fails" '[ "$rc" = 1 ] && has "$o" "FAIL  2 test rows where --m5-model runs exactly one"'
printf 'PictureE2eTest.agentPictureShows FAIL\n' | instrument_for >"$t/ev5/instrument.txt"
rc=0; o=$( (mode=m5-model; evaluate "$t/ev5") 2>&1) || rc=$?
check "evaluate: m5-model with its one method's failing row: fails, naming the row and the missing pass" \
  '[ "$rc" = 1 ] && has "$o" "FAIL  PictureE2eTest#agentPictureShows (code -2)" && has "$o" "MISSING or not passed: PictureE2eTest#agentPictureShows"'
LEDGER=$HOME/.local/state/apofis-e2e/model-budget-m4 LEDGER_LIMIT=10 owned=() key_sent_local='' sessions_state='' journal=() published='' mode=smoke tmp=$t/tmp

# 18. Refusal before any effect: the shipped entry refuses every selection, the internal --remote and --in-shell
# included, before anything happens. Each case runs the real script as an executable in a fresh private tree: its own
# HOME and XDG_RUNTIME_DIR, a cleared environment and a PATH of recorders only (any external command leaves a line in
# calls, any other name a "not found" in the output). The key file of its HOME is a synthetic regular file under a
# kernel open watch (the read spy, spy.py: an inotify IN_OPEN watch, armed and acknowledged with the line "armed" before
# the case starts; after the case's process has exited the selftest closes the spy's input and the spy reads every
# queued event without opening the watched file and answers "opens=<n>"). Any open of the key file, a read or an open
# and close without reading a byte, leaves the case's marker "read". Without "armed" the case skips the script and
# sets status 98. A missing or unrecognized reply leaves "spy-failed".
REFUSED_LINE='REFUSED: real-server runs are off (tools/emulator/README.md); nothing was read, locked or contacted'
REFUSE_TOOLS=(ssh rsync curl adb git flock sqlite3 python3 nix timeout mktemp od date grep cut tr ss sed awk cat ls rm mkdir
  chmod cp mv find stat sleep pgrep kill jq env head tail sort uniq wc sha256sum dirname basename readlink id setsid unshare)
mkdir -p "$t/refuse"
cat >"$t/refuse/spy.py" <<'EOF'
import ctypes, os, struct, sys
libc = ctypes.CDLL(None, use_errno=True)
fd = libc.inotify_init1(os.O_NONBLOCK | os.O_CLOEXEC)
if fd < 0 or libc.inotify_add_watch(fd, os.fsencode(sys.argv[1]), 0x20) < 0:  # 0x20: IN_OPEN
    sys.exit("spy: no watch")
print("armed", flush=True)
sys.stdin.read()  # end of file: the case's process has exited
n = 0
while True:
    try:
        b = os.read(fd, 65536)
    except BlockingIOError:
        break
    i = 0
    while i < len(b):
        _, mask, _, size = struct.unpack_from("iIII", b, i)
        n += bool(mask & 0x20)
        i += 16 + size
print("opens=%d" % n, flush=True)
EOF
refuse_env=() # extra variables for the next case only (NAME=value), reset by refuse_case
refuse_case() { # <name> <script> <arguments...>: sets rc, refuse_out and refuse_dir (the case's directory)
  refuse_dir=$t/refuse/$1
  local s=$2 x spy c a ack res
  shift 2
  mkdir -p "$refuse_dir/home/.hermes" "$refuse_dir/xdg" "$refuse_dir/bin"
  for x in "${REFUSE_TOOLS[@]}"; do printf '#!%s\nprintf "%%s\\n" "${0##*/} $*" >>%q\nexit 97\n' "$BASH" "$refuse_dir/calls" >"$refuse_dir/bin/$x"; done
  chmod +x "$refuse_dir/bin/"*
  printf 'SENTINEL=kept\n' >"$refuse_dir/home/.hermes/.env"
  mkfifo "$refuse_dir.ctl" "$refuse_dir.ack"
  python3 -I "$t/refuse/spy.py" "$refuse_dir/home/.hermes/.env" <"$refuse_dir.ctl" >"$refuse_dir.ack" &
  spy=$!
  exec {c}>"$refuse_dir.ctl" {a}<"$refuse_dir.ack"
  IFS= read -r -t 10 ack <&"$a" || ack=none
  rc=0
  if [ "$ack" = armed ]; then
    refuse_out=$(cd "$refuse_dir" && timeout -k 5 30 env -i HOME="$refuse_dir/home" XDG_RUNTIME_DIR="$refuse_dir/xdg" PATH="$refuse_dir/bin" "${refuse_env[@]}" "$BASH" "$s" "$@" 2>&1 {c}>&- {a}<&-) || rc=$?
  else
    rc=98 refuse_out='the read spy did not arm'
  fi
  exec {c}>&-
  IFS= read -r -t 10 res <&"$a" || res=none
  exec {a}<&-
  if ! wait "$spy" || [[ $ack != armed || ! $res =~ ^opens=(0|[1-9][0-9]*)$ ]]; then
    printf 'invalid read spy for %s\n' "${refuse_dir##*/}" >&2
    res=none
  fi
  case ${refuse_dir##*/}:$rc:$res in
    s[0-9]*:6:opens=0|usage*:2:opens=0) ;;
    s[0-9]*:*|usage*:*) printf 'case %s rc=%s %s chars=%s\n' "${refuse_dir##*/}" "$rc" "$res" "${#refuse_out}" >&2 ;;
  esac
  case $res in opens=0) ;; opens=[1-9]*) : >"$refuse_dir/read" ;; *) : >"$refuse_dir/spy-failed" ;; esac
  refuse_env=()
}
# shellcheck disable=SC2329 # invoked by check
refuse_clean() { [ ! -e "$refuse_dir/read" ] && [ ! -e "$refuse_dir/calls" ] && [ "$(ls -A "$refuse_dir" | tr '\n' ' ')" = "bin home xdg " ] &&
  [ -z "$(ls -A "$refuse_dir/xdg")" ] && [ "$(ls -A "$refuse_dir/home" | tr '\n' ' ')" = ".hermes " ] && [ "$(ls -A "$refuse_dir/home/.hermes")" = .env ]; }
refuse_n=0
for a in --smoke --full "--scenario connectAndChat" "--test SmokeE2eTest#connectViaLoopback" --push --push-model --m4 --m4-model \
  --m5-model "--m4 extra" --scenario "--remote m4 18642 20261124-120000-abcd 0a1b2c3d - - -" \
  "--in-shell m4 18642 $t/refuse/out/runs/20261124-120000-abcd 0a1b2c3d - - -"; do
  read -ra words <<<"$a"
  refuse_n=$((refuse_n + 1))
  refuse_case "s$refuse_n" "$here/run-e2e.sh" "${words[@]}"
  check "refusal: '${words[0]}' (case $refuse_n) refused with status 6 and the one fixed line, before any read, lock, ledger, command or contact" \
    '[ "$rc" = 6 ] && [ "$refuse_out" = "$REFUSED_LINE" ] && refuse_clean'
done
# An invalid dormant setting (here a nonnumeric timeout, which the configuration expands under set -u) on a
# public entry and on both internal ones, and the library switch on an executed script, change nothing: the dispatcher
# runs before the configuration, and only a shell that sources the file gets the library.
for a in "APOFIS_BUILD_TIMEOUT=x --smoke" "APOFIS_BOOT_TIMEOUT=x --remote m4 18642 20261124-120000-abcd 0a1b2c3d - - -" \
  "APOFIS_TEST_TIMEOUT=x --in-shell m4 18642 $t/refuse/out/runs/20261124-120000-abcd 0a1b2c3d - - -" "APOFIS_E2E_LIB=1 --push"; do
  read -ra words <<<"$a"
  refuse_n=$((refuse_n + 1))
  refuse_env=("${words[0]}")
  refuse_case "s$refuse_n" "$here/run-e2e.sh" "${words[@]:1}"
  check "refusal: '${words[1]}' with ${words[0]} (case $refuse_n) refused with status 6 and the one fixed line, before any read, lock, ledger, command or contact" \
    '[ "$rc" = 6 ] && [ "$refuse_out" = "$REFUSED_LINE" ] && refuse_clean'
done
for a in --bogus ""; do
  read -ra words <<<"$a"
  refuse_case "usage${a:+-x}" "$here/run-e2e.sh" "${words[@]}"
  check "refusal: '${a:-no argument}' gives the usage, status 2, purely" '[ "$rc" = 2 ] && has "$refuse_out" "usage: " && has "$refuse_out" "| --m5-model" && refuse_clean'
done
# The detectors, each shown to fire: a plain reader of the key file and a plain opener that reads no byte, then copies of
# the real script with one line added as the first statement of main (so the shipped path meets the effect before its
# refusal). Each condition matches only the effect of its probe or its one added line, never an effect of the script
# around it, so its result on the base does not depend on the dispatcher.
printf 'read -r _ <"$HOME/.hermes/.env" || :\n' >"$t/refuse/reader.sh"
refuse_case reader "$t/refuse/reader.sh"
check "refusal detector: a read of the key file is seen by the read spy" '[ -e "$refuse_dir/read" ]'
printf ': <"$HOME/.hermes/.env"\n' >"$t/refuse/opener.sh"
refuse_case opener "$t/refuse/opener.sh"
check "refusal detector: an open and close of the key file without reading a byte is seen by the read spy" '[ -e "$refuse_dir/read" ]'
refuse_early() { awk -v l="$2" '{ print } /^main\(\) \{$/ { print "  " l }' "$here/run-e2e.sh" >"$t/refuse/$1.sh"; }
# shellcheck disable=SC2329 # invoked by check
one_line() { [ "$(diff "$here/run-e2e.sh" "$t/refuse/$1.sh" | grep -c '^>')" = 1 ] && [ "$(diff "$here/run-e2e.sh" "$t/refuse/$1.sh" | grep -c '^<')" = 0 ]; }
refuse_early early-read 'read -r _ <"$HOME/.hermes/.env" || :'
refuse_case early-read "$t/refuse/early-read.sh" --smoke
check "refusal detector: a key read added before the refusal is seen by the read spy" 'one_line early-read && [ -e "$refuse_dir/read" ]'
refuse_early early-lock 'exec 7>"${XDG_RUNTIME_DIR:-/tmp}/apofis-e2e-detector.lock"'
refuse_case early-lock "$t/refuse/early-lock.sh" --m4-model
check "refusal detector: a lock taken before the refusal leaves its file in the case's own runtime directory" 'one_line early-lock && [ -e "$refuse_dir/xdg/apofis-e2e-detector.lock" ]'
refuse_early early-remote '[ "${1:-}" != --remote ] || ssh h true || :'
refuse_case early-remote "$t/refuse/early-remote.sh" --remote m4 18642 20261124-120000-abcd 0a1b2c3d - - -
check "refusal detector: a host contact added on the --remote entry is recorded" 'one_line early-remote && grep -qx "ssh h true" "$refuse_dir/calls"'
refuse_early early-shell '[ "${1:-}" != --in-shell ] || mkdir -p "$HOME/x" || :'
refuse_case early-shell "$t/refuse/early-shell.sh" --in-shell m4 18642 "$t/refuse/out/runs/20261124-120000-abcd" 0a1b2c3d - - -
check "refusal detector: a command added on the --in-shell entry is recorded" 'one_line early-shell && grep -qx "mkdir -p $t/refuse/early-shell/home/x" "$refuse_dir/calls"'

# 17. Isolation (the preamble at the top): HOME is private and the recorders shadow curl, ssh and adb on the PATH (type -P
# looks past shell functions: the sourced script defines adb() for the emulator host); after the cases that put the stand-in
# for timeout first in PATH (the gate's cases, the kept chat's request cases and the recorder's own controls, each in its
# own subshell or for its one call), the ordinary timeout is the one in PATH again; the readiness gate's calls are the only
# curl calls of the shared recorder, each to the ping route (and every gate check of section 16 holds the recorder's account
# of its one call: gate_saw; the recorder's own controls and the kept chat's request cases call private copies of it, with
# logs of their own); nothing called ssh or adb through a recorder (the fake ssh and rsync of sections 10 and 11 are other
# executables, put first in PATH by those checks alone); and no recorder ever saw the fake key (it travels in a header file,
# which is not logged; the recorder notes a fixed flag of it).
check "isolation: a private HOME, curl, ssh and adb resolve to the recorders, and timeout to the real one again after the cases that put the stand-in first" \
  '[ "$HOME" = "$t/home" ] && [ "$(type -P curl)" = "$t/rec/curl" ] && [ "$(type -P ssh)" = "$t/rec/ssh" ] && [ "$(type -P adb)" = "$t/rec/adb" ] && [ "$(type -P timeout)" = "$real_timeout" ]'
check "isolation: the gate reached the recorder: one curl call per scripted gate case, each to the ping route" \
  '[ "$(rec_calls curl)" = "$gate_calls" ] && [ "$(rec_pings)" = "$gate_calls" ]'
check "isolation: no ssh or adb call reached a recorder" '[ "$(rec_calls ssh)" = 0 ] && [ "$(rec_calls adb)" = 0 ]'
check "isolation: no recorder saw the key" \
  'lacks "$(cat "$t"/*.calls "$t/curl.seen" "$t/neg/curl.calls" "$t/neg/curl.seen" "$t/get/curl.calls" "$t/get/curl.seen" 2>/dev/null)" "$key"'
check "isolation: no recorder log holds the dumped headers (the header canary)" \
  'lacks "$(cat "$t"/*.calls "$t/curl.seen" "$t/neg/curl.calls" "$t/neg/curl.seen" 2>/dev/null)" "$HCANARY"'

remove_tree "$t"
echo "$passed passed, $failed failed"
[ "$failed" = 0 ]
