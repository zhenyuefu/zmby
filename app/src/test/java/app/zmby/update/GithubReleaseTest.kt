package app.zmby.update

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GithubReleaseTest {
    @get:Rule val temp = TemporaryFolder()
    private val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val url = "https://github.com/zhenyuefu/zmby/releases/download/v1.10.0/zmby-1.10.0.apk"
    private val release = """{"tag_name":"v1.10.0","body":"修复","assets":[{"name":"source.zip"},
        {"name":"zmby-1.10.0.apk","size":3,"digest":"sha256:$hash","browser_download_url":"$url"}]}"""

    @Test fun numericVersionsAndOfficialAsset() {
        assertNull(GithubRelease.latest(release, "1.10.0"))
        assertNull(GithubRelease.latest(release, "2.0.1"))
        val next = GithubRelease.latest(release, "1.9.99")!!
        assertEquals("修复", next.notes)
        assertEquals(url, next.downloadUrl(""))
        assertEquals("https://mirror.example/$url", next.downloadUrl("https://mirror.example"))
        for (invalid in listOf(release.replace(url, "https://example.org/other.apk"),
            release.replace("sha256:", "md5:"), release.replace("v1.10.0", "v1.10.0-beta"),
            release.replace("\"assets\"", "\"prerelease\":true,\"assets\""))) {
            assertThrows(UpdateFailure::class.java) { GithubRelease.latest(invalid, "1.0.0") }
        }
    }

    @Test fun mirrorIsAnHttpsOriginOrOfficial() {
        assertEquals("", DownloadMirror.normalize(" "))
        assertEquals("https://mirror.example:8443", DownloadMirror.normalize(" MIRROR.example:8443/ "))
        DownloadMirror.presets.forEach { assertEquals("https://$it", DownloadMirror.normalize(it)) }
        for (bad in listOf("https://", "http://mirror.example", "example.org/file", "user@example.org",
            "mirror.example?x", "mirror.example#frag", "a b.com", "https://mirror.example:65536"))
            assertNull(bad, DownloadMirror.normalize(bad))
    }

    @Test fun verifiesBytesBeforePublishing() {
        val next = GithubRelease.latest(release, "1.0.0")!!
        val dir = temp.newFolder()
        for (bad in listOf("ab", "abd", "abcd")) {
            assertThrows(UpdateFailure::class.java) { next.receive(bad.byteInputStream(), dir) {} }
            assertTrue(dir.listFiles()!!.isEmpty())
        }
        val progress = mutableListOf<Int>()
        val apk = next.receive("abc".byteInputStream(), dir, progress::add)
        assertEquals(listOf(100), progress)
        assertEquals("abc", apk.readText())
        assertEquals("$hash.apk", apk.name)
        assertEquals(listOf(apk), dir.listFiles()!!.toList())
    }
}
