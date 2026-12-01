# Milestone 6, P09: the path S2 spike (record)

Path S2 is native in-place selection of reply text. This record is the outcome of a time-boxed, disposable,
production-shaped prototype judged by an ordered list of exact local checks (SPEC P09, with the replacement clauses
D1 to D4 of review 4). The decision line is the last line of this file and follows from the verdict rules; it was not
chosen.

## Frame (fixed before the first prototype edit)

- Base commit of the prototype: `123df80b9a2a13c8da5efd03a674657d9664ebfb` (main, "Prove bare web links on the real chat screen (#98)").
- Compose BOM `2026.11.01` (`gradle/libs.versions.toml:11`). Its pom maps `foundation` and `foundation-android` to `1.13.0`, and `META-INF/androidx.compose.foundation_foundation.version` in the foundation classes of the Gradle transform cache reads `1.13.0`. The tests ran on Robolectric `sdk = [37]`, qualifiers `w360dp-h760dp-xhdpi`, `GraphicsMode.NATIVE`.
- Elapsed budget for the prototype and its ordered checks: **300 minutes**, written into this file and committed before any prototype edit (the commit "Record the P09 spike budget before the prototype", dated 2026-12-01T21:06:05Z, is the start of the clock). Waits for a build slot and the final clean gates do not count against it. Reading the specification before that commit is not counted.
- Fixture corrections allowed in total: one. **Used: one**, at C1a (below).
- The ordered checks. Stage 1: C1a, C1b, C2 (K01), K23, K24, K22, K03, K07, K12, K13, K08, K09, K10, K11. Stage 2: K02, K04, K05, K06, K21 (a) and (b), K14, K15, K16, K17 (a) to (c), K18, K19, K20. The run stops at the first valid failure and every later check is NOT RUN.
- Clauses beyond SPEC (ruling of Astra, review 4): D1 and D2 (bind a claim to the revision of the surface that started it; read the current eligibility including the running flag), D3 (witness the undrained leave and return of K21 (b) at the placement callbacks), D4 (K05 drags the selection end handle after the initial hold is released). Missing evidence is UNOBSERVABLE under the single correction, never a BUILD from the direct holder tests alone.

## Elapsed time at the stop

- The failure was first observed in execution 3, which ended 1,015 s (about 17 minutes) after the start of the clock. The confirming execution 4 ended at 1,133 s, and the last diagnostic at 1,188 s (about 20 minutes). Budget used: about 17 of 300 minutes. The budget was not exhausted.
- Waits for a build slot: about 1 s before each Gradle run (a slot was free at every start, probed first); not subtracted.

## Executions, in order

Each is `testDebugUnitTest --tests 'xyz.rycerz.apofis.ui.chat.SelectionSpikeTest'` through the slot script. The class runs its methods in the stated order and skips every method after the first failing one, which is how NOT RUN reads in its result file.

| Execution | Checks in the class | Result |
|---|---|---|
| 1 | C1a, C1b, C2, K23, K24 | C1a failed on the writes of one Ctrl+C press (raw `[bravo, bravo]`); the other four NOT RUN. This led to the correction. |
| 2 (after the correction, from C1a) | C1a, C1b, C2, K23, K24 | all five passed |
| 3 | C1a, C1b, C2, K23, K24, K22, K03, K07, K12, K13, K08, K09, K10, K11 | K22, K03, K07, K12 passed; **K13 failed**; K08, K09, K10, K11 NOT RUN |
| 4 (the same code, a confirming execution, not a rerun to get green) | as in 3 | the same: K13 failed with the same observations |

Two throwaway tests were also run and deleted. They are not checks and their readings are used only as stated: a key-event probe (the cause of the C1a correction) and a diagnostic of a hold on a link (below, after the failing source).

## The fixture correction (one of one)

- The observation that failed: C1a, execution 1. After the hold on the middle glyph of "bravo" in `select.piece:0` the toolbar had opened exactly one session (`opened` 1, `open.keys` `[1]`, `closed` `[]`), but one Ctrl+C wrote `[bravo, bravo]` where `[bravo]` was expected.
- Cause (the key-event probe): one press is a key down and a key up of C, and the pinned Foundation handler copies on both. The trail of one press was: KeyDown Ctrl, KeyDown C, write "bravo", KeyUp C, write "bravo", KeyUp Ctrl. The page itself is unmodified shipped code.
- What changed: only how the writes of one press are read. When one press wrote exactly two equal entries, they read as one. Any other count, or two unequal entries, is returned raw and fails the check. The raw delta of every press is observed and is quoted below. The gesture, the page, the prototype and every expected value were not touched. The run then restarted from C1a (execution 2).
- No other fixture change was made after it.

## Calibration (Stage 1, on the unmodified Select page, then the first production row)

- C1a `calibrateOpenAndCopyOnTheSelectPage` (fresh composition, fresh recorder, `SelectTextScreen("Alpha bravo charlie") {}`, hold on the middle glyph of "bravo"): `opened` 1, `open.keys` `[1]`, `closed` `[]`; one Ctrl+C press wrote raw `[bravo, bravo]`, read as `[bravo]`. PASS (execution 2).
- C1b `calibrateCloseOnTheSelectPage` (a fresh composition and recorder, hold on "charlie", then a tap on the middle glyph of "Alpha"): `open.keys` after the hold `[1]`; after the tap `open` `[]`, `closed` `[1]` (the same token 1), clipboard writes `[]`. PASS.
- C2 = K01 `wordInProse` (production `MessageList`, row "Alpha bravo charlie delta."): precondition `registeredState("r1/b0/c0")` non-null held. After the hold on "charlie": highlight (`selectedTexts.map { it.text }` of the registered state) `[charlie]`, `owner.owner?.rowKey` `r1/b0/c0`, `open.size` 1; one Ctrl+C press wrote raw `[charlie, charlie]`, read as `[charlie]`; the row bounds with the prototype on and off are both `Rect.fromLTRB(0.0, 1332.0, 720.0, 1408.0)`. PASS.

## The checks

Expected values are SPEC's. Observed values are the exact printed strings of execution 3 (execution 4 is identical).

| Check | Expected | Observed | Result |
|---|---|---|---|
| C1a | `opened == 1`, `open.keys == {1}`, `closed == []`, Ctrl+C writes `[bravo]` | `1`, `[1]`, `[]`, `[bravo]` (raw `[bravo, bravo]`) | PASS |
| C1b | hold: `open.keys == {1}`; tap: `open` empty, `closed == [1]`, writes `[]` | `[1]`; `[]`, `[1]`, `[]` | PASS |
| C2 (K01) | highlight `[charlie]`, owner row `r1/b0/c0`, `open.size == 1`, writes `[charlie]`, equal bounds | `[charlie]`, `r1/b0/c0`, `1`, `[charlie]` (raw `[charlie, charlie]`), equal | PASS |
| K23 | thirteen steps, see below | all thirteen as expected | PASS |
| K24 | steps 0 to 5, see below | all as expected | PASS |
| K22 | see below | see below | PASS |
| K03 | `"here." + X + "Second"`, X is `\n` or `\n\n` | raw highlight `[here., Second]`; written `here.\nSecond` (raw `[here.\nSecond, here.\nSecond]`); X is `\n` | PASS |
| K07 | see below | see below | PASS |
| K12 | `onLink` once for each tap, writes 0, `opened` 0 | `[https://example.org]` after the named tap, then `[https://example.org, https://example.org/x]`; writes `[]`, `opened` 0, highlight `[]` | PASS |
| K13 | `onLink` 0 and the link's word selected: `[site]` | `onLink` `[https://example.org]`, highlight `[]`, `opened` 0 | **FAIL** |
| K08, K09, K10, K11 | | | NOT RUN |
| K02, K04, K05, K06 | | | NOT RUN |
| K21 (a), K21 (b) | | | NOT RUN |
| K14, K15, K16 | | | NOT RUN |
| K17 (a), K17 (b), K17 (c) | | | NOT RUN |
| K18, K19, K20 | | | NOT RUN |

K23 (the holder, direct, fakes `chosen` and `cleared`), observed as `(owner row, cleared size)` and so on: step 1 `(r1/b0/c0, 0)`; step 2 same `Owner` instance, cleared 0; step 3 registered is `s2`, owner null, cleared is `[s1]`; step 4 owner null, cleared `[s1, s2]`; step 5 owner null, last cleared `s2`, size 3; step 6 the same, size 4; step 7 owner `r1/b0/c0` with text `t`, size 4; step 8 owner null, size 4; step 9 owner `r1/b0/c0`, size 4; step 10 last cleared `s2`, size 5, owner row `y`, reply `r2`, text `u`; step 11 owner `y`; step 12 owner `y`, last cleared `s3`, size 6, `s4` not cleared; step 13 owner null, last cleared `s4`, size 7.

K24 (the visibility latch, direct): step 0 no owner, no read, `layouts` 1; step 1 owner `r1/b0/c0`; step 2 owner kept, cleared 0; step 3 after an absent layout owner kept and cleared 0, after the return and `retireLost()` owner null, cleared `[s]`, registration `s` retained; step 4 owner null, cleared size 1; step 5 owner `y` and cleared `[s, s]` before and after the old latch is consumed.

K22 (production row "Alpha bravo charlie delta."): first hold on "bravo": highlight `[bravo]`, owner row `r1/b0/c0`, `open.keys` `[1]` (t1 is 1). The dismissing tap on "delta": highlight `[]`; then owner `null`, t1 in `closed` true, `open` `[]`, the registration is the same state `s`. Second hold on "charlie": highlight `[charlie]` (and the same after `waitForIdle`), owner row `r1/b0/c0` with state `s`, `open.keys` `[2]` (t2 is 2, not t1); one Ctrl+C press wrote raw `[charlie, charlie]`, read as `[charlie]`.

K07 (rows A `r1/b0/c0` and B `r2/b0/c0`): hold on "bravo" in A: highlight `[bravo]`, `open.keys` `[1]` (tA is 1), owner row `r1/b0/c0`. Hold on "foxtrot" in B: tB is 2, `closed` `[1]`, A's highlight `[]`, B's highlight `[foxtrot]`, owner row `r2/b0/c0`; one Ctrl+C press wrote raw `[foxtrot, foxtrot]`, read as `[foxtrot]`.

The separator: K03 observed `\n` (`here.\nSecond`). K08 and K11, the other two separator checks, were NOT RUN, so the separator is characterized by K03 alone.

K21's `composedAfterLeave` and `registeredThroughout`: not observed (K21 NOT RUN).

## The first failing check: K13

K13 `longPressOnALinkSelects`: a hold on a link glyph must select the link's word and call no link opener (`onLink` 0, highlight `[site]`). Preconditions held: the row was composed with a registered state, and the glyph was a measured point inside the visible part of the text and inside the list viewport. The press arrived: it opened the link (on its release). Failing source (the fixture helpers `glyph` and `hold` are the ones K01 to K12 use: `glyph` is the centre of the character's bounding box in the text layout's coordinates moved to root coordinates, `hold` is `longClick` at that point):

```kotlin
@Test
fun s10_K13_longPressOnALinkSelects() {
    val owner = SelectionOwner()
    rule.setContent { Themed { Host(idle(reply("r1", linkText)), owner) } }
    rule.waitForIdle()
    val key = "r1/b0/c0"
    val tag = "reply:$key"
    precondition("the row is selectable", owner.registeredState(key) != null)
    hold(list(), glyph(tag, "site"))
    observe("K13", "named: onLink, highlight, opened", Triple(links.toList(), highlight(owner, key), recorder.opened))
    assertEquals(emptyList<String>(), links.toList())
    assertEquals(listOf("site"), highlight(owner, key))
    hold(list(), glyph(tag, "https://example.org/x"))
    val bare = highlight(owner, key)
    observe("K13", "bare: onLink, highlight", links.toList() to bare)
    assertEquals(emptyList<String>(), links.toList())
    precondition("a selection inside the address", bare?.size == 1 && bare[0].isNotEmpty())
    assertTrue("the selected word is part of the address: $bare", "https://example.org/x".contains(bare!![0]))
}
```

with `linkText` = `see [site](https://example.org) and https://example.org/x now`.

Message (the first assertion, `onLink` empty): `java.lang.AssertionError: expected:<[]> but was:<[https://example.org]>`. The observation printed just before it: `named: onLink, highlight, opened` was `([https://example.org], [], 0)`. The bare-link half of the check was not reached.

A diagnostic after the failure (a throwaway test, not a check, same fixture, a row "see [site](https://example.org) and plain words now"): a pointer put down on "site" and still down after 650 ms: highlight `[]`, `onLink` `[]`, `opened` 0; after the release: highlight `[]`, `onLink` `[https://example.org]`. The same kind of hold on the plain word "plain": still down after 650 ms highlight `[plain]` (the selection began at the long press). So on the pinned build, native selection does not begin from a link glyph at all, and the release over the link opens it. The control on the plain word shows the hold is delivered and does select where there is no link.

## The owner mechanism as built (disposable, only in the local prototype tree)

- `MessageList.kt`: the SPEC `SelectionOwner` (at most one owner; registrations by identity, only for rows composed now; the claim rules 1 to 4; `released` forgets an owner whose highlight emptied without clearing it again; `unregister` retires an owner holding the disposed state; `layoutDone` latches the first completed layout whose visible items lack the owner's key, `retireLost` consumes that latch for that exact owner only; `checkText` retires on a changed or removed reply text by identity, then length, then content). Test-read fields: `layouts`, and (for D3) `unregistered` row keys and `retireLosts`. A patch-only `SpikeSelection` object holds the on switch (state backed, so one composition can flip it) and a `placed` witness hook called after `layoutDone`, outside the decision.
- The `TextRow` arm: `SelectableRow` when `on && !active && selectableRow(row)`, with lists admitted by a recursive allowlist (paragraphs, headings, quotes and lists of them). It remembers a `SelectionState` (not `rememberSelectionState()`), registers it in a `DisposableEffect`, claims from a `snapshotFlow` of `selectedTexts.isNotEmpty()`, and wraps today's `TextBlock` in `SelectionContainer(state)`. One defaulted `MessageList` parameter `selectionOwner`, and a second, `eligible`, for D2.
- A `SideEffect` retires the owner on `active` and runs `checkText` when the stored head instance or `active` changed. The `LazyColumn` has an outer `layout` modifier whose placement block calls `layoutDone` under `Snapshot.withoutReadObservation`; a `LaunchedEffect` turns `lostSignal` into `retireLost`.
- D1: `TextRow` carries `revision`, the raw reply text of the revision the row was mapped from (set where the row mapper builds the rows). Each selectable row records that text at every pointer down with an Initial pass observer that consumes nothing; the claim's `drawn` is the text recorded at the press that began the attempt, not the list's newest. D2: the claim's `current` comes from `eligible`, which a caller can build from one state snapshot with its running flag; its default is `actionable(rowActions.current(), key)`. It is not wired in `ChatScreen` (not a file of this task); the check that needs it, K17 (c), was not reached. D3: the witnesses exist; K21 was not reached. D4 is a property of the K05 gesture; K05 was not reached.
- `MarkdownView.kt`: `DisableSelection` around the marker `Box` of `ListView`.
- The compiler reported `Condition is always 'false'` on `running = live != null` in the `SideEffect`, because that line only runs when `active` is false. SPEC states it that way and it is harmless.

## What this decides

- P11 and P12 are not written; nothing replaces them. The long press of P10b (path S1: the Select page, the raw text of the reply) is the shipped way to select, on every eligible surface. No native in-place selection ships in this milestone.
- The patch is not kept in the repository: SPEC keeps a patch only for a BUILD. The three fresh executions of the whole class are for a BUILD only and do not apply.

## Limits of this record

- The run stopped at the first valid failure, as ruled. K08 to K11 were written and skipped by that rule; Stage 2 (K02 to K20) was not written. Nothing here says how those checks would have come out.
- K13 is a property of the pinned build (Foundation 1.13.0 link annotations inside a selection container) in Robolectric with Compose test input. It was not observed on a device (the owner's observations of ruling F2 are separate).
- The ChatScreen wiring of D2 and every check that needs D1 to D4 (K05, K17 (c), K21 (b)) were not reached.

S2: DO NOT BUILD, first failing check K13
