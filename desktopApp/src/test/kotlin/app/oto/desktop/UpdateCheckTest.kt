package app.oto.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The update banner must offer newer releases only, and must read GitHub's answer. */
class UpdateCheckTest {
    @Test
    fun comparesVersionsByNumber() {
        assertTrue(DesktopUpdates.isNewer("1.1", "1"))
        assertTrue(DesktopUpdates.isNewer("v1.1", "1.0.45"))
        assertTrue(DesktopUpdates.isNewer("2", "1.9.80"))
        assertTrue(DesktopUpdates.isNewer("1.10", "1.9"))
        assertFalse(DesktopUpdates.isNewer("1.1", "1.1"))
        assertFalse(DesktopUpdates.isNewer("1.1", "1.1.52"))
        assertFalse(DesktopUpdates.isNewer("1", "1.1"))
        assertFalse(DesktopUpdates.isNewer("1.2-beta", "1.1"))
        assertFalse(DesktopUpdates.isNewer("1.2", "dev"))
    }

    @Test
    fun readsAReleaseAndItsInstaller() {
        val release = DesktopUpdates.parseRelease(
            """
            {"tag_name":"v1.1","html_url":"https://github.com/sbjbiz/Oto/releases/tag/v1.1",
             "assets":[
               {"name":"Oto-portable-x64.zip","size":1,"browser_download_url":"https://github.com/sbjbiz/Oto/releases/download/v1.1/Oto-portable-x64.zip"},
               {"name":"Oto-setup-x64.exe","size":166000000,"digest":"sha256:ab",
                "browser_download_url":"https://github.com/sbjbiz/Oto/releases/download/v1.1/Oto-setup-x64.exe"}]}
            """.trimIndent(),
        )
        assertEquals("1.1", release.version)
        assertEquals("https://github.com/sbjbiz/Oto/releases/download/v1.1/Oto-setup-x64.exe", release.setupUrl)
        assertEquals(166000000L, release.setupBytes)
        assertEquals("sha256:ab", release.setupDigest)
    }

    /** Against the real repo; only where the build allows network tests. */
    @Test
    fun readsTheLatestReleaseFromGitHub() {
        if (System.getenv("OTO_NET_TEST") != "1") return
        val latest = DesktopUpdates.fetchLatest()
        println("latest release: ${latest.version} setup=${latest.setupUrl} bytes=${latest.setupBytes} digest=${latest.setupDigest}")
        assertTrue(latest.version.isNotBlank())
        assertNotNull(latest.setupUrl)
        assertTrue(latest.setupBytes > 50_000_000L)
    }
}
