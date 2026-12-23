package pl.rycerz.apofis.api

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * `GET /api/model/options` (docs/hermes-api-notes.md): only `model`, `provider` and each provider's `slug`, `name`,
 * `models`, `authenticated` and what its `capabilities` say about thinking are read. The bodies are hand-written and account-free, kept here rather than under fixtures/ (HermesApiTest serves
 * every file there).
 */
class ModelOptionsTest {
    private lateinit var server: MockWebServer
    private lateinit var api: HermesApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = HermesApi(server.url("/").toString(), "secret-key")
    }

    @After
    fun tearDown() = server.close()

    private fun respond(body: String, code: Int = 200) =
        server.enqueue(MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build())

    // The documented shape with the keys a real response carries around the four that are read.
    private val minimal = """
        {"providers":[
          {"slug":"alpha","name":"Alpha","is_current":true,"is_user_defined":false,"models":["alpha-large","alpha-small"],
           "total_models":2,"source":"config","authenticated":true,"free_tier":false,"pricing_pending":false,
           "unavailable_models":[],"capabilities":{"alpha-large":{"fast":true,"reasoning":true,"can_disable_reasoning":false}}},
          {"slug":"beta","name":"Beta","models":["beta-1"],"authenticated":true}
        ],"model":"alpha-large","provider":"alpha"}
    """.trimIndent()

    private val expected = ModelOptions(
        "alpha-large", "alpha",
        listOf(ProviderModels("alpha", listOf("alpha-large", "alpha-small"), "Alpha", alwaysThinking = setOf("alpha-large")), ProviderModels("beta", listOf("beta-1"), "Beta")),
    )

    @Test
    fun minimalFixture() = runTest {
        respond(minimal)
        assertEquals(expected, api.modelOptions())
    }

    @Test
    fun emptyProvidersDropped() = runTest {
        val long = "x".repeat(257)
        respond(
            """{"providers":[{"slug":"empty","models":[]},{"slug":"nomodels"},{"slug":"a","models":["","$long","ok","${"y".repeat(256)}"]},""" +
                """{"slug":"","models":["m"]},{"slug":"$long","models":["m"]},{"models":["m"]},{"slug":"gone","models":["$long"]}],""" +
                """"model":"$long","provider":""}""",
        )
        assertEquals(ModelOptions(null, null, listOf(ProviderModels("a", listOf("ok", "y".repeat(256))))), api.modelOptions())
    }

    @Test
    fun unauthenticatedProviderDropped() = runTest {
        respond("""{"providers":[{"slug":"a","models":["m"],"authenticated":false},{"slug":"b","models":["m"],"authenticated":true},{"slug":"c","models":["m"]}]}""")
        assertEquals(listOf("b", "c"), api.modelOptions().providers.map { it.slug }) // missing counts as usable
    }

    @Test
    fun blankNamesDropped() = runTest {
        respond("""{"providers":[{"slug":"a","models":["   ","\t","ok"]},{"slug":"  ","models":["m"]}],"model":" ","provider":"\n"}""")
        assertEquals(ModelOptions(null, null, listOf(ProviderModels("a", listOf("ok")))), api.modelOptions())
    }

    @Test
    fun repeatedModelAppearsOnce() = runTest {
        respond("""{"providers":[{"slug":"a","models":["m","n","m"]},{"slug":"b","models":["m"]}]}""")
        assertEquals(listOf(ProviderModels("a", listOf("m", "n")), ProviderModels("b", listOf("m"))), api.modelOptions().providers)
    }

    @Test
    fun repeatedSlugKeepsTheFirst() = runTest {
        respond("""{"providers":[{"slug":"a","models":["first"]},{"slug":"b","models":["m"]},{"slug":"a","models":["second"]}]}""")
        assertEquals(listOf(ProviderModels("a", listOf("first")), ProviderModels("b", listOf("m"))), api.modelOptions().providers)
    }

    @Test
    fun namesAndThinkingAreOptional() = runTest {
        // Only a plain false counts; a name or capabilities of another shape are as good as none and never fail the list.
        respond(
            """{"providers":[{"slug":"a","name":"A Inc.","models":["m","n","o","p"],"capabilities":{"m":{"reasoning":false},"n":{"reasoning":true,"can_disable_reasoning":false},"o":{"reasoning":"no"},"p":7,"gone":{"reasoning":false}}},""" +
                """{"slug":"b","name":{"en":"B"},"models":["m"],"capabilities":["m"]},{"slug":"c","name":" ","models":["m"],"capabilities":null}]}""",
        )
        assertEquals(
            listOf(ProviderModels("a", listOf("m", "n", "o", "p"), "A Inc.", setOf("m"), setOf("n")), ProviderModels("b", listOf("m"), "b"), ProviderModels("c", listOf("m"), "c")),
            api.modelOptions().providers,
        )
    }

    @Test
    fun usageNeverParsed() = runTest {
        // A usage object, a warning, an env var name, pricing and featured models: none can change or enter the result.
        respond(
            """{"providers":[{"slug":"alpha","models":["alpha-large","alpha-small"],"auth_type":"api_key","key_env":"ALPHA_API_KEY",""" +
                """"warning":"quota nearly used","usage":{"windows":[{"used":99,"limit":100,"account":"someone"}]},"pricing":{"x":[1,2]},""" +
                """"featured_models":[{"id":"z"}],"name":"Alpha","capabilities":{"alpha-large":{"can_disable_reasoning":false}}},""" +
                """{"slug":"beta","name":"Beta","models":["beta-1"],"usage":"text","limit":5}],""" +
                """"model":"alpha-large","provider":"alpha","usage":{"total":1},"limit":{"a":null},"warning":["w"]}""",
        )
        assertEquals(expected, api.modelOptions())
    }

    @Test
    fun queryParameter() = runTest {
        respond(minimal)
        api.modelOptions()
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/model/options?include_unconfigured=false", request.target)
        assertEquals("Bearer secret-key", request.headers["Authorization"])
    }

    @Test
    fun unauthorized() = runTest {
        respond("""{"error":{"code":"invalid_api_key"}}""", 401)
        try {
            api.modelOptions()
            fail("expected Unauthorized")
        } catch (e: ApiError) {
            assertEquals(ApiError.Unauthorized, e)
        }
    }

    @Test
    fun malformedBodyIsProtocol() = runTest {
        respond("""{"providers":[{"slug":"a","models":[1,null]}]}""")
        try {
            api.modelOptions()
            fail("expected Protocol")
        } catch (e: ApiError) {
            assertEquals(ApiError.Protocol, e)
        }
    }
}
