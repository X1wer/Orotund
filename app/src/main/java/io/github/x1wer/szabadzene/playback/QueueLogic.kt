package io.github.x1wer.szabadzene.playback

/*
 * A várólista mentésének, visszaállításának és a kevert sorrend kezelésének tiszta logikája.
 * Nincs Android-függősége, ezért JVM-en tesztelhető.
 */

/**
 * Egy „betett” szám jelölése (Hozzáadás a várólistához / Lejátszás következőként, parti mód):
 * ki tette be ([addedBy], null = név nélkül). A jelöletlen elemek a lejátszott lista részei.
 */
data class QueueMark(val addedBy: String?)

/**
 * A mentett várólista. A [shuffleOrder] az alaplista indexeit tartalmazza lejátszási sorrendben, a [marks]
 * az alaplista elemeinek jelölését (üres = egyik sincs jelölve; régi mentésnél ez a helyzet).
 */
data class SavedQueue(
    val trackIds: List<Long>,
    val currentIndex: Int,
    val positionMs: Long,
    val repeatMode: Int,
    val shuffleEnabled: Boolean,
    val shuffleOrder: List<Int>,
    val marks: List<QueueMark?> = emptyList(),
)

/**
 * Új várólista a most szóló szám körül („a mostani szám végigszól” mód): a [before] azonosítók az
 * aktuális szám elé, az [after] azonosítók mögé kerülnek az alaplistában. Keverésnél a [shuffleOrder]
 * az új alaplista indexeit adja lejátszási sorrendben, az aktuális számmal kezdve.
 */
data class KeepCurrentPlan(
    val before: List<Long>,
    val after: List<Long>,
    val shuffleOrder: List<Int>?,
) {
    val currentIndex: Int get() = before.size
    val size: Int get() = before.size + 1 + after.size
}

/** A visszaállítandó várólista: csak a még elérhető számokkal. */
data class RestoredQueue<T>(
    val items: List<T>,
    val startIndex: Int,
    val startPositionMs: Long,
    /** Kevert sorrend az új (szűrt) indexekkel, vagy null, ha nem volt érvényes. */
    val shuffleOrder: List<Int>?,
    /** Az [items] jelölései (azonos hosszú lista). */
    val marks: List<QueueMark?> = List(items.size) { null },
)

object QueueLogic {

    /**
     * A mentett várólistából kihagyja a már nem elérhető számokat, és ehhez igazítja az aktuális
     * számot, a pozíciót és a kevert sorrendet. Ha az aktuális szám tűnt el, a következő elérhető
     * számmal folytat (az elejéről); ha egy sem maradt, null.
     */
    fun <T> restore(saved: SavedQueue, available: Map<Long, T>): RestoredQueue<T>? {
        val keptOld = saved.trackIds.indices.filter { saved.trackIds[it] in available }
        if (keptOld.isEmpty()) return null
        val newIndexOfOld = HashMap<Int, Int>(keptOld.size)
        keptOld.forEachIndexed { newIndex, oldIndex -> newIndexOfOld[oldIndex] = newIndex }
        val items = keptOld.map { available.getValue(saved.trackIds[it]) }

        // A kevert sorrendet akkor is megőrizzük, ha a keverés épp ki van kapcsolva:
        // visszakapcsoláskor így ugyanaz a sorrend folytatódik.
        val validOrder = saved.shuffleOrder.size == saved.trackIds.size &&
            saved.shuffleOrder.toSet() == saved.trackIds.indices.toSet()
        val newOrder = if (validOrder) saved.shuffleOrder.mapNotNull { newIndexOfOld[it] } else null

        val current = saved.currentIndex
        val (startIndex, position) = when {
            newIndexOfOld.containsKey(current) -> newIndexOfOld.getValue(current) to saved.positionMs.coerceAtLeast(0L)
            else -> {
                // A következő elérhető szám a lejátszási sorrendben (kevert vagy alap).
                val playOrderOld = if (saved.shuffleEnabled && validOrder) {
                    saved.shuffleOrder
                } else {
                    saved.trackIds.indices.toList()
                }
                val at = playOrderOld.indexOf(current)
                val next = if (at >= 0) {
                    playOrderOld.drop(at + 1).firstOrNull { newIndexOfOld.containsKey(it) }
                } else {
                    null
                }
                val first = playOrderOld.first { newIndexOfOld.containsKey(it) }
                newIndexOfOld.getValue(next ?: first) to 0L
            }
        }
        val marks = keptOld.map { saved.marks.getOrNull(it) }
        return RestoredQueue(items, startIndex, position, newOrder, marks)
    }

    /**
     * Mentéshez: a várólista a nem menthető (null azonosítójú, pl. vendégtől kapott, ideiglenes) elemek nélkül.
     * Az aktuális elem, ha ideiglenes volt, a lejátszási sorrendben következő menthető elemre kerül (az
     * elejéről), és a kevert sorrend az új indexekre számolódik át.
     */
    fun withoutTransient(
        ids: List<Long?>,
        marks: List<QueueMark?>,
        currentIndex: Int,
        positionMs: Long,
        repeatMode: Int,
        shuffleEnabled: Boolean,
        order: List<Int>,
    ): SavedQueue {
        val kept = ids.indices.filter { ids[it] != null }
        val newIndex = HashMap<Int, Int>(kept.size)
        kept.forEachIndexed { new, old -> newIndex[old] = new }
        val playOrder = if (shuffleEnabled && order.size == ids.size) order else ids.indices.toList()
        val (current, position) = when {
            newIndex.containsKey(currentIndex) -> newIndex.getValue(currentIndex) to positionMs
            kept.isEmpty() -> 0 to 0L
            else -> {
                val at = playOrder.indexOf(currentIndex)
                val next = playOrder.drop(at + 1).firstOrNull { newIndex.containsKey(it) }
                    ?: playOrder.first { newIndex.containsKey(it) }
                newIndex.getValue(next) to 0L
            }
        }
        return SavedQueue(
            trackIds = kept.map { ids[it]!! },
            currentIndex = current,
            positionMs = position,
            repeatMode = repeatMode,
            shuffleEnabled = shuffleEnabled,
            shuffleOrder = order.mapNotNull { newIndex[it] },
            marks = kept.map { marks.getOrNull(it) },
        )
    }

    /** Az első pozíció a lejátszási sorrendben ([order]) a most szóló elem után. */
    fun afterCurrent(order: List<Int>, currentIndex: Int): Int {
        val at = order.indexOf(currentIndex)
        return if (at >= 0) at + 1 else 0
    }

    /**
     * Hova kerüljön a lejátszási sorrendben ([order], alaplista-indexek) egy újonnan betett szám, a Spotify
     * várólistájához hasonlóan: a most szóló szám után sorban következő betett számok ([marks] szerint
     * jelöltek) mögé, a hozzáadás sorrendjében, a lista többi része elé.
     *
     * Igazságos sorrendnél ([fair]) körforgás szerint: mindenki „k-adik” száma a többiek k-adik száma után,
     * de a (k+1)-edikek elé kerül (a most szóló betett szám is beszámít a betevőjénél). Így ha valaki tíz
     * számot tesz be egyszerre, a később érkezők számai is hamar sorra kerülnek. A neveket kis- és
     * nagybetűtől függetlenül hasonlítja; a név nélküli betevések egy „személynek” számítanak.
     */
    fun userQueuePosition(
        order: List<Int>,
        currentIndex: Int,
        marks: List<QueueMark?>,
        addedBy: String?,
        fair: Boolean,
    ): Int {
        val start = afterCurrent(order, currentIndex)
        var end = start
        while (end < order.size && marks.getOrNull(order[end]) != null) end++
        if (!fair) return end

        val counts = HashMap<String?, Int>()
        fun key(name: String?) = name?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        marks.getOrNull(currentIndex)?.let { counts[key(it.addedBy)] = 1 }
        val rounds = IntArray(end - start)
        for (i in start until end) {
            val who = key(marks[order[i]]?.addedBy)
            val round = counts[who] ?: 0
            rounds[i - start] = round
            counts[who] = round + 1
        }
        val myRound = counts[key(addedBy)] ?: 0
        val firstLater = rounds.indexOfFirst { it > myRound }
        return if (firstLater >= 0) start + firstLater else end
    }

    /** A betett számok (a most szóló után, sorban következő jelölt elemek) száma a lejátszási sorrendben. */
    fun upcomingQueuedCount(order: List<Int>, currentIndex: Int, marks: List<QueueMark?>): Int {
        val start = afterCurrent(order, currentIndex)
        var end = start
        while (end < order.size && marks.getOrNull(order[end]) != null) end++
        return end - start
    }

    /**
     * Kevert sorrend „Lejátszás következőként” után: a frissen beszúrt indexek közvetlenül az aktuális
     * szám után kerülnek (a beszúrás sorrendjében), a többi elem sorrendje nem változik.
     */
    fun playNextOrder(order: List<Int>, currentIndex: Int, inserted: List<Int>): List<Int> {
        val insertedSet = inserted.toSet()
        val rest = order.filterNot { it in insertedSet }.toMutableList()
        val at = rest.indexOf(currentIndex)
        rest.addAll(if (at >= 0) at + 1 else 0, inserted)
        return rest
    }

    /** Kevert sorrend „Hozzáadás a várólistához” után: a hozzáfűzött elemek a sor végére kerülnek. */
    fun appendOrder(order: List<Int>, inserted: List<Int>): List<Int> {
        val insertedSet = inserted.toSet()
        return order.filterNot { it in insertedSet } + inserted
    }

    /**
     * A „mostani szám végigszól” mód: az [ids] lista (a zenetár sorrendjében) lesz az új várólista úgy,
     * hogy a most szóló szám a helyén marad. Ha a szám benne van a listában, sorrendben utána a lista
     * következő száma jön; ha nincs benne, a lista elejével folytatódik. Keverésnél a mostani szám után
     * a többi szám véletlen sorrendben jön.
     */
    fun keepCurrentPlan(ids: List<Long>, currentId: Long?, shuffle: Boolean, random: kotlin.random.Random): KeepCurrentPlan {
        val at = if (currentId == null) -1 else ids.indexOf(currentId)
        val before = if (at >= 0) ids.subList(0, at).toList() else emptyList()
        val after = if (at >= 0) ids.subList(at + 1, ids.size).filter { it != currentId } else ids.filter { it != currentId }
        val plan = KeepCurrentPlan(before, after, shuffleOrder = null)
        if (!shuffle) return plan
        val others = (0 until plan.size).filter { it != plan.currentIndex }.shuffled(random)
        return plan.copy(shuffleOrder = listOf(plan.currentIndex) + others)
    }

    fun encodeOrder(order: List<Int>): String = order.joinToString(",")

    fun decodeOrder(text: String): List<Int> =
        if (text.isBlank()) emptyList() else text.split(',').mapNotNull { it.trim().toIntOrNull() }

    /**
     * Egy szám minden előfordulásának indexe a várólistában, csökkenő sorrendben – így
     * egymás után eltávolíthatók anélkül, hogy a még törlendők indexe elcsúszna.
     */
    fun indicesToRemove(mediaIds: List<String>, trackId: Long): List<Int> {
        val id = trackId.toString()
        return mediaIds.indices.filter { mediaIds[it] == id }.sortedDescending()
    }
}
