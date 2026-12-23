package pl.rycerz.apofis.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import pl.rycerz.apofis.R
import pl.rycerz.apofis.ui.theme.claimSideways

/** The one-line search field of the chat list and of the model list. [transient]: the text is not saved with the screen. */
@Composable
internal fun SearchField(query: String, onQuery: (String) -> Unit, hint: String, transient: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyMedium.copy(color = scheme.onSurface)
    val state = if (transient) remember { TextFieldState(query) } else rememberTextFieldState(query)
    val latest by rememberUpdatedState(onQuery)
    LaunchedEffect(state) { snapshotFlow { state.text.toString() }.collect { latest(it) } }
    BasicTextField(
        state,
        Modifier.fillMaxWidth().heightIn(min = 48.dp).claimSideways().semantics { contentDescription = hint },
        textStyle = style,
        lineLimits = TextFieldLineLimits.SingleLine,
        cursorBrush = SolidColor(scheme.primary),
        decorator = { field ->
            Row(
                Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(scheme.surfaceContainerHighest)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.lucide_search), null, Modifier.size(16.dp), tint = scheme.onSurfaceVariant)
                Box(Modifier.padding(start = 10.dp).weight(1f)) {
                    if (state.text.isEmpty()) Text(hint, style = style, color = scheme.onSurfaceVariant)
                    field()
                }
            }
        },
    )
}
