package pl.rycerz.apofis.api

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** `GET /api/model/options` (docs/hermes-api-notes.md). The bodies are hand-written and account-free. */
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

    private fun respond(body: String) =
        server.enqueue(MockResponse.Builder().body(body).addHeader("Content-Type", "application/json").build())

    @Test
    fun providersModelsAndThinkingAreRead() = runTest {
        respond(
            """{"providers":[
              {"slug":"a","name":"A Inc.","is_current":true,"models":["m","n","o"],"usage":{"used":99},"warning":"quota",
               "capabilities":{"m":{"reasoning":false},"n":{"reasoning":true,"can_disable_reasoning":false},"o":{"reasoning":"no"}}},
              {"slug":"b","name":{"en":"B"},"models":["m"],"capabilities":["m"]}
            ],"model":"m","provider":"a"}""",
        )
        assertEquals(
            ModelOptions("m", "a", listOf(ProviderModels("a", listOf("m", "n", "o"), "A Inc.", setOf("m"), setOf("n")), ProviderModels("b", listOf("m"), "b"))),
            api.modelOptions(),
        )
        assertEquals("/api/model/options?include_unconfigured=false", server.takeRequest().target)
    }

    @Test
    fun whatCannotBeChosenIsLeftOut() = runTest {
        respond(
            """{"providers":[{"slug":"a","models":["ok"," ","${"x".repeat(257)}","ok"]},{"slug":"a","models":["again"]},""" +
                """{"slug":"empty","models":[]},{"slug":" ","models":["m"]},{"slug":"locked","models":["m"],"authenticated":false}],""" +
                """"model":" ","provider":""}""",
        )
        assertEquals(ModelOptions(null, null, listOf(ProviderModels("a", listOf("ok")))), api.modelOptions())
    }

    @Test
    fun anUnreadableListIsAProtocolError() = runTest {
        respond("""{"providers":[{"slug":"a","models":[1,null]}]}""")
        assertEquals(ApiError.Protocol, runCatching { api.modelOptions() }.exceptionOrNull())
    }
}
