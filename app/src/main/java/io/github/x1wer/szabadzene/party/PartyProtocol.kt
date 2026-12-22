package io.github.x1wer.szabadzene.party

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/*
 * Parti mód, 3. szint: egy vendég a saját telefonjáról átküld egy számot a házigazda Zengőjének, amely a
 * lejátszás idejére elmenti és betett számként (a vendég nevével) a közös sorba teszi.
 *
 * A protokoll szándékosan egyszerű, és bármilyen bájtfolyamon működik (Bluetooth RFCOMM-on, tesztben memóriában):
 *
 *   vendég → házigazda:  MAGIC (UTF), verzió (int), vendég neve (UTF),
 *                        cím (UTF), előadó (UTF, üres = nincs), MIME (UTF), méret (long), hossz ms (long)
 *   házigazda → vendég:  döntés (int, [Status]), a házigazda neve (UTF)
 *   ha ACCEPTED:
 *   vendég → házigazda:  a fájl [méret] bájtja, majd 32 bájt SHA-256
 *   házigazda → vendég:  eredmény (int, [Status]), előtte sorban álló betett számok (int, -1 = ismeretlen)
 *
 * Kapcsolatonként egy szám. Nincs Android-függőség, ezért JVM-en tesztelhető.
 */

/** Amit a vendég fel akar ajánlani. */
data class GuestOffer(
    val guestName: String,
    val title: String,
    val artist: String?,
    val mimeType: String,
    val sizeBytes: Long,
    val durationMs: Long,
)

/** A házigazda válaszkódjai. */
object Status {
    const val ACCEPTED = 0
    const val PARTY_OFF = 1
    const val TOO_LARGE = 2
    const val BAD_REQUEST = 3
    const val BUSY = 4
    const val VERSION = 5
    const val CHECKSUM = 6
    const val FAILED = 7
    const val QUEUED = 8
}

/** A küldés végeredménye a vendégnél. */
sealed interface SendResult {
    /** Betéve; [ahead] betett szám van előtte (−1 = ismeretlen). */
    data class Queued(val hostName: String, val ahead: Int) : SendResult

    /** A házigazda elutasította vagy hibát jelzett ([status] a [Status] egyik értéke). */
    data class Refused(val hostName: String, val status: Int) : SendResult
}

object PartyProtocol {
    const val MAGIC = "ZENGO-PARTY"
    const val VERSION = 1

    /** Egy szám legfeljebb ekkora lehet (egy hosszú FLAC is belefér). */
    const val MAX_FILE_BYTES = 80L * 1024 * 1024
    const val MAX_TEXT = 200
    private const val BUFFER = 32 * 1024
    private const val DIGEST_BYTES = 32

    /** A befogadott hangformátumok és a mentett fájl kiterjesztése (más MIME-t a házigazda elutasít). */
    private val EXTENSIONS = mapOf(
        "audio/mpeg" to "mp3",
        "audio/mp3" to "mp3",
        "audio/mp4" to "m4a",
        "audio/x-m4a" to "m4a",
        "audio/m4a" to "m4a",
        "audio/aac" to "aac",
        "audio/ogg" to "ogg",
        "application/ogg" to "ogg",
        "audio/opus" to "opus",
        "audio/flac" to "flac",
        "audio/x-flac" to "flac",
        "audio/wav" to "wav",
        "audio/x-wav" to "wav",
    )

    fun extensionFor(mimeType: String): String? = EXTENSIONS[mimeType.lowercase().substringBefore(';').trim()]

    fun clean(text: String?, max: Int = MAX_TEXT): String =
        text.orEmpty().filter { !it.isISOControl() }.trim().take(max)

    // --- Vendég oldal ---

    /**
     * Elküld egy számot: ajánlat, a döntés megvárása, majd (elfogadásnál) az adatok és az ellenőrzőösszeg.
     * A [progress] az elküldött bájtok számát kapja. Kapcsolati hibánál [IOException]-t dob.
     */
    fun send(
        input: InputStream,
        output: OutputStream,
        offer: GuestOffer,
        source: InputStream,
        progress: (Long) -> Unit = {},
    ): SendResult {
        val out = DataOutputStream(output.buffered(BUFFER))
        val inp = DataInputStream(input)
        out.writeUTF(MAGIC)
        out.writeInt(VERSION)
        out.writeUTF(clean(offer.guestName, 30))
        out.writeUTF(clean(offer.title))
        out.writeUTF(clean(offer.artist))
        out.writeUTF(clean(offer.mimeType, 60))
        out.writeLong(offer.sizeBytes)
        out.writeLong(offer.durationMs)
        out.flush()

        val decision = inp.readInt()
        val hostName = clean(inp.readUTF(), 60)
        if (decision != Status.ACCEPTED) return SendResult.Refused(hostName, decision)

        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER)
        var sent = 0L
        while (sent < offer.sizeBytes) {
            val read = source.read(buffer, 0, minOf(buffer.size.toLong(), offer.sizeBytes - sent).toInt())
            if (read < 0) throw IOException("A fájl rövidebb a megadott méretnél")
            out.write(buffer, 0, read)
            digest.update(buffer, 0, read)
            sent += read
            progress(sent)
        }
        out.write(digest.digest())
        out.flush()

        val result = inp.readInt()
        val ahead = inp.readInt()
        return if (result == Status.QUEUED) SendResult.Queued(hostName, ahead) else SendResult.Refused(hostName, result)
    }

    // --- Házigazda oldal ---

    /**
     * Egy vendég kapcsolatának kiszolgálása. A [decide] az ajánlatról dönt ([Status.ACCEPTED] vagy elutasító
     * kód); elfogadásnál a [sink] adja a célfájl kimenetét, a sikeres átvétel után az [onReceived] teszi a
     * sorba (és adja vissza, hány betett szám van előtte). Sikertelen átvételnél az [onFailed] takarít.
     * Visszaadja a végső [Status]-t.
     */
    fun receive(
        input: InputStream,
        output: OutputStream,
        hostName: String,
        decide: (GuestOffer) -> Int,
        sink: (GuestOffer) -> OutputStream,
        onReceived: (GuestOffer) -> Int,
        onFailed: () -> Unit = {},
    ): Int {
        val inp = DataInputStream(input)
        val out = DataOutputStream(output.buffered())

        fun answer(code: Int, ahead: Int? = null): Int {
            out.writeInt(code)
            if (ahead == null) out.writeUTF(clean(hostName, 60)) else out.writeInt(ahead)
            out.flush()
            return code
        }

        if (inp.readUTF() != MAGIC) return answer(Status.BAD_REQUEST)
        if (inp.readInt() != VERSION) return answer(Status.VERSION)
        val offer = GuestOffer(
            guestName = clean(inp.readUTF(), 30),
            title = clean(inp.readUTF()),
            artist = clean(inp.readUTF()).ifEmpty { null },
            mimeType = clean(inp.readUTF(), 60),
            sizeBytes = inp.readLong(),
            durationMs = inp.readLong(),
        )
        val decision = when {
            offer.title.isEmpty() || offer.sizeBytes <= 0 || extensionFor(offer.mimeType) == null -> Status.BAD_REQUEST
            offer.sizeBytes > MAX_FILE_BYTES -> Status.TOO_LARGE
            else -> decide(offer)
        }
        answer(decision)
        if (decision != Status.ACCEPTED) return decision

        val digest = MessageDigest.getInstance("SHA-256")
        try {
            sink(offer).use { target ->
                val buffer = ByteArray(BUFFER)
                var left = offer.sizeBytes
                while (left > 0) {
                    val read = inp.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                    if (read < 0) throw IOException("A kapcsolat megszakadt átvitel közben")
                    target.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                    left -= read
                }
            }
            val expected = ByteArray(DIGEST_BYTES).also { inp.readFully(it) }
            if (!MessageDigest.isEqual(expected, digest.digest())) {
                onFailed()
                out.writeInt(Status.CHECKSUM)
                out.writeInt(-1)
                out.flush()
                return Status.CHECKSUM
            }
        } catch (e: IOException) {
            onFailed()
            throw e
        }
        val ahead = try {
            onReceived(offer)
        } catch (e: Exception) {
            onFailed()
            out.writeInt(Status.FAILED)
            out.writeInt(-1)
            out.flush()
            return Status.FAILED
        }
        out.writeInt(Status.QUEUED)
        out.writeInt(ahead)
        out.flush()
        return Status.QUEUED
    }
}
