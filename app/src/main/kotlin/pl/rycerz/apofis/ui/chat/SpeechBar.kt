package pl.rycerz.apofis.ui.chat

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import pl.rycerz.apofis.R
import pl.rycerz.apofis.chat.joinWords
import pl.rycerz.apofis.speech.SpeechPhase
import pl.rycerz.apofis.speech.SpeechProblem
import pl.rycerz.apofis.speech.SpeechState
import pl.rycerz.apofis.speech.SpeechWay
import pl.rycerz.apofis.ui.theme.ApofisIconButton
import pl.rycerz.apofis.ui.theme.ApofisTheme

/** The tap on the microphone: asks for the permission first, each time it is missing (Android itself stops asking). */
@Composable
internal fun rememberSpeak(actions: ChatActions): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) actions.onSpeak() else actions.onSpeakDenied() }
    return remember(launcher, actions) {
        {
            val granted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (granted) actions.onSpeak() else launcher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
}

/**
 * What stands in the field's place while the user speaks: the [draft] with the words heard so far, and under it one row
 * whose controls keep the places of the composer's: the X where Plus was, the check where the microphone was, the arrow
 * where Send was (the second tap of a double tap on those ends no recording). While the speech is turned into text only
 * the X stays; after a failure there is another try.
 */
@Composable
internal fun SpeechBar(
    speech: SpeechState,
    draft: String,
    wave: StateFlow<List<Float>>?,
    onDrop: () -> Unit,
    onDone: (send: Boolean) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val muted = ApofisTheme.colors.muted
    val settled = rememberSettled(speech.id)
    Column(modifier.fillMaxWidth()) {
        val words = joinWords(draft, speech.heard)
        val style = MaterialTheme.typography.bodyLarge
        val inset = Modifier.fillMaxWidth().padding(start = 8.dp, top = 6.dp, end = 8.dp)
        if (words.isNotEmpty()) {
            val five = with(LocalDensity.current) { lineHeightPx(style).toDp() } * 5
            Text(words, inset.heightIn(max = five).weight(1f, fill = false).verticalScroll(rememberScrollState(), reverseScrolling = true), style = style, color = scheme.onSurface)
        } else if (speech.way == SpeechWay.PHONE && speech.phase == SpeechPhase.LISTENING) {
            Text(stringResource(R.string.speech_hint), inset, style = style, color = muted) // the words will come here
        }
        Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            BarButton(R.drawable.lucide_x, R.string.speech_drop, onDrop)
            when (speech.phase) {
                SpeechPhase.LISTENING, SpeechPhase.STOPPED -> {
                    val time = stringResource(R.string.speech_time, speech.seconds / 60, speech.seconds % 60)
                    val spoken = stringResource(if (speech.phase == SpeechPhase.LISTENING) R.string.speech_listening else R.string.speech_stopped)
                    Row(Modifier.weight(1f).clearAndSetSemantics { contentDescription = "$spoken, $time" }, verticalAlignment = Alignment.CenterVertically) {
                        Wave(wave, if (speech.phase == SpeechPhase.LISTENING) scheme.primary else muted, Modifier.weight(1f))
                        Text(time, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelMedium, color = muted, maxLines = 1)
                    }
                    BarButton(R.drawable.lucide_check, R.string.speech_check, { onDone(false) }, Modifier.onlySettled(settled))
                    RoundButton(R.drawable.lucide_arrow_up, R.string.chat_send, enabled = true, tag = SEND_TAG, modifier = Modifier.onlySettled(settled)) { onDone(true) }
                }
                SpeechPhase.WORKING -> Row(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
                    Text(stringResource(R.string.speech_working), style = style, color = scheme.onSurface)
                    WorkingDots()
                }
                SpeechPhase.FAILED -> Failed(speech.problem, onRetry)
            }
        }
    }
}

@Composable
private fun RowScope.Failed(problem: SpeechProblem?, onRetry: () -> Unit) {
    val text = when (problem) {
        SpeechProblem.NO_CONNECTION -> R.string.speech_no_connection
        SpeechProblem.KEY_REJECTED -> R.string.chat_status_key_rejected
        SpeechProblem.NOT_OFFERED -> R.string.speech_not_offered
        else -> R.string.speech_not_read
    }
    Text(
        stringResource(text),
        Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
    WashTextButton(R.string.chat_load_retry, onRetry)
}

@Composable
private fun BarButton(@DrawableRes icon: Int, label: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    ApofisIconButton(onClick, stringResource(label), modifier, visualSize = 24.dp) {
        Icon(painterResource(icon), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurface)
    }
}

/** The newest levels, the last one at the end; only drawn again when a level comes. */
@Composable
private fun Wave(levels: StateFlow<List<Float>>?, color: Color, modifier: Modifier) {
    val shown = remember(levels) { levels ?: MutableStateFlow(emptyList()) }.collectAsState()
    Box(modifier.height(32.dp)) {
        Canvas(Modifier.matchParentSize()) {
            val bar = 3.dp.toPx()
            val step = 5.dp.toPx()
            val all = shown.value
            for (i in 0 until (size.width / step).toInt()) {
                val height = bar + (size.height - bar) * (all.getOrNull(all.lastIndex - i) ?: 0f)
                drawRoundRect(color, Offset(size.width - bar - i * step, (size.height - height) / 2), Size(bar, height), CornerRadius(bar / 2))
            }
        }
    }
}
