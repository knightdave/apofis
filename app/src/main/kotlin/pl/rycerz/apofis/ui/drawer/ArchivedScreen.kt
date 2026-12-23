package pl.rycerz.apofis.ui.drawer

import androidx.compose.foundation.layout.size
import pl.rycerz.apofis.ui.theme.ApofisIconButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import pl.rycerz.apofis.R
import pl.rycerz.apofis.sync.OtherRef

/** Archived chats, most recently active first, without groups; long-press offers Unarchive and Delete, for a read-only chat Unarchive. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArchivedScreen(chats: List<DrawerRow>, actions: DrawerActions, onBack: () -> Unit, onOpenOther: (OtherRef) -> Unit = {}, list: LazyListState = rememberLazyListState()) {
    SideEffect { list.keepTop() }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.archived_title)) },
                navigationIcon = {
                    ApofisIconButton(onClick = onBack, contentDescription = stringResource(R.string.back)) {
                        Icon(painterResource(R.drawable.lucide_arrow_left), contentDescription = null, Modifier.size(20.dp))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding),
            state = list,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(chats, key = ::drawerKey) { row ->
                when (row) {
                    is DrawerRow.Chat -> ChatRow(
                        row,
                        onClick = { actions.onSelect(row.key) },
                        onLongPress = { actions.onLongPress(row.key) },
                        a11yActions = listOf(
                            stringResource(R.string.drawer_unarchive) to { actions.onArchive(row.key, false) },
                            stringResource(R.string.drawer_delete) to { actions.onDeleteRequest(row.key) },
                        ),
                    )
                    is DrawerRow.Other -> OtherRow(
                        row,
                        onClick = { onOpenOther(row.ref) },
                        onLongPress = { actions.onOtherLongPress(row.ref) },
                        a11yActions = listOf(stringResource(R.string.drawer_unarchive) to { actions.onArchiveOther(row.ref, false) }),
                    )
                    is DrawerRow.Header -> Unit
                }
            }
        }
    }
}
