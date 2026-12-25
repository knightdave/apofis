package pl.rycerz.apofis.ui.chat

import androidx.annotation.StringRes
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import pl.rycerz.apofis.chat.ChatItem
import pl.rycerz.apofis.chat.UserMessage
import pl.rycerz.apofis.speech.Reading
import pl.rycerz.apofis.speech.ReadingPhase
import pl.rycerz.apofis.speech.SpeechProblem
import pl.rycerz.apofis.speech.SpeechWay
import pl.rycerz.apofis.ui.theme.ApofisIconButton
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.theme.wash

// ---- bounded pieces of long text

/** Character budget for one expanded bubble part or approval reader piece, before grapheme slack. */
internal const val PAGE_CHARS = 8000

/**
 * Whether a run is not settled yet: a user message still carries the run id its pending send gives it; the follower
 * settles that send in the same transaction that stores the run's final transcript. Until then no reply has actions:
 * which stored rows belong to that run cannot be told reliably.
 */
internal fun unsettled(items: List<ChatItem>): Boolean = items.any { it is UserMessage && it.runId != null }

/**
 * Copy of a message's stored [text], line endings LF, and [more] beside it. The result, or [note], shows below the
 * buttons, never taking their room.
 */
@Composable
internal fun MessageActionRow(text: String, modifier: Modifier = Modifier, alignEnd: Boolean = false, @StringRes note: Int? = null, more: @Composable () -> Unit = {}) {
    val copier = rememberCopier()
    Column(modifier, horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start) {
        Row {
            ApofisIconButton(onClick = { copier.copy(lf(text)) }, contentDescription = stringResource(R.string.chat_copy), visualSize = 28.dp) {
                Icon(painterResource(R.drawable.lucide_copy), null, Modifier.size(16.dp), tint = ApofisTheme.colors.actionIcon)
            }
            more()
        }
        (copier.note?.note ?: note)?.let {
            Text(
                stringResource(it),
                Modifier.padding(horizontal = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.labelMedium,
                color = ApofisTheme.colors.muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The speaker beside Copy: [onRead] has the reply read aloud; while [reading] is, it is crossed and [onStop] ends it. A ring turns until the first words. */
@Composable
internal fun ReadButton(reading: Reading?, onRead: () -> Unit, onStop: () -> Unit) {
    val on = reading?.active == true
    ApofisIconButton(onClick = if (on) onStop else onRead, contentDescription = stringResource(if (on) R.string.read_stop else R.string.read_aloud), visualSize = 28.dp) {
        if (reading?.phase == ReadingPhase.PREPARING) Spinner(28.dp, MaterialTheme.colorScheme.primary)
        val tint = if (on) MaterialTheme.colorScheme.primary else ApofisTheme.colors.actionIcon
        Icon(painterResource(if (on) R.drawable.lucide_volume_x else R.drawable.lucide_volume_2), null, Modifier.size(16.dp), tint = tint)
    }
}

/** Why it was not read, for the line below the buttons. */
@get:StringRes
internal val Reading.note: Int? get() = when {
    active -> null
    way == SpeechWay.PHONE || problem == SpeechProblem.NO_SOUND -> R.string.read_failed_phone
    problem == SpeechProblem.NO_CONNECTION -> R.string.speech_no_connection
    problem == SpeechProblem.KEY_REJECTED -> R.string.chat_status_key_rejected
    problem == SpeechProblem.NOT_OFFERED -> R.string.speech_not_offered
    else -> R.string.read_failed_server
}

/** A 13 sp primary text button with a 48 dp touch height and the theme's wash (notice actions, Show more). */
@Composable
internal fun SmallTextButton(@StringRes label: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    TextButton(onClick = onClick, modifier.heightIn(min = 48.dp).wash(source, ButtonDefaults.textShape), interactionSource = source) {
        Text(stringResource(label), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
}
