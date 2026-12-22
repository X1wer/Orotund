package io.github.x1wer.szabadzene.ui.party

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.material3.ListItem
import androidx.compose.material3.Switch
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import io.github.x1wer.szabadzene.party.PartyBluetooth
import io.github.x1wer.szabadzene.ui.LocalAppContainer
import kotlinx.coroutines.launch
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Celebration
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.x1wer.szabadzene.R
import io.github.x1wer.szabadzene.data.settings.PartySettings
import io.github.x1wer.szabadzene.ui.components.Icon

/** A vendégzár alatt is elérhető menüpontok (a számot csak betenni lehet a közös sorba). */
val PARTY_LOCK_ALLOWED_ACTIONS = setOf("action_add_to_queue")

/**
 * „Ki teszi be?” – parti módban a betevés előtt. A legutóbbi nevek egy koppintással választhatók, új név
 * beírható, vagy név nélkül is betehető.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PartyNameDialog(
    trackTitle: String?,
    trackCount: Int,
    recentNames: List<String>,
    onPick: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by rememberSaveable { mutableStateOf("") }
    val clean = PartySettings.cleanName(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Celebration, contentDescription = null) },
        title = { Text(stringResource(R.string.party_who_adds)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    trackTitle ?: pluralStringResource(R.plurals.track_count, trackCount, trackCount),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (recentNames.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        recentNames.forEach { name ->
                            AssistChip(
                                onClick = { onPick(name) },
                                label = { Text(name) },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("party_name_$name"),
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(PartySettings.MAX_NAME_LENGTH) },
                    label = { Text(stringResource(R.string.party_name_label)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (clean != null) onPick(clean) }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("party_name_field"),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onPick(clean) },
                enabled = clean != null,
                modifier = Modifier.testTag("party_name_confirm"),
            ) { Text(stringResource(R.string.party_add_button)) }
        },
        dismissButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(onClick = { onPick(null) }, modifier = Modifier.testTag("party_name_none")) {
                    Text(stringResource(R.string.party_without_name))
                }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.dialog_cancel)) }
            }
        },
    )
}

/**
 * A Beállítások helyén vendégzár alatt: csak a feloldás érhető el, hosszú nyomással (véletlen
 * koppintás vagy egy vendég ne oldja fel).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PartyLockedPanel(onUnlock: () -> Unit, modifier: Modifier = Modifier) {
    val unlockLabel = stringResource(R.string.party_unlock)
    Column(
        modifier = modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(Icons.Rounded.Celebration, contentDescription = null, size = 48.dp, tint = MaterialTheme.colorScheme.primary)
        Text(stringResource(R.string.party_locked_title), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Text(
            stringResource(R.string.party_locked_body),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.secondaryContainer,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .testTag("party_unlock")
                .semantics { onLongClick(label = unlockLabel) { onUnlock(); true } }
                .combinedClickable(role = Role.Button, onClick = {}, onLongClick = onUnlock),
        ) {
            Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Rounded.LockOpen, contentDescription = null)
                Text(unlockLabel, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                Text(
                    stringResource(R.string.party_unlock_hint),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/**
 * A házigazda Bluetooth-beállításai a parti módban: vendégek fogadása (a kapcsolódási engedély kérésével) és
 * a telefon láthatóvá tétele 5 percre, hogy a vendégek kereséssel is megtalálják.
 */
@Composable
fun PartyBluetoothHostSettings(party: PartySettings) {
    val context = LocalContext.current
    val container = LocalAppContainer.current ?: return
    val scope = rememberCoroutineScope()
    val adapter = remember { PartyBluetooth.adapter(context) }
    if (adapter == null) return
    val askConnect = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.values.all { it }) scope.launch { container.settings.setPartyBluetoothGuests(true) }
    }
    val enableBluetooth = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
    val discoverable = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
    fun requestDiscoverable() {
        runCatching {
            discoverable.launch(
                Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                    .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, DISCOVERABLE_SECONDS),
            )
        }
    }
    val askAdvertise = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.values.all { it }) requestDiscoverable()
    }

    ListItem(
        headlineContent = { Text(stringResource(R.string.settings_party_bluetooth)) },
        supportingContent = { Text(stringResource(R.string.settings_party_bluetooth_desc)) },
        trailingContent = { Switch(checked = party.bluetoothGuests, onCheckedChange = null) },
        modifier = Modifier
            .testTag("setting_party_bluetooth")
            .heightIn(min = 64.dp)
            .clickable(role = Role.Switch) {
                when {
                    party.bluetoothGuests -> scope.launch { container.settings.setPartyBluetoothGuests(false) }
                    !PartyBluetooth.granted(context, PartyBluetooth.connectPermissions) ->
                        askConnect.launch(PartyBluetooth.connectPermissions)
                    else -> {
                        scope.launch { container.settings.setPartyBluetoothGuests(true) }
                        if (!adapter.isEnabled) runCatching { enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                    }
                }
            },
    )
    if (party.bluetoothGuests) {
        ListItem(
            headlineContent = { Text(stringResource(R.string.settings_party_discoverable)) },
            supportingContent = { Text(stringResource(R.string.settings_party_discoverable_desc)) },
            modifier = Modifier
                .testTag("setting_party_discoverable")
                .heightIn(min = 64.dp)
                .clickable(role = Role.Button) {
                    if (PartyBluetooth.granted(context, PartyBluetooth.advertisePermissions)) {
                        requestDiscoverable()
                    } else {
                        askAdvertise.launch(PartyBluetooth.advertisePermissions)
                    }
                },
        )
    }
}

private const val DISCOVERABLE_SECONDS = 300
