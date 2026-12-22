package io.github.x1wer.szabadzene

import android.Manifest
import android.content.ComponentName
import android.os.Build
import android.os.Bundle
import android.os.Looper
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.x1wer.szabadzene.data.library.Track
import io.github.x1wer.szabadzene.playback.PlaybackCommands
import io.github.x1wer.szabadzene.playback.PlaybackService
import io.github.x1wer.szabadzene.playback.queueMark
import io.github.x1wer.szabadzene.playback.toMediaItem
import io.github.x1wer.szabadzene.ui.components.TrackRowTags
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * A közös sor (Spotify-szerű várólista) a valódi lejátszószolgáltatáson át, és a parti mód névkérése a
 * felületen.
 */
@RunWith(AndroidJUnit4::class)
class SharedQueueTest {

    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val container get() = (context.applicationContext as SzabadZeneApp).container
    private var controller: MediaController? = null

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    @Before
    fun grantPermissions() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            listOf(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        perms.forEach { instrumentation.uiAutomation.grantRuntimePermission(context.packageName, it) }
    }

    @After
    fun cleanUp() {
        controller?.let { c -> onMain { c.clearMediaItems(); c.release() } }
        runBlocking {
            container.settings.setPartyEnabled(false)
            container.settings.clearPartyNames()
        }
    }

    private fun tracks(count: Int): List<Track> = runBlocking {
        container.library.start()
        container.library.refresh().join()
        val all = withTimeout(30_000) { container.library.allTracks.first { it.size >= count } }
        all.take(count)
    }

    private fun connect(): MediaController {
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        return onMain {
            MediaController.Builder(context, token).setApplicationLooper(Looper.getMainLooper()).buildAsync()
        }.get(15, TimeUnit.SECONDS).also { controller = it }
    }

    private fun queueAdd(c: MediaController, track: Track, addedBy: String?, fair: Boolean) {
        val args = Bundle().apply {
            putLongArray(PlaybackCommands.EXTRA_TRACK_IDS, longArrayOf(track.id))
            addedBy?.let { putString(PlaybackCommands.EXTRA_ADDED_BY, it) }
            putBoolean(PlaybackCommands.EXTRA_FAIR, fair)
        }
        val before = onMain { c.mediaItemCount }
        onMain { c.sendCustomCommand(PlaybackCommands.queueAdd, args) }.get(15, TimeUnit.SECONDS)
        waitFor { onMain { c.mediaItemCount } == before + 1 }
    }

    private fun waitFor(timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            assertTrue("időtúllépés", System.currentTimeMillis() < end)
            Thread.sleep(50)
        }
    }

    private fun ids(c: MediaController): List<Long> =
        onMain { (0 until c.mediaItemCount).map { c.getMediaItemAt(it).mediaId.toLong() } }

    @Test
    fun addedTracksPlayInTheOrderTheyWereAddedAndFairOrderInterleaves() {
        val t = tracks(6)
        val c = connect()
        onMain {
            c.shuffleModeEnabled = false
            c.setMediaItems(t.take(3).map { it.toMediaItem() })
            c.prepare()
        }
        waitFor { onMain { c.mediaItemCount } == 3 }

        // Anna két számot tesz be: a lista (t1, t2) elé, egymás után, a betevés sorrendjében.
        queueAdd(c, t[3], "Anna", fair = false)
        queueAdd(c, t[4], "Anna", fair = false)
        assertEquals(listOf(t[0], t[3], t[4], t[1], t[2]).map { it.id }, ids(c))

        // Béla igazságos sorrenddel: Anna első száma után, a második elé.
        queueAdd(c, t[5], "Béla", fair = true)
        assertEquals(listOf(t[0], t[3], t[5], t[4], t[1], t[2]).map { it.id }, ids(c))

        // A jelölés (ki tette be) a vezérlőig, azaz a felületig is eljut; a lista számai jelöletlenek.
        assertEquals("Anna", onMain { c.getMediaItemAt(1).queueMark()?.addedBy })
        assertEquals("Béla", onMain { c.getMediaItemAt(2).queueMark()?.addedBy })
        assertNull(onMain { c.getMediaItemAt(4).queueMark() })
    }

    @Test
    fun partyModeTapAsksForNameAndQueuesTheTrack() {
        tracks(2)
        runBlocking {
            container.settings.setPartyEnabled(true)
            container.settings.setPartyAskName(true)
        }
        val c = connect()
        onMain { c.clearMediaItems() }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(15_000) { compose.onAllNodesWithTag(TrackRowTags.BODY).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithTag(TrackRowTags.BODY).onFirst().performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("party_name_field").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("party_name_field").performTextInput("Kati")
            compose.onNodeWithTag("party_name_confirm").performClick()

            // Üres sornál a szám a sorba kerül és el is indul; a név megjegyződik.
            waitFor { onMain { c.mediaItemCount } == 1 }
            assertEquals("Kati", onMain { c.getMediaItemAt(0).queueMark()?.addedBy })
            waitFor { onMain { c.playWhenReady } }
            val names = runBlocking { withTimeout(5_000) { container.settings.party.first { it.recentNames.isNotEmpty() } }.recentNames }
            assertEquals(listOf("Kati"), names)

            // Másodszor a mentett név egy koppintással választható.
            compose.onAllNodesWithTag(TrackRowTags.BODY).onFirst().performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("party_name_Kati")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("party_name_Kati").performClick()
            waitFor { onMain { c.mediaItemCount } == 2 }
            onMain { c.pause() }
        }
    }
}
