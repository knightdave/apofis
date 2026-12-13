package xyz.rycerz.apofis.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.rycerz.apofis.api.SessionDto
import xyz.rycerz.apofis.db.SessionEntity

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
    fun everySourceIsAnOtherAndNoneIsPromoted() {
        val foreign = listOf(
            dto("api_1_x", source = "api_server"),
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
        val offer = offered(seen(foreign + dto("apofis-a", source = "api_server")))
        assertFalse("an own chat was offered", "apofis-a" in offer)
        assertEquals("a foreign source was not offered", foreign.map { it.id }.toSet(), offer)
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
}
