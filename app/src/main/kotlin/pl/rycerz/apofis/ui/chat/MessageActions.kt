package pl.rycerz.apofis.ui.chat

import androidx.annotation.StringRes
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import pl.rycerz.apofis.R
import pl.rycerz.apofis.ui.markdown.rememberCopier
import pl.rycerz.apofis.chat.AssistantReply
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.ui.theme.ApofisIconButton
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.theme.wash

// ---- bounded pieces of long text

/** Character budget for one expanded bubble part or approval reader piece, before grapheme slack. */
internal const val PAGE_CHARS = 8000

/**
 * Whether the chat has a run that is live (a live reply is shown) or not yet settled (a user message still carries the
 * run id its pending send gives it; the follower settles that send in the same transaction that stores the run's final
 * transcript). While it does, no reply has actions: which stored rows belong to that run cannot be told reliably, and
 * one check over the whole chat cannot misattribute. One pass, once per transcript change or tap.
 */
internal fun unsettled(items: List<ChatItem>): Boolean =
    items.any(::isOpen)

private fun isOpen(item: ChatItem) = (item is AssistantReply && item.live) || (item is UserMessage && item.runId != null)

/** Copy of a message's stored [text], line endings LF. The result shows below the button, never taking its room. */
@Composable
internal fun MessageActionRow(text: String, modifier: Modifier = Modifier, alignEnd: Boolean = false) {
    val copier = rememberCopier()
    Column(modifier, horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start) {
        ApofisIconButton(onClick = { copier.copy(lf(text)) }, contentDescription = stringResource(R.string.chat_copy), visualSize = 28.dp) {
            Icon(painterResource(R.drawable.lucide_copy), null, Modifier.size(16.dp), tint = ApofisTheme.colors.actionIcon)
        }
        copier.note?.let {
            Text(
                stringResource(it.note),
                Modifier.padding(horizontal = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.labelMedium,
                color = ApofisTheme.colors.muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** A 13 sp primary text button with a 48 dp touch height and the theme's wash (notice actions, Show more). */
@Composable
internal fun SmallTextButton(@StringRes label: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    TextButton(onClick = onClick, modifier.heightIn(min = 48.dp).wash(source, ButtonDefaults.textShape), interactionSource = source) {
        Text(stringResource(label), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
}
