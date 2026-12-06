package app.zmby.ui

import app.zmby.catalog.*
import app.zmby.emby.BaseItemDto
import app.zmby.ui.screens.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DetailMetadataLoaderTest {
    @Test fun `resource detail never treats an episode ID or missing TMDB value as a movie ID`() {
        for (id in listOf("None", "null", "unknown", "0", "-1", "12345")) {
            val episode = BaseItemDto("file", type = "Episode", providerIds = mapOf("Tmdb" to id))
            assertNull(detailRecommendationId(episode))
            assertNull(detailRecommendationId(episode, CatalogId("tmdb", "tv", "10")))
            if (id != "12345") assertNull(detailRecommendationId(episode.copy(type = "Movie")))
        }
        assertEquals(CatalogId("tmdb", "movie", "10"), detailRecommendationId(BaseItemDto("movie", type = "Movie", providerIds = mapOf("Tmdb" to "10"))))
    }
    private val item = BaseItemDto("server-item",type="Series",name="Server name",providerIds=mapOf("Tmdb" to "10"))
    private val ref = CatalogId("tmdb","tv","10")
    private val work = CatalogWork(ref,"Provider title")
    @Test fun `known identity starts the catalogue while the server detail is still pending`() = runTest {
        val server = CompletableDeferred<BaseItemDto>()
        val body = CompletableDeferred<CatalogWork>()
        val events = mutableListOf<DetailMetadata>()
        var fullStarted = false
        val loader = DetailMetadataLoader({ item }, { fullStarted = true; server.await() }, { ref }, { null }, { _, publish ->
            publish(work)
            body.await()
        })
        val task = launch { loader.load(null, true, publish = events::add) }
        runCurrent()
        assertTrue(fullStarted)
        assertEquals(ref, events.first().identity?.ref)
        assertEquals(work, events.last().work)
        server.complete(item)
        runCurrent()
        assertFalse(task.isCompleted)
        body.complete(work)
        task.join()
    }

    @Test fun `one full item supplies missing IDs and survives provider failure`() = runTest {
        var reads = 0
        val loader = DetailMetadataLoader({ null }, { reads++; item }, { ref }, { null }, { _, _ -> error("offline") })
        val events = mutableListOf<DetailMetadata>()
        loader.load(null, true, publish = events::add)
        assertEquals(1, reads)
        assertEquals(ref, events.first().identity?.ref)
        assertTrue(events.last().fallbackReady)
        assertNull(events.last().error)
    }

    @Test fun `server and refresh failures retain cached catalogue work`() = runTest {
        val loader = DetailMetadataLoader({ null }, { error("offline") }, { null }, { work }, { _, _ -> error("offline") })
        val events = mutableListOf<DetailMetadata>()
        loader.load(ref, true, publish = events::add)
        assertEquals(work, events.last().work)
        assertNull(events.last().error)
    }

    @Test fun `leaving the page cancels both requests`() = runTest {
        var finished = 0
        val loader = DetailMetadataLoader({ item }, { try { awaitCancellation() } finally { finished++ } },
            { ref }, { null }, { _, _ -> try { awaitCancellation() } finally { finished++ } })
        val job = launch { loader.load(ref, true) {} }
        runCurrent()
        job.cancelAndJoin()
        assertEquals(2, finished)
    }

    @Test fun `resource only never requests the catalogue even with a known ID`() = runTest {
        val loader = DetailMetadataLoader({ null }, { item }, { fail("resolve"); null }, { fail("cache"); null }, { _, _ -> error("fetch") })
        val events = mutableListOf<DetailMetadata>()
        loader.load(ref, true, resourceOnly = true, publish = events::add)
        assertTrue(events.single().fallbackReady)
    }
    @Test fun `episode focus coordinates survive server and provider item ID differences`() {
        assertEquals(episodeSlot(1,7,"emby-77"),episodeSlot(1,7,"tmdb-999"))
        assertNotEquals(episodeSlot(1,7,"same"),episodeSlot(2,7,"same"))
        assertNotEquals(episodeSlot(null,null,"a"),episodeSlot(null,null,"b"))
    }
}
