package app.zmby.emby

import app.zmby.media.DiscFormat
import app.zmby.media.discFormat
import app.zmby.media.discPathFormat

/** A physical disc address has no episode number, even when Emby guessed one. */
data class SeriesDisc(val season: Int, val number: Int) {
    val key get() = "s$season:d$number"
    val label get() = "第 $number 盘"
    val code get() = "S$season D$number"
}

private val numbered = Regex("""(?i)(?<![a-z0-9])(?:s(?:eason)?[ ._-]*(\d{1,3})[ ._-]*)?(?:dis[ck]|d)[ ._-]*(\d{1,3})(?![a-z0-9])""")
private val episode = Regex("""(?i)(?:s\d{1,3}[ ._-]*e|(?<![a-z0-9])ep?)[ ._-]*\d+|(?<!\d)\d{1,2}x\d{1,3}(?!\d)""")
private val seasonFolder = Regex("""(?i)(?:season|s)[ ._-]*(\d{1,3})""")
private val bdmv = Regex("(?i)/BDMV(?:/index[.]bdmv)?$")
private val ordinaryFile = Regex("""(?i)\.(?:mkv|mp4|m4v|avi|ts|m2ts|mov|wmv|webm)(?:\.strm)?$""")

private fun parseDisc(raw: String?, parent: Int?): SeriesDisc? {
    if (raw == null || !raw.contains('d', ignoreCase = true)) return null
    val path = raw.substringBefore('?').substringBefore('#').replace('\\', '/').trimEnd('/').replace("%20", " ")
    // Read only the disc folder or file and its immediate season parent. Never inspect URL queries.
    val root = path.replace(bdmv, "")
    val name = root.substringAfterLast('/')
    val match = numbered.find(name) ?: return null
    if (match.groupValues[1].isEmpty() && !match.value.startsWith("dis", true)) return null
    if (ordinaryFile.containsMatchIn(name) || episode.containsMatchIn(name)) return null
    val number = match.groupValues[2].toInt().takeIf { it > 0 } ?: return null
    val folder = root.substringBeforeLast('/', "").substringAfterLast('/')
    val season = match.groupValues[1].toIntOrNull() ?: seasonFolder.matchEntire(folder)?.groupValues?.get(1)?.toInt()
        ?: parent?.takeIf { it >= 0 } ?: return null
    return SeriesDisc(season, number)
}

internal fun detectSeriesDisc(item: BaseItemDto): SeriesDisc? {
    if ((item.type != "Episode" && item.type != "Video") || item.rangeEnd != null || item.locationType == "Virtual") return null
    if (item.type == "Video" && item.seriesId == null) return null
    val paths = listOfNotNull(item.path) + item.mediaSources.mapNotNull { it.path }
    val names = item.mediaSources.mapNotNull { it.name } + listOfNotNull(item.name)
    val fromPaths = paths.mapNotNull { parseDisc(it, item.parentIndexNumber) }.distinct()
    val candidate = (fromPaths.ifEmpty { names.mapNotNull { parseDisc(it, item.parentIndexNumber) }.distinct() }).singleOrNull()
        ?: return null
    val formats = item.mediaSources.mapNotNull(::discFormat) + paths.mapNotNull(::discPathFormat)
    if (DiscFormat.Dvd in formats) return null
    val files = paths.map { it.substringBefore('?').substringBefore('#').substringAfterLast('/').substringAfterLast('\\') }
    if (files.any { ordinaryFile.containsMatchIn(it) || episode.containsMatchIn(it) }) return null
    if (formats.isEmpty() && item.mediaSources.any { it.container?.lowercase() in setOf("mkv", "mp4", "avi", "m2ts", "ts") }) return null
    return candidate
}

/** Some servers list multiple numbered images as versions of one item. Pin the source on selection. */
fun BaseItemDto.discEntries(): List<BaseItemDto> {
    if (mediaSources.size < 2 || rangeEnd != null || (type != "Episode" && type != "Video")) return listOf(this)
    val groups = mediaSources.groupBy { source ->
        copy(mediaSources = listOf(source), path = source.path, name = source.name).seriesDisc
    }
    if (groups.size < 2 || null in groups || mediaSources.distinctBy { it.id }.size != mediaSources.size) return listOf(this)
    return groups.map { (disc, sources) ->
        copy(mediaSources = sources, path = sources.first().path, name = sources.first().name,
            parentIndexNumber = disc?.season, indexNumber = null)
    }
}

fun BaseItemDto.sourcesForDisc(sources: List<MediaSourceInfo>): List<MediaSourceInfo> {
    if (seriesDisc == null || mediaSources.isEmpty()) return sources
    val ids = mediaSources.filterNot { it.loadingResource }.mapTo(hashSetOf()) { it.id }
    if (ids.isEmpty()) return sources
    return sources.filter { it.id in ids }
}
