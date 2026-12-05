package com.kalaiselvan.ride.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AppUpdateManagerTest {

    @Test
    fun `isAllowedDownloadUrl accepts only HTTPS GitHub hosts`() {
        assertTrue(AppUpdateManager.isAllowedDownloadUrl("https://github.com/kalaiselvan-arumugam/MyRide/releases/download/v1.0.12/app-release.apk"))
        assertTrue(AppUpdateManager.isAllowedDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset/123/app.apk"))
        assertFalse(AppUpdateManager.isAllowedDownloadUrl("http://github.com/kalaiselvan-arumugam/MyRide/app.apk"))
        assertFalse(AppUpdateManager.isAllowedDownloadUrl("https://evil.example.com/app.apk"))
        assertFalse(AppUpdateManager.isAllowedDownloadUrl("https://github.com.evil.com/app.apk"))
        assertFalse(AppUpdateManager.isAllowedDownloadUrl("not a url"))
    }

    @Test
    fun `parseSha256Digest validates 64-char hex with optional prefix`() {
        val valid = "a".repeat(64)
        assertEquals(valid, AppUpdateManager.parseSha256Digest("sha256:${"A".repeat(64)}"))
        assertEquals(valid, AppUpdateManager.parseSha256Digest(valid))
        assertNull(AppUpdateManager.parseSha256Digest(""))
        assertNull(AppUpdateManager.parseSha256Digest("sha256:short"))
        assertNull(AppUpdateManager.parseSha256Digest("z".repeat(64)))
    }

    @Test
    fun `computeFileSha256 computes exact SHA-256`() {
        val tmp = File.createTempFile("myride-sha-test", ".bin")
        try {
            tmp.writeText("abc")
            assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                AppUpdateManager.computeFileSha256(tmp)
            )
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `isVersionNewer compares semver parts`() {
        assertTrue(AppUpdateManager.isVersionNewer("1.0.12", "1.0.13"))
        assertFalse(AppUpdateManager.isVersionNewer("1.0.12", "1.0.12"))
        assertFalse(AppUpdateManager.isVersionNewer("1.0.12", "1.0.11"))
    }
}
