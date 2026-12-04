#!/usr/bin/env python3
"""Self-test for the release path of .github/workflows/ci.yml.

Part one reads the workflow (with the first YAML reader at hand: the python yaml module, yq or ruby) and
checks its structure: what triggers each job, what each job may do, which steps see a signing secret, what
the signed Gradle call is, and that the names and bounds the release receipt reads are still there.

Part two runs the release job's signing, lock and publication steps here with dummy inputs: a recording fake
./gradlew, a dummy keystore, and the fake GitHub CLI of scripts/fake-gh.py, which answers every `gh` call from
a directory without a network. No secret, token, key or APK of the project is read.
"""
import base64
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
WORKFLOW = os.path.join(ROOT, ".github", "workflows", "ci.yml")
LOCK_SCRIPT = os.path.join(HERE, "release-lock.sh")
FAKE = os.path.join(HERE, "fake-gh.py")
RELEASING = os.path.join(ROOT, "RELEASING.md")
MARKER_MESSAGE = "apofis publish lock released v1"
SIGNING_VARIABLES = {"KEYSTORE_BASE64", "APOFIS_KEYSTORE_FILE", "APOFIS_KEYSTORE_PASSWORD", "APOFIS_KEY_ALIAS",
                     "APOFIS_KEY_PASSWORD"}
VERSION_WRITES = {"APOFIS_VERSION_CODE", "APOFIS_VERSION_NAME", "RELEASE_TAG"}
HOST_RUNS = [
    "python3 -I -m unittest discover -s server/apofis-push -p 'test_*.py' -v",
    "python3 -I -m unittest discover -s server/apofis-media -p 'test_*.py' -v",
    "python3 -I -m unittest discover -s tools/emulator -p 'test_*.py' -v",
    "bash tools/emulator/run-e2e-selftest.sh",
]
RELEASE_TEST_RUNS = [
    "scripts/check-server-pin.sh --check-paths",
    "bash scripts/check-apk-permissions-test.sh",
    "scripts/release-lock-test.sh",
    "scripts/prerelease-name-test.sh",
    "python3 -I scripts/release-workflow-test.py",
    "scripts/publish-release-test.sh",
]
ANDROID_RUNS = [
    "./gradlew --build-cache lintDebug assembleDebug",
    'bash scripts/check-apk-permissions.sh "$ANDROID_HOME/build-tools/${{ steps.sdk.outputs.build_tools }}/aapt2" '
    "app/build/outputs/apk/debug/app-debug.apk",
    'scripts/release-guards-test.sh "$ANDROID_HOME/build-tools/${{ steps.sdk.outputs.build_tools }}/apksigner" '
    "app/build/outputs/apk/debug/app-debug.apk",
]
RECEIPT_STEPS = ["Check release ref", "Set version", "Build", "Check permissions", "Check signing certificate",
                 "Acquire publish lock", "Publish release", "Release publish lock"]
BUILD_SHA = "c" * 40
TAG_OBJECT = "e" * 40
TREE = "2" * 40
KEYSTORE = b"dummy keystore bytes, not a key"
WORK = tempfile.mkdtemp(prefix="release-workflow-test.")
RUNNER_TEMP = os.path.join(WORK, "runner-temp")
failures = 0


def check(name, got, want, detail=""):
    global failures
    if got == want:
        print("ok   %s" % name)
    else:
        failures += 1
        print("FAIL %s (got %r, want %r)" % (name, got, want))
    if detail:
        for line in str(detail).splitlines()[:6]:
            print("     | " + line)


def read_workflow():
    with open(WORKFLOW) as handle:
        text = handle.read()
    try:
        import yaml
    except ImportError:
        pass
    else:
        return text, yaml.safe_load(text), "python yaml module " + yaml.__version__
    errors = []
    readers = (("yq", ["yq", "-o=json", "."]),
               ("ruby", ["ruby", "-ryaml", "-rjson", "-e", "puts JSON.generate(YAML.safe_load(STDIN.read))"]))
    for name, command in readers:
        if not shutil.which(name):
            continue
        done = subprocess.run(command, input=text, capture_output=True, text=True)
        if done.returncode == 0:
            return text, json.loads(done.stdout), name
        errors.append("%s: %s" % (name, done.stderr.strip()))
    sys.exit("release-workflow-test: no YAML reader found (python yaml module, yq or ruby): %s"
             % "; ".join(errors))


def lines_of(path):
    if not os.path.exists(path):
        return []
    with open(path) as handle:
        return handle.read().splitlines()


text, workflow, reader = read_workflow()
if "on" not in workflow:
    # YAML 1.1 readers can parse on as a boolean. Ruby serializes that key as a string.
    for key in (True, "true"):
        if key in workflow:
            workflow["on"] = workflow.pop(key)
            break
print("     yaml reader: %s" % reader)
jobs = workflow["jobs"]
triggers = workflow["on"]
check_steps = jobs["check"].get("steps", [])
release_steps = jobs["release"].get("steps", [])


def step_named(name):
    return next((step for step in release_steps if step.get("name") == name), {})


def env_writes(step):
    """The variables a step appends to GITHUB_ENV."""
    return set(re.findall(r'^\s*echo\s+"?([A-Z_]+)=.*>>\s+"?\$GITHUB_ENV', step.get("run") or "", re.M))


def runs_of(steps):
    return [step["run"] for step in steps if "run" in step]


def names_of(steps):
    return [step.get("name") or step.get("uses") for step in steps]


### Part one: the structure of the workflow
check("pull requests trigger the workflow", "pull_request" in triggers, True)
check("pushes to main trigger the workflow", (triggers.get("push") or {}).get("branches"), ["main"])
check("v tags trigger the workflow", (triggers.get("push") or {}).get("tags"), ["v*"])

workers = {
    "host": HOST_RUNS,
    "release-tests": RELEASE_TEST_RUNS,
    "android": ANDROID_RUNS,
    "unit": ["./gradlew --build-cache -PdebugTestShard=${{ matrix.shard }}/${{ strategy.job-total }} "
             "testDebugUnitTest --rerun verifyRoborazziDebug"],
    "policy": ["./gradlew --build-cache testReleaseUnitTest --rerun --tests 'xyz.rycerz.apofis.push.ReleasePolicyTest'"],
}
for name, commands in workers.items():
    job = jobs[name]
    check(name + " runs on every trigger", "if" in job, False)
    check(name + " keeps the task evidence steps", runs_of(job["steps"]), commands)
for name in [*workers, "check"]:
    check(name + " has read-only permissions", jobs[name].get("permissions"), {"contents": "read"})
    check(name + " uses no secret", "secrets." in json.dumps(jobs[name]), False)
shards = jobs["unit"]["strategy"]["matrix"]["shard"]
check("the debug suite runs in parallel", len(shards) > 1, True)
check("every shard index runs exactly once", sorted(shards), list(range(len(shards))))
check("the check gate needs every worker", sorted(jobs["check"]["needs"]), sorted(workers))
check("the check gate also runs after a failure or skip", jobs["check"].get("if"), "always()")
gate, = check_steps
check("the gate gets the actual job results", gate["env"], {"RESULTS": "${{ toJSON(needs) }}"})
for result in ("success", "failure", "cancelled", "skipped"):
    needs = {name: {"result": "success"} for name in workers}
    needs["unit"]["result"] = result
    done = subprocess.run(["bash", "-ec", gate["run"]], env={**os.environ, "RESULTS": json.dumps(needs)},
                          capture_output=True)
    check("check gate with unit result " + result, done.returncode == 0, result == "success")

check("release needs the check job", jobs["release"].get("needs"), "check")
check("the workflow text holds the needle needs: check",
      re.search(r"^\s+needs: check\s*$", text, re.M) is not None, True)
check("release runs only on pushes", jobs["release"].get("if"), "github.event_name == 'push'")
cap = jobs["release"].get("timeout-minutes")
check("release keeps W20's cap", cap, 115, "timeout-minutes: %r" % cap)
check("release may write contents only", jobs["release"].get("permissions"), {"contents": "write"})
concurrency = jobs["release"].get("concurrency") or {}
check("release keeps its per-ref concurrency",
      (concurrency.get("group"), concurrency.get("cancel-in-progress")),
      ("publish-${{ github.ref }}", False))
kept = [name for name in names_of(release_steps) if name in RECEIPT_STEPS]
check("the receipt's step names are kept in order", kept, RECEIPT_STEPS, names_of(release_steps))

check("Set version still writes the version to GITHUB_ENV", env_writes(step_named("Set version")), VERSION_WRITES)
publish = step_named("Publish release")
check("the publish step keeps its 15 minute bound", publish.get("timeout-minutes"), 15)
stale = re.search(r'stale="\$\{LOCK_STALE_SECONDS:-(\d+)\}"', "\n".join(lines_of(LOCK_SCRIPT)))
stale_seconds = int(stale.group(1)) if stale else None
# A holder that is alive reaches its release step within its publish bound plus a minute for the cancellation,
# well before its lock is stale. The lease alone never proves that a holder stopped.
check("the publish step ends before a live lock can be stale",
      isinstance(publish.get("timeout-minutes"), int) and stale_seconds is not None
      and publish["timeout-minutes"] * 60 + 60 < stale_seconds, True,
      "publish bound %r minutes, stale after %r seconds" % (publish.get("timeout-minutes"), stale_seconds))

check("only Build receives the signing secrets",
      names_of([step for step in release_steps if "secrets." in json.dumps(step)]), ["Build"])
check("only Build receives the signing variables",
      names_of([step for step in release_steps if set((step.get("env") or {})) & SIGNING_VARIABLES]), ["Build"])
check("only version fields appear in literal echo writes to GITHUB_ENV",
      names_of([step for step in release_steps if env_writes(step) - VERSION_WRITES]), [])

build = step_named("Build")
build_text = build.get("run") or ""
check("the signed invocation is assembleRelease alone", re.findall(r"^\s*(\./gradlew[^\n]*)$", build_text, re.M),
      ["./gradlew assembleRelease"])
check("Build decodes the keystore under umask 077 into a private directory",
      all(part in build_text for part in ("umask 077", 'mktemp -d "$RUNNER_TEMP/apofis-signing.', "base64 -d")),
      True, build_text)
check("Build installs an EXIT trap", re.search(r"^\s*trap .*EXIT", build_text, re.M) is not None, True)
check("Build still checks that the secrets are present", "Missing or empty signing secrets:" in build_text, True)

cleanup = [step for step in release_steps if step is not build and "apofis-signing." in (step.get("run") or "")]
check("a cleanup step with if: always() removes a leftover keystore",
      [(step.get("if"), step.get("name")) for step in cleanup],
      [("always()", cleanup[0].get("name"))] if cleanup else "one cleanup step after Build", names_of(release_steps))
check("the cleanup step follows Build", [release_steps.index(step) for step in cleanup],
      [release_steps.index(build) + 1] if build in release_steps else "Build")

with open(RELEASING) as handle:
    releasing = handle.read()
check("RELEASING.md names the marker and mentions rollout",
      MARKER_MESSAGE in releasing and "rollout" in releasing.lower(), True)
check("RELEASING.md includes a never-rerun warning",
      re.search(r"rerun", releasing, re.I) is not None and "never rerun" in releasing.lower(), True)
check("RELEASING.md includes the publication recovery section", "Recover a failed publication" in releasing, True)


### Part two: the steps with dummy inputs
def admin(state, *args):
    return subprocess.run([sys.executable, "-I", FAKE, "admin", *args], check=True, capture_output=True, text=True,
                          env=dict(os.environ, FAKE_GH_STATE=state)).stdout.strip()


def fake_repository():
    """A directory shaped like the checkout: the scripts, a recording fake ./gradlew, a fake gh and a state."""
    repo = tempfile.mkdtemp(dir=WORK)
    shutil.copytree(HERE, os.path.join(repo, "scripts"),
                    ignore=shutil.ignore_patterns("*-test.*", "__pycache__"))
    apk_dir = os.path.join(repo, "app/build/outputs/apk/release")
    os.makedirs(apk_dir)
    with open(os.path.join(apk_dir, "app-release.apk"), "wb") as handle:
        handle.write(b"PK\x03\x04" + bytes(index % 251 for index in range(2500)))
    bin_dir = os.path.join(repo, "fake-bin")
    os.mkdir(bin_dir)
    with open(os.path.join(bin_dir, "gh"), "w") as handle:
        handle.write('#!/bin/sh\nexec python3 -I "%s" "$@"\n' % FAKE)
    os.chmod(os.path.join(bin_dir, "gh"), 0o755)
    with open(os.path.join(repo, "gradlew"), "w") as handle:
        handle.write('''#!/bin/sh
# The fake Gradle: records its arguments, the signing variables it sees and the keystore's modes, then exits as told.
{
    echo "args: $*"
    echo "ENCODED_KEYSTORE_PRESENT=${KEYSTORE_BASE64+x}"
    for v in APOFIS_KEYSTORE_FILE APOFIS_KEYSTORE_PASSWORD APOFIS_KEY_ALIAS APOFIS_KEY_PASSWORD; do
        eval "value=\\${$v-}"
        echo "$v=$value"
    done
    if [ -n "${APOFIS_KEYSTORE_FILE-}" ]; then
        stat -c '%a %n' "$APOFIS_KEYSTORE_FILE" "$(dirname "$APOFIS_KEYSTORE_FILE")"
    fi
} > "$GRADLEW_RECORD"
exit "${GRADLEW_STATUS:-0}"
''')
    os.chmod(os.path.join(repo, "gradlew"), 0o755)
    state = os.path.join(repo, "state")
    os.mkdir(state)
    admin(state, "init")
    admin(state, "commit", BUILD_SHA, "the build commit", "2026-12-01T00:00:00Z", "-", TREE)
    admin(state, "commit", "d" * 40, "another commit", "2026-12-01T00:00:00Z", "-", TREE)
    admin(state, "tag-object", TAG_OBJECT, "v0.2.1", BUILD_SHA)
    admin(state, "ref", "refs/tags/v0.2.1", TAG_OBJECT, "tag")
    return repo, bin_dir, state


CONTEXT = {
    "secrets": {"APOFIS_KEYSTORE_BASE64": base64.b64encode(KEYSTORE).decode(),
                "APOFIS_KEYSTORE_PASSWORD": "dummy-password", "APOFIS_KEY_ALIAS": "dummy-alias",
                "APOFIS_KEY_PASSWORD": "dummy-key-password"},
    "github": {"token": "dummy-token", "ref": "refs/heads/main", "sha": BUILD_SHA, "run_number": "9",
               "event_name": "push", "ref_type": "branch", "ref_name": "main"},
    "steps": {"sdk": {"outputs": {"build_tools": "36.0.0", "packages": "platform-tools"}}},
}
os.makedirs(RUNNER_TEMP)


def expand(value):
    """Replaces ${{ a.b.c }} from CONTEXT; an expression CONTEXT does not know stays as written."""
    def replace(match):
        node = CONTEXT
        for part in match.group(1).strip().split("."):
            node = node.get(part) if isinstance(node, dict) else None
            if node is None:
                return match.group(0)
        return str(node)
    return re.sub(r"\$\{\{\s*(.+?)\s*\}\}", replace, value)


def run_step(repo, bin_dir, step, env):
    """One `run` step as the runner executes it: `bash -e` on its text, in the checkout, with its env."""
    script = os.path.join(repo, "step.sh")
    with open(script, "w") as handle:
        handle.write(expand(step["run"]) + "\n")
    step_env = {name: value for name, value in os.environ.items() if name != "GITHUB_ENV"}
    step_env.update({name: expand(value) for name, value in (step.get("env") or {}).items()})
    step_env.update(env)
    step_env["PATH"] = bin_dir + os.pathsep + step_env.get("PATH", "")
    step_env["RUNNER_TEMP"] = RUNNER_TEMP
    return subprocess.run(["bash", "-e", script], cwd=repo, env=step_env, capture_output=True, text=True)


def build_recording(repo, bin_dir, state, status):
    record = os.path.join(repo, "gradlew-record")
    with tempfile.NamedTemporaryFile(dir=repo) as env_file:
        done = run_step(repo, bin_dir, build, {"GRADLEW_RECORD": record, "GRADLEW_STATUS": str(status),
                                               "FAKE_GH_STATE": state, "GITHUB_ENV": env_file.name})
        outcome = "successful" if status == 0 else "failed"
        check("Build leaves GITHUB_ENV empty after " + outcome + " assembly",
              os.path.getsize(env_file.name) == 0, True)
    return done, lines_of(record)


repo, bin_dir, state = fake_repository()
done, record = build_recording(repo, bin_dir, state, 0)
seen = dict(line.split("=", 1) for line in record if re.match(r"[A-Z_]+=", line))
modes = [line for line in record if re.match(r"[0-7]{3} ", line)]
keystore = seen.get("APOFIS_KEYSTORE_FILE", "")
check("assembleRelease alone receives the signing variables",
      (record[0] if record else "", [seen.get(name) for name in ("APOFIS_KEYSTORE_PASSWORD", "APOFIS_KEY_ALIAS", "APOFIS_KEY_PASSWORD")]),
      ("args: assembleRelease", ["dummy-password", "dummy-alias", "dummy-key-password"]), "\n".join(record))
check("Gradle does not inherit the encoded keystore", seen.get("ENCODED_KEYSTORE_PRESENT"), "")
check("the keystore is private while it exists", [mode.split(" ", 1)[0] for mode in modes], ["600", "700"],
      "\n".join(record))
check("the keystore lives in a private directory under RUNNER_TEMP",
      keystore.startswith(RUNNER_TEMP + "/apofis-signing.") and keystore.endswith("/apofis.jks"), True, keystore)
check("Build removes the keystore after a successful assembly",
      (done.returncode, bool(keystore), os.path.exists(keystore), os.path.exists(os.path.dirname(keystore))),
      (0, True, False, False), done.stdout + done.stderr)

done, record = build_recording(repo, bin_dir, state, 1)
# The failed build decoded its own keystore: this reads that path, not the successful build's.
left = dict(line.split("=", 1) for line in record if re.match(r"[A-Z_]+=", line)).get("APOFIS_KEYSTORE_FILE", "")
check("Build removes the keystore after a failed assembly",
      (done.returncode != 0, bool(left), os.path.exists(left), os.path.exists(os.path.dirname(left))),
      (True, True, False, False), done.stdout + done.stderr)

leftover = os.path.join(RUNNER_TEMP, "apofis-signing.leftover")
os.makedirs(leftover, exist_ok=True)
with open(os.path.join(leftover, "apofis.jks"), "wb") as handle:
    handle.write(b"planted")
if cleanup:
    done = run_step(repo, bin_dir, cleanup[0], {})
    check("the cleanup step removes a leftover keystore", (done.returncode, os.path.exists(leftover)), (0, False),
          done.stdout + done.stderr)
else:
    check("the cleanup step removes a leftover keystore", "no cleanup step", "a cleanup step")

for kind in ("main", "tag"):
    repo, bin_dir, state = fake_repository()
    tag = "pre-9" if kind == "main" else "v0.2.1"
    env = {"GH_TOKEN": "dummy-token", "GITHUB_REPOSITORY": "o/r", "GITHUB_SHA": BUILD_SHA, "GITHUB_RUN_ID": "9",
           "GITHUB_REF_TYPE": "branch" if kind == "main" else "tag", "GITHUB_ENV": os.path.join(repo, "env"),
           "APOFIS_VERSION_CODE": "9", "APOFIS_VERSION_NAME": "0.2.1-pre.9" if kind == "main" else "0.2.1",
           "RELEASE_TAG": tag, "FAKE_GH_STATE": state, "PUBLISH_READBACK_PAUSE": "0"}
    done = {}
    for step_name in ("Acquire publish lock", "Publish release", "Release publish lock"):
        done[step_name] = run_step(repo, bin_dir, step_named(step_name), env)
        # As the runner does: what a step appended to GITHUB_ENV is in the environment of the steps after it.
        for line in lines_of(env["GITHUB_ENV"]):
            name, _, value = line.partition("=")
            env[name] = value
    releases = json.loads(admin(state, "show", "releases"))
    ours = [release for release in releases if release["tag_name"] == tag]
    check("%s: the workflow's lock, publish and release steps publish and release" % kind,
          [done[name].returncode for name in done] + ["Published %s" % tag in done["Publish release"].stdout, len(ours),
                                                       [asset["name"] for asset in (ours[0]["assets"] if ours else [])]],
          [0, 0, 0, True, 1, ["apofis-%s.apk" % env["APOFIS_VERSION_NAME"]]],
          "\n".join("%s: exit %d\n%s" % (name, done[name].returncode, done[name].stdout + done[name].stderr) for name in done))
    marker = admin(state, "ref-value", "locks/publish")
    held = [line[len("LOCK_SHA="):] for line in lines_of(os.path.join(repo, "env")) if line.startswith("LOCK_SHA=")]
    check("%s: the lock ref ends on a released marker" % kind,
          (admin(state, "message", marker), admin(state, "parent", marker)), (MARKER_MESSAGE, held[-1] if held else ""))

shutil.rmtree(WORK, ignore_errors=True)
sys.exit(1 if failures else 0)
