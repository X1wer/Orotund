package io.github.x1wer.szabadzene.party

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.github.x1wer.szabadzene.data.library.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.IOException

/** Egy választható házigazda (párosított vagy kereséssel talált Bluetooth-eszköz). */
data class HostDevice(val address: String, val name: String, val paired: Boolean)

/** Bluetooth-segédek a parti módhoz: engedélyek, eszközlista. */
object PartyBluetooth {
    fun adapter(context: Context): BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter

    /** A kapcsolódáshoz (és a párosított eszközök listájához) kellő engedélyek; Android 12 alatt nincs ilyen. */
    val connectPermissions: Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) arrayOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()

    /**
     * A kereséshez kellő engedélyek (Android 12-től helyadat nélkül). Android 12 alatt a kereséshez
     * helymeghatározási engedély kellene, ezért ott nem keresünk: a házigazdát a rendszerben kell párosítani.
     */
    val scanPermissions: Array<String>? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            null
        }

    /** A láthatóvá tételhez (házigazda) kellő engedélyek. */
    val advertisePermissions: Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            emptyArray()
        }

    fun granted(context: Context, permissions: Array<String>): Boolean =
        permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    // Csak a kapcsolódási engedély megléte után hívjuk (granted(connectPermissions)).
    @SuppressLint("MissingPermission")
    fun pairedDevices(context: Context): List<HostDevice> {
        if (!granted(context, connectPermissions)) return emptyList()
        val adapter = adapter(context) ?: return emptyList()
        return runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
            .map { HostDevice(it.address, deviceName(context, it), paired = true) }
            .sortedBy { it.name.lowercase() }
    }

    @SuppressLint("MissingPermission")
    fun deviceName(context: Context, device: BluetoothDevice): String =
        (if (granted(context, connectPermissions)) runCatching { device.name }.getOrNull() else null)
            ?.takeIf { it.isNotBlank() } ?: device.address
}

/**
 * A vendég oldala: egy szám elküldése a házigazda Zengőjének Bluetooth-on ([PartyProtocol]). Kapcsolódási
 * hibánál [IOException]-t dob; a futó küldés a hívó korutin megszakításával leállítható (a kapcsolat bezárul).
 */
class BluetoothPartySender(private val context: Context) {

    // A hívó (GuestSendDialog) a küldés előtt kéri és ellenőrzi a kapcsolódási engedélyt.
    @SuppressLint("MissingPermission")
    suspend fun send(hostAddress: String, track: Track, guestName: String, progress: (Long, Long) -> Unit): SendResult =
        withContext(Dispatchers.IO) {
            if (!PartyBluetooth.granted(context, PartyBluetooth.connectPermissions)) throw IOException("Nincs Bluetooth-engedély")
            val adapter = PartyBluetooth.adapter(context) ?: throw IOException("Nincs Bluetooth")
            // A futó keresés lassítja a kapcsolódást.
            if (PartyBluetooth.scanPermissions == null || PartyBluetooth.granted(context, PartyBluetooth.scanPermissions)) {
                runCatching { adapter.cancelDiscovery() }
            }
            val size = runCatching {
                context.contentResolver.openAssetFileDescriptor(track.contentUri, "r")?.use { it.length }
            }.getOrNull()?.takeIf { it > 0 } ?: track.sizeBytes
            val socket: BluetoothSocket = adapter.getRemoteDevice(hostAddress)
                .createInsecureRfcommSocketToServiceRecord(BluetoothPartyHost.SERVICE_UUID)
            val closer = currentCoroutineContext().job.invokeOnCompletion { runCatching { socket.close() } }
            try {
                socket.connect()
                currentCoroutineContext().ensureActive()
                val source = context.contentResolver.openInputStream(track.contentUri) ?: throw IOException("A fájl nem olvasható")
                source.use {
                    PartyProtocol.send(
                        input = socket.inputStream,
                        output = socket.outputStream,
                        offer = GuestOffer(
                            guestName = guestName,
                            title = track.title,
                            artist = track.artist,
                            mimeType = track.mimeType ?: "audio/mpeg",
                            sizeBytes = size,
                            durationMs = track.durationMs,
                        ),
                        source = it,
                        progress = { sent -> progress(sent, size) },
                    )
                }
            } finally {
                closer.dispose()
                runCatching { socket.close() }
            }
        }
}
