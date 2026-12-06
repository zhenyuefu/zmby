package app.zmby.aggregate

import app.zmby.data.ServerRegistry
import app.zmby.store.RepoCacheDao
import app.zmby.store.RepoCacheRow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class WatchAccount(val server: String, val user: String, val instance: String?)

internal fun ServerRegistry.watchAccounts(ids: List<String>) = ids.mapNotNull { id ->
    get(id)?.config?.let { WatchAccount(id, it.userId, it.embyServerId) }
}

/** The actionable first row, in display order. Room's watching lists remain authoritative. */
@Serializable
internal data class HomeWatchingPreview(val accounts: List<WatchAccount>, val includeNext: Boolean, val cards: List<WatchCard>) {
    companion object {
        const val LIMIT = 12
        const val KIND = "home-watching-v1"
        private val json = Json { ignoreUnknownKeys = true }

        suspend fun read(dao: RepoCacheDao, accounts: List<WatchAccount>, includeNext: Boolean): HomeWatchingPreview? =
            dao.get(KIND, "", "")?.let { row ->
                try {
                    json.decodeFromString(serializer(), row.json).takeIf { it.accounts == accounts && it.includeNext == includeNext }
                } catch (_: kotlinx.serialization.SerializationException) { null }
            }
    }

    suspend fun save(dao: RepoCacheDao) {
        // A row must fit even on devices with a small SQLite cursor window.
        var count = cards.size
        var payload = json.encodeToString(serializer(), this)
        while (payload.toByteArray().size > 768 * 1024 && count > 0) {
            count /= 2
            payload = json.encodeToString(serializer(), copy(cards = cards.take(count)))
        }
        dao.put(RepoCacheRow(KIND, "", "", payload, System.currentTimeMillis()))
    }
}
