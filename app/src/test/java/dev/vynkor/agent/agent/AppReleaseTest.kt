package dev.vynkor.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppReleaseTest {
    private val origin = "https://dl.vynkor.win/android"
    private val sum = "a".repeat(64)

    private fun apk(name: String, url: String = "$origin/v0.2.0/$name.apk", hash: String = sum) =
        """"$name": {"url": "$url", "size": 10, "sha256": "$hash"}"""

    private fun manifest(vararg apks: String) =
        """{"version": "0.2.0", "versionCode": 5, "apks": {${apks.joinToString()}}, "files": {}}"""

    private fun parse(json: String, vararg abis: String) = AppRelease.parse(json, abis.toList(), origin)

    @Test
    fun `takes the apk for the first processor type the phone names`() {
        val json = manifest(apk("armeabi-v7a"), apk("arm64-v8a"), apk("universal"))
        val release = parse(json, "arm64-v8a", "armeabi-v7a")!!
        assertEquals(5, release.versionCode)
        assertEquals("0.2.0", release.versionName)
        assertEquals("$origin/v0.2.0/arm64-v8a.apk", release.apk.url)
    }

    @Test
    fun `falls back to the universal apk`() {
        assertEquals("$origin/v0.2.0/universal.apk", parse(manifest(apk("arm64-v8a"), apk("universal")), "x86")!!.apk.url)
        assertNull(parse(manifest(apk("arm64-v8a")), "x86"))
    }

    @Test
    fun `a link elsewhere or a bad checksum is no update`() {
        assertNull(parse(manifest(apk("x86", url = "https://dl.vynkor.win.example.com/x.apk")), "x86"))
        assertNull(parse(manifest(apk("x86", url = "http://dl.vynkor.win/android/x.apk")), "x86"))
        assertNull(parse(manifest(apk("x86", hash = "abc")), "x86"))
    }

    @Test
    fun `the manifest of the first release and garbage are no update`() {
        assertNull(parse("""{"version": "0.1.0", "files": {"apk": "$origin/latest/vynkor-orb.apk"}}""", "arm64-v8a"))
        assertNull(parse("<html>", "arm64-v8a"))
    }
}
