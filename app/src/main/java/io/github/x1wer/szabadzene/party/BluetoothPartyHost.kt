package io.github.x1wer.szabadzene.party

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * A vendégektől kapott számok ideiglenes tárolója (az app gyorsítótárában). A fájlok csak addig maradnak meg,
 * amíg a várólistán vannak; a szolgáltatás indulásakor minden régi fájl törlődik.
 */
class PartyGuestFiles(context: Context) {
    val dir: File = File(context.cacheDir, "party-guests")
    private val inProgress = HashSet<String>()

    @Synchronized
    fun newFile(extension: String): File {
        dir.mkdirs()
        val file = File(dir, "${UUID.randomUUID()}.$extension")
        inProgress += file.name
        return file
    }

    @Synchronized
    fun finished(file: File) {
        inProgress -= file.name
    }

    @Synchronized
    fun totalBytes(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    /** Minden olyan fájl törlése, amely nincs a [keep] nevek között és épp nem íródik. */
    @Synchronized
    fun cleanup(keep: Set<String>) {
        dir.listFiles()?.forEach { file ->
            if (file.name !in keep && file.name !in inProgress) file.delete()
        }
    }

    @Synchronized
    fun clearAll() {
        inProgress.clear()
        dir.listFiles()?.forEach { it.delete() }
    }

    companion object {
        /** A várólista-elem azonosítójának előtagja a vendégtől kapott számoknál. */
        const val MEDIA_ID_PREFIX = "guest:"

        /** Egyszerre ennyi vendégfájl lehet a gyorsítótárban. */
        const val MAX_TOTAL_BYTES = 1024L * 1024 * 1024

        fun fileNameOf(mediaId: String): String? = mediaId.removePrefix(MEDIA_ID_PREFIX).takeIf { mediaId.startsWith(MEDIA_ID_PREFIX) }
    }
}

/**
 * A házigazda Bluetooth-szervere (RFCOMM): parti módban, a „Vendégek Bluetooth-on” beállítással fogadja a
 * vendégek Zengőjéből küldött számokat ([PartyProtocol]). A kapott fájlt az [onReceived] teszi a közös sorba
 * (a fő szálon), és visszaadja, hány betett szám van előtte.
 *
 * Párosítás nélkül is elérhető („insecure” RFCOMM): a vendég a párosított eszközök közül vagy kereséssel
 * választja ki a házigazdát. Ha a Bluetooth ki van kapcsolva, néhány másodpercenként újra próbálkozik.
 */
class BluetoothPartyHost(
    private val context: Context,
    private val scope: CoroutineScope,
    private val files: PartyGuestFiles,
    private val accepting: () -> Boolean,
    private val onReceived: suspend (File, GuestOffer) -> Int,
) {
    private var job: Job? = null

    @Volatile
    private var server: BluetoothServerSocket? = null
    private val activeClients = AtomicInteger(0)

    val isRunning: Boolean get() = job?.isActive == true

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) { serve() }
    }

    fun stop() {
        job?.cancel()
        job = null
        closeServer()
    }

    private fun closeServer() {
        runCatching { server?.close() }
        server = null
    }

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    // Az engedélyt a ciklus minden körében ellenőrizzük (hasConnectPermission).
    @SuppressLint("MissingPermission")
    private suspend fun serve() {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        while (scope.isActive && job?.isActive != false) {
            if (!hasConnectPermission() || !adapter.isEnabled) {
                delay(RETRY_MS)
                continue
            }
            val socket = try {
                adapter.listenUsingInsecureRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID)
            } catch (e: IOException) {
                Log.w(TAG, "A Bluetooth-szerver nem indult", e)
                delay(RETRY_MS)
                continue
            } catch (e: SecurityException) {
                delay(RETRY_MS)
                continue
            }
            server = socket
            val hostName = runCatching { adapter.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: Build.MODEL
            try {
                while (true) {
                    val client = socket.accept()
                    scope.launch(Dispatchers.IO) { handle(client, hostName) }
                }
            } catch (e: IOException) {
                // Leállítás vagy a Bluetooth kikapcsolása: a külső ciklus dönt az újraindításról.
            } finally {
                closeServer()
            }
            delay(RETRY_MS)
        }
    }

    private fun handle(client: android.bluetooth.BluetoothSocket, hostName: String) {
        try {
            client.use { socket -> serveConnection(socket.inputStream, socket.outputStream, hostName) }
        } catch (e: IOException) {
            Log.i(TAG, "Vendégkapcsolat megszakadt: ${e.message}")
        }
    }

    /**
     * Egy vendégkapcsolat kiszolgálása tetszőleges bájtfolyamon (Bluetooth-on, tesztben memóriában). Nem a fő
     * szálon kell hívni. Visszaadja a végső [Status]-t; kapcsolati hibánál [IOException]-t dob (a félig
     * átvett fájl ilyenkor törlődik).
     */
    fun serveConnection(input: java.io.InputStream, output: java.io.OutputStream, hostName: String): Int {
        val busy = activeClients.incrementAndGet() > MAX_CLIENTS
        var target: File? = null
        fun discard() {
            target?.let { file ->
                files.finished(file)
                file.delete()
            }
        }
        try {
            return PartyProtocol.receive(
                input = input,
                output = output,
                hostName = hostName,
                decide = { offer ->
                    when {
                        !accepting() -> Status.PARTY_OFF
                        busy -> Status.BUSY
                        files.totalBytes() + offer.sizeBytes > PartyGuestFiles.MAX_TOTAL_BYTES -> Status.BUSY
                        else -> Status.ACCEPTED
                    }
                },
                sink = { offer ->
                    val ext = PartyProtocol.extensionFor(offer.mimeType) ?: "bin"
                    files.newFile(ext).also { file -> target = file }.outputStream()
                },
                onReceived = { offer ->
                    val file = target ?: error("nincs célfájl")
                    // Csak a sorba tétel után számít befejezettnek, addig a takarítás nem törölheti.
                    val ahead = runBlocking { withContext(Dispatchers.Main) { onReceived(file, offer) } }
                    files.finished(file)
                    ahead
                },
                onFailed = ::discard,
            )
        } catch (e: IOException) {
            discard()
            throw e
        } finally {
            activeClients.decrementAndGet()
        }
    }

    companion object {
        private const val TAG = "PartyHost"
        private const val RETRY_MS = 3_000L
        private const val MAX_CLIENTS = 3
        const val SERVICE_NAME = "Zengo party"

        /** A Zengő parti szolgáltatásának Bluetooth-azonosítója (SDP). */
        val SERVICE_UUID: UUID = UUID.fromString("6f1c2a3e-8b4d-4e57-9a10-5a2e6d0c7b31")
    }
}
