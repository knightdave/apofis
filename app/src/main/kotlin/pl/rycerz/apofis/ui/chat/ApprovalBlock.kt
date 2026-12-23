package pl.rycerz.apofis.ui.chat

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import pl.rycerz.apofis.ui.theme.sidewaysScroll
import androidx.annotation.StringRes
import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.Shape
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import pl.rycerz.apofis.R
import pl.rycerz.apofis.api.ApprovalChoice
import pl.rycerz.apofis.api.PendingControl
import pl.rycerz.apofis.ui.theme.ApofisIconButton
import pl.rycerz.apofis.ui.theme.ApofisTheme
import pl.rycerz.apofis.ui.theme.ChatText
import pl.rycerz.apofis.ui.theme.wash

/**
 * The command waiting for approval, with Deny and Allow once; the wider grants sit behind an overflow. A command up to
 * [ONE_LINE_MAX] characters is shown whole in its row; a longer one shows its head there and a row that opens all of
 * it in the paged reader ([SelectTextScreen]), so nothing over the bound is laid out in one piece and what Allow grants
 * can always be read whole. Every answer carries this block's own request id and generation. Without command text
 * there is nothing to judge, so only Deny is offered.
 */
@Composable
internal fun ApprovalBlock(control: PendingControl, changed: Boolean, answering: Boolean, settled: () -> Boolean, onChoice: (String, Long, ApprovalChoice) -> Unit) {
    // The request's current command, checked once per distinct command (the blank check walks a whitespace prefix).
    val command = remember(control.command) { control.command?.takeIf { it.isNotBlank() } }
    var reading by rememberSaveable(control.requestId, control.executionGeneration) { mutableStateOf(false) }
    val choose = { choice: ApprovalChoice -> if (settled()) onChoice(control.requestId, control.executionGeneration, choice) }
    ControlCard(R.string.chat_approval_title, changed, R.drawable.lucide_triangle_exclamation_point, ApofisTheme.colors.warning) {
        if (command != null) {
            CodeSurface {
                Text(
                    displayPrefix(command, ONE_LINE_MAX),
                    Modifier.sidewaysScroll(rememberScrollState(), LocalDensity.current).padding(horizontal = 12.dp, vertical = 8.dp),
                    style = ChatText.code,
                    color = MaterialTheme.colorScheme.onSurface,
                    softWrap = false,
                )
            }
            if (command.length > ONE_LINE_MAX) SmallTextButton(R.string.chat_approval_full_command, { reading = true })
            if (reading) {
                Dialog(onDismissRequest = { reading = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
                    SelectTextScreen(command, onBack = { reading = false })
                }
            }
        } else {
            Text(stringResource(R.string.chat_approval_no_command), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Pill(stringResource(R.string.chat_approval_deny), filled = false, enabled = !answering, settled) { choose(ApprovalChoice.DENY) }
            if (command != null) {
                Pill(stringResource(R.string.chat_approval_once), filled = true, enabled = !answering, settled) { choose(ApprovalChoice.ONCE) }
                var menu by rememberSaveable(control.requestId, control.executionGeneration) { mutableStateOf(false) }
                Box {
                    ApofisIconButton(onClick = { menu = true }, contentDescription = stringResource(R.string.chat_approval_more), enabled = !answering) {
                        Icon(painterResource(R.drawable.lucide_ellipsis_vertical), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurface) // the card gives no content colour
                    }
                    DropdownMenu(expanded = menu && !answering, onDismissRequest = { menu = false }) {
                        val session = remember { MutableInteractionSource() }
                        DropdownMenuItem(text = { Text(stringResource(R.string.chat_approval_session)) }, onClick = {
                            menu = false
                            choose(ApprovalChoice.SESSION)
                        }, Modifier.wash(session), interactionSource = session)
                        val always = remember { MutableInteractionSource() }
                        DropdownMenuItem(text = { Text(stringResource(R.string.chat_approval_always)) }, onClick = {
                            menu = false
                            choose(ApprovalChoice.ALWAYS)
                        }, Modifier.wash(always), interactionSource = always)
                    }
                }
            }
        }
    }
}

/**
 * A question from Hermes; the answer is typed in the composer. A single-choice question offers one button per choice,
 * each answering with its exact label by this block's own request id and generation; a multi-select one is answered as
 * free text only.
 */
@Composable
internal fun ClarifyBlock(control: PendingControl, changed: Boolean, answering: Boolean, settled: () -> Boolean, onAnswer: (String, Long, String) -> Unit) {
    ControlCard(R.string.chat_clarify_title, changed) {
        // Read when it appears: the field below switches to answering it.
        control.question?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface) }
        val choices = remember(control.choices) { shownChoices(control.choices) }
        if (choices.isNotEmpty()) {
            Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (choice in choices) {
                    if (control.multiSelect) {
                        Text(choice, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = CHOICE_LINES, overflow = TextOverflow.Ellipsis)
                    } else {
                        Pill(choice, filled = false, enabled = !answering, settled, RoundedCornerShape(18.dp), CHOICE_LINES, vertical = 6.dp) {
                            if (settled()) onAnswer(control.requestId, control.executionGeneration, choice) // the exact label
                        }
                    }
                }
            }
        }
    }
}

/** The clarify tool's own limit on choices; a list longer than this is drawn as no choices at all. */
internal const val MAX_CHOICES = 4

private const val CHOICE_LINES = 3

/** The choices drawn for a clarify: blank labels dropped; none when more than [MAX_CHOICES] remain (free text only). */
internal fun shownChoices(choices: List<String>): List<String> = choices.filter { it.isNotBlank() }.takeIf { it.size <= MAX_CHOICES }.orEmpty()

/** A request of a kind this version does not know: said plainly, with nothing that could grant anything. */
@Composable
internal fun UnsupportedBlock() {
    ControlCard(R.string.chat_unsupported_title, changed = false) {
        Text(stringResource(R.string.chat_unsupported_text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Header: a 24 dp icon column (approval: warning triangle; others: info), then the title as a heading. */
@Composable
private fun ControlCard(
    @StringRes title: Int,
    changed: Boolean,
    @DrawableRes icon: Int = R.drawable.lucide_info,
    tint: Color = ApofisTheme.colors.timelineStrong,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .fillMaxWidth()
            .background(ApofisTheme.colors.timelineFill, shape)
            .border(1.dp, ApofisTheme.colors.hairlineStrong, shape)
            .padding(12.dp),
    ) {
        Row(Modifier.padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(24.dp), contentAlignment = Alignment.Center) { Icon(painterResource(icon), null, Modifier.size(18.dp), tint = tint) }
            Box(Modifier.width(8.dp))
            Text(
                stringResource(title),
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        content()
        if (changed) {
            Text(
                stringResource(R.string.chat_answer_changed),
                Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * An answer button: a pill at least 36 dp high (outlined, or [filled] in primary) centred in a touch target at least
 * 48 dp wide and high, one node with the wash and focus ring on the pill itself. [shape], [maxLines] and [vertical]
 * padding: a clarify choice is a rounded rectangle of at most three lines (one line looks like the approval's
 * circle-ended pill); an approval keeps horizontal padding only.
 */
@Composable
private fun Pill(label: String, filled: Boolean, enabled: Boolean, settled: () -> Boolean, shape: Shape = CircleShape, maxLines: Int = Int.MAX_VALUE, vertical: Dp = 0.dp, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .onlySettled(settled)
            .clickable(source, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .heightIn(min = 36.dp)
                .alpha(if (enabled) 1f else 0.38f)
                .then(if (filled) Modifier.background(scheme.primary, shape) else Modifier.border(1.dp, ApofisTheme.colors.hairlineStrong, shape))
                .wash(source, shape, ring = if (filled) scheme.onPrimary else Color.Unspecified)
                .padding(horizontal = 16.dp, vertical = vertical), // a choice's 6 dp: one line stays within the 36 dp minimum
            contentAlignment = Alignment.Center,
        ) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = if (filled) scheme.onPrimary else scheme.onSurface, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * True once [subject] has been shown for the double-tap interval: the second tap of a double tap must not act on
 * something that has only just appeared. Timed on [LocalAnswerClock]. Asked when a key or a screen reader clicks; a
 * touch is judged by its beginning, see [onlySettled].
 */
@Composable
internal fun rememberSettled(vararg subject: Any?): () -> Boolean {
    val clock = LocalAnswerClock.current
    val interval = LocalViewConfiguration.current.doubleTapTimeoutMillis
    return remember(*subject) {
        val since = clock()
        val settled = { clock() - since >= interval }
        settled
    }
}

/** A touch that begins before [settled] is no press at all, however late it is lifted. */
internal fun Modifier.onlySettled(settled: () -> Boolean) = pointerInput(settled) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (!settled()) down.consume()
    }
}
