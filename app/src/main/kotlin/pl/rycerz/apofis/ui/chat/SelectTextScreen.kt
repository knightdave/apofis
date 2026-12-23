package pl.rycerz.apofis.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.rycerz.apofis.R
import pl.rycerz.apofis.ui.theme.ApofisIconButton
import pl.rycerz.apofis.ui.theme.ChatText
import pl.rycerz.apofis.ui.theme.scaled
import pl.rycerz.apofis.ui.text.graphemeCut

/**
 * A message's raw text (line endings LF), selectable, on its own page: selection across lazy list rows is unreliable.
 * Any length: the text is shown in [PAGE_CHARS] pieces ([graphemeCut] up), one lazy item each, which concatenate to
 * the text exactly; selection works within a piece. Nothing is saved: a reopened or recreated view starts at the top.
 */
@Composable
fun SelectTextScreen(text: CharSequence, onBack: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val pieces = remember(text) {
        val all = lf(text.toString())
        val out = ArrayList<String>()
        var start = 0
        while (start < all.length) {
            val end = selectPieceEnd(all, start)
            out += all.substring(start, end)
            start = end
        }
        out
    }
    Column(Modifier.fillMaxSize().background(scheme.surface)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            ApofisIconButton(onClick = onBack, contentDescription = stringResource(R.string.back)) {
                Icon(painterResource(R.drawable.lucide_arrow_left), contentDescription = null, Modifier.size(20.dp), tint = scheme.onSurface)
            }
            Text(stringResource(R.string.select_title), Modifier.padding(start = 8.dp), style = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.Medium), color = scheme.onSurface)
        }
        LazyColumn(Modifier.fillMaxSize(), remember(text) { LazyListState() }, contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 20.dp)) {
            items(pieces.size) { i ->
                SelectionContainer {
                    Text(pieces[i], Modifier.fillMaxWidth().testTag("select.piece:$i"), style = scaled(ChatText.assistant), color = scheme.onSurface)
                }
            }
        }
    }
}

/** The end of the Select piece of [text] that starts at [start]: [PAGE_CHARS] on, at the end of [text] at most. */
internal fun selectPieceEnd(text: CharSequence, start: Int): Int =
    graphemeCut(text, start, start + minOf(PAGE_CHARS, text.length - start), up = true) // never past Int range
