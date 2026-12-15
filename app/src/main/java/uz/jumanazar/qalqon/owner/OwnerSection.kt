package uz.jumanazar.qalqon.owner

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import uz.jumanazar.qalqon.AppInfo
import uz.jumanazar.qalqon.R

/**
 * Dashboard block for device-owner features. Shows setup instructions on a phone where
 * Qalqon is not (yet) device owner, and the real controls once it is.
 */
@Composable
fun OwnerSection(apps: List<AppInfo>) {
    val ctx = LocalContext.current
    var isOwner by remember { mutableStateOf(OwnerPolicy.isOwner(ctx)) }
    LaunchedEffect(Unit) {
        isOwner = OwnerPolicy.isOwner(ctx)
        OwnerPolicy.enforce(ctx) // self-heal: re-apply saved state whenever the dashboard opens
    }

    HorizontalDivider(Modifier.padding(vertical = 12.dp))
    Text(stringResource(R.string.owner_title), style = MaterialTheme.typography.titleMedium)

    if (!isOwner) {
        Text(stringResource(R.string.owner_not_active),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp))
        Text("adb shell dpm set-device-owner ${ctx.packageName}/uz.jumanazar.qalqon.admin.QalqonAdminReceiver",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 6.dp))
        return
    }

    var confirmRelease by remember { mutableStateOf(false) }
    if (confirmRelease) {
        AlertDialog(
            onDismissRequest = { confirmRelease = false },
            title = { Text(stringResource(R.string.owner_release_title)) },
            text = { Text(stringResource(R.string.owner_release_text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmRelease = false
                    if (OwnerPolicy.release(ctx)) isOwner = false
                }) { Text(stringResource(R.string.owner_release_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRelease = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    var blockInstalls by remember { mutableStateOf(OwnerPolicy.blockInstalls(ctx)) }
    var hidden by remember { mutableStateOf(OwnerPolicy.hidden(ctx)) }
    var windowUntil by remember { mutableStateOf(OwnerPolicy.windowUntil(ctx)) }
    var listOpen by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }

    // Block installs
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.owner_block_installs))
            Text(stringResource(R.string.owner_block_installs_sub),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = blockInstalls, onCheckedChange = {
            OwnerPolicy.setBlockInstalls(ctx, it); blockInstalls = it
        })
    }

    // Time-limited install window
    val windowOpen = System.currentTimeMillis() < windowUntil
    OutlinedButton(
        onClick = {
            if (windowOpen) OwnerPolicy.closeWindow(ctx) else OwnerPolicy.openWindow(ctx, 10)
            windowUntil = OwnerPolicy.windowUntil(ctx)
        },
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(stringResource(if (windowOpen) R.string.owner_window_close else R.string.owner_window_open))
    }
    Text(stringResource(R.string.owner_window_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))

    // Hidden apps
    TextButton(onClick = { listOpen = !listOpen }) {
        Text(stringResource(R.string.owner_hidden_apps, hidden.size) + if (listOpen) "  ▲" else "  ▼")
    }
    OutlinedButton(onClick = { confirmRelease = true }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.owner_release_button))
    }
    if (listOpen) {
        OutlinedTextField(
            value = query, onValueChange = { query = it },
            label = { Text(stringResource(R.string.search_apps)) },
            singleLine = true, modifier = Modifier.fillMaxWidth()
        )
        // Hidden apps vanish from the launcher query, so list them from saved state too.
        val rows = (apps.map { it.pkg to it.label } + hidden.map { it.key to it.value })
            .distinctBy { it.first }
            .filter { query.isBlank() || it.second.contains(query, ignoreCase = true) }
            .sortedBy { it.second.lowercase() }
        rows.forEach { (pkg, label) ->
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f))
                Switch(checked = pkg in hidden, onCheckedChange = { on ->
                    OwnerPolicy.setHidden(ctx, pkg, label, on)
                    hidden = OwnerPolicy.hidden(ctx)
                })
            }
        }
    }
}
