package pl.rycerz.apofis.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.rycerz.apofis.api.SessionDto
import pl.rycerz.apofis.db.SessionEntity

/** The bookkeeping of one refresh's list sightings and the partition that decides what is offered, on plain values. */
class OtherPartitionTest {
    private fun dto(
        id: String,
        source: String = "cli",
        title: String? = "t $id",
        preview: String? = "p",
        messages: Int = 1,
        pinned: Boolean = false,
        archived: Boolean = false,
        hidden: Boolean = false,
        root: String? = null,
        lineage: List<String> = emptyList(),
        child: String? = null,
        parent: String? = null,
        lastActive: Double? = 2.0,
        startedAt: Double = 1.0,
    ): SessionDto = listRowDto(
        id = id, source = source, title = title, preview = preview, messages = messages, pinned = pinned, archived = archived,
        hidden = hidden, root = root, lineage = lineage, child = child, parent = parent, lastActive = lastActive,
        startedAt = startedAt,
    )

    private fun seen(vararg pages: List<SessionDto>) = Sightings().apply { pages.forEach(::observe) }

    private fun offered(s: Sightings, own: Set<String> = emptySet()) = partition(s.all, own, s.vetoes).map { it.shown.id }.toSet()

    /** The offered (id, label) pairs. */
    private fun result(s: Sightings) = partition(s.all, emptySet(), s.vetoes).map { it.shown.id to it.shown.label }.toSet()

    /** An own row as a plain value for claimsOf, never inserted. */
    private fun row(key: String, current: String = key, lineage: String = "", hidden: Boolean = false) = SessionEntity(
        key = key, currentId = current, lineageIds = lineage, title = null, pinned = false, archived = false, startedAt = 1.0,
        lastActiveAt = null, messageCount = 0, preview = null, stale = false, existsOnServer = true, hidden = hidden,
    )

    /** A compressed own row with a stored historical alias, and a retained hidden own row. */
    private val ownClaims = claimsOf(listOf(row("apofis-r", current = "tip-9", lineage = "apofis-r-old"), row("apofis-h", hidden = true)))

    @Test
    fun everySourceButTheApiIsAnOther() {
        val foreign = listOf(
            dto("20261201_101010_ab12"),
            dto("tui_1", source = "tui"),
            dto("tg_1", source = "telegram"),
            dto("cron_1", source = "cron"),
            dto("room_1", source = "bot_room"),
            dto("local_1", source = "local"),
            dto("zz_1", source = "nebula"),
            dto("run_abc"),
            dto("blank_1", source = ""),
            dto("apofis-tmp-00000000-0000-0000-0000-000000000001"),
            dto("apofis-x"),
        )
        val api = listOf(dto("apofis-a", source = "api_server"), dto("api_1_x", source = "api_server"))
        assertEquals("not exactly the other sources were offered", foreign.map { it.id }.toSet(), offered(seen(foreign + api)))
    }

    @Test
    fun aChatOfTheApiIsTheAppsWhoeverStartedIt() {
        val id = "1b4e28ba-2fa1-41d2-883f-0016d3cca427" // as another client names its chats
        val app = mapOf(
            "another client's" to dto(id, source = "api_server"),
            "another client's, compressed" to dto("20261201_101010_ab12", source = "api_server", root = id, lineage = listOf(id)),
            "another client's, empty with a title" to dto(id, source = "api_server", messages = 0, preview = null),
            "its own, empty and unnamed" to dto("apofis-a", source = "api_server", messages = 0, title = null, preview = null),
        )
        val not = mapOf(
            "another source" to dto("apofis-x"),
            "hidden" to dto(id, source = "api_server", hidden = true),
            "a sub-agent's" to dto(id, source = "api_server", child = "true"),
            "empty and unnamed" to dto(id, source = "api_server", messages = 0, title = null, preview = null),
            "an unsafe id" to dto("a/b", source = "api_server"),
            "an unsafe root" to dto("tip", source = "api_server", root = ".."),
            "a reserved id" to dto("apofis-push-1", source = "api_server"),
            "a reserved alias" to dto(id, source = "api_server", lineage = listOf("apofis-probe-1")),
        )
        for ((case, chat) in app) assertTrue("not the app's: $case", isAppSession(chat))
        for ((case, chat) in not) assertFalse("the app's: $case", isAppSession(chat))
        for ((case, chat) in app + not) if (chat.source == "api_server") assertEquals("offered read-only: $case", emptySet<String>(), offered(seen(listOf(chat))))
    }

    @Test
    fun unsafeAndReservedIdsAreRejectedAndStillVeto() {
        val cases = listOf(
            "dot" to dto("."),
            "dotdot" to dto(".."),
            "slash" to dto("a/b"),
            "backslash" to dto("a\\b"),
            "comma" to dto("x,y"),
            "empty root" to dto("r1", root = ""),
            "empty alias" to dto("r2", lineage = listOf("", "ok2")),
            "reserved id" to dto("apofis-push-1"),
            "reserved root" to dto("r3", root = "apofis-probe-1"),
            "reserved alias" to dto("r4", lineage = listOf("apofis-push-2")),
            "unpaired high surrogate" to dto("tip-\uD800"),
            "unpaired low surrogate in an alias" to dto("r6", lineage = listOf("ok6", "\uDC00x")),
        )
        for ((case, row) in cases) assertEquals("an unsafe or reserved id was offered: $case", emptySet<String>(), offered(seen(listOf(row))))
        val competitor9 = dto("v9", root = "shared9")
        assertEquals("a competitor of a reserved alias row was not offered alone", setOf("v9"), offered(seen(listOf(competitor9))))
        assertEquals(
            "a row with a reserved alias did not veto by a shared safe root",
            emptySet<String>(),
            offered(seen(listOf(competitor9, dto("r9", root = "shared9", lineage = listOf("apofis-push-9"))))),
        )
    }

    @Test
    fun anEmptyRawIdIsRejected() {
        assertEquals("an empty raw id was offered", emptySet<String>(), offered(seen(listOf(dto("", title = null, preview = null, messages = 1)))))
        assertEquals("its twin was not offered", setOf("m9"), offered(seen(listOf(dto("m9", title = null, preview = null, messages = 1)))))
    }

    @Test
    fun aRejectedRecordVetoesBySharedValidId() {
        assertEquals(
            "a rejected record did not veto by a shared valid id",
            emptySet<String>(),
            offered(seen(listOf(dto("v", root = "shared"), dto("r5", root = "shared", lineage = listOf("a/b"))))),
        )
    }

    @Test
    fun aRejectedIllFormedAliasStillVetoes() {
        assertEquals(
            "a rejected ill-formed alias did not veto",
            emptySet<String>(),
            offered(seen(listOf(dto("v7", root = "shared7"), dto("r7", lineage = listOf("\uD800", "shared7"))))),
        )
    }

    @Test
    fun aSupplementaryCharacterIdIsSafe() {
        assertEquals("a well-formed supplementary character id was not offered", setOf("tip-\uD83D\uDE00"), offered(seen(listOf(dto("tip-\uD83D\uDE00")))))
        assertTrue("a well-formed supplementary character id is not safe", isSafeId("tip-\uD83D\uDE00"))
    }

    @Test
    fun stubsAreOnlyUnremarkableEmpties() {
        val offer = offered(
            seen(
                listOf(
                    dto("s1", messages = 0, title = null, preview = null),
                    dto("s2", messages = 0, title = "[Image attached: x]", preview = null),
                    dto("s3", messages = 0, title = "  ", preview = "\n \n"),
                    dto("n1", messages = 0, title = "Plan", preview = null),
                    dto("n2", messages = 0, title = null, preview = null, pinned = true),
                    dto("n3", messages = 0, title = null, preview = "Check the backup"),
                    dto("m1", messages = 1, title = null, preview = null),
                ),
            ),
        )
        for (id in listOf("s1", "s2", "s3")) assertFalse("a stub was offered: $id", id in offer)
        for (id in listOf("n1", "n2", "n3", "m1")) assertTrue("a remarkable empty was not offered: $id", id in offer)
    }

    @Test
    fun hiddenAndChildAreOmittedAndStillVeto() {
        val offer = offered(seen(listOf(dto("h1", hidden = true), dto("k1", child = "true"), dto("k2", child = "\"yes\""), dto("k3", child = "false"))))
        assertFalse("a hidden sighting was offered", "h1" in offer)
        assertFalse("an internal child was offered: true", "k1" in offer)
        assertFalse("an internal child was offered: yes", "k2" in offer)
        assertTrue("a sighting whose child bit is false was not offered", "k3" in offer)
        val competitor8 = dto("v8", root = "shared8")
        assertEquals("a competitor of an internal child was not offered alone", setOf("v8"), offered(seen(listOf(competitor8))))
        assertEquals(
            "an internal child did not veto by a shared safe root",
            emptySet<String>(),
            offered(seen(listOf(competitor8, dto("k8", root = "shared8", child = "true")))),
        )
    }

    @Test
    fun aHiddenSightingStillVetoes() {
        assertEquals("a hidden sighting did not veto", emptySet<String>(), offered(seen(listOf(dto("v", root = "x"), dto("h", root = "x", hidden = true)))))
    }

    @Test
    fun bothOrderConflictMatrix() {
        val none = emptySet<Pair<String, String>>()
        val cases = listOf(
            Triple("same id across pages", dto("dup", root = "R1"), dto("dup", root = "R2")) to none,
            Triple("same root, different tips", dto("t1", root = "R"), dto("t2", root = "R")) to none,
            Triple("different roots, shared alias", dto("a1", root = "R1", lineage = listOf("s")), dto("a2", root = "R2", lineage = listOf("s"))) to none,
            Triple("hidden contradiction", dto("v"), dto("v", hidden = true)) to none,
            Triple("archived contradiction", dto("q"), dto("q", archived = true)) to none,
            Triple("child contradiction", dto("c"), dto("c", child = "true")) to none,
            Triple("stub veto", dto("v"), dto("s", root = "v", messages = 0, title = null, preview = null)) to none,
            Triple(
                "truly repeated backfilled pin",
                dto("p", pinned = true, lastActive = 5.0, title = "Old"),
                dto("p", pinned = true, lastActive = 7.0, title = "New"),
            ) to setOf("p" to "New"),
            Triple("alias permutation", dto("w", lineage = listOf("a", "b")), dto("w", lineage = listOf("b", "a"))) to setOf("w" to "t w"),
        )
        for ((case, expected) in cases) {
            val (name, x, y) = case
            assertEquals("$name xy", expected, result(seen(listOf(x), listOf(y))))
            assertEquals("$name yx", expected, result(seen(listOf(y), listOf(x))))
        }
    }

    @Test
    fun aKnownActivityTimeWinsTheLastTie() {
        val unknown = dto("p", lastActive = null, startedAt = 2.0)
        val known = dto("p", lastActive = 2.0, startedAt = 2.0)
        assertEquals("the shown metadata depends on page order", known.sighting(), seen(listOf(unknown), listOf(known)).all.single().shown)
        assertEquals("the shown metadata depends on page order", known.sighting(), seen(listOf(known), listOf(unknown)).all.single().shown)
    }

    @Test
    fun aChainIsOmittedWhole() {
        assertEquals(
            "a chain was not omitted whole",
            setOf("d"),
            offered(seen(listOf(dto("a", root = "x"), dto("b", root = "x", lineage = listOf("y")), dto("c", root = "y"), dto("d")))),
        )
    }

    @Test
    fun removingTheFirstPairFreesNoThird() {
        assertEquals("a removal freed a claimant", emptySet<String>(), offered(seen(listOf(dto("b", root = "x", lineage = listOf("y")), dto("c", root = "y")))))
    }

    @Test
    fun ownClaimsVeto() {
        val s = seen(
            listOf(dto("o1", root = "apofis-r"), dto("o2", lineage = listOf("tip-9")), dto("apofis-h"), dto("o4"), dto("o5", lineage = listOf("apofis-r-old"))),
        )
        assertEquals("an own claim did not veto", setOf("o4"), offered(s, ownClaims))
    }

    @Test
    fun aStoredHistoricalAliasAloneVetoes() {
        assertFalse("a stored historical alias did not veto", "o5" in offered(seen(listOf(dto("o5", lineage = listOf("apofis-r-old")))), ownClaims))
        assertTrue("an alias no own row stores vetoed", "o6" in offered(seen(listOf(dto("o6", lineage = listOf("apofis-r-older")))), ownClaims))
    }

    @Test
    fun exactRepliesVetoButNeverMint() {
        val s = seen(listOf(dto("e1"), dto("e2", root = "z")))
        s.veto(dto("e1"))
        s.veto(dto("other", root = "z"))
        assertEquals("an exact reply did not veto", emptySet<String>(), offered(s))
        assertTrue("an exact reply minted a sighting", s.all.none { it.shown.id == "other" })
    }

    @Test
    fun labelIsTitleElsePreviewLineElseEmpty() {
        assertEquals("a title is not the label", "Plan", dto("t1", title = "Plan").sighting().label)
        assertEquals("an image hint was taken for a title", "First line", dto("t2", title = "[Image attached: x]", preview = "First line\nsecond").sighting().label)
        assertEquals("a preview label is not its first 60 units", "a".repeat(60), dto("t3", title = null, preview = "a".repeat(70)).sighting().label)
        assertEquals(
            "a preview label split a surrogate pair",
            "a".repeat(59),
            dto("t4", title = null, preview = "a".repeat(59) + "\uD83D\uDE00" + "b".repeat(10)).sighting().label,
        )
        assertEquals("no title and no preview did not give the empty label", "", dto("t5", title = null, preview = null).sighting().label)
        assertEquals("an image hint was taken for a preview line", "", dto("t6", title = null, preview = "[Image attached at: x]").sighting().label)
    }

    @Test
    fun aParentIdDoesNotSuppress() {
        assertEquals("a parent id suppressed a branch", setOf("b1", "x", "b2"), offered(seen(listOf(dto("b1", parent = "x"), dto("x"), dto("b2")))))
    }

    @Test
    fun theIdentityBoundAbandonsTheSnapshotAtCapPlusOne() {
        val atCap = Sightings(maxIdentities = 3).apply { observe(listOf(dto("i1"), dto("i2"), dto("i3"))) }
        assertFalse("an at-cap refresh was abandoned", atCap.broken)
        assertEquals("an at-cap refresh was abandoned", setOf("i1", "i2", "i3"), offered(atCap))
        val over = Sightings(maxIdentities = 3).apply { observe(listOf(dto("i1"), dto("i2"), dto("i3"), dto("i4"))) }
        assertTrue("an over-cap refresh kept its sightings", over.broken)
        assertTrue("an over-cap refresh kept its sightings", over.all.isEmpty())
    }

    @Test
    fun theClaimBoundAbandonsTheSnapshotAtCapPlusOne() {
        val four = listOf(dto("c1", lineage = listOf("l1")), dto("c2", lineage = listOf("l2")))
        val atCap = Sightings(maxClaims = 4).apply { observe(four) }
        assertFalse("an at-cap refresh was abandoned", atCap.broken)
        assertEquals("an at-cap refresh was abandoned", setOf("c1", "c2"), offered(atCap))
        val over = Sightings(maxClaims = 4).apply { observe(four + dto("c3")) }
        assertTrue("an over-cap refresh kept its sightings", over.broken)
        assertTrue("an over-cap refresh kept its sightings", over.all.isEmpty())
    }

    @Test
    fun thePayloadBoundAbandonsTheSnapshotAtCapPlusOne() {
        // Retained payload: id, source and label. abc and cli: 6 bytes; d and cli: 4; e and "": 1.
        val ten = listOf(dto("abc", title = null, preview = null), dto("d", title = null, preview = null))
        val atCap = Sightings(maxPayload = 10).apply { observe(ten) }
        assertFalse("an at-cap refresh was abandoned", atCap.broken)
        assertEquals("an at-cap refresh was abandoned", setOf("abc", "d"), offered(atCap))
        val over = Sightings(maxPayload = 10).apply { observe(ten + dto("e", source = "", title = null, preview = null)) }
        assertTrue("an over-cap refresh kept its sightings", over.broken)
        assertTrue("an over-cap refresh kept its sightings", over.all.isEmpty())
    }

    @Test
    fun aBrokenSightingsVetoAndClaimNothing() {
        val s = Sightings(maxIdentities = 1).apply { observe(listOf(dto("i1"), dto("i2"))) }
        assertTrue("setup: the bookkeeping did not overflow", s.broken)
        s.veto(dto("z"))
        s.claimOwn(listOf(row("apofis-r")), listOf(row("apofis-s")))
        assertTrue("a broken bookkeeping kept a veto", s.vetoes.isEmpty())
        assertTrue("a broken bookkeeping kept an own claim", s.own.isEmpty())
    }

    @Test
    fun aCompatibleRepeatKeepsItsChargedIdentity() {
        val s = Sightings(maxPayload = 7).apply {
            observe(listOf(dto("p", title = null, preview = null, lineage = listOf("a"), lastActive = 2.0))) // 5 bytes: p, a, cli
            observe(listOf(dto("p", title = "N", preview = null, lineage = listOf("a", "a"), lastActive = 3.0))) // its label: 1
            observe(listOf(dto("p", title = "Q", preview = null, lineage = List(1_000) { "a" }, lastActive = 4.0))) // 1: 7 of 7
        }
        assertFalse("an at-budget compatible repeat abandoned the snapshot", s.broken)
        val one = s.all.single()
        assertEquals("a compatible repeat retained aliases it was never charged for", listOf("a"), one.shown.lineage)
        assertEquals("a compatible repeat did not show its newest metadata", "Q" to 4.0, one.shown.label to one.shown.lastActive)
        assertEquals("a compatible repeat changed the claimed ids", setOf("p", "a"), one.ids)
        assertEquals("a compatible repeat was not offered", setOf("p"), offered(s))
        val compact = Sightings(maxPayload = 4).apply {
            observe(listOf(dto("z", title = null, preview = null, lineage = List(1_000) { "" })))
            observe(listOf(dto("z", title = null, preview = null, lineage = listOf(""))))
        }
        assertFalse("empty aliases consumed field bytes", compact.broken)
        val kept = compact.all.single()
        assertEquals("repeated empty aliases occupied more than one slot", listOf(""), kept.shown.lineage)
        assertFalse("alias multiplicity disputed the identity", kept.disputed)
        assertEquals("an empty alias was dropped before validation", setOf("z", ""), kept.ids)
        assertTrue("an empty alias was accepted", offered(compact).isEmpty())
    }

    @Test
    fun aDisputedUnionAbandonsTheSnapshotAtCapPlusOne() {
        // Retained payload: u, R1 and cli: 6 bytes; the disputed repeat adds R2 and d0 to d9 only: 22 bytes.
        val pages = listOf(
            listOf(dto("u", root = "R1", title = null, preview = null)),
            listOf(dto("u", root = "R2", lineage = (0 until 10).map { "d$it" }, title = null, preview = null)),
        )
        val atCap = Sightings(maxPayload = 28).apply { pages.forEach(::observe) }
        assertFalse("an at-cap disputed union was abandoned", atCap.broken)
        assertEquals("an at-cap disputed union lost an id", setOf("u", "R1", "R2") + (0 until 10).map { "d$it" }, atCap.all.single().ids)
        assertTrue("an at-cap disputed union was not disputed", atCap.all.single().disputed)
        val over = Sightings(maxPayload = 27).apply { pages.forEach(::observe) }
        assertTrue("an over-cap disputed union kept its sightings", over.broken)
        assertTrue("an over-cap disputed union did not release its sightings", over.all.isEmpty())
    }

    @Test
    fun titleFromCases() {
        assertEquals("first line", titleFrom("first line\nsecond"))
        assertEquals("real", titleFrom("\n   \n  real  \nmore"))
        assertEquals("a".repeat(60), titleFrom("a".repeat(200)))
        assertEquals("", titleFrom(""))
    }
}
