package pl.rycerz.apofis.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import pl.rycerz.apofis.BuildConfig
import pl.rycerz.apofis.R
import pl.rycerz.apofis.media.ServerSpeech
import pl.rycerz.apofis.speech.SpeechWay
import pl.rycerz.apofis.speech.SpeechWays
import pl.rycerz.apofis.ui.chat.Choice
import pl.rycerz.apofis.ui.chat.PageBar
import pl.rycerz.apofis.ui.theme.ApofisSheet
import pl.rycerz.apofis.ui.theme.ApofisTheme

/** The two things done by Hermes or by the phone, and their words: [WRITE] turns speech into text, [READ] reads a reply aloud. */
internal enum class SpeechUse(
    @param:DrawableRes val icon: Int, @param:StringRes val title: Int, @param:StringRes val hermes: Int, @param:StringRes val off: Int,
    @param:StringRes val phone: Int, @param:StringRes val phoneNamed: Int, @param:StringRes val phoneNone: Int, @param:StringRes val about: Int,
) {
    WRITE(
        R.drawable.lucide_mic, R.string.speech_title, R.string.speech_hermes_note, R.string.speech_server_off,
        R.string.speech_phone_note, R.string.speech_phone_note_named, R.string.speech_phone_none, R.string.speech_about,
    ),
    READ(
        R.drawable.lucide_volume_2, R.string.read_aloud, R.string.read_hermes_note, R.string.speech_not_offered,
        R.string.read_phone_note, R.string.read_phone_note_named, R.string.read_phone_none, R.string.read_about,
    ),
}

private fun ServerSpeech.note(use: SpeechUse) = when (this) {
    ServerSpeech.READY -> use.hermes
    ServerSpeech.UNKNOWN -> R.string.speech_server_unknown
    ServerSpeech.OFF -> use.off
    ServerSpeech.ADDON_OLD -> R.string.speech_addon_old
    ServerSpeech.ADDON_NEEDED -> R.string.speech_addon_needed
    ServerSpeech.NOT_WORKING -> R.string.speech_addon_not_working
}

/** Who does it: the two ways, one that is not there with the reason, and what the server's still needs. */
@Composable
internal fun SpeechSheet(use: SpeechUse, ways: SpeechWays, onPick: (SpeechWay) -> Unit, onDismiss: () -> Unit, commit: String = BuildConfig.SERVER_COMMIT) {
    ApofisSheet(onDismiss, full = true) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            PageBar(use.title, R.drawable.lucide_x, R.string.sheet_close, onDismiss)
            Choice(0, 2, stringResource(R.string.speech_hermes), stringResource(ways.server.note(use)), ways.next == SpeechWay.HERMES, ways.has(SpeechWay.HERMES), noteLines = 2) { onPick(SpeechWay.HERMES) }
            val phone = ways.phone
            val note = when {
                phone == null -> stringResource(use.phoneNone)
                phone.isEmpty() -> stringResource(use.phone)
                else -> stringResource(use.phoneNamed, phone)
            }
            Choice(1, 2, stringResource(R.string.speech_phone), note, ways.next == SpeechWay.PHONE, ways.has(SpeechWay.PHONE), noteLines = 2) { onPick(SpeechWay.PHONE) }
            Text(stringResource(use.about), Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium, color = ApofisTheme.colors.muted)
            if (ways.server == ServerSpeech.ADDON_NEEDED || ways.server == ServerSpeech.ADDON_OLD) {
                val what = "${stringResource(ways.server.note(use))}. ${stringResource(R.string.pictures_install)}"
                Text(what, Modifier.padding(start = 14.dp, end = 14.dp, bottom = 8.dp), style = MaterialTheme.typography.bodyMedium)
                AddonCommand(commit, replace = ways.server == ServerSpeech.ADDON_OLD)
            }
        }
    }
}

/** The row in the settings; [onOpen]: the sheet opens, a look at the server's add-on is due. */
@Composable
internal fun SpeechSetting(use: SpeechUse, ways: SpeechWays, onPick: (SpeechWay) -> Unit, onOpen: () -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val phone = ways.phone
    val value = when {
        ways.next == SpeechWay.HERMES -> stringResource(R.string.speech_hermes)
        ways.next == SpeechWay.PHONE -> if (phone.isNullOrEmpty()) stringResource(R.string.speech_phone) else stringResource(R.string.speech_phone_named, phone)
        // Chosen, but not there now: why.
        ways.chosen == SpeechWay.HERMES -> stringResource(ways.server.note(use))
        ways.chosen == SpeechWay.PHONE -> stringResource(use.phoneNone)
        else -> stringResource(if (ways.any) R.string.speech_not_chosen else R.string.speech_none)
    }
    InfoRow(use.icon, stringResource(use.title), value) {
        onOpen()
        open = true
    }
    if (open) {
        SpeechSheet(use, ways, onPick = {
            onPick(it)
            open = false
        }, onDismiss = { open = false })
    }
}
