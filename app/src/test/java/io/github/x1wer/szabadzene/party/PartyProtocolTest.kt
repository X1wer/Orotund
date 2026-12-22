package io.github.x1wer.szabadzene.party

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.random.Random

class PartyProtocolTest {

    /** A házigazda egy külön szálon fut; a két irány egy-egy csövön megy (mint egy Bluetooth-kapcsolat). */
    private class Link {
        val toHost = PipedOutputStream()
        val hostIn = PipedInputStream(toHost, 64 * 1024)
        val toGuest = PipedOutputStream()
        val guestIn = PipedInputStream(toGuest, 64 * 1024)
    }

    private class HostRun(
        val status: AtomicReference<Int?> = AtomicReference(null),
        val error: AtomicReference<Throwable?> = AtomicReference(null),
        val received: ByteArrayOutputStream = ByteArrayOutputStream(),
        val offer: AtomicReference<GuestOffer?> = AtomicReference(null),
        var failed: Boolean = false,
    )

    private fun startHost(
        link: Link,
        decide: (GuestOffer) -> Int = { Status.ACCEPTED },
        corruptInput: Boolean = false,
    ): Pair<Thread, HostRun> {
        val run = HostRun()
        val t = thread {
            try {
                val input: InputStream = if (corruptInput) CorruptingStream(link.hostIn) else link.hostIn
                run.status.set(
                    PartyProtocol.receive(
                        input = input,
                        output = link.toGuest,
                        hostName = "Házigazda",
                        decide = decide,
                        sink = { run.received },
                        onReceived = { offer -> run.offer.set(offer); 2 },
                        onFailed = { run.failed = true },
                    ),
                )
            } catch (e: Throwable) {
                run.error.set(e)
            } finally {
                link.toGuest.close()
            }
        }
        return t to run
    }

    /** Egy bájtot elront az átvitt adatokban (a fejléc után), hogy az ellenőrzőösszeg ne egyezzen. */
    private class CorruptingStream(source: InputStream) : FilterInputStream(source) {
        private var count = 0L

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            for (i in 0 until n) {
                count++
                if (count == 200L) b[off + i] = (b[off + i].toInt() xor 0xFF).toByte()
            }
            return n
        }
    }

    private fun offer(size: Long, mime: String = "audio/mpeg") =
        GuestOffer("Kati", "Csendes éj", "Kórus", mime, size, 180_000)

    @Test
    fun fileArrivesIntactAndIsQueued() {
        val data = Random(7).nextBytes(150_000)
        val link = Link()
        val (host, run) = startHost(link)
        var lastProgress = 0L
        val result = PartyProtocol.send(link.guestIn, link.toHost, offer(data.size.toLong()), ByteArrayInputStream(data)) {
            lastProgress = it
        }
        host.join(5_000)
        assertNull(run.error.get())
        assertEquals(SendResult.Queued("Házigazda", 2), result)
        assertEquals(Status.QUEUED, run.status.get())
        assertArrayEquals(data, run.received.toByteArray())
        assertEquals(data.size.toLong(), lastProgress)
        assertEquals(offer(data.size.toLong()), run.offer.get())
    }

    @Test
    fun hostCanRefuseAndNoDataIsSent() {
        val link = Link()
        val (host, run) = startHost(link, decide = { Status.PARTY_OFF })
        val source = object : InputStream() {
            override fun read(): Int = throw AssertionError("elutasításnál nem olvashat a fájlból")
        }
        val result = PartyProtocol.send(link.guestIn, link.toHost, offer(1_000), source)
        host.join(5_000)
        assertEquals(SendResult.Refused("Házigazda", Status.PARTY_OFF), result)
        assertEquals(0, run.received.size())
    }

    @Test
    fun tooLargeOrNonAudioIsRefused() {
        val big = Link()
        val (h1, _) = startHost(big)
        val r1 = PartyProtocol.send(big.guestIn, big.toHost, offer(PartyProtocol.MAX_FILE_BYTES + 1), ByteArrayInputStream(ByteArray(0)))
        h1.join(5_000)
        assertEquals(Status.TOO_LARGE, (r1 as SendResult.Refused).status)

        val exe = Link()
        val (h2, _) = startHost(exe)
        val r2 = PartyProtocol.send(exe.guestIn, exe.toHost, offer(10, mime = "application/x-msdownload"), ByteArrayInputStream(ByteArray(10)))
        h2.join(5_000)
        assertEquals(Status.BAD_REQUEST, (r2 as SendResult.Refused).status)
    }

    @Test
    fun corruptedTransferIsRejectedAndCleanedUp() {
        val data = Random(3).nextBytes(5_000)
        val link = Link()
        val (host, run) = startHost(link, corruptInput = true)
        val result = PartyProtocol.send(link.guestIn, link.toHost, offer(data.size.toLong()), ByteArrayInputStream(data))
        host.join(5_000)
        assertEquals(Status.CHECKSUM, (result as SendResult.Refused).status)
        assertTrue(run.failed)
        assertNull(run.offer.get())
    }

    @Test
    fun wrongMagicGetsBadRequest() {
        val link = Link()
        val (host, run) = startHost(link)
        java.io.DataOutputStream(link.toHost).apply {
            writeUTF("HELLO")
            flush()
        }
        host.join(5_000)
        assertEquals(Status.BAD_REQUEST, run.status.get())
    }

    @Test
    fun textsAreCleanedAndExtensionsWhitelisted() {
        assertEquals("ab", PartyProtocol.clean(" a\u0000b\n "))
        assertEquals(5, PartyProtocol.clean("x".repeat(50), 5).length)
        assertEquals("mp3", PartyProtocol.extensionFor("audio/mpeg"))
        assertEquals("flac", PartyProtocol.extensionFor("AUDIO/FLAC"))
        assertNull(PartyProtocol.extensionFor("text/html"))
    }
}
