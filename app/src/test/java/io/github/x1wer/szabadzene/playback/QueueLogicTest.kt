package io.github.x1wer.szabadzene.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueueLogicTest {

    private fun saved(
        ids: List<Long>,
        current: Int,
        position: Long = 12_345,
        shuffle: Boolean = false,
        order: List<Int> = emptyList(),
    ) = SavedQueue(ids, current, position, repeatMode = 2, shuffleEnabled = shuffle, shuffleOrder = order)

    private fun available(vararg ids: Long) = ids.associateWith { "T$it" }

    @Test
    fun restoresEverythingWhenAllTracksExist() {
        val r = QueueLogic.restore(saved(listOf(1, 2, 3), current = 1), available(1, 2, 3))!!
        assertEquals(listOf("T1", "T2", "T3"), r.items)
        assertEquals(1, r.startIndex)
        assertEquals(12_345L, r.startPositionMs)
    }

    @Test
    fun missingTracksAreDroppedAndIndexFollows() {
        val r = QueueLogic.restore(saved(listOf(1, 2, 3, 4), current = 3), available(1, 3, 4))!!
        assertEquals(listOf("T1", "T3", "T4"), r.items)
        assertEquals(2, r.startIndex)
        assertEquals(12_345L, r.startPositionMs)
    }

    @Test
    fun missingCurrentTrackContinuesWithNextFromStart() {
        val r = QueueLogic.restore(saved(listOf(1, 2, 3), current = 1), available(1, 3))!!
        assertEquals(listOf("T1", "T3"), r.items)
        assertEquals(1, r.startIndex) // a 3-as szám
        assertEquals(0L, r.startPositionMs)
    }

    @Test
    fun missingLastTrackWrapsToFirstAvailable() {
        val r = QueueLogic.restore(saved(listOf(1, 2, 3), current = 2), available(1, 2))!!
        assertEquals(0, r.startIndex)
        assertEquals(0L, r.startPositionMs)
    }

    @Test
    fun missingCurrentTrackUsesShuffleOrderWhenShuffling() {
        // Kevert sorrend: 2 → 0 → 3 → 1; az aktuális (0) eltűnt, a kevert sorrendben a 3-as jön.
        val r = QueueLogic.restore(
            saved(listOf(10, 11, 12, 13), current = 0, shuffle = true, order = listOf(2, 0, 3, 1)),
            available(11, 12, 13),
        )!!
        assertEquals(listOf("T11", "T12", "T13"), r.items)
        assertEquals(2, r.startIndex) // T13 az új listában
        assertEquals(listOf(1, 2, 0), r.shuffleOrder) // 2→1, 3→2, 1→0
    }

    @Test
    fun shuffleOrderIsKeptAndRemapped() {
        val r = QueueLogic.restore(
            saved(listOf(1, 2, 3, 4), current = 0, shuffle = true, order = listOf(3, 1, 0, 2)),
            available(1, 2, 3, 4),
        )!!
        assertEquals(listOf(3, 1, 0, 2), r.shuffleOrder)
    }

    @Test
    fun invalidShuffleOrderIsIgnored() {
        val r = QueueLogic.restore(
            saved(listOf(1, 2, 3), current = 0, shuffle = true, order = listOf(0, 0, 1)),
            available(1, 2, 3),
        )!!
        assertNull(r.shuffleOrder)
    }

    @Test
    fun nothingAvailableMeansNothingToRestore() {
        assertNull(QueueLogic.restore(saved(listOf(1, 2), current = 0), available(7)))
    }

    @Test
    fun playNextGoesRightAfterCurrentInShuffleOrder() {
        // Eredeti kevert sorrend: 3, 0, 2, 1 (aktuális: 0); beszúrt elemek: 4, 5.
        val order = listOf(3, 0, 4, 2, 5, 1)
        assertEquals(listOf(3, 0, 4, 5, 2, 1), QueueLogic.playNextOrder(order, currentIndex = 0, inserted = listOf(4, 5)))
    }

    @Test
    fun appendGoesToEndOfShuffleOrder() {
        assertEquals(listOf(2, 0, 1, 3), QueueLogic.appendOrder(listOf(2, 3, 0, 1), inserted = listOf(3)))
    }

    @Test
    fun orderEncodingRoundTrips() {
        assertEquals("3,0,2", QueueLogic.encodeOrder(listOf(3, 0, 2)))
        assertEquals(listOf(3, 0, 2), QueueLogic.decodeOrder("3,0,2"))
        assertEquals(emptyList<Int>(), QueueLogic.decodeOrder(""))
        assertEquals(listOf(1, 2), QueueLogic.decodeOrder("1,x,2"))
    }

    // --- Betett számok (közös sor) ---

    private fun m(name: String?) = QueueMark(name)

    @Test
    fun queuedTracksPlayInTheOrderTheyWereAdded() {
        // 0 szól, 1–3 a lista többi része; az első betett szám a mostani mögé kerül.
        val marks = MutableList<QueueMark?>(4) { null }
        val order = (0..3).toList()
        assertEquals(1, QueueLogic.userQueuePosition(order, 0, marks, null, fair = false))
        // Ha már van két betett szám (1, 2), a harmadik ezek mögé kerül, nem a mostani mögé.
        marks[1] = m(null); marks[2] = m(null)
        assertEquals(3, QueueLogic.userQueuePosition(order, 0, marks, null, fair = false))
    }

    @Test
    fun queuedSegmentFollowsShuffledOrder() {
        // Kevert sorrend: 2 szól, utána 4 (betett), 0, 1, 3.
        val order = listOf(2, 4, 0, 1, 3)
        val marks = listOf(null, null, null, null, m("Anna"))
        assertEquals(2, QueueLogic.userQueuePosition(order, 2, marks, "Béla", fair = false))
        assertEquals(1, QueueLogic.upcomingQueuedCount(order, 2, marks))
    }

    @Test
    fun fairOrderInterleavesPeople() {
        // 0 szól; Anna három számot tett be (1, 2, 3), a lista folytatása 4.
        val order = (0..4).toList()
        val marks = listOf(null, m("Anna"), m("Anna"), m("Anna"), null)
        // Béla első száma Anna első száma után jön (pozíció 2), nem a három mögé.
        assertEquals(2, QueueLogic.userQueuePosition(order, 0, marks, "Béla", fair = true))
        // Igazságos sorrend nélkül a betett számok végére.
        assertEquals(4, QueueLogic.userQueuePosition(order, 0, marks, "Béla", fair = false))
        // Anna negyedik száma a sor végére kerül.
        assertEquals(4, QueueLogic.userQueuePosition(order, 0, marks, "anna ", fair = true))
    }

    @Test
    fun fairOrderSecondRound() {
        // Sor: A0 B0 A1 A2 (indexek 1–4), 0 szól. Béla második száma A1 után, A2 elé.
        val order = (0..5).toList()
        val marks = listOf(null, m("Anna"), m("Béla"), m("Anna"), m("Anna"), null)
        assertEquals(4, QueueLogic.userQueuePosition(order, 0, marks, "Béla", fair = true))
        // Cili első száma az első kör végére (B0 után).
        assertEquals(3, QueueLogic.userQueuePosition(order, 0, marks, "Cili", fair = true))
    }

    @Test
    fun fairOrderCountsTheTrackNowPlaying() {
        // Anna száma szól (0), Anna következő száma (1) már a sorban: Béla első száma elé kerül.
        val order = (0..2).toList()
        val marks = listOf(m("Anna"), m("Anna"), null)
        assertEquals(1, QueueLogic.userQueuePosition(order, 0, marks, "Béla", fair = true))
    }

    @Test
    fun guestTracksAreLeftOutOfTheSavedQueue() {
        // 0: lista, 1: vendégszám (ideiglenes), 2: betett, 3: lista; a vendégszám szól.
        val saved = QueueLogic.withoutTransient(
            ids = listOf(10, null, 12, 13),
            marks = listOf(null, m("Vendég"), m("Kati"), null),
            currentIndex = 1, positionMs = 5_000, repeatMode = 0,
            shuffleEnabled = false, order = listOf(0, 1, 2, 3),
        )
        assertEquals(listOf(10L, 12L, 13L), saved.trackIds)
        assertEquals(listOf(null, m("Kati"), null), saved.marks)
        // A következő menthető szám (12) lesz az aktuális, az elejéről.
        assertEquals(1, saved.currentIndex)
        assertEquals(0L, saved.positionMs)
        assertEquals(listOf(0, 1, 2), saved.shuffleOrder)
    }

    @Test
    fun savedQueueKeepsPositionWhenCurrentIsSaveable() {
        val saved = QueueLogic.withoutTransient(
            ids = listOf(null, 20, 21), marks = listOf(m("V"), null, null),
            currentIndex = 2, positionMs = 7_000, repeatMode = 2,
            shuffleEnabled = true, order = listOf(2, 0, 1),
        )
        assertEquals(1, saved.currentIndex)
        assertEquals(7_000L, saved.positionMs)
        assertEquals(listOf(1, 0), saved.shuffleOrder)
    }

    @Test
    fun restoreKeepsMarksOfAvailableTracks() {
        val s = SavedQueue(
            trackIds = listOf(1, 2, 3), currentIndex = 0, positionMs = 0, repeatMode = 0,
            shuffleEnabled = false, shuffleOrder = emptyList(), marks = listOf(null, m("Kati"), m(null)),
        )
        val r = QueueLogic.restore(s, available(1, 3))!!
        assertEquals(listOf(null, m(null)), r.marks)
        // Régi mentés (jelölések nélkül): minden elem jelöletlen.
        val old = QueueLogic.restore(saved(listOf(1, 2), current = 0), available(1, 2))!!
        assertEquals(listOf<QueueMark?>(null, null), old.marks)
    }
}
