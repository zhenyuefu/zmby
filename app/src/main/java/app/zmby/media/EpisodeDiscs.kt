package app.zmby.media

import app.zmby.data.ServerItem
import app.zmby.emby.BaseItemDto

/** Bound expansion of untrusted Emby ranges. An implausible span stays playable as one item. */
internal val BaseItemDto.discEpisodes: IntRange?
    get() {
        val end = rangeEnd ?: return null
        val start = indexNumber ?: return null
        if (parentIndexNumber == null || end - start >= 100 || locationType == "Virtual") return null
        if (!mediaSources.any(::isDiscImage) && discPathFormat(path) == null) return null
        return start..end
    }

/** A display slot never changes the physical item's coordinates, identity or progress. */
internal data class EpisodeSlot(val number: Int?, val copies: List<ServerItem>)

/** For server directories without catalogue episodes, fill only the known disc spans. */
internal fun serverEpisodeSlots(entries: List<ServerItem>): List<EpisodeSlot> {
    val discs = mutableMapOf<Pair<Int?, Int>, MutableList<ServerItem>>()
    val ordinary = mutableListOf<ServerItem>()
    for (ref in entries) {
        val span = ref.item.discEpisodes
        if (span == null) ordinary += ref
        else for (n in span) discs.getOrPut(ref.item.parentIndexNumber to n) { mutableListOf() }.add(ref)
    }
    if (discs.isEmpty()) return ordinary.map { EpisodeSlot(it.item.indexNumber, listOf(it)) }
    val slots = ordinary.mapNotNull { ref ->
        val n = ref.item.indexNumber
        val key = ref.item.parentIndexNumber to n
        val extra = if (n != null && !ref.item.groupedResource) discs[key] else null
        if (extra != null && ref.item.locationType == "Virtual") null
        else EpisodeSlot(n, listOf(ref) + extra.orEmpty())
    }.toMutableList()
    val backed = slots.mapNotNull { slot ->
        val item = slot.copies.first().item
        if (item.groupedResource) null else item.parentIndexNumber to slot.number
    }.toSet()
    for ((key, refs) in discs) if (key !in backed) slots += EpisodeSlot(key.second, refs)
    return slots.sortedBy { it.number ?: Int.MAX_VALUE }
}
