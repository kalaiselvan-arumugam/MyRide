package com.kalaiselvan.ride.ui.screens

import android.Manifest
import android.app.DatePickerDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import com.kalaiselvan.ride.maintenance.MaintenanceStatus
import com.kalaiselvan.ride.maintenance.MaintenanceStore
import com.kalaiselvan.ride.maintenance.ServiceRecord
import com.kalaiselvan.ride.preferences.SpeedUnit
import com.kalaiselvan.ride.telemetry.TelemetryState
import com.kalaiselvan.ride.utils.UnitConversions
import com.kalaiselvan.ride.theme.*
import com.kalaiselvan.ride.ui.components.CustomDatePickerDialog
import com.kalaiselvan.ride.ui.components.FlatIcon
import com.kalaiselvan.ride.ui.components.FlatIconType
import com.kalaiselvan.ride.ui.theme.neumorphicInner
import com.kalaiselvan.ride.ui.theme.neumorphicOuter
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

@Composable
fun MaintenanceScreen(
    telemetry: TelemetryState,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val store = remember { MaintenanceStore.getInstance(context) }
    val records by store.records.collectAsState()

    val speedUnit = telemetry.speedUnit
    val currentOdo = telemetry.currentOdo
    val status = remember(records, currentOdo, speedUnit) { store.getStatus(currentOdo, speedUnit) }

    var editingRecord by remember { mutableStateOf<ServiceRecord?>(null) }
    var isCreatingNew by remember { mutableStateOf(false) }
    var viewingReceiptPaths by remember { mutableStateOf<List<String>?>(null) }
    var recordToDelete by remember { mutableStateOf<ServiceRecord?>(null) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(BgDark)
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // ── 1. Next Service Status Banner ──────────────────────────────
            item {
                NextServiceStatusCard(status = status, currentOdo = currentOdo, speedUnit = speedUnit)
            }

            // ── 2. Service History Section Header ───────────────────────────
            item {
                Text(
                    text = "SERVICE HISTORY (${records.size})",
                    color = TextMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp,
                    modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
                )
            }

            // ── 3. Service History Cards ────────────────────────────────────
            if (records.isEmpty()) {
                item {
                    EmptyHistoryPlaceholder(onAddClick = { isCreatingNew = true })
                }
            } else {
                items(records, key = { it.id }) { record ->
                    ServiceRecordCard(
                        record = record,
                        speedUnit = speedUnit,
                        onViewReceipts = { viewingReceiptPaths = it },
                        onEdit = { editingRecord = record },
                        onDelete = { recordToDelete = record }
                    )
                }
            }

            item {
                Spacer(modifier = Modifier.height(72.dp))
            }
        }

        // ── Floating Circular Button to Log Service Record ───────────────
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 20.dp, bottom = 20.dp)
                .size(56.dp)
                .clip(CircleShape)
                .background(AccentGreen)
                .clickable { isCreatingNew = true },
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "+",
                color = Color.Black,
                fontSize = 32.sp,
                fontWeight = FontWeight.ExtraBold,
                textAlign = TextAlign.Center,
                modifier = Modifier.offset(y = (-1).dp)
            )
        }

        // ── Dialog: Add / Edit Service Record ───────────────────────────────
        if (isCreatingNew || editingRecord != null) {
            ServiceRecordFormDialog(
                initialRecord = editingRecord,
                existingRecords = records,
                currentBikeOdo = currentOdo,
                onDismiss = {
                    isCreatingNew = false
                    editingRecord = null
                },
                onSave = { record ->
                    if (editingRecord != null) {
                        store.updateRecord(record)
                        Toast.makeText(context, "Service record updated", Toast.LENGTH_SHORT).show()
                    } else {
                        store.addRecord(record)
                        Toast.makeText(context, "Service record logged", Toast.LENGTH_SHORT).show()
                    }
                    isCreatingNew = false
                    editingRecord = null
                }
            )
        }

        // ── Dialog: Full Screen Receipt Viewer ──────────────────────────────
        if (!viewingReceiptPaths.isNullOrEmpty()) {
            FullScreenReceiptDialog(
                imagePaths = viewingReceiptPaths!!,
                onDismiss = { viewingReceiptPaths = null }
            )
        }

        // ── Dialog: Confirm Delete ──────────────────────────────────────────
        if (recordToDelete != null) {
            AlertDialog(
                onDismissRequest = { recordToDelete = null },
                containerColor = BgCard,
                title = { Text("Delete Service Record?", color = TextMain, fontWeight = FontWeight.Bold) },
                text = { Text("Are you sure you want to delete this maintenance entry? Any attached receipts (photos/PDFs) will also be removed.", color = TextMuted) },
                confirmButton = {
                    TextButton(onClick = {
                        recordToDelete?.let { store.deleteRecord(it.id) }
                        recordToDelete = null
                        Toast.makeText(context, "Record deleted", Toast.LENGTH_SHORT).show()
                    }) {
                        Text("Delete", color = RpmRed, fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { recordToDelete = null }) {
                        Text("Cancel", color = TextMuted)
                    }
                }
            )
        }
    }
}

@Composable
private fun NextServiceStatusCard(
    status: MaintenanceStatus,
    currentOdo: Double,
    speedUnit: SpeedUnit
) {
    val distUnit = if (speedUnit == SpeedUnit.MPH) "MI" else "KM"
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .neumorphicOuter(cornerRadius = 20.dp, blurRadius = 10.dp)
            .padding(18.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "NEXT SERVICE STATUS",
                    color = TextMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp
                )

                if (status.hasActiveReminder) {
                    Text(
                        text = "Service scheduled",
                        color = AccentGreen,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Text(
                text = status.statusText,
                color = TextMain,
                fontSize = 18.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.5.sp
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                if (status.targetOdoKm != null && status.targetOdoKm > 0) {
                    val targetDisplay = if (speedUnit == SpeedUnit.MPH) UnitConversions.kmToMiles(status.targetOdoKm) else status.targetOdoKm
                    Column(modifier = Modifier.weight(1f)) {
                        Text("TARGET ODO", color = TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        Text(
                            text = "${String.format(Locale.US, "%.0f", targetDisplay)} $distUnit",
                            color = TextMain,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                if (status.targetDateFormatted != null) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("TARGET DATE", color = TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        Text(
                            text = status.targetDateFormatted,
                            color = TextMain,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                if (currentOdo > 0) {
                    val currentDisplay = if (speedUnit == SpeedUnit.MPH) UnitConversions.kmToMiles(currentOdo) else currentOdo
                    Column(modifier = Modifier.weight(1f)) {
                        Text("CURRENT ODO", color = TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        Text(
                            text = "${String.format(Locale.US, "%.0f", currentDisplay)} $distUnit",
                            color = AccentGreen,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ServiceRecordCard(
    record: ServiceRecord,
    speedUnit: SpeedUnit,
    onViewReceipts: (List<String>) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val distUnit = if (speedUnit == SpeedUnit.MPH) "MI" else "KM"
    val odoDisplay = if (speedUnit == SpeedUnit.MPH) UnitConversions.kmToMiles(record.odoKm) else record.odoKm
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .neumorphicOuter(cornerRadius = 18.dp, blurRadius = 8.dp)
            .padding(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // Metrics Row with explicit labels: SERVICE DATE, ODO, COST
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                // Column 1: SERVICE DATE
                Column(modifier = Modifier.weight(1.15f)) {
                    Text(
                        text = "SERVICE DATE",
                        color = TextMuted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.5.sp
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        FlatIcon(FlatIconType.CALENDAR, tint = TextMuted, size = 11.dp)
                        Text(
                            text = record.formattedServiceDate,
                            color = TextMain,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                    }
                }

                // Column 2: ODO
                Column(modifier = Modifier.weight(0.9f)) {
                    Text(
                        text = "ODO",
                        color = TextMuted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.5.sp
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "${String.format(Locale.US, "%.0f", odoDisplay)} $distUnit",
                        color = AccentGreen,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                // Column 3: COST
                Column(
                    modifier = Modifier.weight(0.95f),
                    horizontalAlignment = Alignment.End
                ) {
                    Text(
                        text = "COST",
                        color = TextMuted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.5.sp
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "${record.currency}${String.format(Locale.US, "%.0f", record.totalCost)}",
                        color = TextMain,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
            }

            if (record.notes.isNotBlank()) {
                Text(
                    text = record.notes,
                    color = TextMuted,
                    fontSize = 12.sp,
                    maxLines = 2,
                    lineHeight = 16.sp
                )
            }

            // Receipt Attachment Button (No Thumbnail) & Edit/Delete Icons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Receipt / Document Preview Button (Without Thumbnail)
                val validReceiptPaths = remember(record.receiptImagePaths) {
                    record.receiptImagePaths.filter { File(it).exists() }
                }
                if (validReceiptPaths.isNotEmpty()) {
                    val isSinglePdf = validReceiptPaths.size == 1 && validReceiptPaths.first().endsWith(".pdf", ignoreCase = true)
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(ChipBg)
                            .border(1.dp, ChipBorder, RoundedCornerShape(10.dp))
                            .clickable { onViewReceipts(validReceiptPaths) }
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FlatIcon(
                            type = FlatIconType.FOLDER,
                            tint = if (isSinglePdf) RpmRed else BluetoothBlue,
                            size = 13.dp
                        )
                        Text(
                            text = when {
                                validReceiptPaths.size == 1 && isSinglePdf -> "View PDF"
                                validReceiptPaths.size == 1 -> "View Receipt"
                                else -> "View Receipts (${validReceiptPaths.size})"
                            },
                            color = if (isSinglePdf) RpmRed else BluetoothBlue,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                } else {
                    Text(
                        text = "No receipts attached",
                        color = TextMuted.copy(alpha = 0.6f),
                        fontSize = 11.sp,
                        fontStyle = androidx.compose.ui.text.font.FontStyle.Italic
                    )
                }

                // Edit / Delete Action Icons
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(ChipBg)
                            .border(1.dp, ChipBorder, RoundedCornerShape(8.dp))
                            .clickable { onEdit() },
                        contentAlignment = Alignment.Center
                    ) {
                        FlatIcon(
                            type = FlatIconType.EDIT,
                            tint = TextMuted,
                            size = 14.dp
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(ChipBg)
                            .border(1.dp, ChipBorder, RoundedCornerShape(8.dp))
                            .clickable { onDelete() },
                        contentAlignment = Alignment.Center
                    ) {
                        FlatIcon(
                            type = FlatIconType.TRASH,
                            tint = RpmRed.copy(alpha = 0.85f),
                            size = 14.dp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyHistoryPlaceholder(onAddClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .neumorphicOuter(cornerRadius = 20.dp, blurRadius = 8.dp)
            .padding(32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            FlatIcon(FlatIconType.WRENCH, tint = AccentGreen, size = 42.dp)
            Text(
                text = "No Service Records Yet",
                color = TextMain,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Keep track of your bike's maintenance, attach receipts, and get notified before your next service.",
                color = TextMuted,
                fontSize = 13.sp,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                lineHeight = 18.sp
            )
            Spacer(modifier = Modifier.height(4.dp))
            Button(
                onClick = onAddClick,
                colors = ButtonDefaults.buttonColors(containerColor = AccentGreen, contentColor = Color.Black),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("+ Log First Service Record", fontWeight = FontWeight.Bold)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ServiceRecordFormDialog(
    initialRecord: ServiceRecord?,
    existingRecords: List<ServiceRecord>,
    currentBikeOdo: Double,
    onDismiss: () -> Unit,
    onSave: (ServiceRecord) -> Unit
) {
    val context = LocalContext.current
    val store = remember { MaintenanceStore.getInstance(context) }
    val appPrefs = remember { com.kalaiselvan.ride.preferences.AppPreferences.getInstance(context) }
    val userPrefs by appPrefs.userPreferences.collectAsState()

    val speedUnit = userPrefs.speedUnit
    val isMph = speedUnit == SpeedUnit.MPH
    val distUnit = if (isMph) "MI" else "KM"
    fun toDisplayDist(km: Double): Double = if (isMph) UnitConversions.kmToMiles(km) else km
    fun toStorageKm(displayDist: Double): Double = if (isMph) UnitConversions.milesToKm(displayDist) else displayDist

    var serviceDateMs by remember { mutableStateOf(initialRecord?.serviceDateMs ?: System.currentTimeMillis()) }
    var odoText by remember {
        mutableStateOf(
            if (initialRecord != null) String.format(Locale.US, "%.0f", toDisplayDist(initialRecord.odoKm))
            else if (currentBikeOdo > 0) String.format(Locale.US, "%.0f", toDisplayDist(currentBikeOdo))
            else ""
        )
    }
    var costText by remember {
        mutableStateOf(if (initialRecord != null) String.format(Locale.US, "%.0f", initialRecord.totalCost) else "")
    }
    var currency by remember { mutableStateOf(initialRecord?.currency ?: userPrefs.preferredCurrency) }
    var notes by remember { mutableStateOf(initialRecord?.notes ?: "") }
    var receiptPaths by remember { mutableStateOf(initialRecord?.receiptImagePaths ?: emptyList()) }

    // Next service reminder targets
    var nextOdoText by remember {
        mutableStateOf(
            if (initialRecord?.nextServiceOdoKm != null) String.format(Locale.US, "%.0f", toDisplayDist(initialRecord.nextServiceOdoKm))
            else {
                val base = (odoText.toDoubleOrNull() ?: toDisplayDist(currentBikeOdo)).takeIf { it > 0 } ?: 0.0
                val defaultInterval = if (isMph) 4000.0 else 6000.0
                if (base > 0) String.format(Locale.US, "%.0f", base + defaultInterval) else ""
            }
        )
    }
    var nextDateMs by remember {
        mutableStateOf(
            initialRecord?.nextServiceDateMs ?: Calendar.getInstance().apply { add(Calendar.MONTH, 6) }.timeInMillis
        )
    }
    var reminderEnabled by remember { mutableStateOf(initialRecord?.reminderEnabled ?: true) }

    // Validation against other service records
    val otherRecords = remember(existingRecords, initialRecord) {
        existingRecords.filter { it.id != initialRecord?.id }
    }
    val maxPastOdoDisplay = remember(otherRecords, serviceDateMs, isMph) {
        val raw = otherRecords.filter { it.serviceDateMs <= serviceDateMs }.maxOfOrNull { it.odoKm } ?: 0.0
        toDisplayDist(raw)
    }
    val minFutureOdoDisplay = remember(otherRecords, serviceDateMs, isMph) {
        otherRecords.filter { it.serviceDateMs > serviceDateMs }.minOfOrNull { it.odoKm }?.let { toDisplayDist(it) }
    }

    val currentOdoValue = odoText.toDoubleOrNull() ?: 0.0
    val odoError: String? = when {
        odoText.isNotBlank() && currentOdoValue <= 0.0 ->
            "ODO must be greater than 0 $distUnit"
        odoText.isNotBlank() && maxPastOdoDisplay > 0.0 && currentOdoValue < kotlin.math.floor(maxPastOdoDisplay) ->
            "ODO cannot be less than previous record (${maxPastOdoDisplay.toInt()} $distUnit)"
        odoText.isNotBlank() && minFutureOdoDisplay != null && currentOdoValue > kotlin.math.ceil(minFutureOdoDisplay) ->
            "ODO cannot be greater than subsequent record (${minFutureOdoDisplay.toInt()} $distUnit)"
        else -> null
    }

    val nextOdoValue = nextOdoText.toDoubleOrNull() ?: 0.0
    val nextOdoError: String? = if (!reminderEnabled) null else when {
        nextOdoText.isNotBlank() && nextOdoValue <= 0.0 ->
            "Target ODO must be greater than 0 $distUnit"
        nextOdoText.isNotBlank() && currentOdoValue > 0.0 && nextOdoValue <= currentOdoValue ->
            "Target ODO must be greater than current ODO (${currentOdoValue.toInt()} $distUnit)"
        else -> null
    }

    val nextDateError: String? = if (!reminderEnabled) null else when {
        nextDateMs <= serviceDateMs ->
            "Target date must be after service date"
        else -> null
    }

    // Camera Capture setup
    var tempCameraFile by remember { mutableStateOf<File?>(null) }
    var tempCameraUri by remember { mutableStateOf<Uri?>(null) }

    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        if (success && tempCameraFile != null) {
            receiptPaths = receiptPaths + tempCameraFile!!.absolutePath
            Toast.makeText(context, "Receipt photo captured", Toast.LENGTH_SHORT).show()
        }
    }

    val documentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            val newPaths = mutableListOf<String>()
            for (uri in uris) {
                try {
                    val ext = getFileExtension(context, uri)
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        val saved = store.saveReceiptImage(stream, extension = ext)
                        newPaths.add(saved)
                    }
                } catch (e: Exception) {
                    Toast.makeText(context, "Failed to load document: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
            if (newPaths.isNotEmpty()) {
                receiptPaths = receiptPaths + newPaths
                Toast.makeText(context, "${newPaths.size} document(s) attached", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun launchCamera() {
        try {
            val file = store.createReceiptTempFile()
            tempCameraFile = file
            val uri = FileProvider.getUriForFile(context, "com.kalaiselvan.ride.fileprovider", file)
            tempCameraUri = uri
            cameraLauncher.launch(uri)
        } catch (e: Exception) {
            Toast.makeText(context, "Camera launch error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            launchCamera()
        } else {
            Toast.makeText(context, "Camera permission is required to capture receipts", Toast.LENGTH_SHORT).show()
        }
    }

    var showServiceDatePicker by remember { mutableStateOf(false) }
    var showTargetDatePicker by remember { mutableStateOf(false) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .background(Color.Black.copy(alpha = 0.75f))
                .padding(16.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.92f)
                    .clip(RoundedCornerShape(24.dp))
                    .background(BgCard)
                    .border(1.dp, ChipBorder, RoundedCornerShape(24.dp))
                    .padding(20.dp)
            ) {
                // Modal Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (initialRecord != null) "EDIT SERVICE RECORD" else "LOG SERVICE RECORD",
                        color = TextMain,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 1.sp
                    )
                    Text(
                        text = "✕",
                        color = TextMuted,
                        fontSize = 18.sp,
                        modifier = Modifier
                            .clickable { onDismiss() }
                            .padding(6.dp)
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Scrollable Form Body
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    // Service Date Picker Row
                    FormSectionLabel("SERVICE DATE")
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(DialTrackBg)
                            .border(1.dp, ChipBorder, RoundedCornerShape(12.dp))
                            .clickable { showServiceDatePicker = true }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = SimpleDateFormat("dd MMMM, yyyy", Locale.getDefault()).format(Date(serviceDateMs)),
                            color = TextMain,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(text = "Change", color = BluetoothBlue, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            FlatIcon(FlatIconType.CALENDAR, tint = BluetoothBlue, size = 13.dp)
                        }
                    }

                    // Odometer & Total Cost in 2 columns
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(modifier = Modifier.weight(1f)) {
                            FormSectionLabel("ODOMETER (ODO)")
                            OutlinedTextField(
                                value = odoText,
                                onValueChange = { odoText = it },
                                placeholder = { Text("e.g. 6200", color = TextMuted) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                isError = odoError != null && odoText.isNotBlank(),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = if (odoError != null && odoText.isNotBlank()) RpmRed else AccentGreen,
                                    unfocusedBorderColor = if (odoError != null && odoText.isNotBlank()) RpmRed else Color(0xFF2A313C),
                                    errorBorderColor = RpmRed,
                                    focusedTextColor = TextMain,
                                    unfocusedTextColor = TextMain
                                ),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                            if (odoError != null && odoText.isNotBlank()) {
                                Text(
                                    text = odoError,
                                    color = RpmRed,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(start = 2.dp, top = 3.dp)
                                )
                            }
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            FormSectionLabel("TOTAL COST")
                            OutlinedTextField(
                                value = costText,
                                onValueChange = { costText = it },
                                placeholder = { Text("e.g. 4850", color = TextMuted) },
                                leadingIcon = { Text(currency, color = TextMain, fontWeight = FontWeight.Bold) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = AccentGreen,
                                    unfocusedBorderColor = Color(0xFF2A313C),
                                    focusedTextColor = TextMain,
                                    unfocusedTextColor = TextMain
                                ),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }

                    // Service Notes / Work description
                    FormSectionLabel("WORK PERFORMED & PARTS")
                    OutlinedTextField(
                        value = notes,
                        onValueChange = { notes = it },
                        placeholder = { Text("e.g. Motul 300V oil, OEM filter, chain cleaning & lube", color = TextMuted) },
                        maxLines = 3,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = AccentGreen,
                            unfocusedBorderColor = Color(0xFF2A313C),
                            focusedTextColor = TextMain,
                            unfocusedTextColor = TextMain
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    // ── RECEIPT ATTACHMENTS SECTION ──────────────────────────
                    FormSectionLabel("ATTACHMENTS & RECEIPTS (${receiptPaths.size})")
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(DialTrackBg)
                            .border(1.dp, ChipBorder, RoundedCornerShape(14.dp))
                            .padding(12.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (receiptPaths.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    receiptPaths.forEachIndexed { index, path ->
                                        val isPdf = path.endsWith(".pdf", ignoreCase = true)
                                        val fileName = File(path).name
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(ChipBg)
                                                .border(1.dp, ChipBorder, RoundedCornerShape(8.dp))
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                modifier = Modifier.weight(1f)
                                            ) {
                                                FlatIcon(
                                                    FlatIconType.FOLDER,
                                                    tint = if (isPdf) RpmRed else BluetoothBlue,
                                                    size = 14.dp
                                                )
                                                Column {
                                                    Text(
                                                        text = "Attachment #${index + 1} (${if (isPdf) "PDF" else "Image"})",
                                                        color = TextMain,
                                                        fontSize = 12.sp,
                                                        fontWeight = FontWeight.Bold
                                                    )
                                                    Text(
                                                        text = fileName,
                                                        color = TextMuted,
                                                        fontSize = 10.sp,
                                                        maxLines = 1
                                                    )
                                                }
                                            }

                                            IconButton(
                                                onClick = {
                                                    receiptPaths = receiptPaths.toMutableList().apply { removeAt(index) }
                                                },
                                                modifier = Modifier.size(28.dp)
                                            ) {
                                                Text(
                                                    text = "✕",
                                                    color = RpmRed,
                                                    fontSize = 14.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                            launchCamera()
                                        } else {
                                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                        }
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TextMain),
                                    border = BorderStroke(1.dp, ChipBorder),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        FlatIcon(FlatIconType.CAMERA, tint = TextMain, size = 14.dp)
                                        Text(if (receiptPaths.isEmpty()) "Camera / Scan" else "+ Camera", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                }

                                OutlinedButton(
                                    onClick = { documentLauncher.launch(arrayOf("image/*", "application/pdf")) },
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TextMain),
                                    border = BorderStroke(1.dp, ChipBorder),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        FlatIcon(FlatIconType.FOLDER, tint = TextMain, size = 14.dp)
                                        Text(if (receiptPaths.isEmpty()) "Upload Docs" else "+ Upload Doc", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }

                    // ── NEXT SERVICE TARGETS & REMINDER SETUP ────────────────
                    HorizontalDivider(color = TextMuted.copy(alpha = 0.15f), thickness = 1.dp)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            FormSectionLabel("NEXT SERVICE REMINDERS")
                            Text(
                                text = if (isMph) "Alerts 311 MI or 15 days before due" else "Alerts 500 KM or 15 days before due",
                                color = TextMuted,
                                fontSize = 11.sp
                            )
                        }

                        NeumorphicSwitch(
                            checked = reminderEnabled,
                            onCheckedChange = { reminderEnabled = it }
                        )
                    }

                    if (reminderEnabled) {
                        // Next Service Odometer
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("TARGET $distUnit", color = TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                OutlinedTextField(
                                    value = nextOdoText,
                                    onValueChange = { nextOdoText = it },
                                    placeholder = { Text("e.g. 12000", color = TextMuted) },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    isError = nextOdoError != null && nextOdoText.isNotBlank(),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = if (nextOdoError != null && nextOdoText.isNotBlank()) RpmRed else AccentGreen,
                                        unfocusedBorderColor = if (nextOdoError != null && nextOdoText.isNotBlank()) RpmRed else Color(0xFF2A313C),
                                        errorBorderColor = RpmRed,
                                        focusedTextColor = TextMain,
                                        unfocusedTextColor = TextMain
                                    ),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                if (nextOdoError != null && nextOdoText.isNotBlank()) {
                                    Text(
                                        text = nextOdoError,
                                        color = RpmRed,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(start = 2.dp, top = 3.dp)
                                    )
                                }
                            }

                            Column(modifier = Modifier.weight(1f)) {
                                Text("TARGET DUE DATE", color = TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(56.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(DialTrackBg)
                                        .border(
                                            1.dp,
                                            if (nextDateError != null) RpmRed else ChipBorder,
                                            RoundedCornerShape(12.dp)
                                        )
                                        .clickable { showTargetDatePicker = true }
                                        .padding(horizontal = 12.dp),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = SimpleDateFormat("dd MMM, yyyy", Locale.getDefault()).format(Date(nextDateMs)),
                                            color = TextMain,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                        FlatIcon(FlatIconType.CALENDAR, tint = TextMuted, size = 14.dp)
                                    }
                                }
                                if (nextDateError != null) {
                                    Text(
                                        text = nextDateError,
                                        color = RpmRed,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(start = 2.dp, top = 3.dp)
                                    )
                                }
                            }
                        }

                        // Quick target presets
                        val preset1 = if (isMph) 4000.0 else 6000.0
                        val preset2 = if (isMph) 8000.0 else 12000.0
                        val preset1Label = if (isMph) "+4,000 MI" else "+6,000 KM"
                        val preset2Label = if (isMph) "+8,000 MI" else "+12,000 KM"
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PresetPill(preset1Label) {
                                val base = odoText.toDoubleOrNull() ?: toDisplayDist(currentBikeOdo)
                                if (base > 0) nextOdoText = String.format(Locale.US, "%.0f", base + preset1)
                            }
                            PresetPill(preset2Label) {
                                val base = odoText.toDoubleOrNull() ?: toDisplayDist(currentBikeOdo)
                                if (base > 0) nextOdoText = String.format(Locale.US, "%.0f", base + preset2)
                            }
                            PresetPill("+6 Months") {
                                nextDateMs = Calendar.getInstance().apply { timeInMillis = serviceDateMs; add(Calendar.MONTH, 6) }.timeInMillis
                            }
                            PresetPill("+1 Year") {
                                nextDateMs = Calendar.getInstance().apply { timeInMillis = serviceDateMs; add(Calendar.YEAR, 1) }.timeInMillis
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Footer Buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = TextMuted),
                        border = BorderStroke(1.dp, ChipBorder),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Cancel", fontWeight = FontWeight.Bold)
                    }

                    Button(
                        onClick = {
                            val odo = odoText.toDoubleOrNull() ?: 0.0
                            val cost = costText.toDoubleOrNull() ?: 0.0
                            val nextOdo = nextOdoText.toDoubleOrNull()

                            if (odo <= 0.0) {
                                Toast.makeText(context, "Please enter current odometer reading (> 0 $distUnit)", Toast.LENGTH_SHORT).show()
                                return@Button
                            }
                            if (odoError != null) {
                                Toast.makeText(context, odoError, Toast.LENGTH_SHORT).show()
                                return@Button
                            }
                            if (reminderEnabled) {
                                if (nextOdo == null || nextOdo <= 0.0) {
                                    Toast.makeText(context, "Please enter next target $distUnit", Toast.LENGTH_SHORT).show()
                                    return@Button
                                }
                                if (nextOdoError != null) {
                                    Toast.makeText(context, nextOdoError, Toast.LENGTH_SHORT).show()
                                    return@Button
                                }
                                if (nextDateError != null) {
                                    Toast.makeText(context, nextDateError, Toast.LENGTH_SHORT).show()
                                    return@Button
                                }
                            }

                            val newRecord = ServiceRecord(
                                id = initialRecord?.id ?: UUID.randomUUID().toString(),
                                serviceDateMs = serviceDateMs,
                                odoKm = toStorageKm(odo),
                                totalCost = cost,
                                currency = currency,
                                notes = notes.trim(),
                                receiptImagePaths = receiptPaths,
                                nextServiceDateMs = if (reminderEnabled) nextDateMs else null,
                                nextServiceOdoKm = if (reminderEnabled && nextOdo != null) toStorageKm(nextOdo) else null,
                                reminderEnabled = reminderEnabled
                            )
                            onSave(newRecord)
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = AccentGreen, contentColor = Color.Black),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1.3f)
                    ) {
                        Text("Save Record", fontWeight = FontWeight.ExtraBold)
                    }
                }
            }
        }
    }

    if (showServiceDatePicker) {
        CustomDatePickerDialog(
            initialDateMs = serviceDateMs,
            maxDateMs = System.currentTimeMillis(),
            title = "Select Service Date",
            onDismiss = { showServiceDatePicker = false },
            onDateSelected = { picked ->
                serviceDateMs = picked
                if (nextDateMs <= picked) {
                    nextDateMs = Calendar.getInstance().apply {
                        timeInMillis = picked
                        add(Calendar.MONTH, 6)
                    }.timeInMillis
                }
                showServiceDatePicker = false
            }
        )
    }

    if (showTargetDatePicker) {
        CustomDatePickerDialog(
            initialDateMs = if (nextDateMs > serviceDateMs) nextDateMs else serviceDateMs + 86400000L,
            minDateMs = serviceDateMs + 86400000L,
            title = "Select Target Due Date",
            onDismiss = { showTargetDatePicker = false },
            onDateSelected = { picked ->
                nextDateMs = picked
                showTargetDatePicker = false
            }
        )
    }
}

@Composable
private fun FormSectionLabel(title: String) {
    Text(
        text = title,
        color = TextMuted,
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.sp
    )
}

@Composable
private fun PresetPill(text: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(ChipBg)
            .border(1.dp, ChipBorder, RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 5.dp)
    ) {
        Text(text = text, color = BluetoothBlue, fontSize = 10.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun FullScreenReceiptDialog(
    imagePaths: List<String>,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var currentIndex by remember { mutableStateOf(0) }
    val validPaths = remember(imagePaths) { imagePaths.filter { File(it).exists() } }

    if (validPaths.isEmpty()) {
        onDismiss()
        return
    }

    val safeIndex = currentIndex.coerceIn(0, validPaths.size - 1)
    val currentPath = validPaths[safeIndex]
    val isPdf = currentPath.endsWith(".pdf", ignoreCase = true)

    val theme = LocalThemeColors.current

    // For images
    val imageBitmap = remember(currentPath) {
        if (!isPdf) loadReceiptBitmap(currentPath) else null
    }

    // For PDFs: load all rendered pages
    val pdfPages = remember(currentPath) {
        if (isPdf) loadReceiptPdfPages(currentPath) else emptyList()
    }

    // Interactive Pan & Zoom states
    var scale by remember(currentPath) { mutableFloatStateOf(1f) }
    var offset by remember(currentPath) { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(if (theme.isLight) theme.bgDark else Color.Black)
                .statusBarsPadding()
                .navigationBarsPadding(),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Sleek Top App Bar / Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isPdf) "DOCUMENT PREVIEW (PDF)" else "RECEIPT PREVIEW",
                            color = TextMain,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                            letterSpacing = 0.5.sp
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (validPaths.size > 1) {
                                Text(
                                    text = "Doc ${safeIndex + 1} of ${validPaths.size}",
                                    color = BluetoothBlue,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            if (isPdf && pdfPages.isNotEmpty()) {
                                Text(
                                    text = "${pdfPages.size} ${if (pdfPages.size == 1) "Page" else "Pages"}",
                                    color = TextMuted,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Reset Zoom Button (when zoomed or panned)
                        if (scale != 1f || offset != androidx.compose.ui.geometry.Offset.Zero) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(ChipBg)
                                    .border(1.dp, ChipBorder, RoundedCornerShape(8.dp))
                                    .clickable {
                                        scale = 1f
                                        offset = androidx.compose.ui.geometry.Offset.Zero
                                    }
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Text("Reset Zoom", color = TextMain, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }

                        // Close Circular Button
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(if (theme.isLight) Color(0x15000000) else Color(0x33FFFFFF))
                                .border(1.dp, if (theme.isLight) Color(0x20000000) else Color(0x22FFFFFF), CircleShape)
                                .clickable { onDismiss() },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "✕",
                                color = TextMain,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                // Multiple Attachments Switcher Chips
                if (validPaths.size > 1) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (safeIndex > 0) ChipBg else ChipBg.copy(alpha = 0.3f))
                                .border(1.dp, if (safeIndex > 0) ChipBorder else Color.Transparent, RoundedCornerShape(10.dp))
                                .clickable(enabled = safeIndex > 0) {
                                    currentIndex = safeIndex - 1
                                    scale = 1f
                                    offset = androidx.compose.ui.geometry.Offset.Zero
                                }
                                .padding(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Text("‹ Previous", color = if (safeIndex > 0) TextMain else TextMuted.copy(alpha = 0.4f), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }

                        Text(
                            text = "${safeIndex + 1} / ${validPaths.size}",
                            color = TextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )

                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (safeIndex < validPaths.size - 1) ChipBg else ChipBg.copy(alpha = 0.3f))
                                .border(1.dp, if (safeIndex < validPaths.size - 1) ChipBorder else Color.Transparent, RoundedCornerShape(10.dp))
                                .clickable(enabled = safeIndex < validPaths.size - 1) {
                                    currentIndex = safeIndex + 1
                                    scale = 1f
                                    offset = androidx.compose.ui.geometry.Offset.Zero
                                }
                                .padding(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Text("Next ›", color = if (safeIndex < validPaths.size - 1) TextMain else TextMuted.copy(alpha = 0.4f), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                // Main Content View Area (Interactive Pinch/Double-Tap Zoom & Pan & Swipe between documents)
                var swipeAccumulator by remember(currentPath) { mutableFloatStateOf(0f) }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(if (isPdf) Color.White else (if (theme.isLight) Color(0xFFF5F6F9) else Color(0xFF0A0C10)))
                        .border(1.dp, if (isPdf) Color(0xFFE0E0E0) else (if (theme.isLight) Color(0xFFDCDFE5) else Color(0x22FFFFFF)), RoundedCornerShape(16.dp))
                        .pointerInput(currentPath) {
                            detectTapGestures(
                                onDoubleTap = {
                                    if (scale > 1.2f) {
                                        scale = 1f
                                        offset = androidx.compose.ui.geometry.Offset.Zero
                                    } else {
                                        scale = 2.5f
                                    }
                                }
                            )
                        }
                        .pointerInput(currentPath) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                val newScale = (scale * zoom).coerceIn(1f, 5f)
                                scale = newScale
                                if (newScale > 1f) {
                                    val maxOffset = 600f * (newScale - 1f)
                                    offset = androidx.compose.ui.geometry.Offset(
                                        x = (offset.x + pan.x).coerceIn(-maxOffset, maxOffset),
                                        y = (offset.y + pan.y).coerceIn(-maxOffset, maxOffset)
                                    )
                                } else {
                                    offset = androidx.compose.ui.geometry.Offset.Zero
                                    // When not zoomed, accumulate horizontal swipe drag to switch attachments
                                    if (validPaths.size > 1) {
                                        swipeAccumulator += pan.x
                                        if (swipeAccumulator < -100f && safeIndex < validPaths.size - 1) {
                                            swipeAccumulator = 0f
                                            currentIndex = safeIndex + 1
                                            scale = 1f
                                            offset = androidx.compose.ui.geometry.Offset.Zero
                                        } else if (swipeAccumulator > 100f && safeIndex > 0) {
                                            swipeAccumulator = 0f
                                            currentIndex = safeIndex - 1
                                            scale = 1f
                                            offset = androidx.compose.ui.geometry.Offset.Zero
                                        }
                                    }
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    if (isPdf) {
                        if (pdfPages.isNotEmpty()) {
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .graphicsLayer(
                                        scaleX = scale,
                                        scaleY = scale,
                                        translationX = offset.x,
                                        translationY = offset.y
                                    ),
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                contentPadding = PaddingValues(16.dp)
                            ) {
                                items(pdfPages.size) { pageIdx ->
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(8.dp))
                                            .border(1.dp, Color(0xFFDDDDDD), RoundedCornerShape(8.dp))
                                            .background(Color.White)
                                    ) {
                                        Image(
                                            bitmap = pdfPages[pageIdx],
                                            contentDescription = "PDF Page ${pageIdx + 1}",
                                            modifier = Modifier.fillMaxWidth(),
                                            contentScale = ContentScale.FillWidth
                                        )
                                    }
                                }
                            }
                        } else {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                FlatIcon(FlatIconType.FOLDER, tint = RpmRed, size = 42.dp)
                                Text("Could not render PDF preview", color = Color.DarkGray, fontSize = 13.sp)
                            }
                        }
                    } else {
                        // Image Receipt with Pan & Zoom
                        if (imageBitmap != null) {
                            Image(
                                bitmap = imageBitmap,
                                contentDescription = "Receipt Image",
                                modifier = Modifier
                                    .fillMaxSize()
                                    .graphicsLayer(
                                        scaleX = scale,
                                        scaleY = scale,
                                        translationX = offset.x,
                                        translationY = offset.y
                                    ),
                                contentScale = ContentScale.Fit
                            )
                        } else {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                FlatIcon(FlatIconType.FOLDER, tint = TextMuted, size = 42.dp)
                                Text("Could not load receipt photo", color = TextMuted, fontSize = 13.sp)
                            }
                        }
                    }
                }

                // Sleek Bottom Control Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isPdf) {
                        OutlinedButton(
                            onClick = {
                                try {
                                    val file = File(currentPath)
                                    val uri = FileProvider.getUriForFile(context, "com.kalaiselvan.ride.fileprovider", file)
                                    val intent = Intent(Intent.ACTION_VIEW).apply {
                                        setDataAndType(uri, "application/pdf")
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(Intent.createChooser(intent, "Open PDF"))
                                } catch (e: Exception) {
                                    Toast.makeText(context, "Cannot open PDF: ${e.message}", Toast.LENGTH_SHORT).show()
                                }
                            },
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (theme.isLight) Color(0xFFF0F2F5) else Color(0x15FFFFFF),
                                contentColor = TextMain
                            ),
                            border = BorderStroke(1.dp, if (theme.isLight) Color(0xFFD0D4DC) else ChipBorder),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Open in External Viewer", color = TextMain, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }

                    Button(
                        onClick = onDismiss,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (theme.isLight) Color(0xFF1E222B) else Color(0xFF2C323F),
                            contentColor = Color.White
                        ),
                        shape = RoundedCornerShape(14.dp),
                        modifier = if (isPdf) Modifier.weight(1f) else Modifier.fillMaxWidth()
                    ) {
                        Text("Done", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

private fun getFileExtension(context: Context, uri: Uri): String {
    val mimeType = context.contentResolver.getType(uri)
    if (mimeType == "application/pdf") return "pdf"
    if (mimeType?.startsWith("image/png") == true) return "png"
    if (mimeType?.startsWith("image/webp") == true) return "webp"
    if (mimeType?.startsWith("image/") == true) return "jpg"

    try {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIndex != -1 && cursor.moveToFirst()) {
                val name = cursor.getString(nameIndex)
                if (name != null && name.contains(".")) {
                    val ext = name.substringAfterLast(".").lowercase()
                    if (ext in listOf("pdf", "jpg", "jpeg", "png", "webp")) {
                        return if (ext == "jpeg") "jpg" else ext
                    }
                }
            }
        }
    } catch (_: Exception) {}

    return "jpg"
}

private fun loadReceiptPdfPages(path: String?): List<ImageBitmap> {
    if (path == null) return emptyList()
    val file = File(path)
    if (!file.exists()) return emptyList()
    return try {
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = PdfRenderer(pfd)
        val list = mutableListOf<ImageBitmap>()
        for (i in 0 until renderer.pageCount) {
            val page = renderer.openPage(i)
            val scale = when {
                page.width > 2000 || page.height > 2000 -> 1.5f
                page.width > 1000 || page.height > 1000 -> 2f
                else -> 2.5f
            }
            val width = (page.width * scale).toInt().coerceAtLeast(1)
            val height = (page.height * scale).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            // Render on crisp white canvas
            val canvas = android.graphics.Canvas(bmp)
            canvas.drawColor(android.graphics.Color.WHITE)
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            page.close()
            list.add(bmp.asImageBitmap())
        }
        renderer.close()
        pfd.close()
        list
    } catch (_: Exception) {
        emptyList()
    }
}

private fun loadReceiptBitmap(path: String?): ImageBitmap? {
    if (path == null) return null
    val file = File(path)
    if (!file.exists()) return null
    return try {
        if (path.endsWith(".pdf", ignoreCase = true)) {
            val pages = loadReceiptPdfPages(path)
            pages.firstOrNull()
        } else {
            BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap()
        }
    } catch (_: Exception) {
        null
    }
}
