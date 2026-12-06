package app.zmby.catalog

import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Mimics Android's cursor window: a stored row over 2 MB cannot be read back. */
class TooBigRowException : RuntimeException("Row too big to fit into CursorWindow")

class CatalogRepositoryTest {
    @Test fun `movie response identifies the series and simultaneous directory reads share one request`() = runBlocking {
        MockWebServer().use { server ->
            val cache = MemoryCache()
            val repo = CatalogRepository(CatalogHttp(OkHttpClient(), cache, { "test" }, server.url("/3/").toString()),
                cache, { "zh-CN" }, { "zh-CN" }, { "zh-CN" }, { false })
            server.enqueue(MockResponse().setBody("""{"id":2,"original_title":"Two","belongs_to_collection":{"id":7}}"""))
            server.enqueue(MockResponse().setBody("{}"))
            server.enqueue(MockResponse().setBody("""{"id":7,"name":"Series","parts":[{"id":2,"release_date":"2020-01-01"},
                {"id":1,"release_date":"2010-01-01"},{"id":1},{"id":3},{"id":0}]}"""))
            val work = repo.work(CatalogId("tmdb", "movie", "2"))
            assertEquals("7", work.collectionId)
            assertEquals("7", repo.cached(work.ref)?.collectionId)
            val reads = List(2) { async { repo.movieCollection(requireNotNull(work.collectionId)) } }.awaitAll()
            assertEquals(reads.first(), reads.last())
            assertEquals(listOf("1", "2", "3"), reads.first().second.map { it.item.providerIds["Tmdb"] })
            assertEquals(3, server.requestCount)
            assertEquals("/3/movie/2", server.takeRequest().requestUrl!!.encodedPath)
            assertEquals("/3/movie/2/images", server.takeRequest().requestUrl!!.encodedPath)
            assertEquals("/3/collection/7", server.takeRequest().requestUrl!!.encodedPath)
        }
    }

    @Test fun `danmu alternate names stay on the known work identity for TV and movies`() = runBlocking {
        MockWebServer().use { server ->
            for ((kind, field) in listOf("tv" to "name", "movie" to "title")) {
                server.enqueue(MockResponse().setBody("""{"$field":"菜鸟伙房兵","original_$field":"취사병",
                    "translations":{"translations":[
                        {"iso_639_1":"en","data":{"$field":"The Cook"}},
                        {"iso_639_1":"zh","data":{"$field":"菜鸟炊事兵"}}]},
                    "alternative_titles":{"${if (kind == "tv") "results" else "titles"}":[{"title":"另一译名"}]}}"""))
                val cache = MemoryCache()
                val api = CatalogHttp(OkHttpClient(), cache, { "test-token" }, server.url("/3/").toString())
                val repo = CatalogRepository(api, cache, { "zh-CN" }, { "zh-CN" }, { "zh-CN" }, { false })
                assertEquals(listOf("菜鸟炊事兵", "The Cook", "菜鸟伙房兵", "취사병", "另一译名"),
                    repo.danmuAliases(CatalogId("tmdb", kind, "10")))
                val request = server.takeRequest()
                assertEquals("/3/$kind/10", request.requestUrl!!.encodedPath)
                assertEquals("translations,alternative_titles", request.requestUrl!!.queryParameter("append_to_response"))
                assertEquals("Bearer test-token", request.getHeader("Authorization"))
            }
        }
    }

    @Test fun `bangumi aliases are available without TMDB credentials`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"name_cn":"中文名","name":"原名",
                "infobox":[{"key":"别名","value":[{"v":"另一译名"},{"v":"中文名"}]}]}"""))
            val cache = MemoryCache()
            val api = CatalogHttp(OkHttpClient(), cache, { "" }, bgmBase = server.url("/v0/").toString())
            val repo = CatalogRepository(api, cache, { "zh-CN" }, { "zh-CN" }, { "zh-CN" }, { true })
            assertEquals(listOf("中文名", "原名", "另一译名"), repo.danmuAliases(CatalogId("bangumi", "tv", "12")))
            val request = server.takeRequest()
            assertEquals("/v0/subjects/12", request.requestUrl!!.encodedPath)
            assertNull(request.getHeader("Authorization"))
        }
    }

    @Test fun `secondary episode lookup uses the official find route with cache refresh and no credential in keys`() = runBlocking {
        MockWebServer().use { server ->
            val cache = MemoryCache()
            server.enqueue(MockResponse().setBody("""{"tv_episode_results":[{"id":301,"show_id":10,"season_number":3,"episode_number":1}]}"""))
            server.enqueue(MockResponse().setBody("""{"tv_episode_results":[{"id":302,"show_id":10,"season_number":3,"episode_number":2}]}"""))
            val api = CatalogHttp(OkHttpClient(), cache, { "test-read-token" }, server.url("/3/").toString())
            val repo = CatalogRepository(api, cache, { "zh-CN" }, { "zh-CN" }, { "zh-CN" }, { false })
            val work = CatalogWork(CatalogId("tmdb", "tv", "10"), "Series")
            val item = app.zmby.emby.BaseItemDto("file", type = "Episode", providerIds = mapOf("Imdb" to "tt123"))
            assertEquals("301", repo.episodeIdentity(work, item).episodeId)
            assertEquals("301", repo.episodeIdentity(work, item).episodeId)
            assertEquals(1, server.requestCount)
            assertEquals("302", repo.episodeIdentity(work, item, refresh = true).episodeId)
            val request = server.takeRequest()
            assertEquals("/3/find/tt123", request.requestUrl!!.encodedPath)
            assertEquals("imdb_id", request.requestUrl!!.queryParameter("external_source"))
            assertEquals("Bearer test-read-token", request.getHeader("Authorization"))
            assertFalse(cache.rows.keys.any { "test-read-token" in it })
        }
    }
    private class WindowLimitedCache : CatalogStorage {
        val rows = mutableMapOf<String, CatalogCache>()
        override suspend fun get(key: String) = rows[key]?.also { if (it.json.length > 2 * 1024 * 1024) throw TooBigRowException() }
        override suspend fun put(row: CatalogCache) { rows[row.key] = row }
        override suspend fun prune(before: Long) = Unit
    }
    /** A bangumi-data stand-in over 2 MB: many unrelated items and one real alias. */
    private fun bigDataset(): String = buildString {
        append("""{"siteMeta":{},"items":[""")
        for (i in 1..30_000) append("""{"title":"填充条目$i","titleTranslate":{"zh-Hans":["Filler $i"]},"begin":"2001-01-01","sites":[{"site":"bangumi","id":"${100_000 + i}"}]},""")
        append("""{"title":"原名","titleTranslate":{"zh-Hans":["长篇番剧"]},"begin":"2020-04-01","sites":[{"site":"bangumi","id":"424242"}]}]}""")
    }
    @Test fun `bangumi-data survives a restart from the private index without touching the cache`() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("catalog").toFile()
        try {
            MockWebServer().use { server ->
                val data = bigDataset()
                assertTrue(data.length > 2 * 1024 * 1024)
                server.enqueue(MockResponse().setBody(data))
                val dao = WindowLimitedCache()
                val file = java.io.File(dir, "bangumi-data-index.txt")
                val first = CatalogHttp(OkHttpClient(), dao, { "" }, animeIndexFile = file, animeEndpoints = listOf(server.url("/data.json").toString()))
                assertEquals("424242", first.animeIndex().find(listOf("长篇番剧"), 2020))
                assertTrue("the dataset never goes into the response cache", dao.rows.isEmpty())
                assertTrue(file.length() < data.length / 2)
                assertEquals(listOf("bangumi-data-index.txt"), dir.list()!!.toList())
                // Restart: the CDN is down, the stored index still answers without a request.
                server.enqueue(MockResponse().setResponseCode(503))
                val again = CatalogHttp(OkHttpClient(), dao, { "" }, animeIndexFile = file, animeEndpoints = listOf(server.url("/data.json").toString()))
                assertEquals("424242", again.animeIndex().find(listOf("原名"), null))
                assertEquals(1, server.requestCount)
                val repo = CatalogRepository(again, dao, { "zh-CN" }, { "zh-CN" }, { "zh-CN" }, { true })
                assertEquals(CatalogId("bangumi", "tv", "424242"), repo.resolve(app.zmby.emby.BaseItemDto("x", name = "长篇番剧", type = "Series", productionYear = 2020)))
            }
        } finally { dir.deleteRecursively() }
    }
    @Test fun `an expired index is fetched again and a failed refresh keeps the stale one`() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("catalog").toFile()
        try {
            MockWebServer().use { server ->
                var now = 0L
                val file = java.io.File(dir, "index.txt")
                server.enqueue(MockResponse().setBody("""[{"title":"A","sites":[{"site":"bangumi","id":"1"}]}]"""))
                val api = CatalogHttp(OkHttpClient(), WindowLimitedCache(), { "" }, clock = { now }, animeIndexFile = file, animeEndpoints = listOf(server.url("/d").toString()))
                assertEquals("1", api.animeIndex().find(listOf("A"), null))
                now += CatalogHttp.ANIME_TTL
                server.enqueue(MockResponse().setResponseCode(500))
                assertEquals("1", api.animeIndex().find(listOf("A"), null))
                // No second download attempt within the retry window.
                assertEquals("1", api.animeIndex().find(listOf("A"), null))
                assertEquals(2, server.requestCount)
                now += CatalogHttp.ANIME_RETRY_MS
                server.enqueue(MockResponse().setBody("""[{"title":"A","sites":[{"site":"bangumi","id":"2"}]}]"""))
                assertEquals("2", api.animeIndex().find(listOf("A"), null))
            }
        } finally { dir.deleteRecursively() }
    }
    @Test fun `an unreadable cached row is a miss and the request still succeeds`() = runBlocking {
        MockWebServer().use { server ->
            val dao = WindowLimitedCache()
            val api = CatalogHttp(OkHttpClient(), dao, { "test-token" }, server.url("/").toString())
            val key = server.url("/tv/10").toString()
            dao.rows[key] = CatalogCache(key, "x".repeat(3 * 1024 * 1024), System.currentTimeMillis())
            server.enqueue(MockResponse().setBody("""{"id":10}"""))
            assertEquals("10", api.tmdb("tv/10")["id"].toString())
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun `the other catalogue's entry comes from explicit IDs without a title search`() = runBlocking {
        MockWebServer().use { server ->
            val cache = MemoryCache()
            val api = CatalogHttp(OkHttpClient(), cache, { "test-token" }, server.url("/3/").toString())
            val repo = CatalogRepository(api, cache, { "zh-CN" }, { "zh-CN" }, { "zh-CN" }, { false })
            val copy = app.zmby.emby.BaseItemDto("x", name = "芙莉莲", type = "Series", providerIds = mapOf("Tmdb" to "209867", "Bangumi" to "400602"))
            val tmdb = CatalogWork(CatalogId("tmdb", "tv", "209867"), "葬送的芙莉莲", genres = listOf("动画"))
            assertEquals(CatalogId("bangumi", "tv", "400602"), repo.companion(tmdb, listOf(copy)))
            val bgm = CatalogWork(CatalogId("bangumi", "tv", "400602"), "葬送的芙莉莲")
            assertEquals(CatalogId("tmdb", "tv", "209867"), repo.companion(bgm, listOf(copy)))
            // No IDs and aliases off: nothing, and nothing asked.
            assertNull(repo.companion(tmdb, listOf(copy.copy(providerIds = emptyMap()))))
            assertEquals(0, server.requestCount)
        }
    }

    private class MemoryCache : CatalogStorage {
        val rows = mutableMapOf<String, CatalogCache>()
        override suspend fun get(key: String) = rows[key]
        override suspend fun put(row: CatalogCache) { rows[row.key] = row }
        override suspend fun prune(before: Long) { rows.entries.removeAll { it.value.fetchedAt < before } }
    }
    @Test fun `changing the endpoint routes new requests and token checks without sharing HTTP cache`() = runBlocking {
        MockWebServer().use { first ->
            MockWebServer().use { second ->
                var base = first.url("/3/").toString()
                val api = CatalogHttp(OkHttpClient(), MemoryCache(), { "test-token" }, tmdbBaseProvider = { base })
                first.enqueue(MockResponse().setBody("""{"id":1}"""))
                assertEquals("1", api.tmdb("movie/1")["id"].toString())
                assertEquals("/3/movie/1", first.takeRequest().path)
                base = second.url("/proxy/3/").toString()
                second.enqueue(MockResponse().setBody("""{"id":2}"""))
                assertEquals("2", api.tmdb("movie/1")["id"].toString())
                val request = second.takeRequest()
                assertEquals("/proxy/3/movie/1", request.path)
                assertEquals("Bearer test-token", request.getHeader("Authorization"))
                second.enqueue(MockResponse().setBody("{}"))
                assertNull(api.verifyToken("candidate-token"))
                val check = second.takeRequest()
                assertEquals("/proxy/3/configuration", check.path)
                assertEquals("Bearer candidate-token", check.getHeader("Authorization"))
                assertEquals(1, first.requestCount)
            }
        }
    }

    private val detail = """{"id":10,"name":"Wrong fallback","original_name":"Original","original_language":"ja","first_air_date":"2024-01-01","translations":{"translations":[{"iso_639_1":"zh","iso_3166_1":"CN","data":{"name":"简体片名","overview":"简体简介"}},{"iso_639_1":"zh","iso_3166_1":"TW","data":{"name":"繁體片名","overview":"繁體簡介"}},{"iso_639_1":"ja","iso_3166_1":"JP","data":{"name":"Original","overview":"Original overview"}}]},"seasons":[{"season_number":1,"name":"Season 1","episode_count":3},{"season_number":2,"name":"Season 2","episode_count":5}],"aggregate_credits":{"cast":[{"id":7,"name":"Actor","roles":[{"character":"A"}]},{"id":7,"name":"Actor","roles":[{"character":"B"}]}],"crew":[]},"external_ids":{"imdb_id":"tt1"}}"""
    private val images = """{"posters":[{"iso_639_1":"zh","iso_3166_1":"TW","file_path":"/tw.jpg","vote_average":10},{"iso_639_1":"zh","iso_3166_1":"CN","file_path":"/cn.jpg","vote_average":1},{"iso_639_1":"ja","file_path":"/ja.jpg"}],"logos":[{"iso_639_1":"ja","file_path":"/logo.png"}],"backdrops":[{"iso_639_1":null,"file_path":"/bg.jpg"}]}"""
    @Test fun `work uses regional translations and artwork caches provider only and deduplicates people`() = runBlocking {
        MockWebServer().use { server ->
            val dao = MemoryCache()
            server.enqueue(MockResponse().setBody(detail)); server.enqueue(MockResponse().setBody(images))
            val api = CatalogHttp(OkHttpClient(), dao, { "test-read-token" }, server.url("/3/").toString())
            var language = "zh-CN"
            val repo = CatalogRepository(api, dao, { language }, { "zh-CN" }, { "zh-CN" }, { false })
            val ref = CatalogId("tmdb", "tv", "10")
            val work = repo.work(ref)
            assertEquals("简体片名", work.title); assertEquals("简体简介", work.overview)
            assertTrue(work.poster!!.endsWith("/cn.jpg")); assertTrue(work.logo!!.endsWith("/logo.png"))
            assertEquals(2, work.seasons.size); assertEquals(1, work.cast.size); assertEquals("A · B", work.cast.single().role)
            assertEquals(work, repo.cached(ref)); repo.work(ref); assertEquals(2, server.requestCount)
            val request = server.takeRequest(); assertEquals("Bearer test-read-token", request.getHeader("Authorization")); assertEquals("zh-CN", request.requestUrl!!.queryParameter("language"))
            val imageRequest = server.takeRequest(); assertEquals("zh-CN,ja,null", imageRequest.requestUrl!!.queryParameter("include_image_language"))
            assertFalse(dao.rows.keys.any { "test-read-token" in it }); assertFalse(dao.rows.values.any { "test-read-token" in it.json })
            // The page opened from a card reads the same work from memory, for these languages only.
            assertEquals(work, repo.recent(ref))
            language = "zh-TW"; assertNull(repo.cached(ref)); assertNull(repo.recent(ref))
        }
    }
    @Test fun `detail credits and collection are delivered while images are held back`() = runBlocking {
        MockWebServer().use { server ->
            val gate = java.util.concurrent.CountDownLatch(1)
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    if (request.requestUrl!!.encodedPath.endsWith("/images")) {
                        gate.await(6, TimeUnit.SECONDS)
                        return MockResponse().setBody(images)
                    }
                    return MockResponse().setBody("""{"original_title":"Film","belongs_to_collection":{"id":7},
                        "credits":{"cast":[{"id":1,"name":"Actor"}]}}""")
                }
            }
            val cache = MemoryCache()
            val repo = CatalogRepository(CatalogHttp(OkHttpClient(), cache, { "test" }, server.url("/3/").toString()),
                cache, { "zh-CN" }, { "zh-CN" }, { "zh-CN" }, { false })
            val first = CompletableDeferred<CatalogWork>()
            val logo = CompletableDeferred<String?>()
            val load = async { repo.detailWork(CatalogId("tmdb", "movie", "2"), { first.complete(it) }, { logo.complete(it) }) }
            try {
                val early = withTimeout(4000) { first.await() }
                assertEquals("Actor", early.cast.single().name)
                assertEquals("7", early.collectionId)
                assertFalse(load.isCompleted)
            } finally { gate.countDown() }
            assertNull(load.await().preferredLogo)
            assertNull(logo.await())
        }
    }

    @Test fun `season heading uses cached work summaries then enriches from the existing episode response`() = runBlocking {
        MockWebServer().use { server ->
            val dao = MemoryCache()
            server.enqueue(MockResponse().setBody(detail.replace("\"episode_count\":5", "\"episode_count\":5,\"overview\":\"季简介\",\"air_date\":\"2022-01-02\"")))
            server.enqueue(MockResponse().setBody(images))
            val api = CatalogHttp(OkHttpClient(), dao, { "test" }, server.url("/3/").toString())
            val repo = CatalogRepository(api, dao, { "zh-CN" }, { "zh-CN" }, { "zh-CN" }, { false })
            val ref = CatalogId("tmdb", "tv", "10")
            val work = repo.work(ref)
            val summary = repo.cached(ref)!!.seasons.single { it.number == 2 }
            assertEquals("季简介", summary.overview)
            assertEquals("2022-01-02", summary.date)
            server.enqueue(MockResponse().setBody("""{"name":"第二季","vote_average":8.5,"episodes":[{"id":201,"episode_number":1}]}"""))
            val page = repo.seasonPage(work, 2)
            assertEquals(summary.copy(title = "第二季", rating = 8.5), page.season)
            assertEquals(1, page.episodes.size)
            assertEquals(page.episodes, repo.episodes(work, 2))
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun `failed refresh preserves cached responses and cancellation is not swallowed`() = runBlocking {
        MockWebServer().use { server ->
            val dao = MemoryCache(); var now = 1L
            server.enqueue(MockResponse().setBody("""{"id":10}""")); server.enqueue(MockResponse().setResponseCode(500))
            val api = CatalogHttp(OkHttpClient(), dao, { "test-token" }, server.url("/").toString(), clock = { now })
            val first = api.tmdb("tv/10"); now += 2 * CatalogHttp.DAY
            assertEquals(first, api.tmdb("tv/10"))
            val before = dao.rows.size
            server.enqueue(MockResponse().setHeadersDelay(5, TimeUnit.SECONDS).setBody("{}"))
            val job = launch { api.tmdb("tv/11") }; delay(30); job.cancelAndJoin()
            assertTrue(job.isCancelled); assertEquals(before, dao.rows.size)
        }
    }
    @Test fun `Bangumi paging retains specials and never forwards TMDB credentials`() = runBlocking {
        MockWebServer().use { server ->
            val dao = MemoryCache()
            server.enqueue(MockResponse().setBody("""{"total":2,"data":[{"id":101,"type":0,"sort":1,"name":"One","name_cn":"第一集"}]}"""))
            server.enqueue(MockResponse().setBody("""{"total":2,"data":[{"id":102,"type":1,"sort":1,"name":"Special"}]}"""))
            val api = CatalogHttp(OkHttpClient(), dao, { "test-token" }, bgmBase = server.url("/v0/").toString())
            val repo = CatalogRepository(api, dao, { "zh-CN" }, { "zh-CN" }, { "zh-CN" }, { true })
            val work = CatalogWork(CatalogId("bangumi", "tv", "20"), "Anime")
            val episodes = repo.episodes(work, 1)
            assertEquals("第一集", episodes.single().title)
            assertEquals(2, server.requestCount)
            val first = server.takeRequest(); val second = server.takeRequest()
            assertNull(first.getHeader("Authorization")); assertEquals("1", second.requestUrl!!.queryParameter("offset"))
            assertEquals("102", repo.episodes(work, 0).single().id)
            assertEquals(2, server.requestCount)
        }
    }
    @Test fun `provider person biography and credits are available offline without Emby aliases`() = runBlocking {
        MockWebServer().use { server ->
            val dao = MemoryCache()
            server.enqueue(MockResponse().setBody("""{"id":7,"name":"Actor","biography":"Biography","combined_credits":{"cast":[{"id":1,"media_type":"movie","title":"Film"},{"id":1,"media_type":"movie","title":"Film"},{"id":1,"media_type":"tv","name":"Series"}]}}"""))
            val api = CatalogHttp(OkHttpClient(), dao, { "test-token" }, server.url("/3/").toString())
            val repo = CatalogRepository(api, dao, { "zh-CN" }, { "zh-CN" }, { "zh-CN" }, { false })
            val person = repo.person("tmdb", "7")
            assertEquals("Biography", person.overview); assertEquals(2, person.works.size)
            assertEquals(person, repo.cachedPerson("tmdb", "7"))
            assertEquals(1, server.requestCount)
            assertTrue(server.takeRequest().path!!.startsWith("/3/person/7?"))
        }
    }
    @Test fun `rate limiting pauses the provider without dropping cached data`() = runBlocking {
        MockWebServer().use { server ->
            val api = CatalogHttp(OkHttpClient(), MemoryCache(), { "test-token" }, server.url("/").toString())
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "60"))
            for (path in listOf("tv/10", "tv/11")) {
                try { api.tmdb(path); fail("rate limited") } catch (_: CatalogException) { }
            }
            assertEquals(1, server.requestCount)
        }
    }
    @Test fun `missing credentials never issues TMDB requests`() = runBlocking {
        MockWebServer().use { server ->
            val api = CatalogHttp(OkHttpClient(), MemoryCache(), { "" }, server.url("/").toString())
            try { api.tmdb("tv/10"); fail("expected configuration error") } catch (e: CatalogException) { assertTrue(e.message!!.contains("Token")) }
            assertEquals(0, server.requestCount)
        }
    }
}
