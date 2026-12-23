package pl.rycerz.apofis.ui.chat

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import pl.rycerz.apofis.R
import pl.rycerz.apofis.api.ChatModel
import pl.rycerz.apofis.api.ModelOptions
import pl.rycerz.apofis.api.ProviderModels
import pl.rycerz.apofis.ui.SearchField
import pl.rycerz.apofis.ui.theme.ApofisIconButton
import pl.rycerz.apofis.ui.theme.ApofisSheet
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.theme.SheetRow

private enum class Page { MENU, ALL, THINKING }

/**
 * The model sheet: a menu of the server's default and a [shortList], the chat's thinking level, and behind More models
 * everything the server offers, with a search. A model picked closes the sheet, a level picked ([onThinking]) leads back
 * to the menu. While the list is missing (loading or failed) the default and the models used last stay selectable. A
 * stored choice the server no longer offers checks nothing.
 */
@Composable
internal fun ModelSheet(
    sheet: ChoiceSheet.Model,
    choice: ChatModel,
    onPick: (provider: String?, model: String?) -> Unit,
    onThinking: (String?) -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    var page by rememberSaveable { mutableStateOf(Page.MENU) }
    val toMenu = { page = Page.MENU }
    ApofisSheet(onDismiss, full = true) {
        BackHandler(enabled = page != Page.MENU, onBack = toMenu)
        when (page) {
            Page.MENU -> Menu(sheet, choice, onPick, onRetry, onDismiss) { page = it }
            Page.ALL -> sheet.options?.let { AllModels(it, choice, onPick, onBack = toMenu) }
            Page.THINKING -> Thinking(sheet.options, choice, R.drawable.lucide_arrow_left, R.string.back, onLeave = toMenu) {
                onThinking(it)
                toMenu()
            }
        }
    }
}

/** The thinking levels alone, for /reasoning. */
@Composable
internal fun ReasoningSheet(choice: ChatModel, options: ModelOptions?, onPick: (String?) -> Unit, onDismiss: () -> Unit) {
    ApofisSheet(onDismiss, full = true) { Thinking(options, choice, R.drawable.lucide_x, R.string.sheet_close, onDismiss, onPick) }
}

@Composable
private fun Menu(sheet: ChoiceSheet.Model, choice: ChatModel, onPick: (String?, String?) -> Unit, onRetry: () -> Unit, onDismiss: () -> Unit, open: (Page) -> Unit) {
    val options = sheet.options
    val short = remember(options, choice, sheet.used) { shortList(options, choice, sheet.used) }
    Column(Modifier.testTag("model.menu").verticalScroll(rememberScrollState())) { // a short window still reaches every row
        PageBar(R.string.model_title, R.drawable.lucide_x, R.string.sheet_close, onDismiss)
        val server = stringResource(R.string.model_default)
        val default = options?.defaultModel?.let(::modelName)
        Choice(0, short.size + 1, default ?: server, server.takeIf { default != null }, options.isDefault(choice)) { onPick(null, null) }
        short.forEachIndexed { i, m ->
            Choice(i + 1, short.size + 1, modelName(m.model!!), options?.providers?.firstOrNull { it.slug == m.provider }?.name ?: m.provider, m.isModelOf(choice)) { onPick(m.provider, m.model) }
        }
        if (sheet.failed) {
            Text(
                stringResource(R.string.model_load_failed),
                Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            SheetRow(null, stringResource(R.string.model_retry), onRetry, color = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.height(12.dp))
        val thinks = options.thinks(choice)
        val level = stringResource(if (thinks) reasoningLabel(choice.reasoning) else R.string.reasoning_unavailable)
        Choice(0, 1, stringResource(R.string.reasoning_title), enabled = thinks, value = level) { open(Page.THINKING) }
        Spacer(Modifier.height(12.dp))
        Choice(0, 1, stringResource(R.string.model_more), enabled = options != null, value = "") { open(Page.ALL) }
    }
}

/** Every model by provider. The list is lazy: a long one costs only what is on screen. */
@Composable
private fun AllModels(options: ModelOptions, choice: ChatModel, onPick: (String?, String?) -> Unit, onBack: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val found = remember(options, query) { options.search(query) }
    val list = rememberLazyListState()
    // Models of one provider that get the same name show their ids too.
    val alike = remember(options) { options.providers.flatMap { p -> p.models.groupBy(::modelName).values.filter { it.size > 1 }.flatten().map { p.slug to it } }.toSet() }
    Column(Modifier.fillMaxHeight().imePadding()) {
        PageBar(R.string.model_more, R.drawable.lucide_arrow_left, R.string.back, onBack)
        SearchField(query, {
            if (it != query) list.requestScrollToItem(0) // another search starts at its first hit
            query = it
        }, stringResource(R.string.model_search))
        LazyColumn(Modifier.testTag("model.list"), list) {
            for (p in found) {
                stickyHeader(key = p.slug) { ProviderHeading(p) }
                itemsIndexed(p.models, key = { _, m -> p.slug to m }) { i, m ->
                    val model = ChatModel(m, p.slug)
                    Choice(i, p.models.size, modelName(m), note = m.takeIf { p.slug to it in alike }, selected = model.isModelOf(choice) || options.isDefault(choice) && options.isDefault(model)) { onPick(p.slug, m) }
                }
            }
            if (found.isEmpty()) {
                item {
                    Text(stringResource(R.string.model_none), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium, color = ApofisTheme.colors.muted)
                }
            }
        }
    }
}

/** The providers with the models [query] finds, the default's provider first: each word is in a model's name, its id or its provider's name. */
internal fun ModelOptions.search(query: String): List<ProviderModels> {
    val words = query.lowercase().split(' ').filter { it.isNotEmpty() }
    return providers.sortedByDescending { it.slug == defaultProvider }.mapNotNull { p ->
        val found = p.models.filter { m ->
            val text = "${modelName(m)} $m ${p.name}".lowercase()
            words.all { it in text }
        }
        p.copy(models = found).takeIf { found.isNotEmpty() }
    }
}

@Composable
private fun Thinking(options: ModelOptions?, choice: ChatModel, @DrawableRes icon: Int, leave: Int, onLeave: () -> Unit, onPick: (String?) -> Unit) {
    val levels = options.levels(choice)
    Column(Modifier.testTag("thinking.list").verticalScroll(rememberScrollState())) {
        PageBar(R.string.reasoning_title, icon, leave, onLeave)
        levels.forEachIndexed { i, level -> Choice(i, levels.size, stringResource(reasoningLabel(level)), selected = choice.reasoning == level) { onPick(level) } }
    }
}

internal fun reasoningLabel(level: String?) = when (level) {
    null -> R.string.reasoning_default
    "none" -> R.string.reasoning_off
    "low" -> R.string.reasoning_low
    "medium" -> R.string.reasoning_medium
    "high" -> R.string.reasoning_high
    "xhigh" -> R.string.reasoning_xhigh
    else -> R.string.reasoning_max
}

private fun ChatModel.isModelOf(choice: ChatModel) = model == choice.model && provider == choice.provider

/** A page's title between the control that leaves it and the same room at the end. */
@Composable
private fun PageBar(title: Int, @DrawableRes icon: Int, leave: Int, onLeave: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(bottom = 8.dp), contentAlignment = Alignment.Center) {
        ApofisIconButton(onLeave, stringResource(leave), Modifier.align(Alignment.CenterStart)) {
            Icon(painterResource(icon), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurface)
        }
        Text(
            stringResource(title),
            Modifier.padding(horizontal = 48.dp).semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** A provider's name and the number of its models, over them and in place while they scroll. */
@Composable
private fun ProviderHeading(p: ProviderModels) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp)
            .semantics(mergeDescendants = true) { heading() },
    ) {
        Text(p.name, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = ApofisTheme.colors.sectionTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("${p.models.size}", Modifier.padding(start = 12.dp), style = MaterialTheme.typography.labelMedium, color = ApofisTheme.colors.muted)
    }
}

/**
 * Row [index] of a card of [count] rows, 2 dp apart: a choice, [selected] or not (the check and the primary color), or
 * a way on, with its present [value] and a chevron. One selection feedback per tap.
 */
@Composable
private fun Choice(
    index: Int,
    count: Int,
    label: String,
    note: String? = null,
    selected: Boolean? = null,
    enabled: Boolean = true,
    value: String? = null,
    onClick: () -> Unit,
) {
    val haptics = ApofisTheme.haptics
    val primary = MaterialTheme.colorScheme.primary
    val top = if (index == 0) 16.dp else 4.dp
    val bottom = if (index == count - 1) 16.dp else 4.dp
    Row(
        Modifier
            .padding(top = if (index == 0) 0.dp else 2.dp)
            .fillMaxWidth()
            .heightIn(min = if (note == null) 48.dp else 60.dp)
            .clip(RoundedCornerShape(top, top, bottom, bottom))
            .background(ApofisTheme.colors.cardFill)
            .clickable(enabled = enabled, role = Role.Button) {
                haptics.selection()
                onClick()
            }
            .semantics { if (selected != null) this.selected = selected }
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .alpha(if (enabled) 1f else 0.38f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(if (value == null) Modifier.weight(1f) else Modifier) { // the label has its full width before a value
            Text(label, style = MaterialTheme.typography.bodyLarge, color = if (selected == true) primary else MaterialTheme.colorScheme.onSurface)
            if (note != null) {
                Text(
                    note,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (selected == true) primary else ApofisTheme.colors.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (value != null) {
            val muted = ApofisTheme.colors.muted
            if (value.isEmpty()) Spacer(Modifier.weight(1f))
            else Text(value, Modifier.weight(1f).padding(start = 12.dp), style = MaterialTheme.typography.bodyLarge, color = muted, textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(painterResource(R.drawable.lucide_chevron_right), null, Modifier.padding(start = 8.dp).size(18.dp), tint = muted)
        }
        if (selected == true) Icon(painterResource(R.drawable.lucide_check), null, Modifier.padding(start = 12.dp).size(20.dp), tint = primary)
    }
}
