package io.github.x1wer.szabadzene.ui.party

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.BluetoothSearching
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import io.github.x1wer.szabadzene.R
import io.github.x1wer.szabadzene.data.library.Track
import io.github.x1wer.szabadzene.data.settings.PartySettings
import io.github.x1wer.szabadzene.party.BluetoothPartySender
import io.github.x1wer.szabadzene.party.HostDevice
import io.github.x1wer.szabadzene.party.PartyBluetooth
import io.github.x1wer.szabadzene.party.SendResult
import io.github.x1wer.szabadzene.party.Status
import io.github.x1wer.szabadzene.ui.LocalAppContainer
import io.github.x1wer.szabadzene.ui.components.Icon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private sealed interface SendPhase {
    data object Pick : SendPhase
    data class Sending(val index: Int, val total: Int, val title: String, val fraction: Float) : SendPhase
    data class Done(val lines: List<String>) : SendPhase
}

/**
 * Vendégként: számok küldése egy házigazda Zengőjének Bluetooth-on (parti mód, 3. szint). A házigazdát a
 * párosított eszközök közül vagy kereséssel (Android 12-től) lehet kiválasztani; a legutóbbi elöl áll.
 */
@Composable
fun GuestSendDialog(tracks: List<Track>, party: PartySettings, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val container = LocalAppContainer.current ?: return
    val scope = rememberCoroutineScope()
    val adapter = remember { PartyBluetooth.adapter(context) }
    var permissionTick by remember { mutableIntStateOf(0) }
    val hasConnect = remember(permissionTick) { PartyBluetooth.granted(context, PartyBluetooth.connectPermissions) }
    val enabled = remember(permissionTick) { adapter?.isEnabled == true }
    val askPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissionTick++ }
    val enableBluetooth = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { permissionTick++ }

    var name by remember { mutableStateOf(party.recentNames.firstOrNull().orEmpty()) }
    var phase by remember { mutableStateOf<SendPhase>(SendPhase.Pick) }
    var job by remember { mutableStateOf<Job?>(null) }
    val found = remember { mutableStateListOf<HostDevice>() }
    var scanning by remember { mutableStateOf(false) }
    val paired = remember(permissionTick) { PartyBluetooth.pairedDevices(context) }
    val devices = remember(paired, found.toList(), party.lastHostAddress) {
        (paired + found.filter { f -> paired.none { it.address == f.address } })
            .sortedByDescending { it.address == party.lastHostAddress }
    }

    // Keresés (Android 12-től): a talált eszközök a lista végére kerülnek.
    DisposableEffect(Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                when (intent.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                            ?: return
                        if (found.none { it.address == device.address }) {
                            found += HostDevice(device.address, PartyBluetooth.deviceName(context, device), paired = false)
                        }
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> scanning = false
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
            job?.cancel()
            stopDiscovery(context, adapter)
        }
    }

    fun startScan() {
        val perms = PartyBluetooth.scanPermissions ?: return
        if (!PartyBluetooth.granted(context, perms)) {
            askPermissions.launch(perms)
            return
        }
        scanning = startDiscovery(context, adapter)
    }

    val texts = SendTexts.current()
    fun send(host: HostDevice) {
        val guestName = PartySettings.cleanName(name).orEmpty()
        stopDiscovery(context, adapter)
        scanning = false
        job = scope.launch {
            container.settings.setPartyLastHost(host.address)
            if (guestName.isNotEmpty()) container.settings.rememberPartyName(guestName)
            val lines = ArrayList<String>()
            val sender = BluetoothPartySender(context)
            for ((index, track) in tracks.withIndex()) {
                phase = SendPhase.Sending(index, tracks.size, track.title, 0f)
                val line = try {
                    val result = sender.send(host.address, track, guestName) { sent, total ->
                        phase = SendPhase.Sending(index, tracks.size, track.title, if (total > 0) sent.toFloat() / total else 0f)
                    }
                    texts.result(track.title, result)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    texts.connectionFailed(track.title)
                }
                lines += line
            }
            phase = SendPhase.Done(lines)
        }
    }

    AlertDialog(
        onDismissRequest = { if (phase !is SendPhase.Sending) onDismiss() },
        icon = { Icon(Icons.Rounded.Bluetooth, contentDescription = null) },
        title = { Text(stringResource(R.string.bt_send_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (val p = phase) {
                    SendPhase.Pick -> when {
                        adapter == null -> Text(stringResource(R.string.bt_unavailable))
                        !hasConnect -> {
                            Text(stringResource(R.string.bt_permission_needed))
                            FilledTonalButton(onClick = { askPermissions.launch(PartyBluetooth.connectPermissions) }) {
                                Text(stringResource(R.string.bt_grant_permission))
                            }
                        }
                        !enabled -> {
                            Text(stringResource(R.string.bt_disabled))
                            FilledTonalButton(onClick = {
                                runCatching { enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                            }) { Text(stringResource(R.string.bt_turn_on)) }
                        }
                        else -> {
                            Text(
                                if (tracks.size == 1) tracks.first().title else pluralStringResource(R.plurals.track_count, tracks.size, tracks.size),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedTextField(
                                value = name,
                                onValueChange = { name = it.take(PartySettings.MAX_NAME_LENGTH) },
                                label = { Text(stringResource(R.string.bt_your_name)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("bt_guest_name"),
                            )
                            Text(stringResource(R.string.bt_pick_host), style = MaterialTheme.typography.titleSmall)
                            if (devices.isEmpty()) {
                                Text(stringResource(R.string.bt_no_devices), style = MaterialTheme.typography.bodySmall)
                            }
                            devices.forEach { device ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 56.dp)
                                        .clickable(role = Role.Button) { send(device) }
                                        .padding(vertical = 4.dp),
                                ) {
                                    Icon(Icons.Rounded.PhoneAndroid, contentDescription = null)
                                    Column(Modifier.weight(1f)) {
                                        Text(device.name)
                                        if (device.address == party.lastHostAddress) {
                                            Text(
                                                stringResource(R.string.bt_last_host),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        } else if (!device.paired) {
                                            Text(stringResource(R.string.bt_nearby), style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                            }
                            if (PartyBluetooth.scanPermissions != null) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    FilledTonalButton(onClick = ::startScan, enabled = !scanning) {
                                        Icon(Icons.Rounded.BluetoothSearching, contentDescription = null)
                                        Text(stringResource(R.string.bt_search), Modifier.padding(start = 8.dp))
                                    }
                                    if (scanning) CircularProgressIndicator(Modifier.size(24.dp))
                                }
                            }
                            Text(
                                stringResource(R.string.bt_host_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    is SendPhase.Sending -> {
                        Text(stringResource(R.string.bt_sending, p.index + 1, p.total, p.title))
                        LinearProgressIndicator(progress = { p.fraction }, modifier = Modifier.fillMaxWidth())
                        Text(
                            stringResource(R.string.bt_sending_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    is SendPhase.Done -> p.lines.forEach { Text(it, Modifier.testTag("bt_result")) }
                }
            }
        },
        confirmButton = {
            when (phase) {
                is SendPhase.Sending -> TextButton(onClick = {
                    job?.cancel()
                    phase = SendPhase.Pick
                }) { Text(stringResource(R.string.dialog_cancel)) }
                else -> TextButton(onClick = onDismiss) { Text(stringResource(R.string.dialog_close)) }
            }
        },
    )
}

/** A küldés eredményeinek szövegei (a korutinon belül is használhatók). */
private class SendTexts(
    private val resources: android.content.res.Resources,
    private val queued: String,
    private val partyOff: String,
    private val tooLarge: String,
    private val busy: String,
    private val version: String,
    private val failed: String,
    private val noConnection: String,
) {
    fun result(title: String, result: SendResult): String = when (result) {
        is SendResult.Queued ->
            if (result.ahead > 0) {
                resources.getQuantityString(R.plurals.bt_result_queued_ahead, result.ahead, title, result.hostName, result.ahead)
            } else {
                queued.format(title, result.hostName)
            }
        is SendResult.Refused -> when (result.status) {
            Status.PARTY_OFF -> partyOff.format(title, result.hostName)
            Status.TOO_LARGE -> tooLarge.format(title)
            Status.BUSY -> busy.format(title, result.hostName)
            Status.VERSION -> version.format(title)
            else -> failed.format(title)
        }
    }

    fun connectionFailed(title: String) = noConnection.format(title)

    companion object {
        @Composable
        fun current() = SendTexts(
            resources = LocalResources.current,
            queued = stringResource(R.string.bt_result_queued),
            partyOff = stringResource(R.string.bt_result_party_off),
            tooLarge = stringResource(R.string.bt_result_too_large),
            busy = stringResource(R.string.bt_result_busy),
            version = stringResource(R.string.bt_result_version),
            failed = stringResource(R.string.bt_result_failed),
            noConnection = stringResource(R.string.bt_result_no_connection),
        )
    }
}

// A keresés engedélyét a hívó ellenőrzi (PartyBluetooth.scanPermissions).
@android.annotation.SuppressLint("MissingPermission")
private fun startDiscovery(context: Context, adapter: BluetoothAdapter?): Boolean {
    val perms = PartyBluetooth.scanPermissions ?: return false
    if (adapter == null || !PartyBluetooth.granted(context, perms)) return false
    return runCatching { adapter.cancelDiscovery(); adapter.startDiscovery() }.getOrDefault(false)
}

@android.annotation.SuppressLint("MissingPermission")
private fun stopDiscovery(context: Context, adapter: BluetoothAdapter?) {
    val perms = PartyBluetooth.scanPermissions ?: return
    if (adapter == null || !PartyBluetooth.granted(context, perms)) return
    runCatching { adapter.cancelDiscovery() }
}
