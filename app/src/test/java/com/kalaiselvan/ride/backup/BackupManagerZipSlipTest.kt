package com.kalaiselvan.ride.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class BackupManagerZipSlipTest {

    @Test
    fun `resolveSafeReceiptFile rejects traversal and blank paths`() {
        val baseDir = File(System.getProperty("java.io.tmpdir"), "myride-zipslip-test")
        assertNull(BackupManager.resolveSafeReceiptFile(baseDir, ""))
        assertNull(BackupManager.resolveSafeReceiptFile(baseDir, "   "))
        assertNull(BackupManager.resolveSafeReceiptFile(baseDir, "../shared_prefs/evil.xml"))
        assertNull(BackupManager.resolveSafeReceiptFile(baseDir, "../../evil.txt"))
    }

    @Test
    fun `resolveSafeReceiptFile accepts normal receipt file`() {
        val baseDir = File(System.getProperty("java.io.tmpdir"), "myride-zipslip-test")
        val resolved = BackupManager.resolveSafeReceiptFile(baseDir, "receipt_123.jpg")
        assertNotNull(resolved)
        assertEquals("receipt_123.jpg", resolved!!.name)
    }
}
