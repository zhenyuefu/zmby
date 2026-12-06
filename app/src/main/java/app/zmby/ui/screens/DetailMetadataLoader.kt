package app.zmby.ui.screens

import app.zmby.catalog.CatalogId
import app.zmby.catalog.CatalogWork
import app.zmby.emby.BaseItemDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

data class DetailMetadata(val work: CatalogWork? = null, val fallbackReady: Boolean = false, val error: String? = null, val identity: CatalogWork? = null)

/** A server refresh and a known catalogue identity can make progress independently. */
class DetailMetadataLoader(
    private val seed: suspend () -> BaseItemDto?,
    private val serverDetail: suspend () -> BaseItemDto,
    private val resolve: suspend (BaseItemDto) -> CatalogId?,
    private val cached: suspend (CatalogId) -> CatalogWork?,
    private val fetch: suspend (CatalogId, (CatalogWork) -> Unit) -> CatalogWork,
    private val enabled: (CatalogId) -> Boolean = { true },
) {
    suspend fun load(provider: CatalogId?, hasServer: Boolean, resourceOnly: Boolean = false, publish: (DetailMetadata) -> Unit) = coroutineScope {
        val full = if (hasServer) async { available { serverDetail() } } else null
        val local = if (hasServer && provider == null && !resourceOnly) available { seed() } else null
        val initialId = if (resourceOnly) null else provider ?: local?.takeIf { it.providerIds.isNotEmpty() }?.let { available { resolve(it) } }
        val id = initialId ?: if (resourceOnly) null else full?.await()?.let { available { resolve(it) } }
        if (id != null) {
            publish(DetailMetadata(identity = CatalogWork(id, local?.name.orEmpty(), ids = local?.providerIds.orEmpty() + (id.source to id.id))))
            if (enabled(id)) {
                val saved = available { cached(id) }
                saved?.let { publish(DetailMetadata(work = it)) }
                val fresh = available { fetch(id) { publish(DetailMetadata(work = it)) } }
                if (fresh != null) {
                    publish(DetailMetadata(work = fresh))
                    return@coroutineScope
                }
                if (saved != null) return@coroutineScope
            }
        }
        val serverItem = full?.await() ?: local
        publish(DetailMetadata(fallbackReady = hasServer,
            error = if (serverItem == null) "暂时无法获取资料，请重试" else null))
    }

    private suspend fun <T> available(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}
