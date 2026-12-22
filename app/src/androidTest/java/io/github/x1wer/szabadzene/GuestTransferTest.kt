package io.github.x1wer.szabadzene

import android.Manifest
import android.content.ComponentName
import android.os.Build
import android.os.Looper
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.x1wer.szabadzene.party.GuestOffer
import io.github.x1wer.szabadzene.party.PartyGuestFiles
import io.github.x1wer.szabadzene.party.PartyProtocol
import io.github.x1wer.szabadzene.party.SendResult
import io.github.x1wer.szabadzene.party.Status
import io.github.x1wer.szabadzene.playback.PlaybackService
import io.github.x1wer.szabadzene.playback.queueMark
import io.github.x1wer.szabadzene.playback.toMediaItem
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Parti mód, vendégek: egy szám átvétele a valódi lejátszószolgáltatáson át (a Bluetooth helyett memóriában
 * összekötött bájtfolyamokon, ugyanazzal a protokollal), a sorba tétel a vendég nevével, a lejátszás és a
 * takarítás.
 */
@RunWith(AndroidJUnit4::class)
class GuestTransferTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val container get() = (context.applicationContext as SzabadZeneApp).container
    private var controller: MediaController? = null
    private val guestDir get() = File(context.cacheDir, "party-guests")

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun waitFor(timeoutMs: Long = 15_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            assertTrue("időtúllépés", System.currentTimeMillis() < end)
            Thread.sleep(50)
        }
    }

    @Before
    fun setUp() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            listOf(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        perms.forEach { instrumentation.uiAutomation.grantRuntimePermission(context.packageName, it) }
    }

    @After
    fun cleanUp() {
        controller?.let { c -> onMain { c.clearMediaItems(); c.release() } }
        runBlocking {
            container.settings.setPartyBluetoothGuests(false)
            container.settings.setPartyEnabled(false)
        }
    }

    private fun connect(): MediaController {
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        return onMain {
            MediaController.Builder(context, token).setApplicationLooper(Looper.getMainLooper()).buildAsync()
        }.get(15, TimeUnit.SECONDS).also { controller = it }
    }

    /** A vendég oldala a teszt szálán, a házigazdáé (a szolgáltatásban) egy másik szálon. */
    private fun sendAsGuest(bytes: ByteArray, name: String): Pair<SendResult, Int?> {
        val toHost = PipedOutputStream()
        val hostIn = PipedInputStream(toHost, 64 * 1024)
        val toGuest = PipedOutputStream()
        val guestIn = PipedInputStream(toGuest, 64 * 1024)
        val hostStatus = AtomicReference<Int?>(null)
        val host = thread {
            try {
                hostStatus.set(PlaybackService.serveGuestForTest(hostIn, toGuest))
            } finally {
                toGuest.close()
            }
        }
        val offer = GuestOffer(name, "Vendégdal", "Vendég Zenekar", "audio/mpeg", bytes.size.toLong(), 0)
        val result = PartyProtocol.send(guestIn, toHost, offer, bytes.inputStream())
        host.join(15_000)
        return result to hostStatus.get()
    }

    @Test
    fun guestSongIsQueuedWithNamePlaysAndIsCleanedUp() {
        val mp3 = instrumentation.context.assets.open("audio/fx_tagged.mp3").use { it.readBytes() }
        val tracks = runBlocking {
            container.library.start()
            container.library.refresh().join()
            withTimeout(30_000) { container.library.allTracks.first { it.size >= 2 } }.take(2)
        }
        val c = connect()
        onMain {
            c.shuffleModeEnabled = false
            c.setMediaItems(tracks.map { it.toMediaItem() })
            c.prepare()
        }
        waitFor { onMain { c.mediaItemCount } == 2 }

        // Kikapcsolt fogadásnál a házigazda elutasít, és nem marad fájl.
        runBlocking { container.settings.setPartyEnabled(false) }
        Thread.sleep(300)
        val (refused, refusedStatus) = sendAsGuest(mp3, "Vera")
        assertEquals(Status.PARTY_OFF, (refused as SendResult.Refused).status)
        assertEquals(Status.PARTY_OFF, refusedStatus)

        runBlocking {
            container.settings.setPartyEnabled(true)
            container.settings.setPartyBluetoothGuests(true)
            withTimeout(5_000) { container.settings.party.first { it.enabled && it.bluetoothGuests } }
        }
        Thread.sleep(300)
        val (result, status) = sendAsGuest(mp3, "Vera")
        assertEquals(Status.QUEUED, status)
        assertEquals(SendResult.Queued("Teszt", 0), result)

        // A vendégszám a mostani után áll, a vendég nevével; a fájl a gyorsítótárban van.
        waitFor { onMain { c.mediaItemCount } == 3 }
        val item = onMain { c.getMediaItemAt(1) }
        assertTrue(item.mediaId, item.mediaId.startsWith(PartyGuestFiles.MEDIA_ID_PREFIX))
        assertEquals("Vera", item.queueMark()?.addedBy)
        assertEquals("Vendégdal", item.mediaMetadata.title.toString())
        val file = File(guestDir, PartyGuestFiles.fileNameOf(item.mediaId)!!)
        assertTrue(file.exists())
        assertEquals(mp3.size.toLong(), file.length())

        // Le is játszható.
        onMain {
            c.seekTo(1, 0)
            c.play()
        }
        waitFor { onMain { c.isPlaying && c.currentMediaItemIndex == 1 } }
        onMain { c.pause() }

        // A várólistáról levéve a fájl törlődik.
        onMain { c.removeMediaItem(1) }
        waitFor { !file.exists() }
    }
}
