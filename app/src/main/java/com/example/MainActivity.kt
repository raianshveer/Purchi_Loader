package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.credentials.CredentialManager
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.data.GuestLedgerRepository
import com.example.data.LedgerRepository
import com.example.data.configureAppCheck
import com.example.data.model.LedgerEntry
import com.example.ui.auth.AuthScreen
import com.example.ui.auth.onGoogleSignInClicked
import com.example.ui.auth.signOut
import com.example.ui.ledger.EntryEditorScreen
import com.example.ui.ledger.LedgerScreen
import com.example.ui.ledger.LedgerViewModel
import com.example.ui.theme.SnapLedgerTheme
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch

private sealed interface EditorMode {
    data object Closed : EditorMode
    data object Create : EditorMode
    data class Edit(val entry: LedgerEntry) : EditorMode
}

internal fun FirebaseAuth.authStateFlow(): Flow<FirebaseUser?> = callbackFlow {
    val listener = FirebaseAuth.AuthStateListener { auth ->
        trySend(auth.currentUser)
    }
    addAuthStateListener(listener)
    awaitClose { removeAuthStateListener(listener) }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureAppCheck(this, intent)
        enableEdgeToEdge()
        setContent {
            SnapLedgerTheme {
                AppContent()
            }
        }
    }
}

@Composable
private fun AppContent() {
    val context = LocalContext.current
    val auth: FirebaseAuth? = remember(context) {
        if (FirebaseApp.getApps(context).isNotEmpty()) {
            runCatching { Firebase.auth }.getOrNull()
        } else {
            null
        }
    }
    val currentUser by if (auth != null) {
        auth.authStateFlow().collectAsStateWithLifecycle(initialValue = auth.currentUser)
    } else {
        remember { mutableStateOf<FirebaseUser?>(null) }
    }
    var isGuestMode by rememberSaveable { mutableStateOf(false) }
    val user = currentUser

    if (user != null) {
        key(user.uid) {
            PurchiLoaderHome(
                sessionKey = user.uid,
                userEmail = user.email,
                isGuestMode = false,
                onExitGuest = {},
                onSwitchToGoogle = {}
            )
        }
    } else if (isGuestMode) {
        key(GuestLedgerRepository.GUEST_USER_ID) {
            PurchiLoaderHome(
                sessionKey = GuestLedgerRepository.GUEST_USER_ID,
                userEmail = null,
                isGuestMode = true,
                onExitGuest = { isGuestMode = false },
                onSwitchToGoogle = { isGuestMode = false }
            )
        }
    } else {
        AuthScreen(
            onAuthSuccess = { isGuestMode = false },
            onContinueAsGuest = { isGuestMode = true }
        )
    }
}

@Composable
private fun PurchiLoaderHome(
    sessionKey: String,
    userEmail: String?,
    isGuestMode: Boolean,
    onExitGuest: () -> Unit,
    onSwitchToGoogle: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }
    val snackbarHostState = remember { SnackbarHostState() }

    val viewModel: LedgerViewModel = viewModel(
        key = sessionKey,
        factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY]) {
                    "APPLICATION_KEY missing from CreationExtras"
                }
                val dataSource = if (isGuestMode) {
                    GuestLedgerRepository(app)
                } else {
                    val databaseId = app.getString(R.string.firestore_database_id)
                    val db = FirebaseFirestore.getInstance(databaseId)
                    LedgerRepository(db)
                }
                LedgerViewModel(app, dataSource, sessionKey)
            }
        }
    )

    val dashboardState by viewModel.dashboardState.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val sortOrder by viewModel.sortOrder.collectAsStateWithLifecycle()
    val isSaving by viewModel.isSaving.collectAsStateWithLifecycle()
    val aiState by viewModel.aiState.collectAsStateWithLifecycle()

    var editorMode by remember { mutableStateOf<EditorMode>(EditorMode.Closed) }

    val savedMsg = stringResource(R.string.entry_saved_message)
    val autoSavedMsg = stringResource(R.string.ai_auto_saved_message)
    val updatedMsg = stringResource(R.string.entry_updated_message)
    val deletedMsg = stringResource(R.string.entry_deleted_message)

    when (val mode = editorMode) {
        EditorMode.Closed -> {
            LedgerScreen(
                dashboardState = dashboardState,
                searchQuery = searchQuery,
                sortOrder = sortOrder,
                isSaving = isSaving,
                isGuestMode = isGuestMode,
                userEmail = userEmail,
                snackbarHostState = snackbarHostState,
                onSearchQueryChange = viewModel::setSearchQuery,
                onSortOrderChange = viewModel::setSortOrder,
                onAddEntryClick = {
                    viewModel.clearAiState()
                    editorMode = EditorMode.Create
                },
                onEditEntryClick = { entry ->
                    viewModel.clearAiState()
                    editorMode = EditorMode.Edit(entry)
                },
                onDeleteEntry = { entry ->
                    viewModel.deleteEntry(entry.id) { result ->
                        scope.launch {
                            result.onSuccess {
                                snackbarHostState.showSnackbar(deletedMsg)
                            }.onFailure { err ->
                                snackbarHostState.showSnackbar(
                                    err.localizedMessage ?: "Failed to delete entry"
                                )
                            }
                        }
                    }
                },
                onSwitchToGoogleClick = {
                    onGoogleSignInClicked(
                        context = context,
                        credentialManager = credentialManager,
                        onAuthSuccess = onSwitchToGoogle,
                        onAuthError = { msg ->
                            scope.launch { snackbarHostState.showSnackbar(msg) }
                        },
                        scope = scope
                    )
                },
                onSignOutClick = {
                    if (isGuestMode) {
                        onExitGuest()
                    } else {
                        signOut(credentialManager = credentialManager, scope = scope)
                    }
                }
            )
        }

        EditorMode.Create -> {
            EntryEditorScreen(
                existingEntry = null,
                isSaving = isSaving,
                aiState = aiState,
                onAnalyzePhoto = viewModel::analyzePhoto,
                onClearAiState = viewModel::clearAiState,
                onBack = { editorMode = EditorMode.Closed },
                onSave = { input ->
                    viewModel.saveEntry(null, input) { result ->
                        scope.launch {
                            result.onSuccess {
                                editorMode = EditorMode.Closed
                                snackbarHostState.showSnackbar(savedMsg)
                            }.onFailure { err ->
                                snackbarHostState.showSnackbar(
                                    err.localizedMessage ?: "Failed to save entry"
                                )
                            }
                        }
                    }
                },
                onAutoSave = { input ->
                    viewModel.saveEntry(null, input) { result ->
                        scope.launch {
                            result.onSuccess {
                                editorMode = EditorMode.Closed
                                snackbarHostState.showSnackbar(autoSavedMsg)
                            }.onFailure { err ->
                                snackbarHostState.showSnackbar(
                                    err.localizedMessage ?: "Failed to save entry"
                                )
                            }
                        }
                    }
                }
            )
        }

        is EditorMode.Edit -> {
            EntryEditorScreen(
                existingEntry = mode.entry,
                isSaving = isSaving,
                aiState = aiState,
                onAnalyzePhoto = viewModel::analyzePhoto,
                onClearAiState = viewModel::clearAiState,
                onBack = { editorMode = EditorMode.Closed },
                onSave = { input ->
                    viewModel.saveEntry(mode.entry.id, input) { result ->
                        scope.launch {
                            result.onSuccess {
                                editorMode = EditorMode.Closed
                                snackbarHostState.showSnackbar(updatedMsg)
                            }.onFailure { err ->
                                snackbarHostState.showSnackbar(
                                    err.localizedMessage ?: "Failed to update entry"
                                )
                            }
                        }
                    }
                },
                onAutoSave = {}
            )
        }
    }
}
