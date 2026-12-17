package com.example.ui.ledger

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.data.LedgerEntryInput
import com.example.data.PhotoStorageHelper
import com.example.data.model.LedgerEntry
import com.example.data.model.PhotoSource
import com.example.data.model.WeightUnit
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EntryEditorScreen(
    existingEntry: LedgerEntry?,
    isSaving: Boolean,
    aiState: AiExtractionState,
    onAnalyzePhoto: (localPhotoPath: String, todayIsoDate: String) -> Unit,
    onClearAiState: () -> Unit,
    onBack: () -> Unit,
    onSave: (LedgerEntryInput) -> Unit,
    onAutoSave: (LedgerEntryInput) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val isAnalyzing = aiState is AiExtractionState.Analyzing
    BackHandler(enabled = !isSaving && !isAnalyzing) {
        onClearAiState()
        onBack()
    }

    val todayIso = remember {
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    }

    var name by remember(existingEntry?.id) { mutableStateOf(existingEntry?.name ?: "") }
    var entryDate by remember(existingEntry?.id) {
        mutableStateOf(existingEntry?.entryDate?.takeIf { it.length == 10 } ?: todayIso)
    }
    var weightText by remember(existingEntry?.id) {
        mutableStateOf(existingEntry?.weight?.let { cleanNumberInput(it) } ?: "")
    }
    var selectedUnit by remember(existingEntry?.id) {
        mutableStateOf(existingEntry?.resolvedUnit ?: WeightUnit.QUINTAL)
    }
    var rateText by remember(existingEntry?.id) {
        mutableStateOf(existingEntry?.rate?.let { cleanNumberInput(it) } ?: "450")
    }
    var notes by remember(existingEntry?.id) { mutableStateOf(existingEntry?.notes ?: "") }

    var localPhotoPath by remember(existingEntry?.id) {
        mutableStateOf(existingEntry?.localPhotoPath)
    }
    var photoThumbnailBase64 by remember(existingEntry?.id) {
        mutableStateOf(existingEntry?.photoThumbnailBase64)
    }
    var photoSource by remember(existingEntry?.id) {
        mutableStateOf(existingEntry?.resolvedPhotoSource ?: PhotoSource.NONE)
    }

    var autoSaveFromPhoto by remember(existingEntry?.id) {
        mutableStateOf(existingEntry == null)
    }
    var aiReviewBanner by remember { mutableStateOf(false) }

    var isProcessingPhoto by remember { mutableStateOf(false) }
    var pendingCameraUri by remember { mutableStateOf<Uri?>(null) }
    var showDatePicker by remember { mutableStateOf(false) }
    var unitMenuExpanded by remember { mutableStateOf(false) }
    var validationError by remember { mutableStateOf<String?>(null) }

    val cameraDeniedMessage = stringResource(R.string.camera_permission_denied)
    val photoProcessErrorMessage = stringResource(R.string.photo_processing_error)
    val nameErrorMessage = stringResource(R.string.validation_name_required)
    val weightErrorMessage = stringResource(R.string.validation_weight_invalid)
    val rateErrorMessage = stringResource(R.string.validation_rate_invalid)

    // Auto-fill fields (and optionally auto-save) whenever AI finishes reading the photo
    LaunchedEffect(aiState) {
        if (aiState is AiExtractionState.Success) {
            val extracted = aiState.data
            extracted.name?.let { name = it }
            extracted.entryDate?.let { entryDate = it }
            extracted.weight?.let { weightText = cleanNumberInput(it) }
            extracted.weightUnit?.let { selectedUnit = it }
            extracted.rate?.let { rateText = cleanNumberInput(it) }
            extracted.notes?.let { notes = it }
            validationError = null

            val resolvedName = (extracted.name ?: name).trim()
            val resolvedWeight = extracted.weight ?: weightText.toDoubleOrNull()
            val resolvedRate = extracted.rate ?: rateText.toDoubleOrNull()
            val resolvedDate = extracted.entryDate ?: entryDate
            val resolvedUnit = extracted.weightUnit ?: selectedUnit
            val resolvedNotes = (extracted.notes ?: notes).trim().takeIf { it.isNotEmpty() }

            if (autoSaveFromPhoto &&
                existingEntry == null &&
                resolvedName.length in 1..120 &&
                resolvedWeight != null && resolvedWeight > 0.0 && resolvedWeight <= 1_000_000.0 &&
                resolvedRate != null && resolvedRate >= 0.0 && resolvedRate <= 10_000_000.0
            ) {
                onClearAiState()
                onAutoSave(
                    LedgerEntryInput(
                        name = resolvedName,
                        entryDate = resolvedDate,
                        weight = resolvedWeight,
                        weightUnit = resolvedUnit,
                        rate = resolvedRate,
                        notes = resolvedNotes,
                        photoSource = photoSource,
                        localPhotoPath = localPhotoPath,
                        photoThumbnailBase64 = photoThumbnailBase64
                    )
                )
            } else {
                aiReviewBanner = true
            }
        }
    }

    fun handlePhotoPicked(uri: Uri, source: PhotoSource) {
        isProcessingPhoto = true
        aiReviewBanner = false
        scope.launch {
            val result = PhotoStorageHelper.processPhotoUri(context, uri)
            isProcessingPhoto = false
            result.onSuccess { processed ->
                val previousPath = localPhotoPath
                if (previousPath != null && previousPath != existingEntry?.localPhotoPath) {
                    PhotoStorageHelper.deleteLocalPhotoIfOwned(context, previousPath)
                }
                localPhotoPath = processed.localPhotoPath
                photoThumbnailBase64 = processed.photoThumbnailBase64
                photoSource = source
                onAnalyzePhoto(processed.localPhotoPath, todayIso)
            }.onFailure {
                snackbarHostState.showSnackbar(photoProcessErrorMessage)
            }
        }
    }

    val takePictureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        val capturedUri = pendingCameraUri
        if (success && capturedUri != null) {
            handlePhotoPicked(capturedUri, PhotoSource.CAMERA)
        }
    }

    fun launchCameraCapture() {
        val (uri, _) = PhotoStorageHelper.createCameraTempUri(context)
        pendingCameraUri = uri
        takePictureLauncher.launch(uri)
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchCameraCapture()
        } else {
            scope.launch {
                snackbarHostState.showSnackbar(cameraDeniedMessage)
            }
        }
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            handlePhotoPicked(uri, PhotoSource.GALLERY)
        }
    }

    val parsedWeight = weightText.toDoubleOrNull()
    val parsedRate = rateText.toDoubleOrNull()
    val liveTotal = if (parsedWeight != null && parsedRate != null && parsedWeight > 0.0 && parsedRate >= 0.0) {
        parsedWeight * parsedRate
    } else {
        null
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(
                            if (existingEntry == null) R.string.add_entry_title else R.string.edit_entry_title
                        ),
                        style = MaterialTheme.typography.titleLarge
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            onClearAiState()
                            onBack()
                        },
                        enabled = !isSaving && !isAnalyzing,
                        modifier = Modifier.testTag("editor_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.back_action)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .imePadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Photo capture + gallery upload + AI auto-fill card
                Card(
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.photo_section_title),
                                style = MaterialTheme.typography.titleMedium
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val pathForRescan = localPhotoPath
                                if (pathForRescan != null) {
                                    TextButton(
                                        onClick = { onAnalyzePhoto(pathForRescan, todayIso) },
                                        enabled = !isAnalyzing && !isSaving && !isProcessingPhoto,
                                        modifier = Modifier.testTag("ai_read_again_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.AutoAwesome,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(stringResource(R.string.ai_read_again))
                                    }
                                }
                                if (localPhotoPath != null || photoThumbnailBase64 != null) {
                                    TextButton(
                                        onClick = {
                                            if (localPhotoPath != existingEntry?.localPhotoPath) {
                                                PhotoStorageHelper.deleteLocalPhotoIfOwned(context, localPhotoPath)
                                            }
                                            localPhotoPath = null
                                            photoThumbnailBase64 = null
                                            photoSource = PhotoSource.NONE
                                            aiReviewBanner = false
                                            onClearAiState()
                                        },
                                        enabled = !isAnalyzing && !isSaving,
                                        modifier = Modifier.testTag("remove_photo_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.DeleteOutline,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(stringResource(R.string.remove_photo))
                                    }
                                }
                            }
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(200.dp)
                                .clip(MaterialTheme.shapes.medium),
                            contentAlignment = Alignment.Center
                        ) {
                            if (localPhotoPath != null || photoThumbnailBase64 != null) {
                                EntryPhotoView(
                                    localPhotoPath = localPhotoPath,
                                    photoThumbnailBase64 = photoThumbnailBase64,
                                    contentDescription = stringResource(R.string.entry_photo_desc),
                                    modifier = Modifier.fillMaxSize(),
                                    contentScale = ContentScale.Crop
                                )
                                PhotoSourceBadge(
                                    photoSource = photoSource,
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .padding(10.dp)
                                )
                            } else {
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    modifier = Modifier.fillMaxSize()
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(20.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.CameraAlt,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(36.dp)
                                        )
                                        Spacer(Modifier.height(8.dp))
                                        Text(
                                            text = stringResource(R.string.photo_placeholder_hint),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            textAlign = TextAlign.Center
                                        )
                                    }
                                }
                            }

                            if (isProcessingPhoto) {
                                Surface(
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
                                    modifier = Modifier.fillMaxSize()
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        CircularProgressIndicator()
                                    }
                                }
                            }
                        }

                        if (existingEntry == null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = stringResource(R.string.auto_save_from_photo),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(Modifier.width(12.dp))
                                Switch(
                                    checked = autoSaveFromPhoto,
                                    onCheckedChange = { autoSaveFromPhoto = it },
                                    modifier = Modifier.testTag("auto_save_switch")
                                )
                            }
                        }

                        if (isAnalyzing) {
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer,
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.AutoAwesome,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Text(
                                            text = stringResource(R.string.ai_reading_photo),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    }
                                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                }
                            }
                        }

                        if (aiState is AiExtractionState.Error) {
                            Surface(
                                color = MaterialTheme.colorScheme.errorContainer,
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = aiState.message,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(12.dp)
                                )
                            }
                        } else if (aiReviewBanner) {
                            Surface(
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = stringResource(R.string.ai_filled_review),
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(12.dp)
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            FilledTonalButton(
                                onClick = {
                                    val hasPermission = ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.CAMERA
                                    ) == PackageManager.PERMISSION_GRANTED
                                    if (hasPermission) {
                                        launchCameraCapture()
                                    } else {
                                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                    }
                                },
                                enabled = !isProcessingPhoto && !isSaving && !isAnalyzing,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("take_photo_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.CameraAlt,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.take_photo))
                            }

                            OutlinedButton(
                                onClick = {
                                    photoPickerLauncher.launch(
                                        PickVisualMediaRequest(
                                            ActivityResultContracts.PickVisualMedia.ImageOnly
                                        )
                                    )
                                },
                                enabled = !isProcessingPhoto && !isSaving && !isAnalyzing,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("upload_photo_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.PhotoLibrary,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.upload_photo))
                            }
                        }
                    }
                }

                validationError?.let { errorMsg ->
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = errorMsg,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }

                // Name
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        if (it.length <= 120) {
                            name = it
                            validationError = null
                        }
                    },
                    label = { Text(stringResource(R.string.field_name_label)) },
                    placeholder = { Text(stringResource(R.string.field_name_placeholder)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Words,
                        imeAction = ImeAction.Next
                    ),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("entry_name_input")
                )

                // Date Picker Trigger
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .clickable { showDatePicker = true }
                        .testTag("entry_date_button")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.field_date_label),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = formatDisplayDate(entryDate),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        Icon(
                            imageVector = Icons.Filled.CalendarMonth,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                // Weight + Unit
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    OutlinedTextField(
                        value = weightText,
                        onValueChange = { input ->
                            val filtered = filterDecimalInput(input)
                            if (filtered != null) {
                                weightText = filtered
                                validationError = null
                            }
                        },
                        label = { Text(stringResource(R.string.field_weight_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Decimal,
                            imeAction = ImeAction.Next
                        ),
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier
                            .weight(1.5f)
                            .testTag("entry_weight_input")
                    )

                    ExposedDropdownMenuBox(
                        expanded = unitMenuExpanded,
                        onExpandedChange = { unitMenuExpanded = !unitMenuExpanded },
                        modifier = Modifier.weight(1f)
                    ) {
                        OutlinedTextField(
                            value = selectedUnit.label,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text(stringResource(R.string.field_unit_label)) },
                            trailingIcon = {
                                ExposedDropdownMenuDefaults.TrailingIcon(expanded = unitMenuExpanded)
                            },
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                                .fillMaxWidth()
                                .testTag("entry_unit_selector")
                        )
                        ExposedDropdownMenu(
                            expanded = unitMenuExpanded,
                            onDismissRequest = { unitMenuExpanded = false }
                        ) {
                            WeightUnit.entries.forEach { unit ->
                                DropdownMenuItem(
                                    text = { Text(unit.label) },
                                    onClick = {
                                        selectedUnit = unit
                                        unitMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }

                // Rate
                OutlinedTextField(
                    value = rateText,
                    onValueChange = { input ->
                        val filtered = filterDecimalInput(input)
                        if (filtered != null) {
                            rateText = filtered
                            validationError = null
                        }
                    },
                    label = { Text(stringResource(R.string.field_rate_label)) },
                    suffix = { Text("/ ${selectedUnit.label}") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Decimal,
                        imeAction = ImeAction.Next
                    ),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("entry_rate_input")
                )

                // Live Calculated Total Banner
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.calculated_total_label),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = liveTotal?.let { formatDecimal(it) } ?: "—",
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // Notes
                OutlinedTextField(
                    value = notes,
                    onValueChange = { if (it.length <= 500) notes = it },
                    label = { Text(stringResource(R.string.field_notes_label)) },
                    placeholder = { Text(stringResource(R.string.field_notes_placeholder)) },
                    minLines = 2,
                    maxLines = 4,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("entry_notes_input")
                )

                Button(
                    onClick = {
                        val trimmedName = name.trim()
                        val w = weightText.toDoubleOrNull()
                        val r = rateText.toDoubleOrNull()
                        when {
                            trimmedName.isEmpty() || trimmedName.length > 120 -> {
                                validationError = nameErrorMessage
                            }
                            w == null || w <= 0.0 || w > 1_000_000.0 -> {
                                validationError = weightErrorMessage
                            }
                            r == null || r < 0.0 || r > 10_000_000.0 -> {
                                validationError = rateErrorMessage
                            }
                            else -> {
                                validationError = null
                                onClearAiState()
                                onSave(
                                    LedgerEntryInput(
                                        name = trimmedName,
                                        entryDate = entryDate,
                                        weight = w,
                                        weightUnit = selectedUnit,
                                        rate = r,
                                        notes = notes.trim().takeIf { it.isNotEmpty() },
                                        photoSource = photoSource,
                                        localPhotoPath = localPhotoPath,
                                        photoThumbnailBase64 = photoThumbnailBase64
                                    )
                                )
                            }
                        }
                    },
                    enabled = !isSaving && !isProcessingPhoto && !isAnalyzing,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .testTag("save_entry_button")
                ) {
                    if (isSaving) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            color = MaterialTheme.colorScheme.onPrimary,
                            strokeWidth = 2.5.dp
                        )
                    } else {
                        Text(
                            text = stringResource(
                                if (existingEntry == null) R.string.save_entry else R.string.update_entry
                            ),
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))
            }
        }
    }

    if (showDatePicker) {
        val initialMillis = remember(entryDate) { isoDateToUtcMillis(entryDate) }
        val datePickerState = rememberDatePickerState(initialSelectedDateMillis = initialMillis)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        datePickerState.selectedDateMillis?.let { millis ->
                            entryDate = utcMillisToIsoDate(millis)
                        }
                        showDatePicker = false
                    }
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        ) {
            DatePicker(state = datePickerState)
        }
    }
}

private fun filterDecimalInput(raw: String): String? {
    if (raw.isEmpty()) return raw
    val normalized = raw.replace(',', '.')
    if (normalized.count { it == '.' } > 1) return null
    if (!normalized.all { it.isDigit() || it == '.' }) return null
    if (normalized.length > 12) return null
    return normalized
}

private fun cleanNumberInput(value: Double): String {
    return if (value % 1.0 == 0.0) {
        value.toLong().toString()
    } else {
        value.toBigDecimal().stripTrailingZeros().toPlainString()
    }
}

private fun isoDateToUtcMillis(iso: String): Long? {
    return try {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        fmt.parse(iso)?.time
    } catch (_: Exception) {
        null
    }
}

private fun utcMillisToIsoDate(millis: Long): String {
    val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    return fmt.format(Date(millis))
}
