package xyz.rycerz.apofis.ui.chat

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import xyz.rycerz.apofis.AppContainer
import xyz.rycerz.apofis.Connected
import xyz.rycerz.apofis.api.HermesApi
import xyz.rycerz.apofis.chat.Composer
import xyz.rycerz.apofis.db.AppDatabase
import xyz.rycerz.apofis.run.RunFollower
import xyz.rycerz.apofis.sync.ApiOtherReads
import xyz.rycerz.apofis.sync.ChatRepository
import xyz.rycerz.apofis.sync.L0
import xyz.rycerz.apofis.sync.OtherAdmission
import xyz.rycerz.apofis.sync.OtherEntry
import xyz.rycerz.apofis.sync.OtherIndex
import xyz.rycerz.apofis.sync.OtherReadSource
import xyz.rycerz.apofis.sync.OtherRef
import xyz.rycerz.apofis.sync.SendQueue
import xyz.rycerz.apofis.sync.entry
import xyz.rycerz.apofis.sync.joinWithin10s
import xyz.rycerz.apofis.sync.jsonResponse
import xyz.rycerz.apofis.sync.listRow
import xyz.rycerz.apofis.sync.page
import xyz.rycerz.apofis.sync.serverError
import xyz.rycerz.apofis.ui.drawer.DrawerViewModel

/** Classes of this app: their declared instance fields are walked and their objects descended into. */
private const val APP = "xyz.rycerz.apofis."

/** The production sources, as the unit tests see them from the module. */
private const val MAIN = "src/main/kotlin/xyz/rycerz/apofis"

/** Walked before every other field, in this order, so that no alias takes the first descent into the lease. */
private val FIRST = listOf("ref", "admission")

/** What the reader must never reach, beside a DAO and a client at any path but source.api. */
private val DENIED: List<Class<*>> = listOf(
    OtherIndex::class.java, RoomDatabase::class.java, ChatRepository::class.java, Connected::class.java, ChatViewModel::class.java,
    SendQueue::class.java, RunFollower::class.java, Composer::class.java, DrawerViewModel::class.java, AppContainer::class.java,
)

/**
 * The documented walk of what [root] holds: depth first, each object walked once (an identity set), and every non-null value
 * met recorded with its path ([prefix] first, then .field, [i] or .value), also when met again. (1) The declared instance
 * fields of every class of an object's hierarchy whose name starts with xyz.rycerz.apofis. (synthetic ones included, static
 * ones left out), descending into each value of such a class, except a HermesApi, which is recorded and not descended;
 * (2) the elements of an Iterable or an Array and the keys and values of a Map, each recorded and walked by the same rules;
 * (3) the current value of a StateFlow, recorded and walked; (4) every other object is an opaque leaf, recorded and not
 * descended. An object of an application class is walked by (1) as well when it is also an Iterable, an Array, a Map or a
 * StateFlow, after its elements or value. Fields named ref, then admission, come first and the rest follow by name, so
 * neither the walk's priority nor its result depends on the order reflection returns them. Evidence about the objects this
 * code builds, not a sandbox against reflection.
 */
internal fun reachable(root: Any, prefix: String = ""): List<Pair<String, Any>> = Walk().apply { from(root, prefix) }.found

/**
 * Every recorded value the reader must never reach, as a message: an instance of a denied class or of a class whose simple
 * name ends in Dao or Dao_Impl ("the reader can reach <simple name> at <path>"), and every HermesApi at a path other than
 * source.api ("the reader can reach HermesApi at <path>").
 */
internal fun denied(found: List<Pair<String, Any>>): List<String> = found.mapNotNull { (path, value) ->
    when {
        value is HermesApi -> if (path == "source.api") null else "the reader can reach HermesApi at $path"
        DENIED.any { it.isInstance(value) } || typesOf(value.javaClass).any { it.simpleName.endsWith("Dao") || it.simpleName.endsWith("Dao_Impl") } ->
            "the reader can reach ${value.javaClass.simpleName} at $path"
        else -> null
    }
}

private class Walk {
    val found = ArrayList<Pair<String, Any>>()
    private val walked: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

    fun from(root: Any, prefix: String) {
        walked += root
        open(root, prefix)
    }

    private fun meet(value: Any, path: String) {
        found += path to value
        if (value is HermesApi || !walked.add(value)) return // a client is recorded, never descended; a value met again is not walked again
        open(value, path)
    }

    private fun open(value: Any, path: String) {
        when (value) {
            is StateFlow<*> -> value.value?.let { meet(it, "$path.value") }
            is Iterable<*> -> for ((i, element) in value.withIndex()) if (element != null) meet(element, "$path[$i]")
            is Array<*> -> for ((i, element) in value.withIndex()) if (element != null) meet(element, "$path[$i]")
            is Map<*, *> -> for ((i, entry) in value.entries.withIndex()) {
                entry.key?.let { meet(it, "$path[$i]") }
                entry.value?.let { meet(it, "$path[$i]") }
            }
        }
        // An application class is walked by its fields as well, whatever else it is: a flow or a collection can hold more.
        if (value.javaClass.name.startsWith(APP)) {
            for (field in fieldsOf(value.javaClass)) field.get(value)?.let { meet(it, if (path.isEmpty()) field.name else "$path.${field.name}") }
        }
    }
}

/** The declared instance fields of every application class of [type]'s hierarchy, accessible, in the walk's written order. */
private fun fieldsOf(type: Class<*>): List<Field> =
    generateSequence(type) { it.superclass }.filter { it.name.startsWith(APP) }
        .flatMap { it.declaredFields.asSequence() }
        .filter { !Modifier.isStatic(it.modifiers) }
        .sortedWith(compareBy<Field>({ FIRST.indexOf(it.name).let { i -> if (i < 0) FIRST.size else i } }, { it.name }, { it.declaringClass.name }))
        .onEach { it.setAccessible(true) }
        .toList()

/** [type], its superclasses and every interface any of them implements. */
private fun typesOf(type: Class<*>): Set<Class<*>> {
    val out = LinkedHashSet<Class<*>>()
    fun add(t: Class<*>?) {
        if (t != null && out.add(t)) {
            add(t.superclass)
            t.interfaces.forEach(::add)
        }
    }
    add(type)
    return out
}

/** [text] with its comments removed: block comments first, then line comments. */
private fun stripped(text: String): String = text.replace(Regex("/\\*[\\s\\S]*?\\*/"), " ").replace(Regex("//[^\n]*"), "")

/** [file]'s text with its comments removed. */
private fun codeOf(file: File): String = stripped(file.readText())

/** A call of [name], with any whitespace before its parenthesis, in text whose comments are removed. */
private fun callOf(name: String) = Regex("\\b" + Regex.escape(name) + "\\s*\\(")

private fun wholeWord(word: String) = Regex("\\b" + Regex.escape(word) + "\\b")

/** Every Kotlin file under src/main, by its path from the module. */
private fun mainSources(): List<File> = File("src/main").walk().filter { it.isFile && it.extension == "kt" }.toList()

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ReaderBoundaryTest {
    private class Holder(val index: Any)

    private class Box(val value: Any)

    /** An application flow by delegation with a harmless value: what it must not hold is only in its own field. */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class FlowPort(private val held: Any) : StateFlow<Int> by MutableStateFlow(0)

    /** An application list by delegation, empty: what it must not hold is only in its own field. */
    private class ListPort(private val held: Any) : List<Int> by emptyList<Int>()

    /**
     * One graph shaped as the index's refresh tests build it: its server records every request as "<METHOD> <target>" and
     * answers an unrouted one 500; its own in-memory database, index and repository.
     */
    private class BoundaryGraph : AutoCloseable {
        val requests = CopyOnWriteArrayList<String>()
        val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
        private val server = MockWebServer()
        val db: AppDatabase = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val open = AtomicBoolean(true)
        val idx = OtherIndex(db)
        val api: HermesApi
        val repo: ChatRepository

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val target = "${request.method} ${request.target}"
                    requests.add(target)
                    return routes[target]?.invoke(request) ?: serverError()
                }
            }
            server.start()
            api = HermesApi(server.url("/").toString(), "secret-key")
            repo = ChatRepository(api, db, now = { 1_000L }, active = open::get, others = idx)
        }

        override fun close() {
            db.close()
            server.close()
        }
    }

    private val store = ViewModelStore()
    private val graphs = mutableListOf<BoundaryGraph>()

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() {
        try {
            store.clear()
        } finally {
            graphs.forEach { it.close() }
            Dispatchers.resetMain()
        }
    }

    /** A graph whose real refresh offers tip-f, and tip-f's handle, taken before any view model exists. */
    private suspend fun listed(): Pair<BoundaryGraph, OtherRef> {
        val g = BoundaryGraph().also { graphs += it }
        g.routes[L0] = { jsonResponse(page(listOf(listRow("tip-f")))) }
        g.repo.refreshSessions()
        return g to withContext(Dispatchers.Default) { entry(g.idx, "tip-f") }.ref
    }

    @Test
    fun theReaderHoldsNoWriteCapabilityAtRuntime() = runBlocking<Unit> {
        assertEquals(
            "the reader's constructor changed",
            listOf(listOf(OtherRef::class.java, OtherAdmission::class.java, OtherReadSource::class.java, Flow::class.java, CoroutineContext::class.java, ReadLife::class.java)),
            OtherReaderViewModel::class.java.declaredConstructors.filter { !it.isSynthetic }.map { it.parameterTypes.toList() },
        )
        val (g, ref) = listed()
        // The classes and constructors behind the reader's two ports of a connection: its admission and its read source.
        val vm = ViewModelProvider.create(store, viewModelFactory { initializer { OtherReaderViewModel(ref, g.idx.admission, ApiOtherReads(g.api, g.idx.issuer), flowOf(true)) } })
            .get("reader", OtherReaderViewModel::class)
        // A stable point: no question of the attempt is in flight while the walk reads the port's fields.
        assertTrue("setup: the initial attempt did not end", joinWithin10s(vm.attempt!!))
        val found = denied(reachable(vm))
        assertEquals(emptyList<String>(), found)
    }

    @Test
    fun theWalkFindsAnIndexWhenThereIsOne() = runBlocking<Unit> {
        val idx = listed().first.idx
        val found = denied(reachable(Holder(idx)))
        assertTrue("the walker missed an index in a field", "the reader can reach OtherIndex at index" in found)
        assertTrue("the walker missed the database under index.db", found.any { it.startsWith("the reader can reach ") && it.endsWith(" at index.db") })
        assertTrue("the walker missed an index in a collection", "the reader can reach OtherIndex at index[0].value" in denied(reachable(Holder(listOf(Box(idx))))))
        assertTrue("the walker missed an index in a flow's value", "the reader can reach OtherIndex at index.value.value" in denied(reachable(Holder(MutableStateFlow(Box(idx))))))
        assertTrue("the walker ignored its prefix", "the reader can reach OtherIndex at source.index.value" in denied(reachable(Holder(Box(idx)), "source")))
        assertTrue("the walker missed an index in an application flow's field", "the reader can reach OtherIndex at index.held" in denied(reachable(Holder(FlowPort(idx)))))
        assertTrue("the walker missed an index in an application list's field", "the reader can reach OtherIndex at index.held" in denied(reachable(Holder(ListPort(idx)))))
    }

    @Test
    fun theReadCapabilityIsOneGet() {
        assertEquals("the read capability is more than one GET", setOf("page"), OtherReadSource::class.java.declaredMethods.map { it.name }.toSet())
        assertEquals(
            "the admission port gained a public method",
            setOf("watch", "confirm", "toString"),
            OtherAdmission::class.java.declaredMethods.filter { Modifier.isPublic(it.modifiers) && '$' !in it.name }.map { it.name }.toSet(),
        )
        assertEquals(
            "the read source holds more than its client and its token",
            listOf("java.lang.Object", "xyz.rycerz.apofis.api.HermesApi"),
            ApiOtherReads::class.java.declaredFields.filter { !Modifier.isStatic(it.modifiers) }.map { it.type.name }.sorted(),
        )
    }

    @Test
    fun readerSourcesNameNoOwnWritePath() {
        val ownWritePath = listOf(
            "ChatRepository", "HermesApi", "Connected", "AppDatabase", "Dao", "OtherIndex", "ChatViewModel", "SendQueue", "RunFollower",
            "Composer", "resolveKey", "DrawerActions", "Preferences", "SharedPreferences", "Log",
            "rememberSaveable", "rememberViewModelStoreOwner", "rememberLauncherForActivityResult", "ChatScreen", "ComposerParts",
            "SlashPalette", "ModelSheet", "ReasoningSheet", "ShareSheet", "ImageViewer", "ViewerImageSaver",
        )
        for (name in listOf("OtherReaderViewModel.kt", "OtherReader.kt")) {
            val code = codeOf(File("$MAIN/ui/chat/$name"))
            for (word in ownWritePath) assertFalse("$name names $word", wholeWord(word).containsMatchIn(code))
        }
        val handles = listOf("OtherRef", "OtherEntry", "OtherLease").map(::wholeWord)
        val ownKeys = listOf("requestSegment", "ClaimedEntry", "sessionKeyOf", "resolveKey", "requireAppKey", "findByAnyId", "lineageIds").map(::wholeWord) +
            listOf(callOf("OtherRef"), callOf("OtherLease"))
        var named = 0
        for (file in mainSources()) {
            val path = file.invariantSeparatorsPath
            if (path == "$MAIN/sync/OtherIndex.kt" || path == "$MAIN/sync/OtherRead.kt") continue
            val code = codeOf(file)
            if (handles.none { it.containsMatchIn(code) }) continue
            named++
            assertTrue("$path can extract or refabricate an own key", ownKeys.none { it.containsMatchIn(code) })
        }
        assertTrue("setup: no production file outside the index and the transport names a handle", named > 0)
        assertTrue("the constructor check missed a spaced call", ownKeys.any { it.containsMatchIn(stripped("val r = OtherRef (\"x\", lease, key)")) })
        assertTrue("the constructor check missed a commented call", ownKeys.any { it.containsMatchIn(stripped("val l = OtherLease/* a token */(token)")) })
    }

    @Test
    fun onlyTheReadTransportTakesTheId() = runBlocking<Unit> {
        val sources = mainSources().associate { it.invariantSeparatorsPath to codeOf(it) }
        val segment = callOf("requestSegment")
        assertEquals(
            "requestSegment is called outside the read transport",
            mapOf("$MAIN/sync/OtherIndex.kt" to 1, "$MAIN/sync/OtherRead.kt" to 1),
            sources.mapValues { (_, code) -> segment.findAll(code).count() }.filterValues { it > 0 },
        )
        assertEquals("requestSegment is not declared once in the index", 1, Regex("\\bfun\\s+requestSegment\\s*\\(").findAll(sources.getValue("$MAIN/sync/OtherIndex.kt")).count())
        val pageBody = sources.getValue("$MAIN/sync/OtherRead.kt")
            .substringAfter("internal class ApiOtherReads(", "")
            .substringAfter("override suspend fun page(", "")
            .substringBefore("\n    }")
        assertEquals("the read page must call requestSegment on its handle once", 1, Regex("\\bref\\s*\\.\\s*" + segment.pattern).findAll(pageBody).count())
        assertEquals("the call count missed a repeated call", 2, segment.findAll(stripped("ref.requestSegment()\nref.requestSegment /* again */ ()")).count())
        assertEquals("ClaimedEntry left the index's file", setOf("$MAIN/sync/OtherIndex.kt"), sources.filterValues { wholeWord("ClaimedEntry").containsMatchIn(it) }.keys)
        assertEquals(
            "an entry exposes its raw ids",
            setOf("ref", "label", "pinned", "archived", "startedAt", "lastActive"),
            OtherEntry::class.java.declaredFields.filter { !Modifier.isStatic(it.modifiers) }.map { it.name }.toSet(),
        )
        val ref = listed().second
        assertEquals(
            "OtherRef gained a public member",
            setOf("getKey", "toString"),
            OtherRef::class.java.declaredMethods.filter { Modifier.isPublic(it.modifiers) && '$' !in it.name }.map { it.name }.toSet(),
        )
        assertTrue("the handle returns the raw id", listOf(ref.key, ref.toString(), ref.lease.toString(), ref.hashCode().toString()).none { "tip-f" in it })
        assertTrue("the handle's key is not its presentation digest", Regex("other:[0-9a-f]{32}").matches(ref.key))
    }
}
