package pl.rycerz.apofis.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.rycerz.apofis.api.ChatModel
import pl.rycerz.apofis.api.ModelOptions
import pl.rycerz.apofis.api.ProviderModels

class ModelNamesTest {
    @Test
    fun idsBecomeReadable() {
        val names = mapOf(
            "gpt-6.2-sol" to "GPT-6.2 Sol",
            "gpt-4o-mini" to "GPT-4o Mini",
            "gpt-4o-2024-08-06" to "GPT-4o 2024 08 06",
            "anthropic/claude-opus-5.6" to "Claude Opus 5.6",
            "qwen/qwen3.8-max-0902" to "Qwen 3.8 Max 0902",
            "nvidia/nemotron-3-super-120b-a12b:free" to "Nemotron 3 Super 120B A12B (free)",
            "z-ai/glm-5.3:us" to "GLM 5.3 (US)",
            "vendor/" to "vendor/",
        )
        for ((id, name) in names) assertEquals(id, name, modelName(id))
    }

    private fun m(provider: String, model: String) = ChatModel(model, provider)

    private val options = ModelOptions(
        "sol", "home",
        listOf(ProviderModels("other", listOf("opus", "sol")), ProviderModels("home", listOf("terra", "sol", "luna", "astra", "nova", "vega"), noThinking = setOf("luna"), alwaysThinking = setOf("terra"))),
    )

    @Test
    fun theShortListIsTheChatsModelThenTheLastUsed() {
        val used = listOf(m("other", "opus"), m("home", "sol"), m("home", "luna"), m("gone", "x"), m("other", "retired"), m("home", "terra"), m("home", "astra"), m("home", "nova"))
        assertEquals(
            "the chat's own first; without the default, a provider that is gone and a model no longer offered",
            listOf(m("home", "vega"), m("other", "opus"), m("home", "luna"), m("home", "terra")),
            shortList(options, ChatModel("vega", "home", reasoning = "high"), used),
        )
        assertEquals(
            "filled up from the default's provider; the default's name at another provider is another model",
            listOf(m("other", "sol"), m("home", "terra"), m("home", "luna"), m("home", "astra")), shortList(options, ChatModel(), listOf(m("other", "sol"))),
        )
        assertEquals("the list is not known", listOf(m("gone", "x")), shortList(null, ChatModel(), listOf(m("gone", "x"))))
        assertEquals(emptyList<ChatModel>(), shortList(null, ChatModel(), emptyList()))
    }

    @Test
    fun theLabelNamesTheDefaultAndDropsALevelNobodyUses() {
        assertEquals(ModelLabel(null, null), modelLabel(ChatModel(), null))
        assertEquals(ModelLabel("Sol", "high"), modelLabel(ChatModel(reasoning = "high"), options))
        assertEquals(ModelLabel("Luna", null), modelLabel(ChatModel("luna", "home", "high"), options))
        assertEquals("a model no longer offered keeps its name", ModelLabel("Retired", "low"), modelLabel(ChatModel("retired", "gone", "low"), options))
        assertFalse(options.thinks(m("home", "luna")))
        assertTrue(options.thinks(m("other", "luna")))
        assertFalse("none" in options.levels(m("home", "terra")))
        assertEquals(REASONING_LEVELS, options.levels(ChatModel()))
        assertEquals("only the server's own", listOf(null), options.levels(m("home", "luna")))
    }
}
