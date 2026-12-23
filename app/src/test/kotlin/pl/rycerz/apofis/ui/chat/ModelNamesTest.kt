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
            "gpt-6.1-terra-900k" to "GPT-6.1 Terra 900K",
            "gpt-4o-mini" to "GPT-4o Mini",
            "gpt-4o-2024-08-06" to "GPT-4o 2024 08 06", // a date, no version
            "gpt-4o-2024-11-20" to "GPT-4o 2024 11 20",
            "o3-mini" to "o3 Mini",
            "openai/gpt-oss-120b" to "GPT OSS 120B",
            "anthropic/claude-opus-5.6" to "Claude Opus 5.6",
            "claude-haiku-4-5-20251001" to "Claude Haiku 4.5 20251001",
            "deepseek/deepseek-v4.1-flash-1214" to "DeepSeek V4.1 Flash 1214",
            "qwen/qwen3.8-max-0902" to "Qwen 3.8 Max 0902",
            "moonshotai/kimi-k3" to "Kimi K3",
            "z-ai/glm-5.3-flashx" to "GLM 5.3 FlashX",
            "glm-4-32b-0414-128k" to "GLM 4 32B 0414 128K",
            "glm-4.5v" to "GLM 4.5V",
            "nvidia/nemotron-3-super-120b-a12b:free" to "Nemotron 3 Super 120B A12B (free)",
            "z-ai/glm-5.3:us" to "GLM 5.3 (US)",
            "MiniMax-M2" to "MiniMax M2",
            "DeepHermes-Large" to "DeepHermes Large",
            "local" to "Local",
            "vendor/" to "vendor/", // nothing to read: the id itself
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
