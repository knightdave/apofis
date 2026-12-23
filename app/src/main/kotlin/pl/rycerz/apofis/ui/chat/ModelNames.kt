package pl.rycerz.apofis.ui.chat

import pl.rycerz.apofis.api.ChatModel
import pl.rycerz.apofis.api.ModelOptions

/** Words that a capital first letter does not make readable. */
private val WORDS = mapOf(
    "gpt" to "GPT", "oss" to "OSS", "4o" to "4o", "o1" to "o1", "o3" to "o3", "o4" to "o4",
    "glm" to "GLM", "deepseek" to "DeepSeek", "minimax" to "MiniMax", "mimo" to "MiMo", "flashx" to "FlashX",
)
private val PARTED_VERSION = Regex("(?<!\\d{4})(^|-)([1-9]\\d?)-(\\d{1,2})(?=-|$)") // opus-4-5, but no date: 2024-08-06
private val SIZE_OR_VERSION = Regex("\\d[\\d.]*[a-z]*|[a-z]\\d.*") // 900k, 4.5v; v4.1, k3, a12b
private val NAME_AND_VERSION = Regex("([a-z]{3,})(\\d[\\d.]*)") // qwen3.8

/**
 * A model's readable name, made from its [id]: the server sends no other. The vendor before the slash goes, hyphens part
 * the words, and a `:tag` stands in brackets: `z-ai/glm-5.3-flash:free` is "GLM 5.3 Flash (free)".
 */
internal fun modelName(id: String): String {
    val last = id.substringAfterLast('/')
    val tag = last.substringAfter(':', "")
    val name = PARTED_VERSION.replace(last.substringBefore(':'), "$1$2.$3").split('-').joinToString(" ", transform = ::readable)
    return (name.replace(Regex("^GPT (?=\\d)"), "GPT-") + if (tag.isEmpty()) "" else " (${if (tag.length < 3) tag.uppercase() else tag})").ifBlank { id }
}

private fun readable(word: String): String {
    val w = word.lowercase()
    return WORDS[w] ?: when {
        w != word -> word // written with capitals of its own
        SIZE_OR_VERSION.matches(w) -> w.uppercase()
        else -> NAME_AND_VERSION.matchEntire(w)?.destructured?.let { (name, version) -> "${name.capital()} $version" } ?: w.capital()
    }
}

/** The models, as provider and id, that share their name with another one of their provider: their ids tell them apart. */
internal fun ModelOptions?.alike(): Set<Pair<String?, String?>> =
    this?.providers.orEmpty().flatMap { p -> p.models.groupBy(::modelName).values.filter { it.size > 1 }.flatten().map { p.slug to it } }.toSet()

private fun String.capital() = replaceFirstChar { it.uppercase() }

/** What the model button says: [name] is null while the server's default is not known by name, [level] while it is the server's own. */
internal data class ModelLabel(val name: String?, val level: String?)

/** The label of [choice]; a level is left out for a model that cannot think. */
internal fun modelLabel(choice: ChatModel, options: ModelOptions?): ModelLabel {
    val model = choice.model ?: options?.defaultModel
    return ModelLabel(model?.let(::modelName), choice.reasoning.takeIf { options.thinks(choice) })
}

/** Whether [choice]'s model can think; true while the list is not known or does not say. */
internal fun ModelOptions?.thinks(choice: ChatModel): Boolean = !(this?.providerOf(choice)?.noThinking.orEmpty().contains(choice.model ?: this?.defaultModel))

/** The levels to offer for [choice]: without Off where its model cannot stop thinking, only the server's own where it cannot think. */
internal fun ModelOptions?.levels(choice: ChatModel): List<String?> = when {
    !thinks(choice) -> listOf(null)
    this?.providerOf(choice)?.alwaysThinking.orEmpty().contains(choice.model ?: this?.defaultModel) -> REASONING_LEVELS - "none"
    else -> REASONING_LEVELS
}

private fun ModelOptions.providerOf(choice: ChatModel) = (choice.provider ?: defaultProvider).let { slug -> providers.firstOrNull { it.slug == slug } }

/** Whether [choice] is the server's default: unset, or the same model chosen by name. */
internal fun ModelOptions?.isDefault(choice: ChatModel): Boolean =
    choice.model == null && choice.provider == null || this != null && choice.model == defaultModel && choice.provider == defaultProvider

private const val SHORT_LIST = 4

/**
 * The menu's models besides the server's default, at most four: the chat's own [choice], those this phone's chats [used]
 * last, then the first of the default's provider. Once the list is known, only what it offers.
 */
internal fun shortList(options: ModelOptions?, choice: ChatModel, used: List<ChatModel>): List<ChatModel> {
    fun offered(m: ChatModel) = options == null || options.providers.any { it.slug == m.provider && m.model in it.models }
    val home = options?.providers?.firstOrNull { it.slug == options.defaultProvider }
    return (listOf(choice) + used + home?.models.orEmpty().map { ChatModel(it, home?.slug) })
        .filter { it.model != null && it.provider != null }.map { ChatModel(it.model, it.provider) }
        .distinct().filter { offered(it) && !options.isDefault(it) }.take(SHORT_LIST)
}
