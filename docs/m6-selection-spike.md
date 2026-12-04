# Milestone 6, P09: the path S2 spike (record)

This is a historical Milestone 6 experiment. Milestone 7 revisits conversation selection. The measurements and decision below describe the earlier build.

Path S2 is native in-place selection of reply text. This record is the outcome of a time-boxed, disposable, production-shaped prototype that an ordered list of exact local checks was to judge. The decision line is the last line of this file. It follows from the verdict rules of the specification; it was not chosen.

## Summary

- **Decision:** `S2: DO NOT BUILD, reason CALIBRATION/UNOBSERVABLE`.
- **First fact not established:** that one Ctrl+C press on the unmodified Select page writes the clipboard exactly once, as the delta `[bravo]` (check C1a). The delta was `[bravo, bravo]` in execution 1 and again in the restart that followed the one allowed fixture correction (execution 2). The run stops at C1a, and every later check is NOT RUN for the decision.
- **This version corrects an earlier one.** The earlier version of this record reported C1a as passed and ended with `S2: DO NOT BUILD, first failing check K13`. That was wrong, and the decision line changed after Astra's review of that version. This is the record's own finding about itself: the one fixture correction read two equal writes of one press as one entry. That changed the quantity C1a asks for, because it accepts one correct write and two alike. It was therefore not the repair of an input or of a broken observation, and it could not authorize judging what came after C1a. The one correction is used and spent (see "The one fixture correction").
- **What ran afterwards is kept apart.** Executions 2 to 4 ran later checks too, reading a Ctrl+C press through the corrected reading, and a throwaway test probed a hold on a link. They are reported in a diagnostic account that is not part of the verdict. In it, a hold on the named link `site` selected nothing in the Robolectric fixture, and the release called the link opener once.
- **What this decides:** no native in-place selection ships in this milestone (see "What this decides").

## Terms

- Design notes that are not shipped with this repository: SPEC (the specification of the milestone, with its section for task P09, this spike), review 4 (the fourth review of that specification: its clauses D1 to D4 amend P09, and another of its clauses fixes the starting state of a transition) and the plan (which names the tasks). This record states the requirements it needs from them and links none of them. The task names: P09 is this spike; P10a and P10b build the long press that opens the Select page; P11 and P12 are the two follow-on tasks that exist only if this spike records a build.
- D1 to D4, one line each: D1 and D2 (bind a claim to the revision of the surface that started it; read the current eligibility including the running flag), D3 (witness the undrained leave and return of K21 (b) at the placement callbacks), D4 (K05 drags the selection end handle after the initial hold is released). Their requirements are stated in full under "Qualifications of review 4 (D1 to D4) for the checks they touch".
- Checks are named as in the specification: C1a, C1b and C2 (the same as K01) calibrate, the K checks judge. "NOT RUN for the decision" means that the check is not part of the ordered verdict, whether or not its test method physically ran afterwards.
- The Select page is the app's existing full-screen view of a reply's raw text, where text is selected with the platform's own selection.
- Words of the fixture: a toolbar recorder counts the sessions of the platform's selection toolbar (`opened` is how many have started, `open.keys` the tokens of those still open, `closed` the tokens of those finished, in order; the tokens of `open.keys` are compared as a set, so `open.keys == {t}` means that exactly the token `t` is open); a highlight is the list of texts selected in a row's selection state (`selectedTexts.map { it.text }` of the state that the holder registered for the row key, such as `r1/b0/c0`, compared as a list in order); the clipboard delta (also "writes") is the list of entries that one action wrote to the recording clipboard, asserted apart from the highlight. The recorder is provided as `LocalTextContextMenuToolbarProvider` above every selection container (the platform's default toolbar is used only when none is provided; a rerun that provides none sees no session and ends as a failed calibration on a healthy build). Each session's token is its invocation number, and a finished session removes only its own token from `open`. The holder is read by the row key; the node of a row is found by the tag `reply:<row key>`.
- Gestures and keys: a hold is a real long press and a tap a real click, each at a position measured from the text layout; no selection is made by a direct call (not by select-all, not by selecting at an offset). Ctrl+C is the key sequence left Ctrl down, C pressed, Ctrl up. It is sent to the node that holds the selection (for a zero-write check after a retirement or a refusal: the node of the row that held it, `reply:<row key>`, if it is still present; where the row itself is gone, as after the removal in K17 (b), the chord is delivered through an input target that survives, the node that holds focus now, else the list node, without first changing focus or making another selection; if delivery cannot be established, the observation is unavailable, not zero), unless the check names another node: C1a and C1b name `select.piece:0`, K07 names row B, K21 names row R, and K06's retired branch names the node that holds focus now, else the row's node. A key press that never arrives is not a measurement of Copy. As a fact about the disposable prototype and not as a rule: its own presses of K01, K22, K03 and K07 (and those of K08 to K11, which were written and skipped) were sent to the list node, the one with the scroll-to-index action, and not to a row node; its K17 (c) was never written. This changes no observed value.
- The owner is the selection owner of the holder (the `SelectionOwner` described under "The owner mechanism as built"): the one row state, with its row key, its reply key and its text, whose selection the holder tracks. There is at most one, and `null` means none. The word never means the person who owns the project, who is called the project owner.
- The "normalized reading" is the corrected reading of the clipboard that is described in "The one fixture correction".
- Only the section "Frame (fixed before the first prototype edit)" is kept as it was written before the run, in the commit that started the clock. Every other section was written after the run.

## Frame (fixed before the first prototype edit)

- Base commit of the prototype and of its patch: `123df80b9a2a13c8da5efd03a674657d9664ebfb` (main, "Prove bare web links on the real chat screen (#98)").
- Compose BOM `2026.11.01` (`gradle/libs.versions.toml:11`); its pom maps `foundation` and `foundation-android` to `1.13.0`. The Gradle transform cache holds the classes of that foundation, and `META-INF/androidx.compose.foundation_foundation.version` in it reads `1.13.0`.
- Elapsed budget for the prototype and its ordered checks: **300 minutes**, set here, before any prototype edit. The clock starts at the commit date of the commit that first holds this line. Not counted against it: waits for a build slot (measured from starting the wrapper to its first output, an upper bound) and the final clean gates of the documents-only candidate. Reading the specification before this line is not counted.
- Fixture corrections allowed in total for the whole task: one. Used: none yet.
- The ordered checks (SPEC P09): Stage 1 C1a, C1b, C2 (K01), K23, K24, K22, K03, K07, K12, K13, K08, K09, K10, K11; Stage 2 K02, K04, K05, K06, K21 (a) and (b), K14, K15, K16, K17 (a) to (c), K18, K19, K20. The run stops at budget exhaustion or at the first valid failure; every later check is then NOT RUN.
- Governing clauses beyond SPEC (ruling of Astra, review 4): D1 and D2 (bind a claim to the revision of the surface that started it and read the current eligibility including the running flag), D3 (witness the undrained leave and return of K21 (b) at the placement callbacks), D4 (K05 and the handle drag after the initial hold is released). Missing evidence is UNOBSERVABLE under the single correction, never a BUILD from the direct holder tests alone.

## Frame notes (written after the run)

- The clock started with the commit "Record the P09 spike budget before the prototype", dated 2026-12-01T21:06:05Z. That commit holds the frame above and no observation.
- The tests ran on Robolectric `sdk = [37]`, qualifiers `w360dp-h760dp-xhdpi`, `GraphicsMode.NATIVE`.
- Fixture corrections: **one used**, after execution 1, at C1a, and spent (see "The one fixture correction"). The frame's "Used: none yet." was true when it was written.
- A stop rule that the frame does not repeat, from the specification: a broken precondition or an unobservable hook that the one fixture correction did not fix ends the run as `CALIBRATION/UNOBSERVABLE`, names the first fact not established and marks every later check NOT RUN. The specification treats a calibration that does not give its expected value as such a broken hook or precondition (its verdict paragraph: if C1a never opens a session or never writes `bravo`, if C1b never closes the token it opened, or if C2 finds no registered state for its row, "the hook or a precondition is broken"). Such an end is never reported as the failure of a K check or as a defect of native selection. C1a printed two writes again after its correction, so it ends the run in this way.

## Elapsed time (written after the run)

- Budget: 300 minutes. It was not exhausted: 14 minutes were used at the calibration stop and about 20 at the last diagnostic.
- At the calibration stop, the end of execution 2 (21:20:05Z): 840 s, 14 minutes after the start of the clock. Execution 2 is the restart from C1a after the one correction, and it printed `[bravo, bravo]` again.
- At the later link observation, the end of execution 3 (21:23:00Z), the first run that reached K13: 1,015 s, about 17 minutes. Execution 4 ended at 1,133 s and the last diagnostic at 1,188 s, about 20 minutes.
- The wait before each execution was about 1 s. Nothing was subtracted from these times.

## Executions, in order

Each execution is a run of the test class `SelectionSpikeTest`. The class runs its methods in the stated order and skips every method after the first one that fails. A skip in a result file is that stop of the class and says nothing about the decision.

| Step | What ran | Ended (UTC) | Elapsed | Result |
|---|---|---|---|---|
| Execution 1 | five methods: C1a, C1b, C2 (K01), K23, K24 | 21:14:54Z | 529 s | C1a failed with `expected:<[bravo]> but was:<[bravo, bravo]>`; the other four skipped |
| Probe 1 | a throwaway test of one Ctrl+C press on the unmodified Select page | 21:18:52Z | 767 s | the trail of one press: KeyDown Ctrl, KeyDown C, write `bravo`, KeyUp C, write `bravo`, KeyUp Ctrl |
| Execution 2 | the same five methods, restarted from C1a after the one correction | 21:20:05Z | 840 s | all five passed (C1a on the normalized reading, with the raw `[bravo, bravo]` printed again) |
| Execution 3 | fourteen methods: C1a, C1b, C2 (K01), K23, K24, K22, K03, K07, K12, K13, K08, K09, K10, K11 | 21:23:00Z | 1,015 s | nine passed (C1a, C1b, C2, K23, K24, K22, K03, K07, K12); K13 failed; K08 to K11 skipped |
| Execution 4 | the same code and methods as execution 3: a confirming execution, not a rerun to get a different result | 21:24:58Z | 1,133 s | the same result; the 68 printed observation lines are identical to execution 3's |
| Probe 2 | a throwaway test of a held pointer on a named link and on a plain word | 21:25:53Z | 1,188 s | see the diagnostic account |

## The ordered verdict

The ordered checks were to run in the order of the frame and to stop at the first valid failure, at budget exhaustion, or at a broken calibration that the one correction did not fix. They stopped at C1a. The table gives, for every check, the expected value of the specification, the question it would have answered, what was observed for the decision, and the result for the decision. "not observed" means the check took no part in the verdict; several of those test methods physically ran afterwards, and the diagnostic account reports them. The columns of expected values and questions are a reading of the specification, not an implementation. Each expected value carries every outcome, precondition and control that the specification gives for the check, so that a later reader can rerun the check from this record; where the prototype's own check asserted something that the specification does not, the cell says so. The starting state of a transition (what must be observed before a selection is changed or ended) is stated once under the table, in "The starting state of a transition".

Calibration rule, for C1a, C1b and C2 (K01) alike: each calibration uses its own fresh composition and its own fresh toolbar recorder, so that its first token is 1. None reuses the composition or the recorder of another, because a token left open or counted by an earlier check changes what its assertions mean.

| Check | Expected (specification) | Would have answered | Observed | Result for the decision |
|---|---|---|---|---|
| C1a | On the unmodified Select page (`SelectTextScreen("Alpha bravo charlie") {}`, under the calibration rule above, so the first token is 1), a hold on the middle glyph of "bravo" in `select.piece:0`: `opened == 1`, `open.keys == {1}`, `closed` empty; one Ctrl+C press on `select.piece:0` writes the clipboard delta `[bravo]` | On the shipped page, does one hold open exactly one toolbar session, and does one Ctrl+C press produce exactly the clipboard delta `[bravo]`? | `opened` `1`, `open.keys` `[1]`, `closed` `[]`; delta `[bravo, bravo]` in execution 1 and again in execution 2 | **CALIBRATION FAILED** |
| C1b | On the same page under the calibration rule above, a hold on "charlie": `open.keys == {1}`; a tap on the middle of "Alpha": `open` empty, `closed == [1]` (the same token), delta `[]`. C1a and C1b read no highlight: the shipped page has none to read | Does a dismissing tap close the very session the hold opened, with nothing written? | not observed | NOT RUN |
| C2 (K01) | Under the calibration rule above (its own fresh composition and recorder; the assertion stays `open.size == 1`), production row "Alpha bravo charlie delta."; precondition: the holder has a registered state for the row key `r1/b0/c0` (the node is tagged `reply:r1/b0/c0`); a hold on "charlie": that state's highlight `[charlie]`, owner row `r1/b0/c0`, `open.size == 1`; Ctrl+C delta `[charlie]`; row bounds equal with the prototype on and off | Does one word of a production row select in place, with one owner and one session, and the row's bounds unchanged? | not observed | NOT RUN |
| K23 | Thirteen steps of direct holder use on a fake, no composition; owner and clears after each step as listed below | Do the claim rules keep at most one owner and clear exactly what they must? | not observed | NOT RUN |
| K24 | Steps 0 to 5 on the same kind of fake, listed below | Does the visibility decision latch on the first layout that lacks the owner's key, retire only when its consumer runs, never reclaim on return, and never apply an old latch to a later owner? | not observed | NOT RUN |
| K22 | Production row "Alpha bravo charlie delta.". A hold on "bravo": precondition highlight `[bravo]`, owner row `r1/b0/c0`, `open.keys == {t1}`; record `s`, the registered state of the row. A tap on the middle glyph of "delta" in the same row (the dismissing tap that C1b calibrated; no scroll, no run, no new head): precondition `s`'s highlight is empty; then owner null, `t1` in `closed`, `open` empty, the registration still `s`. A hold on "charlie" in the same row: the registration is `s`, `s`'s highlight `[charlie]` (and still so after `waitForIdle`), the owner has row key `r1/b0/c0` and state `s`, `open.keys == {t2}` with `t2 != t1`; Ctrl+C delta exactly `[charlie]`, once | After a dismissal, does the same row select again, without the holder clearing the new selection or keeping the old owner? | not observed | NOT RUN |
| K03 | `> First ends here.\n>\n> Second starts now.`: one row, two layout nodes; a selection from "here" to "Second" copies `"here." + X + "Second"`, X being `\n` or `\n\n` the first time that a new attempt characterizes it, in its own ordered run (the `\n` of the diagnostic account is not a first characterization); that exact escaped string is then required in the attempt's three consecutive runs and in the tasks that port this check. A crossing inside one row is supported | Does a selection cross two paragraphs of one quote row, and with which separator? | not observed | NOT RUN |
| K07 | Rows A (`r1/b0/c0`, "Alpha bravo charlie delta.") and B (`r2/b0/c0`, "Echo foxtrot golf."): a hold on "bravo" in A, with no Copy; precondition: A's highlight `[bravo]`, `open.keys == {tA}`, owner A; a hold on "foxtrot" in B: `tA` in `closed`, `open.keys == {tB}` with `tB != tA`, A's highlight empty, B's `[foxtrot]`, owner B; Ctrl+C on B: delta exactly `[foxtrot]` | Does a selection in a second row retire the first row's selection and session? | not observed | NOT RUN |
| K12 | A tap on a named link and a tap on a bare address: `onLink` once for each, delta `[]`, `opened == 0`. (The prototype's own check also asserted that nothing is highlighted; the specification does not ask for that) | Do taps on links in a selectable row still open them, with nothing written and no toolbar session? | not observed | NOT RUN |
| K13 | A hold on a link glyph: `onLink` 0 and the link's word selected | Does a hold on a link select its word without calling the link opener? | not observed (see the diagnostic account) | NOT RUN |
| K08 | `- outer\n  - inner words`: a hold on "words" selects "words"; "outer" to "inner" copies `"outer" + X + "inner"`, with no bullet marker (the glyph U+2022); X is `\n` or `\n\n` the first time that a new attempt characterizes it, in its own ordered run, as for K03; that exact separator is then required in the attempt's three consecutive runs and in the tasks that port this check | Does selection inside a nested item, and across items, leave out the marker? | not observed | NOT RUN |
| K09 | `- top\n  - [x] done task text`: copies `"done task"`, with no box glyph | Does a checked nested task item select its words and never its box? | not observed | NOT RUN |
| K10 | A 4,000-character list item cut into rows; precondition: a continuation row exists; in that continuation row (the same row for both), a word is selected, then a phrase | Does the continuation row of a cut item select a word and a phrase? | not observed | NOT RUN |
| K11 | `1. first item\n2. second`: copies `"first item" + X + "second"`, with no `1.` or `2.`; X is `\n` or `\n\n` the first time that a new attempt characterizes it, in its own ordered run, as for K03; that exact separator is then required in the attempt's three consecutive runs and in the tasks that port this check | Does selection across ordered items leave out the numbers? | not observed | NOT RUN |
| K02 | A hold and a drag select the phrase `"bravo charlie delta"` | Does a drag extend a held word to a phrase? | not observed | NOT RUN |
| K04 | The words of a heading and of a quote select without `#` or `>` | Do headings and quotes select their words and not their marks? | not observed | NOT RUN |
| K05 | A 2,500-character paragraph in rows c0 and c1, then the row of the next reply, `r2`. The initial word hold in c0 is finished, and its exact highlight, owner and open toolbar token are observed without copying; then the selection end handle is dragged in one continuous gesture across the measured edge of c1 and into the measured bounds of `r2`'s row (D4, below; precondition: the last position of that drag lies inside `r2`'s row bounds, after crossing c1's): the highlight is exactly c0's text from the word to its end | Does a selection stop at the edge of its own row? | not observed | NOT RUN |
| K06 | A selected row scrolled partly off screen and back. If its highlight is unchanged, Ctrl+C writes the K05 string once. If it is gone (the retired branch), there is no session, and Ctrl+C sent to the node that holds focus now (`onNode(isFocused())`), else to the row's node, writes zero new | Does a partly visible row keep its selection, and does a retired selection copy nothing? | not observed | NOT RUN |
| K21 (a) | Twelve replies, the owner a word in a middle reply's row R. Scroll by the measured distance `d` that puts R's key just out of the visible items (precondition: R's key is absent from `visibleItemsInfo`); record `composedAfterLeave`, whether R still has a registered state at that parked leave (`owner.registeredState(R) != null`; it may be false). At once, whether or not R is still registered: the owner is null, the owner's token is in `closed`, `open` is empty; and R's highlight is empty if its state is still registered (this holds for K21 (a) only: there the absence of a state is not an empty highlight). Scroll back the same distance (precondition: R's key is visible again, confirmed before the next checks): highlight empty, owner null, Ctrl+C on R writes 0; a new hold in R selects exactly its word (owner R, one open token `tb`) | Does a selection retire when its row scrolls fully out of the list, and stay retired when the row returns? | not observed | NOT RUN |
| K21 (b) | From (a)'s last hold, record `sb`, the registered state of R, and assert that it is not null: the opposite registration condition to (a), where the state may be gone; here it must exist and survive both placements. In one UI block, with no frame and no coroutine in between, `listState.dispatchRawDelta` by `d` (precondition read in the block: R's key is absent from `visibleItemsInfo`), then by `-d` (precondition read in the block: R's key is present), then record `registeredThroughout` (the registration is still `sb`). Two more preconditions, read in the same block: the layout count advanced after each delta (the placement block that calls `layoutDone` ran after each delta, not only in a later frame), and `registeredThroughout` is true. D3, below: the actual membership of R is recorded at the two qualifying placement callbacks, and there is no unregister of `sb` and no `retireLost` delivery from just before the first delta through the return sample. Only then `waitForIdle`: owner null, R's highlight empty, `tb` in `closed`, `open` empty, Ctrl+C on R writes 0; a new hold in R selects exactly its word | Does a selection retire when its row leaves and returns inside one undrained drive, with the registration retained throughout? | not observed | NOT RUN |
| K14 | Two chats under `key(sessionKey)`, identical row keys and text; the chat is switched: the old highlight is empty (the highlight read is that of the state recorded at the start of the transition, the state that held the selection, as K22 records `s`; the row key now holds the new chat's fresh state, whose empty highlight proves nothing), owner null, the owner's token is in `closed` and no token of it is in `open`, Ctrl+C writes 0; once idle, a new hold selects the new text exactly | Does a chat switch retire the selection although the new chat has the same keys and text, and does the new chat then select again? | not observed | NOT RUN |
| K15 | A new run starts: the same outcome as K14 (the old highlight, that of the state recorded at the start of the transition, empty, although its registration is gone by design while the reply is ineligible; owner null, the owner's token in `closed` and none in `open`, Ctrl+C writes 0); while the reply is ineligible, a hold in the old reply selects nothing and opens no session; once idle, a new hold selects the new text exactly | Does the start of a run retire the selection and refuse new ones until the transcript is idle? | not observed | NOT RUN |
| K16 | A live reply replaced by its stored version under a reused row key: the same outcome as K15 (the old highlight read is that of the state recorded at the start of the transition, as in K15, and not whatever the reused row key holds afterwards), including that before settlement a hold in the old reply selects nothing and opens no session; once idle again, a hold selects the new text exactly | Does the swap from the live reply to the stored one, with the same row key, retire the old selection? | not observed | NOT RUN |
| K17 (a) | `r1 = "Alpha bravo charlie delta.\n\nTail words here."`, a hold on "charlie" in its first row; a new stored head, `r1.copy(text = "Alpha bravo charlie delta.\n\nTail words changed.")`, changes the second paragraph to `Tail words changed.`; precondition: the first row has the same key and an equal chunk before and after, and `registeredState(key)` is the same instance, so nothing is disposed. Then: the old highlight is empty, owner null, the token is in `closed` and none is in `open`, Ctrl+C writes 0; once idle, a new hold selects the new text exactly | Does a changed reply text retire a selection in a row that did not itself change, and does the row then select again? | not observed | NOT RUN |
| K17 (b) | The owner's reply is removed from the stored head: the same outcome as K17 (a) (the old highlight, that of the state recorded at the start of the transition, empty, although its registration is gone; owner null, the token in `closed` and none in `open`, Ctrl+C, sent as the gestures paragraph says for a removed row, writes 0), and `registeredState` is null for each of its row keys; once idle, a new hold selects the new text exactly, made on eligible text and not on the removed node | Does removing the reply retire its selection and its registrations, and does eligible text then select again? | not observed | NOT RUN |
| K17 (c) | `r1` as in (a), drawn and idle, and unowned at the start (the first claim is the refused one, by design); the fixture's current-state callback (`MessageList`'s `current`) is set to return `[changed]`, where `changed = r1.copy(text = "Alpha bravo charlie delta.\n\nTail words changed.")`, without drawing it. A hold on "charlie" in `r1/b0/c0` (precondition: its registered state is not null): after `waitForIdle` that state's highlight is empty, the owner null, `open` empty (a token opened and already closed by the refusal may be in `closed`; a token still open is forbidden), Ctrl+C on the row writes 0. Then the changed stored head is drawn (precondition as in (a): the same key, an equal first chunk and the identical registered state instance, so that disposal cannot pass as refusal): still no owner, highlight empty, `open` empty, Ctrl+C writes 0. A fresh hold on "bravo": highlight `[bravo]`, owner `r1/b0/c0` whose `text` equals `changed.text`. Then an equal-content refold, `r1c = changed.copy(text = String(changed.text.toCharArray()))`, is both drawn and returned from the current-state callback (asserted: `r1c == changed` and `r1c.text !== changed.text`): the same owner record, highlight `[bravo]`, the same open token, Ctrl+C writes exactly `[bravo]` (D1 and D2, below) | Does a claim refuse a selection whose drawn revision is not the current one, and keep one that was only refolded? | not observed | NOT RUN |
| K18 | `swipeUp` on prose: `firstVisibleItemIndex` or its offset moves in the scroll direction, no highlight, and zero writes from the swipe itself (the clipboard delta from before the swipe to after it is empty; a later Ctrl+C that adds no write does not replace this) | Does a vertical drag on selectable prose still scroll, select nothing and write nothing? | not observed | NOT RUN |
| K19 | The drawer gesture works from selectable prose (`covered == true`) | Does the drawer gesture still work from a selectable row? | not observed | NOT RUN |
| K20 | `swipeLeft` on wide code text and on wide table text: each shows `HorizontalScrollAxisRange.value > 0` and a measured positive sideways displacement (from a fresh zero offset, or as the change from before to after each swipe: the table scroll state is shared, so an offset that was already positive is not displacement); "Copy code" and "Copy table" each write exactly their production source once | Do wide code and tables still scroll sideways and copy exactly their source? | not observed | NOT RUN |

What execution 1 printed for C1a, and then stopped on:

```
SPIKE|C1a|opened|1
SPIKE|C1a|open.keys|[1]
SPIKE|C1a|closed|[]
SPIKE|C1a|writes|[bravo, bravo]
SPIKE|STOP|s01_C1a_calibrateOpenAndCopyOnTheSelectPage|FAILURE|expected:<[bravo]> but was:<[bravo, bravo]>
```

What execution 2 (the restart after the correction) printed for C1a; the last line is the normalized reading:

```
SPIKE|C1a|opened|1
SPIKE|C1a|open.keys|[1]
SPIKE|C1a|closed|[]
SPIKE|C1a|press writes (raw)|[bravo, bravo]
SPIKE|C1a|writes|[bravo]
```

K21's `composedAfterLeave` and `registeredThroughout`: not observed. The separator of a selection across text nodes (`\n` or `\n\n`): not characterized for the decision (the `\n` that the diagnostic account prints for K03 is not a first characterization: a new attempt characterizes each separator afresh). The three consecutive fresh runs of the whole class: not applicable, they are required only for a build.

### The starting state of a transition

SPEC and review 4 give one rule, stated here once for all checks:

- A retirement transition starts from an observed non-empty highlight, an owner and an open toolbar session (its token), with no Ctrl+C (no Copy) before it. This covers K06, K07, K14 to K16, K17 (a) and (b), K21 (a) and (b), and the dismissing tap of K22 (whose preconditions observe the hold first). The extension of K05 starts the same way, with the gesture of D4 (below).
- A refusal or a fresh hold starts in the stated empty state and is not a retirement transition: K17 (c)'s first hold starts from no owner by design, because its first claim is the refused one, and K22's second hold starts after an asserted dismissal, so it has no old token to require.

### Expected values of K23, step by step

Direct holder use, without composition, on a holder built with two fakes: `SelectionOwner(selected = { it in chosen }, clear = { cleared += it; chosen -= it })`, where `chosen` is a set of states and `cleared` a list of the cleared states in order. A clear also removes its state from `chosen`, so each `chosen += s` below re-selects `s`. `k` is the row key `r1/b0/c0`, and `s1` to `s4` are plain selection states that are never attached to a composition. "Owner `k`" means that the holder's owner has the row key `k`.

1. `register(k, s1)`, `chosen += s1`, `claim(k, "r1", "t", "t", s1)`: owner `k`, `cleared` empty.
2. The same claim again: `owner.owner` is the same `Owner` instance (`assertSame`), `cleared` empty.
3. `register(k, s2)`, `unregister(k, s1)`: `registeredState(k) === s2`, owner null, `cleared == [s1]`.
4. `claim(k, "r1", "t", "t", s2)` with `s2` not in `chosen`: owner null, `cleared == [s1, s2]`.
5. `chosen += s2`, `claim(k, "r1", null, "t", s2)` (nothing drawn): owner null, `cleared.last() === s2`, size 3.
6. `chosen += s2`, `claim(k, "r1", "t", "u", s2)` (drawn `"t"`, current `"u"`): owner null, `cleared.last() === s2`, size 4.
7. `chosen += s2`, `claim(k, "r1", "t", String("t".toCharArray()), s2)` (the current text is an equal copy of `"t"` that is not the same instance): owner `k` with text `"t"`, `cleared` size 4.
8. `chosen -= s2`, `released(s2)`: owner null, `cleared` size 4.
9. `chosen += s2`, `claim(k, "r1", "t", "t", s2)`: owner `k`, `cleared` size 4.
10. `register("y", s4)`, `chosen += s4`, `claim("y", "r2", "u", "u", s4)`: `cleared.last() === s2`, size 5; owner `y` with reply key `r2` and text `"u"`, the only owner.
11. `released(s2)`: owner `y`.
12. `chosen += s3`, `claim("x", "r1", "t", "t", s3)` with `s3` never registered: owner `y`, `cleared.last() === s3`, size 6, `s4` not in `cleared`.
13. `claim("y", "r2", "u", "v", s4)`: owner null, `cleared.last() === s4`, size 7.

### Expected values of K24, step by step

The same kind of holder and fakes (`chosen`, `cleared`), no composition; `s` and `s2` are states, `k` as above.

0. No owner: `layoutDone { error("read without an owner") }` never calls the visibility predicate, so it throws nothing (the layout is still counted).
1. `register(k, s)`, `chosen += s`, `claim(k, "r1", "t", "t", s)`: owner `k`.
2. Partly visible (the key is present): `layoutDone { it == k }`, `retireLost()`: owner `k`, `cleared` empty.
3. Absent, then present before the consumer runs: `layoutDone { false }`: owner still `k`, `cleared` empty (nothing retires inside a layout); `layoutDone { it == k }`; `retireLost()`: owner null, `cleared == [s]`, `registeredState(k) === s` (the registration is retained).
4. The return does not reclaim it: `layoutDone { it == k }`, `retireLost()`: owner null, `cleared == [s]`.
5. An old latch never retires a later owner: `chosen += s`, `claim(k, "r1", "t", "t", s)`: owner `k`; `layoutDone { false }` latches; `register("y", s2)`, `chosen += s2`, `claim("y", "r2", "u", "u", s2)`: owner `y`, `cleared == [s, s]`; then `retireLost()`: owner `y`, `cleared == [s, s]`.

### Qualifications of review 4 (D1 to D4) for the checks they touch

- K05, D4: finish the initial word hold, observe its exact highlight, owner and open toolbar token without copying, then drag the selection end handle in one continuous gesture across the measured edge of c1 and into the measured bounds of `r2`'s row, and verify the exact extent that stays in c0. As review 4 read the pinned library, the toolbar is hidden while the initial pointer is down, so its token cannot be required before that release; this is why the handle, and not the initial pointer, is dragged. The old highlight, owner and token are required before the retirement or extension, not before a fresh hold that follows an asserted dismissal. A handle drag may transiently hide the toolbar; what is required is the actual crossing and the final highlight. A synthetic selection call, or a pointer that ends inside c0, is not a substitute.
- K17 (c), D1: each attempted claim is bound to the raw revision of the surface that started it, not to the list as read on delivery; a pending attempt on an unequal revision is invalidated and not reassigned to the successor; equal-content refolds are preserved. K17 (c) must also witness an actual selected attempt on the old revision that is delivered after both the parent list and the current-state input have advanced to the new revision, and the actual application of the equal-but-distinct control head. The existing mismatch case, the zero writes after the refusal and the fresh successful hold stay. If the prototype cannot bind a real attempt within the spike rules, there is no BUILD.
- K17 (c), D2: the current eligible reply is resolved from one state snapshot, with its items and its running flag, through an internal callback that the chat screen passes where necessary. Draw idle, advance only the callback to polling with unchanged settled items, and require a witnessed hold to leave no owner, highlight, open token or Ctrl+C write before the redraw. The disposable prototype's file allowance includes that wiring in the chat screen if needed; the merge stays documents-only.
- K21 (b), D3: record the actual membership of R in the list at the two qualifying placement callbacks; assert that `sb` is not null and that the registration is the same at the leave and at the return, with no unregister of it and no `retireLost` delivery from just before the first move through the return sample; then drain and assert the external outcomes above. Use only two samples of the target during the drive, not a production layout history and not a forced scan with no owner. These witnesses sit outside the visibility decision that a break would mutate. If any of the four preconditions of K21 (b) fails, or the drive cannot be witnessed or read inside one block on the pinned build, it is a broken precondition under the one correction; if it still fails, the run ends `S2: DO NOT BUILD, reason CALIBRATION/UNOBSERVABLE` with that fact, never a BUILD on polling current visibility and never one resting on K24 alone. A K21 (b) red is an observed product failure only when all four preconditions held. No step relies on lazy disposal: both `composedAfterLeave` and `registeredThroughout` are recorded, because disposal can retire the owner before the visibility path does.

## The one fixture correction

- The observation that failed: C1a in execution 1. After the hold on the middle glyph of "bravo" in `select.piece:0` the toolbar had opened exactly one session (`opened` 1, `open.keys` `[1]`, `closed` `[]`), but one Ctrl+C press wrote `[bravo, bravo]` where `[bravo]` was expected.
- Cause: a throwaway key-event probe (probe 1, run after execution 1) pressed Ctrl+C once on the unmodified Select page. Its trail was KeyDown Ctrl, KeyDown C, write `bravo`, KeyUp C, write `bravo`, KeyUp Ctrl. So in this test environment the shipped page writes the clipboard at the key down of C and again at its key up. The page is unmodified shipped code.
- What changed, after execution 1 and before execution 2: only how the writes of one press are read, as the prototype's author reports. The reader returns the raw delta of a press unless it is exactly two equal entries, which it returns as one entry: `return if (delta.size == 2 && delta[0] == delta[1]) listOf(delta[0]) else delta`. So one write and the same text written twice both read as `[bravo]`, and the reader cannot tell them apart. Any other delta (two unequal entries, three or more, none) is returned as it is: C1a, which expects exactly `[bravo]`, fails on every one of them, while a check that expects no write correctly sees the empty delta. The raw delta of every press is printed as `press writes (raw)`. The author reports that this correction changed only the clipboard reader, not the gesture, the page, the prototype mechanism or the expected literals, and that no second fixture correction was attempted. That is the author's report and not captured evidence: the results show the delta, the final test source shows how it was read, and neither is an edit history (the test class later grew from five methods to fourteen, and a second throwaway probe ran). Expected literals that did not change are not acceptance criteria that did not change: the reader changed what C1a accepts (see the next item). The run then restarted from C1a (execution 2).
- Why it does not count, as this record's own finding about itself: the one correction that the specification allows is for a broken precondition or an unobservable hook, that is, for an input or for a broken observation. C1a asks for the clipboard delta of one press, `[bravo]`. The harness worked as built and nothing needed repair; what failed is C1a's exact expected value. The input (the hold and the key press) and the observation (a recording clipboard that appends one entry per write call, which the probe's trail agrees with) were not broken: they showed what the shipped page does. Reading two equal writes as one did not repair either of them. It changed the quantity that is asked for, from the clipboard delta of one press to one logical Copy command, and it accepts one correct write and two alike. So it could not authorize judging what came after, and the restart printed the raw `[bravo, bravo]` again. That is why the decision line changed after review.
- The one correction was used and is spent.

## Diagnostic account (not part of the verdict)

This account says what executions 2, 3 and 4 and the second throwaway test physically ran and printed after the calibration had already ended the verdict at C1a. It decides nothing. Where those methods read a Ctrl+C press they read it through the normalized reading of the clipboard, and the class went on under its own rule (a stop after its own first failing method) instead of the verdict's stop at C1a.

### What the methods printed

| Check | Result in execution 3 (execution 4 the same) | Normalized reading used (raw delta printed) |
|---|---|---|
| C1a | passed (in execution 1: failed) | yes, raw `[bravo, bravo]` |
| C1b | passed | no: the delta after the tap, `[]`, was read raw |
| C2 (K01) | passed | yes, raw `[charlie, charlie]` |
| K23 | passed | no clipboard involved |
| K24 | passed | no clipboard involved |
| K22 | passed | yes, raw `[charlie, charlie]` |
| K03 | passed | yes, raw `[here.\nSecond, here.\nSecond]` |
| K07 | passed | yes, raw `[foxtrot, foxtrot]` |
| K12 | passed | no: the delta, `[]`, was read raw |
| K13 | **failed** | no clipboard involved |
| K08, K09, K10, K11 | written, skipped by the class after K13 (they would have used the normalized reading) | not run |

For K01, K22, K07 and K03 the specification asks for the delta of one press (for K22: once). Their raw deltas are two equal writes, so these methods establish the copied text and do not establish a single write. The `\n` that K03 printed (`copied across nodes`) is an observation of this diagnostic only and not a first characterization of the separator: a new attempt characterizes K03's separator afresh (see K03 and "To try path S2 again").

Every observation line that execution 3 printed, in order. Execution 4 printed the same 68 lines, and execution 2 printed the first 37 of them (up to the last K24 line).

```
SPIKE|C1a|opened|1
SPIKE|C1a|open.keys|[1]
SPIKE|C1a|closed|[]
SPIKE|C1a|press writes (raw)|[bravo, bravo]
SPIKE|C1a|writes|[bravo]
SPIKE|C1b|open.keys after the hold|[1]
SPIKE|C1b|open after the tap|[]
SPIKE|C1b|closed|[1]
SPIKE|C1b|writes|[]
SPIKE|K01|highlight|[charlie]
SPIKE|K01|owner.rowKey|r1/b0/c0
SPIKE|K01|open.size|1
SPIKE|K01|press writes (raw)|[charlie, charlie]
SPIKE|K01|writes|[charlie]
SPIKE|K01|bounds with the patch|Rect.fromLTRB(0.0, 1332.0, 720.0, 1408.0)
SPIKE|K01|bounds without the patch|Rect.fromLTRB(0.0, 1332.0, 720.0, 1408.0)
SPIKE|K23|step 1 owner row and cleared|(r1/b0/c0, 0)
SPIKE|K23|step 2 same Owner instance and cleared|(true, 0)
SPIKE|K23|step 3 registered is s2, owner, cleared|(true, null, [true])
SPIKE|K23|step 4 owner, cleared|(null, [s1, s2])
SPIKE|K23|step 5 owner, last cleared is s2, size|(null, true, 3)
SPIKE|K23|step 6 owner, last cleared is s2, size|(null, true, 4)
SPIKE|K23|step 7 owner row, text, cleared size|(r1/b0/c0, t, 4)
SPIKE|K23|step 8 owner, cleared size|(null, 4)
SPIKE|K23|step 9 owner row, cleared size|(r1/b0/c0, 4)
SPIKE|K23|step 10 last cleared is s2, size, owner row, reply, text|[true, 5, y, r2, u]
SPIKE|K23|step 11 owner row|y
SPIKE|K23|step 12 owner row, last cleared is s3, size, s4 cleared|[y, true, 6, false]
SPIKE|K23|step 13 owner, last cleared is s4, size|(null, true, 7)
SPIKE|K24|step 0 layouts|1
SPIKE|K24|step 1 owner row|r1/b0/c0
SPIKE|K24|step 2 owner row, cleared|(r1/b0/c0, 0)
SPIKE|K24|step 3 after the absent layout: owner row, cleared|(r1/b0/c0, 0)
SPIKE|K24|step 3 after the return and the consumer: owner, cleared, registration retained|(null, [true], true)
SPIKE|K24|step 4 owner, cleared size|(null, 1)
SPIKE|K24|step 5 owner row, cleared before the latch is consumed|(y, [s, s])
SPIKE|K24|step 5 owner row, cleared after the old latch is consumed|(y, [s, s])
SPIKE|K22|first highlight|[bravo]
SPIKE|K22|first owner row|r1/b0/c0
SPIKE|K22|first open.keys|[1]
SPIKE|K22|highlight after the dismissing tap|[]
SPIKE|K22|owner after the tap|null
SPIKE|K22|t1 in closed|true
SPIKE|K22|open after the tap|[]
SPIKE|K22|registration is the same state|true
SPIKE|K22|second highlight|[charlie]
SPIKE|K22|second highlight after waitForIdle|[charlie]
SPIKE|K22|second owner row, state is s|(r1/b0/c0, true)
SPIKE|K22|tokens t1, t2, open.keys|(1, 2, [2])
SPIKE|K22|press writes (raw)|[charlie, charlie]
SPIKE|K22|writes|[charlie]
SPIKE|K03|raw highlight|[here., Second]
SPIKE|K03|press writes (raw)|[here.\nSecond, here.\nSecond]
SPIKE|K03|copied across nodes|here.\nSecond
SPIKE|K07|A highlight|[bravo]
SPIKE|K07|A open.keys|[1]
SPIKE|K07|A owner row|r1/b0/c0
SPIKE|K07|tA, tB, closed|(1, 2, [1])
SPIKE|K07|A highlight after|[]
SPIKE|K07|B highlight|[foxtrot]
SPIKE|K07|owner row after|r2/b0/c0
SPIKE|K07|press writes (raw)|[foxtrot, foxtrot]
SPIKE|K07|writes|[foxtrot]
SPIKE|K12|onLink after the named tap|[https://example.org]
SPIKE|K12|onLink after the bare tap|[https://example.org, https://example.org/x]
SPIKE|K12|writes, opened, highlight|([], 0, [])
SPIKE|K13|named: onLink, highlight, opened|([https://example.org], [], 0)
SPIKE|STOP|s10_K13_longPressOnALinkSelects|FAILURE|expected:<[]> but was:<[https://example.org]>
```

Reading the tuples: the values follow the order of their label. A `true` or `false` answers the identity question that the label names (`same Owner instance`, `registered is s2`, `last cleared is s2`, `s4 cleared`, `registration retained`). In a `cleared` list such as `[true]`, each entry says whether that cleared state is the one the expectation names: `s1` in K23 step 3, `s` in K24 step 3. A `cleared` list of names such as `[s1, s2]` or `[s, s]` gives the cleared states in order, and a number printed for `cleared` or for the size is the length of that list. `s`, `s1`, `s2` name selection states, `null` means no owner, and `y` and `r1/b0/c0` are row keys.

### K13, the link hold

K13 `longPressOnALinkSelects`: a hold on a link glyph must select the link's word and call no link opener (`onLink` 0, highlight `[site]`). Its preconditions held in code: the row was composed with a registered state, and the glyph was a measured point inside the visible part of the text and inside the list viewport. The press arrived: the same point opened the link on a tap in K12, and the hold ended with one call of the opener (the throwaway test below shows that it came on the release). The failing source (the helpers `glyph` and `hold` are the ones that the calibration and the other gesture checks use: `glyph` is the centre of the character's bounding box in the text layout's coordinates moved to root coordinates, and `hold` is `longClick` at that point):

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

The assertion that failed is the first one, `assertEquals(emptyList<String>(), links.toList())`, with the message `java.lang.AssertionError: expected:<[]> but was:<[https://example.org]>`. The observation printed just before it: `named: onLink, highlight, opened` was `([https://example.org], [], 0)`. So the opener was called once, nothing was selected (the next assertion expects `[site]`) and no toolbar session opened.

K13 is not unobservable: the hold was measured, the press arrived, and the named-link observation is real evidence of what that hold did in that fixture. It is kept as a diagnostic and as a regression case for a retry. It is not the verdict, because the run had already stopped at C1a, and no check after a failed calibration decides.

The hold was on the named word `site`. The bare address was tapped in K12 and never held, so the bare-link half of the source (from the second `hold`) was not reached. That half is the prototype author's reading, not the specification's, which gives K13 only as `onLink` 0 and the link's word. In the quoted source it has three parts. The opener count after the second hold (`onLink` 0) is an assertion. That the held bare address selected one non-empty entry at all is written as a precondition (the line `precondition("a selection inside the address", ...)`), which the prototype reports as a broken precondition and not as a K13 failure. That this selected text is contained in the address is an assertion. A retry must make the existence of that selection an assertion too.

### The 650 ms hold

After execution 4 a second throwaway test (its source was not kept) held a pointer down on the named link `site` and then on the plain word `plain`, and read the state after 650 ms with the pointer still down and again after the release. It printed, for `site`: after 650 ms highlight `[]`, `onLink` `[]`, `opened` 0; after the release highlight `[]` and `onLink` `[https://example.org]`. For `plain`: after 650 ms highlight `[plain]`, and after the release highlight `[plain]`.

It differs from the fixture's holds in at least these ways, as far as its output shows. It read the state while the pointer was still down, where the fixture's `hold` is `longClick`, read after the release. Its plain-word hold opened no toolbar session (`opened` 0), where every fixture hold of a plain word (K01, K22, K07) opened one; that difference was not investigated. And its row text differs from K13's: its output names a word `plain`, which K13's text does not contain. So it is a weaker observation than a check. It shows that selection had begun at the long press on the plain word and not on the named link. That the press on the link arrived is shown by K13's own opener call, not by this test.

### What this supports, and what it does not

- Supported: on the pinned build (Foundation 1.13.0), in the Robolectric fixture with Compose test input, selection did not begin from the held named-link glyph `site`, and the release called the opener once. In the throwaway test the plain word `plain` selected at the long press.
- Not shown: a held bare address (it was never held), another kind of link, another version of Foundation, a device, or TalkBack.
- The cause is an inference, not a measurement. Reading the pinned Foundation classes suggests it: the clickable box that Foundation draws over a link range consumes the pointer down and has no long-click handler, and the selection gesture waits for a down that nobody has consumed. The prototype's own first-down observer consumes nothing, and the same selection container selected plain words in this fixture (K01, K22, K07). Nothing was measured on a device or on other versions.

## The owner mechanism as built (disposable, only in the local prototype tree)

- `MessageList.kt`: the specification's `SelectionOwner` (at most one owner; registrations by identity, only for rows composed now; the claim rules 1 to 4; `released` forgets an owner whose highlight emptied without clearing it again; `unregister` retires an owner holding the disposed state; `layoutDone` latches the first completed layout whose visible items lack the owner's key, and `retireLost` consumes that latch for that exact owner only; `checkText` retires on a changed or removed reply text, by identity, then length, then content). Test-read fields: `layouts` and, for D3, the `unregistered` row keys and `retireLosts`. A patch-only `SpikeSelection` object holds the on switch (state backed, so one composition can flip it) and a `placed` hook that is called after `layoutDone`, outside the decision.
- The `TextRow` arm: `SelectableRow` when `on && !active && selectableRow(row)`, with lists admitted by a recursive allowlist (paragraphs, headings, quotes and lists of them). It remembers a `SelectionState` (not `rememberSelectionState()`), registers it in a `DisposableEffect`, claims from a `snapshotFlow` of `selectedTexts.isNotEmpty()`, and wraps today's `TextBlock` in `SelectionContainer(state)`. `MessageList` gains two defaulted parameters: `selectionOwner`, and `eligible` for D2.
- A `SideEffect` retires the owner on `active` and runs `checkText` when the stored head instance or `active` changed. The `LazyColumn` has an outer `layout` modifier whose placement block calls `layoutDone` under `Snapshot.withoutReadObservation`, and a `LaunchedEffect` turns `lostSignal` into `retireLost`.
- `MarkdownView.kt`: `DisableSelection` around the marker `Box` of `ListView`.
- D1, as built and not proved: `TextRow` carries `revision`, the raw reply text of the revision the row was mapped from. Each selectable row stores that text in a mutable slot at every first pointer down, with an Initial-pass observer that consumes nothing, and the claim's `drawn` is the slot's value at delivery. Not proved: that a delayed attempt stays bound to the revision it started on (the check for it, K17 (c), was not reached), and that an equal-content refold is preserved (its control was not run).
- D2, not wired: the claim's `current` comes from a defaulted `eligible` callback whose default is `actionable(rowActions.current(), key)`, which does not read the running flag. The D2 clause allowed the disposable prototype to wire the chat screen where needed. The prototype did not (the task's list of three files for the prototype did not name the chat screen), so nothing passes a callback from the chat screen, and K17 (c) did not run.
- D3, instrumentation and not witnesses: the prototype has a placement hook, a log of unregistered row keys and a count of `retireLost` deliveries. It captured neither of the two samples that K21 (b) requires; K21 was not reached.
- D4 is a property of the K05 gesture; K05 was not reached.
- The compiler reported `Condition is always 'false'` on `running = live != null` in the `SideEffect`, because that line runs only when `active` is false. The specification states it that way, and it is harmless.

## What this decides

- P11 and P12 are not written, and nothing replaces them.
- The long press of the next task (P10b) opens the reply's Select page, which shows the raw text of the reply. That is how eligible reply text is selected in this milestone. No native in-place selection ships in this milestone.
- An observation about the shipped Select page that the calibration produced: in this test environment, one Ctrl+C press on that page writes the same text to the clipboard twice, at key down and at key up (`[bravo, bravo]`; the two writes are equal, the text is not corrupted). Whether a phone with a hardware keyboard shows it was not measured. No fix is part of this task.
- The prototype is not kept in the repository: a patch is kept only for a build, and the three consecutive fresh executions of the whole class are required only for a build. Neither applies to this decision.

## To try path S2 again

Requirements for a new attempt, in this order:

1. First a legitimate single-write calibration on the intended build, in which one Ctrl+C press writes the clipboard once; or a different clipboard contract, approved before any new experiment. The normalized reading of this attempt is not such a contract.
2. A hold on a link must select without activating the link opener, while taps on links keep opening them (K13 and K12). A newer Foundation, or another way of presenting links, is a reason to run the experiment again, not evidence that it passed.
3. Then the full ordered run from C1a, with a new budget and one correction: the clauses D1 to D4, including the wiring of the current eligibility from the chat screen; K13's bare-link half with the existence of its selection as an assertion; the separators of K03, K08 and K11, each characterized afresh in the attempt's own ordered run (one newline or two the first time; the `\n` of the diagnostic account is not a first characterization) and then required exactly in the attempt's three consecutive runs and in the tasks that port them; three consecutive fresh green executions of the whole class on the pinned build; and a replayable patch.

## Limits of this record

- The verdict stops at C1a. Nothing in this record says how any later check would have come out for the decision. K08 to K11 were written and skipped by the class; Stage 2 (K02, K04, K05, K06, K21 (a) and (b), K14, K15, K16, K17 (a) to (c), K18, K19, K20, in that order) was not written.
- The link observation is of one named link on the pinned build, in Robolectric with Compose test input. It was not observed on a device (the project owner's separate observations on a phone are not part of this record), and its cause in Foundation is an inference from reading code.
- D1 to D4 were not proved (see "The owner mechanism as built"). A later attempt must rerun those checks and not port assumptions from this prototype.
- The double write on the Select page was seen in the test environment only.
- Where the specification leaves a detail open, this record leaves it open too: for example the reply texts of K02, K04, K14 to K16 and K18 to K20, and the word that a held bare address selects in K13. A later run must choose such a detail and record the choice.
- Deviations on record: executions 3 and 4 and the second throwaway test ran after the calibration had ended the verdict, and execution 4 only confirmed execution 3 (the same code). The two throwaway tests were outside the three files that the task listed for the prototype (two production files and the spike test class); neither merged.

S2: DO NOT BUILD, reason CALIBRATION/UNOBSERVABLE
