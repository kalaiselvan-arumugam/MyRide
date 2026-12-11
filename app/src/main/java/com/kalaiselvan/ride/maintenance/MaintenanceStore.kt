package com.kalaiselvan.ride.maintenance

import android.content.Context
import com.kalaiselvan.ride.logs.LogStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import com.kalaiselvan.ride.preferences.SpeedUnit
import com.kalaiselvan.ride.utils.UnitConversions
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

data class MaintenanceStatus(
    val hasActiveReminder: Boolean,
    val isOverdue: Boolean,
    val isWarning: Boolean,
    val remainingKm: Double?,
    val remainingDays: Int?,
    val targetOdoKm: Double?,
    val targetDateFormatted: String?,
    val statusText: String
)

class MaintenanceStore private constructor(private val context: Context) {

    private val file = File(context.filesDir, "maintenance_records.json")
    private val receiptsDir = File(context.filesDir, "receipts").apply { mkdirs() }

    private val _records = MutableStateFlow<List<ServiceRecord>>(emptyList())
    val records: StateFlow<List<ServiceRecord>> = _records.asStateFlow()
    private val ioScope = CoroutineScope(Dispatchers.IO)

    init {
        loadRecords()
    }

    fun loadRecords() {
        val atomicFile = androidx.core.util.AtomicFile(file)
        if (!file.exists()) {
            _records.value = emptyList()
            return
        }
        try {
            val jsonStr = atomicFile.openRead().use { stream ->
                stream.bufferedReader(Charsets.UTF_8).readText()
            }
            val array = JSONArray(jsonStr)
            val list = mutableListOf<ServiceRecord>()
            for (i in 0 until array.length()) {
                list.add(ServiceRecord.fromJsonObject(array.getJSONObject(i)))
            }
            list.sortByDescending { it.serviceDateMs }
            _records.value = list
        } catch (e: Exception) {
            LogStore.logEvent("Failed to load maintenance records: ${e.message}")
            _records.value = emptyList()
        }
    }

    private fun saveRecords() {
        val snapshot = _records.value
        ioScope.launch {
            val atomicFile = androidx.core.util.AtomicFile(file)
            var stream: java.io.FileOutputStream? = null
            try {
                val array = JSONArray()
                snapshot.forEach { array.put(it.toJsonObject()) }
                val bytes = array.toString(2).toByteArray(Charsets.UTF_8)
                stream = atomicFile.startWrite()
                stream.write(bytes)
                atomicFile.finishWrite(stream)
            } catch (e: Exception) {
                LogStore.logEvent("Failed to save maintenance records: ${e.message}")
                stream?.let { atomicFile.failWrite(it) }
            }
        }
    }

    fun addRecord(record: ServiceRecord) {
        // When a new service record is logged, any older records' reminders are fulfilled/superseded
        val recordsWithoutCurrent = _records.value.filter { it.id != record.id }
        val updatedList = recordsWithoutCurrent.map { older ->
            if (older.reminderEnabled && (older.serviceDateMs <= record.serviceDateMs || (older.nextServiceOdoKm != null && older.nextServiceOdoKm <= record.odoKm))) {
                older.copy(reminderEnabled = false)
            } else {
                older
            }
        } + record
        _records.value = updatedList.sortedByDescending { it.serviceDateMs }
        saveRecords()
        LogStore.logEvent("Maintenance: Added service record for ${record.odoKm} KM")
        MaintenanceReminderNotifier.cancelReminderNotifications(context)
        MaintenanceReminderNotifier.scheduleNextDateAlarm(context)
        triggerAutoBackup()
    }

    fun updateRecord(record: ServiceRecord) {
        val updated = _records.value.map { if (it.id == record.id) record else it }.sortedByDescending { it.serviceDateMs }
        _records.value = updated
        saveRecords()
        LogStore.logEvent("Maintenance: Updated service record ${record.id}")
        MaintenanceReminderNotifier.cancelReminderNotifications(context)
        MaintenanceReminderNotifier.scheduleNextDateAlarm(context)
        triggerAutoBackup()
    }

    fun deleteRecord(id: String) {
        val rec = _records.value.firstOrNull { it.id == id }
        rec?.receiptImagePaths?.forEach { path ->
            try { File(path).delete() } catch (_: Exception) {}
        }
        _records.value = _records.value.filter { it.id != id }
        saveRecords()
        LogStore.logEvent("Maintenance: Deleted service record $id")
        MaintenanceReminderNotifier.scheduleNextDateAlarm(context)
        triggerAutoBackup()
    }

    fun saveReceiptImage(inputStream: InputStream, extension: String = "jpg"): String {
        val fileName = "receipt_${System.currentTimeMillis()}_${(100..999).random()}.$extension"
        val destFile = File(receiptsDir, fileName)
        FileOutputStream(destFile).use { out ->
            inputStream.copyTo(out)
        }
        return destFile.absolutePath
    }

    fun createReceiptTempFile(): File {
        return File(receiptsDir, "camera_receipt_${System.currentTimeMillis()}_${(100..999).random()}.jpg")
    }

    fun getActiveReminder(): ServiceRecord? {
        val latestOdo = _records.value.maxOfOrNull { it.odoKm } ?: 0.0
        return _records.value.firstOrNull {
            it.reminderEnabled &&
            (it.nextServiceDateMs != null || it.nextServiceOdoKm != null) &&
            (it.nextServiceOdoKm == null || it.nextServiceOdoKm > latestOdo)
        }
    }

    fun getStatus(currentOdo: Double, speedUnit: SpeedUnit = SpeedUnit.KMH): MaintenanceStatus {
        return computeStatus(getActiveReminder(), currentOdo, speedUnit)
    }

    private fun triggerAutoBackup() {
        try {
            val appPrefs = com.kalaiselvan.ride.preferences.AppPreferences.getInstance(context)
            val prefs = appPrefs.userPreferences.value
            if (prefs.autoBackupEnabled && prefs.autoBackupFolderUri.isNotBlank()) {
                val (canProceed, password) = com.kalaiselvan.ride.backup.BackupScheduler.resolveBackupPassword(appPrefs)
                if (!canProceed) {
                    LogStore.logEvent("MaintenanceStore: encryption enabled without a stored password; skipping auto-backup")
                    return
                }
                val uri = android.net.Uri.parse(prefs.autoBackupFolderUri)
                CoroutineScope(Dispatchers.IO).launch {
                    val success = com.kalaiselvan.ride.backup.BackupManager.performAutoBackupToDirectory(
                        context,
                        uri,
                        password
                    )
                    if (success) {
                        appPrefs.setLastBackupTimestamp(System.currentTimeMillis())
                        LogStore.logEvent("Auto-backup synced to ${prefs.autoBackupFolderName}")
                    } else {
                        LogStore.logEvent("Auto-backup failed for folder ${prefs.autoBackupFolderName}")
                    }
                }
            }
        } catch (e: Exception) {
            LogStore.logEvent("Auto-backup error: ${e.message}")
        }
    }

    companion object {
        @Volatile
        private var INSTANCE: MaintenanceStore? = null

        fun getInstance(context: Context): MaintenanceStore {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: MaintenanceStore(context.applicationContext).also { INSTANCE = it }
            }
        }

        internal fun computeStatus(
            active: ServiceRecord?,
            currentOdo: Double,
            speedUnit: SpeedUnit = SpeedUnit.KMH,
            nowMs: Long = System.currentTimeMillis()
        ): MaintenanceStatus {
            if (active == null) {
                return MaintenanceStatus(
                    hasActiveReminder = false,
                    isOverdue = false,
                    isWarning = false,
                    remainingKm = null,
                    remainingDays = null,
                    targetOdoKm = null,
                    targetDateFormatted = null,
                    statusText = "No upcoming service scheduled"
                )
            }

            val targetOdo = active.nextServiceOdoKm
            val targetDate = active.nextServiceDateMs
            val targetDateStr = active.formattedNextServiceDate

            val remainingKm = if (targetOdo != null && targetOdo > 0 && currentOdo > 0) targetOdo - currentOdo else null
            val remainingDays = if (targetDate != null && targetDate > 0) {
                val diffMs = targetDate - nowMs
                Math.floorDiv(diffMs, 1000L * 60 * 60 * 24).toInt()
            } else null

            val isDistOverdue = remainingKm != null && remainingKm <= 0.0
            val isDateOverdue = remainingDays != null && remainingDays < 0
            val isOverdue = isDistOverdue || isDateOverdue

            val isDistWarning = remainingKm != null && remainingKm in 0.0..500.0
            val isDateWarning = remainingDays != null && remainingDays in 0..15
            val isWarning = isDistWarning || isDateWarning

            val distUnit = if (speedUnit == SpeedUnit.MPH) "MI" else "KM"
            val remainingDisplay = remainingKm?.let {
                if (speedUnit == SpeedUnit.MPH) UnitConversions.kmToMiles(it) else it
            }

            val statusText = when {
                isOverdue -> {
                    if (isDistOverdue && isDateOverdue) "Service Overdue by ${String.format(java.util.Locale.US, "%.0f", -remainingDisplay!!)} $distUnit & ${kotlin.math.abs(remainingDays)} Days"
                    else if (isDistOverdue) "Service Overdue by ${String.format(java.util.Locale.US, "%.0f", -remainingDisplay!!)} $distUnit"
                    else "Service Overdue by ${kotlin.math.abs(remainingDays!!)} Days"
                }
                isWarning -> {
                    if (isDistWarning && isDateWarning) "Due Soon in ${String.format(java.util.Locale.US, "%.0f", remainingDisplay!!)} $distUnit or $remainingDays Days"
                    else if (isDistWarning) "Due Soon in ${String.format(java.util.Locale.US, "%.0f", remainingDisplay!!)} $distUnit"
                    else "Due Soon in $remainingDays Days"
                }
                else -> {
                    if (remainingDisplay != null && remainingDays != null) "Next Service in ${String.format(java.util.Locale.US, "%.0f", remainingDisplay)} $distUnit or $remainingDays Days"
                    else if (remainingDisplay != null) "Next Service in ${String.format(java.util.Locale.US, "%.0f", remainingDisplay)} $distUnit"
                    else if (remainingDays != null) "Next Service in $remainingDays Days"
                    else "Service scheduled"
                }
            }

            return MaintenanceStatus(
                hasActiveReminder = true,
                isOverdue = isOverdue,
                isWarning = isWarning,
                remainingKm = remainingKm,
                remainingDays = remainingDays,
                targetOdoKm = targetOdo,
                targetDateFormatted = targetDateStr,
                statusText = statusText
            )
        }
    }
}
