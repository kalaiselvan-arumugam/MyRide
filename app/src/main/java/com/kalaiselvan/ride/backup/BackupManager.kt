package com.kalaiselvan.ride.backup

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.kalaiselvan.ride.logs.LogStore
import com.kalaiselvan.ride.maintenance.MaintenanceStore
import com.kalaiselvan.ride.maintenance.ServiceRecord
import com.kalaiselvan.ride.preferences.AppPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.*
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Manifest information describing a backup archive.
 */
data class BackupManifest(
    val backupVersion: Int = 2,
    val appVersion: String = "1.0.0",
    val createdAtMs: Long = System.currentTimeMillis(),
    val serviceRecordCount: Int = 0,
    val receiptFileCount: Int = 0,
    val rideSessionCount: Int = 0,
    val hasSettings: Boolean = true,
    val hasRides: Boolean = true,
    val isEncrypted: Boolean = false
) {
    val formattedDate: String
        get() = SimpleDateFormat("dd MMM, yyyy • HH:mm", Locale.getDefault()).format(Date(createdAtMs))

    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("backupVersion", backupVersion)
        put("appVersion", appVersion)
        put("createdAtMs", createdAtMs)
        put("serviceRecordCount", serviceRecordCount)
        put("receiptFileCount", receiptFileCount)
        put("rideSessionCount", rideSessionCount)
        put("hasSettings", hasSettings)
        put("hasRides", hasRides)
        put("isEncrypted", isEncrypted)
    }

    companion object {
        fun fromJsonObject(json: JSONObject): BackupManifest {
            return BackupManifest(
                backupVersion = json.optInt("backupVersion", 1),
                appVersion = json.optString("appVersion", "1.0.0"),
                createdAtMs = json.optLong("createdAtMs", System.currentTimeMillis()),
                serviceRecordCount = json.optInt("serviceRecordCount", 0),
                receiptFileCount = json.optInt("receiptFileCount", 0),
                rideSessionCount = json.optInt("rideSessionCount", 0),
                hasSettings = json.optBoolean("hasSettings", true),
                hasRides = json.optBoolean("hasRides", false),
                isEncrypted = json.optBoolean("isEncrypted", false)
            )
        }
    }
}

sealed class BackupInspectionResult {
    data class Success(val manifest: BackupManifest, val isEncrypted: Boolean) : BackupInspectionResult()
    object PasswordRequired : BackupInspectionResult()
    object InvalidPassword : BackupInspectionResult()
    data class Error(val message: String) : BackupInspectionResult()
}

sealed class RestoreResult {
    data class Success(
        val serviceRecordsRestored: Int,
        val receiptFilesRestored: Int,
        val settingsRestored: Boolean,
        val ridesRestored: Boolean = false,
        val rideCountRestored: Int = 0,
        val securitySummary: List<String> = emptyList(),
        val pendingSecurityJson: String? = null
    ) : RestoreResult()
    object InvalidPassword : RestoreResult()
    data class Error(val message: String) : RestoreResult()
}

/**
 * Robust, 100% clean-room backup and restore manager for MyRide Telemetry.
 *
 * Supports streaming AES-256-GCM authenticated encryption with PBKDF2 key derivation,
 * unlimited file sizes for large PDFs & photos, and zero OutOfMemory memory overhead.
 */
object BackupManager {

    private const val TAG = "BackupManager"
    private val MAGIC_HEADER_V1 = "MYRIDE_BKP_V1\n".toByteArray(Charsets.UTF_8)
    private val MAGIC_HEADER_V2 = "MYRIDE_BKP_V2\n".toByteArray(Charsets.UTF_8)
    private const val FLAG_PLAIN: Byte = 0x00
    private const val FLAG_ENCRYPTED: Byte = 0x01
    private const val SALT_LENGTH = 16
    private const val GCM_IV_LENGTH = 12
    private const val GCM_TAG_LENGTH = 128
    private const val VERIFIER_LENGTH = 16
    private val VERIFIER_PAYLOAD = "MYRIDE_AUTH_TOKEN_V2".toByteArray(Charsets.UTF_8)
    private const val PBKDF2_ITERATIONS = 100_000
    private const val PBKDF2_LEGACY_V2_ITERATIONS = 5_000
    private const val PBKDF2_LEGACY_ITERATIONS = 100_000
    private const val KEY_LENGTH_BITS = 256

    /**
     * Non-draining wrapper around InputStream to prevent CipherInputStream from
     * reading through millions of bytes of attachments to EOF on close during inspection.
     */
    private class NonDrainingInputStream(private val delegate: InputStream) : InputStream() {
        override fun read(): Int = delegate.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
        override fun available(): Int = delegate.available()
        override fun close() {
            // Intentionally NO-OP. Do not delegate close to CipherInputStream,
            // which otherwise drains the entire archive to EOF to verify the AEAD tag.
        }
    }

    // Buffer size for streaming IO
    private const val BUFFER_SIZE = 64 * 1024 // 64 KB

    /**
     * Derives a 256-bit AES key from a user password using PBKDF2WithHmacSHA256.
     */
    private fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int = PBKDF2_ITERATIONS): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(password, salt, iterations, KEY_LENGTH_BITS)
        val keyBytes = factory.generateSecret(spec).encoded
        return SecretKeySpec(keyBytes, "AES")
    }

    private fun computeVerifierToken(secretKey: SecretKeySpec): ByteArray {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(secretKey)
        return mac.doFinal(VERIFIER_PAYLOAD).copyOf(VERIFIER_LENGTH)
    }

    /**
     * Exports all application data (maintenance records, receipts, preferences) into an OutputStream.
     */
    fun createBackup(
        context: Context,
        outputStream: OutputStream,
        password: String? = null,
        onProgress: ((progress: Float, status: String) -> Unit)? = null
    ): Boolean {
        return try {
            onProgress?.invoke(0.05f, "Preparing backup...")
            val isEncrypted = !password.isNullOrBlank()

            // 1. Write Magic Header (V2 format with fast verification token)
            outputStream.write(MAGIC_HEADER_V2)
            outputStream.write(if (isEncrypted) FLAG_ENCRYPTED.toInt() else FLAG_PLAIN.toInt())

            var targetStream: OutputStream = outputStream

            if (isEncrypted) {
                onProgress?.invoke(0.12f, "Securing backup with password...")
                val secureRandom = SecureRandom()
                val salt = ByteArray(SALT_LENGTH).apply { secureRandom.nextBytes(this) }
                val iv = ByteArray(GCM_IV_LENGTH).apply { secureRandom.nextBytes(this) }

                val secretKey = deriveKey(password.toCharArray(), salt, PBKDF2_ITERATIONS)
                val verifierToken = computeVerifierToken(secretKey)

                // Write Salt, IV, and 16-byte Verifier Token in header
                outputStream.write(salt)
                outputStream.write(iv)
                outputStream.write(verifierToken)

                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                val gcmSpec = GCMParameterSpec(GCM_TAG_LENGTH, iv)
                cipher.init(Cipher.ENCRYPT_MODE, secretKey, gcmSpec)

                targetStream = CipherOutputStream(outputStream, cipher)
            }

            // 2. Package into ZIP stream
            val zipOut = ZipOutputStream(BufferedOutputStream(targetStream, BUFFER_SIZE))
            try {
                val maintenanceStore = MaintenanceStore.getInstance(context)
                val serviceRecords = maintenanceStore.records.value
                val receiptsDir = File(context.filesDir, "receipts")
                val receiptFiles = receiptsDir.listFiles()?.filter { it.isFile } ?: emptyList()
                val rideSessions = com.kalaiselvan.ride.logs.RideSessionRecorder.completedSessions.value

                // 2a. Write manifest.json
                onProgress?.invoke(0.20f, "Preparing backup details...")
                val manifest = BackupManifest(
                    backupVersion = 2,
                    createdAtMs = System.currentTimeMillis(),
                    serviceRecordCount = serviceRecords.size,
                    receiptFileCount = receiptFiles.size,
                    rideSessionCount = rideSessions.size,
                    hasSettings = true,
                    hasRides = true,
                    isEncrypted = isEncrypted
                )
                zipOut.putNextEntry(ZipEntry("manifest.json"))
                zipOut.write(manifest.toJsonObject().toString(2).toByteArray(Charsets.UTF_8))
                zipOut.closeEntry()

                // 2b. Write maintenance_records.json
                onProgress?.invoke(0.28f, "Backing up ${serviceRecords.size} service records...")
                val maintenanceFile = File(context.filesDir, "maintenance_records.json")
                if (maintenanceFile.exists()) {
                    zipOut.putNextEntry(ZipEntry("maintenance_records.json"))
                    maintenanceFile.inputStream().buffered().use { input ->
                        input.copyTo(zipOut, BUFFER_SIZE)
                    }
                    zipOut.closeEntry()
                }

                // 2c. Write ride_sessions.json
                onProgress?.invoke(0.35f, "Backing up ${rideSessions.size} ride records...")
                val ridesFile = File(context.filesDir, "ride_sessions.json")
                if (ridesFile.exists()) {
                    zipOut.putNextEntry(ZipEntry("ride_sessions.json"))
                    ridesFile.inputStream().buffered().use { input ->
                        input.copyTo(zipOut, BUFFER_SIZE)
                    }
                    zipOut.closeEntry()
                }

                // 2d. Write receipts directory (images, PDFs)
                val totalReceipts = receiptFiles.size
                receiptFiles.forEachIndexed { idx, file ->
                    val progressFraction = 0.40f + ((idx + 1).toFloat() / totalReceipts.coerceAtLeast(1).toFloat()) * 0.45f
                    onProgress?.invoke(progressFraction, "Backing up attachment ${idx + 1} of $totalReceipts...")
                    zipOut.putNextEntry(ZipEntry("receipts/${file.name}"))
                    file.inputStream().buffered().use { input ->
                        input.copyTo(zipOut, BUFFER_SIZE)
                    }
                    zipOut.closeEntry()
                }

                // 2e. Write preferences.json
                onProgress?.invoke(0.90f, "Backing up app settings, destinations & achievements...")
                val appPrefs = AppPreferences.getInstance(context)
                val prefsJson = appPrefs.exportPreferencesJson()
                zipOut.putNextEntry(ZipEntry("preferences.json"))
                zipOut.write(prefsJson.toString(2).toByteArray(Charsets.UTF_8))
                zipOut.closeEntry()

                onProgress?.invoke(0.95f, "Finalizing backup...")
                zipOut.finish()
                zipOut.flush()
            } finally {
                // Critical: closing zipOut closes BufferedOutputStream and CipherOutputStream,
                // which triggers cipher.doFinal() and writes all encrypted blocks + GCM tag.
                zipOut.close()
            }
            onProgress?.invoke(1.0f, "Backup complete!")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create backup: ${e.message}", e)
            false
        }
    }

    /**
     * Inspects a backup archive header and reads its manifest without fully extracting the archive.
     */
    fun inspectBackup(
        inputStream: InputStream,
        password: String? = null
    ): BackupInspectionResult {
        return try {
            val bufferedIn = BufferedInputStream(inputStream, BUFFER_SIZE)

            // Read magic header
            val magic = ByteArray(MAGIC_HEADER_V2.size)
            if (!readFullyExact(bufferedIn, magic)) {
                return BackupInspectionResult.Error("Not a valid MyRide backup file")
            }
            val isV2 = magic.contentEquals(MAGIC_HEADER_V2)
            val isV1 = magic.contentEquals(MAGIC_HEADER_V1)
            if (!isV2 && !isV1) {
                return BackupInspectionResult.Error("Not a valid MyRide backup file")
            }

            val flag = bufferedIn.read()
            if (flag == -1) {
                return BackupInspectionResult.Error("Truncated MyRide backup header")
            }
            val isEncrypted = (flag == FLAG_ENCRYPTED.toInt())

            var streamToRead: InputStream = bufferedIn

            if (isEncrypted) {
                if (password.isNullOrBlank()) {
                    return BackupInspectionResult.PasswordRequired
                }

                val salt = ByteArray(SALT_LENGTH)
                val iv = ByteArray(GCM_IV_LENGTH)
                if (!readFullyExact(bufferedIn, salt) || !readFullyExact(bufferedIn, iv)) {
                    return BackupInspectionResult.Error("Truncated encrypted backup header")
                }

                val secretKey: SecretKeySpec
                if (isV2) {
                    val expectedToken = ByteArray(VERIFIER_LENGTH)
                    if (!readFullyExact(bufferedIn, expectedToken)) {
                        return BackupInspectionResult.Error("Truncated encrypted backup header")
                    }

                    var key = deriveKey(password.toCharArray(), salt, PBKDF2_ITERATIONS)
                    var computedToken = computeVerifierToken(key)
                    if (!computedToken.contentEquals(expectedToken)) {
                        // Check legacy 5k iteration v2 format
                        val legacyKey = deriveKey(password.toCharArray(), salt, PBKDF2_LEGACY_V2_ITERATIONS)
                        val legacyToken = computeVerifierToken(legacyKey)
                        if (legacyToken.contentEquals(expectedToken)) {
                            key = legacyKey
                        } else {
                            return BackupInspectionResult.InvalidPassword
                        }
                    }
                    secretKey = key
                } else {
                    // Legacy V1 without verifier token
                    secretKey = deriveKey(password.toCharArray(), salt, PBKDF2_LEGACY_ITERATIONS)
                }

                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                val gcmSpec = GCMParameterSpec(GCM_TAG_LENGTH, iv)
                cipher.init(Cipher.DECRYPT_MODE, secretKey, gcmSpec)

                streamToRead = CipherInputStream(bufferedIn, cipher)
            }

            val nonDrainingStream = NonDrainingInputStream(streamToRead)
            val zipIn = ZipInputStream(nonDrainingStream)
            var manifest: BackupManifest? = null
            try {
                var entry: ZipEntry? = zipIn.nextEntry
                while (entry != null) {
                    if (entry.name == "manifest.json") {
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(1024)
                        var count: Int
                        while (zipIn.read(buf).also { count = it } != -1) {
                            out.write(buf, 0, count)
                        }
                        val jsonStr = out.toString(Charsets.UTF_8.name())
                        manifest = BackupManifest.fromJsonObject(JSONObject(jsonStr))
                        break
                    }
                    zipIn.closeEntry()
                    entry = zipIn.nextEntry
                }
            } catch (e: Exception) {
                return if (isEncrypted) {
                    BackupInspectionResult.InvalidPassword
                } else {
                    BackupInspectionResult.Error("Corrupted or unreadable backup archive")
                }
            } finally {
                try { zipIn.close() } catch (_: Exception) {}
                try { bufferedIn.close() } catch (_: Exception) {}
            }

            if (manifest != null) {
                BackupInspectionResult.Success(manifest, isEncrypted)
            } else {
                if (isEncrypted) BackupInspectionResult.InvalidPassword
                else BackupInspectionResult.Error("Backup manifest not found in archive")
            }
        } catch (e: javax.crypto.AEADBadTagException) {
            BackupInspectionResult.InvalidPassword
        } catch (e: Exception) {
            val msg = e.message ?: ""
            if (msg.contains("tag", ignoreCase = true) || msg.contains("cipher", ignoreCase = true) || msg.contains("padding", ignoreCase = true)) {
                BackupInspectionResult.InvalidPassword
            } else {
                BackupInspectionResult.Error("Failed to inspect backup: ${e.message}")
            }
        }
    }

    /**
     * Restores application data from a backup archive stream.
     */
    fun restoreBackup(
        context: Context,
        inputStream: InputStream,
        password: String? = null,
        allowSecuritySettings: Boolean = false,
        onProgress: ((progress: Float, status: String) -> Unit)? = null
    ): RestoreResult {
        return try {
            onProgress?.invoke(0.05f, "Checking backup file...")
            val bufferedIn = BufferedInputStream(inputStream, BUFFER_SIZE)

            // Read magic header
            val magic = ByteArray(MAGIC_HEADER_V2.size)
            if (!readFullyExact(bufferedIn, magic)) {
                return RestoreResult.Error("Not a valid MyRide backup file")
            }
            val isV2 = magic.contentEquals(MAGIC_HEADER_V2)
            val isV1 = magic.contentEquals(MAGIC_HEADER_V1)
            if (!isV2 && !isV1) {
                return RestoreResult.Error("Not a valid MyRide backup file")
            }

            val flag = bufferedIn.read()
            if (flag == -1) {
                return RestoreResult.Error("Truncated MyRide backup header")
            }
            val isEncrypted = (flag == FLAG_ENCRYPTED.toInt())

            var streamToRead: InputStream = bufferedIn

            if (isEncrypted) {
                if (password.isNullOrBlank()) {
                    return RestoreResult.InvalidPassword
                }

                onProgress?.invoke(0.12f, "Unlocking backup...")
                val salt = ByteArray(SALT_LENGTH)
                val iv = ByteArray(GCM_IV_LENGTH)
                if (!readFullyExact(bufferedIn, salt) || !readFullyExact(bufferedIn, iv)) {
                    return RestoreResult.Error("Truncated encrypted backup header")
                }

                val secretKey: SecretKeySpec
                if (isV2) {
                    val expectedToken = ByteArray(VERIFIER_LENGTH)
                    if (!readFullyExact(bufferedIn, expectedToken)) {
                        return RestoreResult.Error("Truncated encrypted backup header")
                    }

                    var key = deriveKey(password.toCharArray(), salt, PBKDF2_ITERATIONS)
                    var computedToken = computeVerifierToken(key)
                    if (!computedToken.contentEquals(expectedToken)) {
                        // Check legacy 5k iteration v2 format
                        val legacyKey = deriveKey(password.toCharArray(), salt, PBKDF2_LEGACY_V2_ITERATIONS)
                        val legacyToken = computeVerifierToken(legacyKey)
                        if (legacyToken.contentEquals(expectedToken)) {
                            key = legacyKey
                        } else {
                            return RestoreResult.InvalidPassword
                        }
                    }
                    secretKey = key
                } else {
                    secretKey = deriveKey(password.toCharArray(), salt, PBKDF2_LEGACY_ITERATIONS)
                }

                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                val gcmSpec = GCMParameterSpec(GCM_TAG_LENGTH, iv)
                cipher.init(Cipher.DECRYPT_MODE, secretKey, gcmSpec)

                streamToRead = CipherInputStream(bufferedIn, cipher)
            }

            val zipIn = ZipInputStream(streamToRead)
            val receiptsDir = File(context.filesDir, "receipts").apply { mkdirs() }

            var serviceRecordsRestored = 0
            var receiptFilesRestored = 0
            var settingsRestored = false
            var pendingSecurityJson: String? = null
            val securitySummary = mutableListOf<String>()
            var ridesRestored = false
            var rideCountRestored = 0
            var parsedManifest: BackupManifest? = null
            var maintenanceSeen = false
            var ridesSeen = false
            val restoredReceiptNames = mutableSetOf<String>()

            try {
                var entry: ZipEntry? = zipIn.nextEntry
                while (entry != null) {
                    val name = entry.name
                    when {
                        name == "manifest.json" -> {
                            val outBytes = ByteArrayOutputStream()
                            zipIn.copyTo(outBytes)
                            try {
                                parsedManifest = BackupManifest.fromJsonObject(JSONObject(outBytes.toString(Charsets.UTF_8.name())))
                            } catch (_: Exception) {}
                        }
                        name == "maintenance_records.json" -> {
                            maintenanceSeen = true
                            onProgress?.invoke(0.35f, "Restoring maintenance log...")
                            val destFile = File(context.filesDir, "maintenance_records.json")
                            val outBytes = ByteArrayOutputStream()
                            zipIn.copyTo(outBytes)
                            val rawJson = outBytes.toString(Charsets.UTF_8.name())
                            try {
                                val arr = JSONArray(rawJson)
                                serviceRecordsRestored = arr.length()
                                // Re-point receipt paths to this installation's filesDir
                                for (i in 0 until arr.length()) {
                                    val obj = arr.getJSONObject(i)
                                    if (obj.has("receiptImagePaths")) {
                                        val paths = obj.getJSONArray("receiptImagePaths")
                                        val normalized = JSONArray()
                                        for (j in 0 until paths.length()) {
                                            val p = paths.getString(j)
                                            val fName = File(p).name
                                            normalized.put(File(receiptsDir, fName).absolutePath)
                                        }
                                        obj.put("receiptImagePaths", normalized)
                                        if (normalized.length() > 0) {
                                            obj.put("receiptImagePath", normalized.getString(0))
                                        }
                                    }
                                }
                                val atomicDest = androidx.core.util.AtomicFile(destFile)
                                var fos: java.io.FileOutputStream? = null
                                try {
                                    val bytes = arr.toString(2).toByteArray(Charsets.UTF_8)
                                    fos = atomicDest.startWrite()
                                    fos.write(bytes)
                                    atomicDest.finishWrite(fos)
                                } catch (e: Exception) {
                                    fos?.let { atomicDest.failWrite(it) }
                                    throw e
                                }
                            } catch (_: Exception) {
                                val atomicDest = androidx.core.util.AtomicFile(destFile)
                                var fos: java.io.FileOutputStream? = null
                                try {
                                    val bytes = rawJson.toByteArray(Charsets.UTF_8)
                                    fos = atomicDest.startWrite()
                                    fos.write(bytes)
                                    atomicDest.finishWrite(fos)
                                } catch (e: Exception) {
                                    fos?.let { atomicDest.failWrite(it) }
                                }
                            }
                        }
                        name == "ride_sessions.json" -> {
                            onProgress?.invoke(0.55f, "Restoring ride history...")
                            val destFile = File(context.filesDir, "ride_sessions.json")
                            val outBytes = ByteArrayOutputStream()
                            zipIn.copyTo(outBytes)
                            val rawJson = outBytes.toString(Charsets.UTF_8.name())
                            val atomicDest = androidx.core.util.AtomicFile(destFile)
                            var fos: java.io.FileOutputStream? = null
                            try {
                                val bytes = rawJson.toByteArray(Charsets.UTF_8)
                                fos = atomicDest.startWrite()
                                fos.write(bytes)
                                atomicDest.finishWrite(fos)
                            } catch (e: Exception) {
                                fos?.let { atomicDest.failWrite(it) }
                            }
                            try {
                                val arr = JSONArray(rawJson)
                                rideCountRestored = arr.length()
                            } catch (_: Exception) {}
                            ridesSeen = true
                            ridesRestored = true
                        }
                        name.startsWith("receipts/") && !entry.isDirectory -> {
                            val fileName = name.removePrefix("receipts/")
                            val destFile = resolveSafeReceiptFile(receiptsDir, fileName)
                            if (destFile != null) {
                                onProgress?.invoke(0.70f, "Restoring attachment: ${destFile.name}...")
                                FileOutputStream(destFile).use { out ->
                                    zipIn.copyTo(out, BUFFER_SIZE)
                                }
                                restoredReceiptNames.add(destFile.name)
                                receiptFilesRestored++
                            } else if (fileName.isNotBlank()) {
                                Log.w(TAG, "Blocked unsafe zip entry path: $name")
                            }
                        }
                        name == "preferences.json" -> {
                            onProgress?.invoke(0.88f, "Restoring preferences, destinations & achievements...")
                            val outBytes = ByteArrayOutputStream()
                            zipIn.copyTo(outBytes)
                            val jsonStr = outBytes.toString(Charsets.UTF_8.name())
                            try {
                                val appPrefs = AppPreferences.getInstance(context)
                                val currentPrefs = appPrefs.userPreferences.value
                                val json = JSONObject(jsonStr)
                                if (!allowSecuritySettings) {
                                    if (json.has("crashEmergencyContacts")) {
                                        val validated = appPrefs.validateContactsJson(json.optString("crashEmergencyContacts", "[]"))
                                        if (validated != null && validated != currentPrefs.crashEmergencyContacts) {
                                            val formatted = formatContactsSummary(validated)
                                            if (formatted.isNotEmpty() || currentPrefs.crashEmergencyContacts != "[]") {
                                                securitySummary.add("Emergency contacts: ${formatted.ifEmpty { "Cleared" }}")
                                            }
                                        }
                                    }
                                    if (json.has("crashDetectionEnabled")) {
                                        val incomingCrash = json.optBoolean("crashDetectionEnabled", false)
                                        if (incomingCrash != currentPrefs.crashDetectionEnabled) {
                                            securitySummary.add("Crash detection: ${if (incomingCrash) "Enabled" else "Disabled"}")
                                        }
                                    }
                                    if (json.has("navSource")) {
                                        val incomingNav = json.optString("navSource", "")
                                        if (incomingNav.isNotBlank() && incomingNav != currentPrefs.navSource.name) {
                                            securitySummary.add("Navigation source: $incomingNav")
                                        }
                                    }
                                    if (json.has("olaMapsApiKey")) {
                                        val incomingKey = json.optString("olaMapsApiKey", "").trim()
                                        if (incomingKey.isNotBlank() && incomingKey != currentPrefs.olaMapsApiKey) {
                                            securitySummary.add("Ola Maps API key")
                                        }
                                    }
                                    if (json.has("simPhoneOverrides")) {
                                        val validatedSim = appPrefs.validateSimOverridesJson(json.optString("simPhoneOverrides", "{}"))
                                        if (validatedSim != null && validatedSim != currentPrefs.simPhoneOverrides) {
                                            val incomingCount = try { JSONObject(validatedSim).length() } catch (_: Exception) { 0 }
                                            if (incomingCount > 0 || currentPrefs.simPhoneOverrides != "{}") {
                                                securitySummary.add("SIM phone overrides ($incomingCount)")
                                            }
                                        }
                                    }
                                    if (securitySummary.isNotEmpty()) {
                                        pendingSecurityJson = json.toString()
                                    }
                                }
                                applyPreferencesJson(context, json, allowSecuritySettings)
                                settingsRestored = true
                            } catch (e: Exception) {
                                Log.e(TAG, "Failed to apply restored preferences: ${e.message}")
                            }
                        }
                    }
                    zipIn.closeEntry()
                    entry = zipIn.nextEntry
                }
            } finally {
                try { zipIn.close() } catch (_: Exception) {}
                try { bufferedIn.close() } catch (_: Exception) {}
            }

            // Clear local records/rides/orphaned receipts if the restored archive's manifest
            // explicitly reflects an empty snapshot (no entries omitted accidentally).
            parsedManifest?.let { manifest ->
                if (!maintenanceSeen && manifest.serviceRecordCount == 0) {
                    File(context.filesDir, "maintenance_records.json").writeText("[]")
                }
                if (!ridesSeen && manifest.hasRides && manifest.rideSessionCount == 0) {
                    File(context.filesDir, "ride_sessions.json").writeText("[]")
                    ridesRestored = true
                }
                if (receiptsDir.exists()) {
                    receiptsDir.listFiles()?.forEach { existing ->
                        if (existing.isFile && !restoredReceiptNames.contains(existing.name)) {
                            existing.delete()
                        }
                    }
                }
            }

            // Refresh maintenance store and ride sessions in memory
            onProgress?.invoke(0.96f, "Reloading data stores...")
            try {
                MaintenanceStore.getInstance(context).loadRecords()
            } catch (e: Exception) {
                Log.w(TAG, "Could not call reload on MaintenanceStore: ${e.message}")
            }
            try {
                com.kalaiselvan.ride.logs.RideSessionRecorder.reloadPersistedSessions(context)
            } catch (e: Exception) {
                Log.w(TAG, "Could not call reload on RideSessionRecorder: ${e.message}")
            }

            onProgress?.invoke(1.0f, "Restore completed!")
            RestoreResult.Success(
                serviceRecordsRestored = serviceRecordsRestored,
                receiptFilesRestored = receiptFilesRestored,
                settingsRestored = settingsRestored,
                ridesRestored = ridesRestored,
                rideCountRestored = rideCountRestored,
                securitySummary = securitySummary,
                pendingSecurityJson = pendingSecurityJson
            )
        } catch (e: javax.crypto.AEADBadTagException) {
            RestoreResult.InvalidPassword
        } catch (e: Exception) {
            val msg = e.message ?: ""
            if (msg.contains("tag", ignoreCase = true) || msg.contains("cipher", ignoreCase = true)) {
                RestoreResult.InvalidPassword
            } else {
                RestoreResult.Error("Failed to restore backup: ${e.message}")
            }
        }
    }

    private fun applyPreferencesJson(context: Context, json: JSONObject, allowSecuritySettings: Boolean = false) {
        val appPrefs = AppPreferences.getInstance(context)
        appPrefs.applyBackupPreferences(json, allowSecuritySettings = allowSecuritySettings)
    }

    /**
     * Executes an automatic backup to a user-selected SAF DocumentTree folder.
     */
    fun performAutoBackupToDirectory(
        context: Context,
        treeUri: Uri,
        password: String? = null
    ): Boolean {
        return try {
            val rootDoc = DocumentFile.fromTreeUri(context, treeUri)
            if (rootDoc == null || !rootDoc.canWrite()) {
                Log.w(TAG, "Cannot write to selected backup tree URI: $treeUri")
                return false
            }

            val fileName = "MyRide_Backup_Auto.myride"
            val existing = rootDoc.findFile(fileName)
            val targetDoc = existing ?: rootDoc.createFile("application/octet-stream", fileName)
            if (targetDoc == null) {
                Log.w(TAG, "Failed to create auto-backup document in folder")
                return false
            }

            context.contentResolver.openOutputStream(targetDoc.uri, "wt")?.use { out ->
                createBackup(context, out, password)
            } ?: false
        } catch (e: Exception) {
            Log.e(TAG, "performAutoBackupToDirectory failed: ${e.message}", e)
            false
        }
    }

    internal fun resolveSafeReceiptFile(receiptsDir: File, fileName: String): File? {
        if (fileName.isBlank()) return null
        val destFile = File(receiptsDir, fileName)
        val baseCanonical = receiptsDir.canonicalPath.let {
            if (it.endsWith(File.separator)) it else it + File.separator
        }
        return if (destFile.canonicalPath.startsWith(baseCanonical)) destFile else null
    }

    private fun readFullyExact(stream: InputStream, buffer: ByteArray): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val read = stream.read(buffer, offset, buffer.size - offset)
            if (read == -1) return false
            offset += read
        }
        return true
    }

    private fun formatContactsSummary(contactsJson: String): String {
        return try {
            val arr = JSONArray(contactsJson)
            (0 until arr.length()).mapNotNull { i ->
                val obj = arr.optJSONObject(i)
                if (obj != null) {
                    val name = obj.optString("name", "").trim()
                    val num = obj.optString("number", "").trim()
                    when {
                        num.isBlank() -> null
                        name.isNotBlank() -> "$name ($num)"
                        else -> num
                    }
                } else {
                    arr.optString(i, "").trim().takeIf { it.isNotBlank() }
                }
            }.joinToString(", ")
        } catch (_: Exception) {
            ""
        }
    }
}
