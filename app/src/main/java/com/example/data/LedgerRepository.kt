package com.example.data

import android.content.Context
import com.example.R
import com.example.data.model.LedgerEntry
import com.example.data.model.PhotoSource
import com.example.data.model.WeightUnit
import com.google.firebase.Firebase
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

data class LedgerEntryInput(
    val name: String,
    val entryDate: String,
    val weight: Double,
    val weightUnit: WeightUnit,
    val rate: Double,
    val notes: String?,
    val photoSource: PhotoSource,
    val localPhotoPath: String?,
    val photoThumbnailBase64: String?
)

interface LedgerDataSource {
    fun observeEntries(userId: String): Flow<List<LedgerEntry>>
    suspend fun addEntry(userId: String, input: LedgerEntryInput): Result<Unit>
    suspend fun updateEntry(userId: String, entryId: String, input: LedgerEntryInput): Result<Unit>
    suspend fun deleteEntry(userId: String, entryId: String): Result<Unit>
}

class LedgerRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth
) : LedgerDataSource {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private fun requireUserId(): String =
        auth.currentUser?.uid
            ?: throw IllegalStateException("User must be signed in with Google before accessing Firestore.")

    override fun observeEntries(userId: String): Flow<List<LedgerEntry>> = flow {
        if (userId.isBlank()) {
            emit(emptyList())
            return@flow
        }
        val path = "users/$userId/entries"
        emitAll(
            db.collection("users")
                .document(userId)
                .collection("entries")
                .orderBy("entryDate", Query.Direction.DESCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        LedgerEntry::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedWith(
                        compareByDescending<LedgerEntry> { it.entryDate }
                            .thenByDescending { it.createdAt ?: Timestamp(0, 0) }
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == userId) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    override suspend fun addEntry(userId: String, input: LedgerEntryInput): Result<Unit> {
        var docPath = "users/$userId/entries"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Signed-in user changed; refusing cross-user write." }
            validateInput(input)

            val trimmedName = input.name.trim()
            val trimmedNotes = input.notes?.trim()?.takeIf { it.isNotEmpty() }
            val trimmedPath = input.localPhotoPath?.trim()?.takeIf { it.isNotEmpty() }
            val trimmedThumb = input.photoThumbnailBase64?.trim()?.takeIf { it.isNotEmpty() }
            val totalAmount = input.weight * input.rate

            val docRef = db.collection("users")
                .document(uid)
                .collection("entries")
                .document()
            docPath = docRef.path

            val payload = mutableMapOf<String, Any>(
                "userId" to uid,
                "name" to trimmedName,
                "entryDate" to input.entryDate,
                "weight" to input.weight,
                "weightUnit" to input.weightUnit.wireValue,
                "rate" to input.rate,
                "totalAmount" to totalAmount,
                "photoSource" to input.photoSource.wireValue,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (trimmedNotes != null) payload["notes"] = trimmedNotes
            if (trimmedPath != null) payload["localPhotoPath"] = trimmedPath
            if (trimmedThumb != null) payload["photoThumbnailBase64"] = trimmedThumb

            docRef.set(payload).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    override suspend fun updateEntry(
        userId: String,
        entryId: String,
        input: LedgerEntryInput
    ): Result<Unit> {
        var docPath = "users/$userId/entries/$entryId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Signed-in user changed; refusing cross-user write." }
            require(entryId.isNotBlank()) { "Entry ID must not be blank for update." }
            validateInput(input)

            val trimmedName = input.name.trim()
            val trimmedNotes = input.notes?.trim()?.takeIf { it.isNotEmpty() }
            val trimmedPath = input.localPhotoPath?.trim()?.takeIf { it.isNotEmpty() }
            val trimmedThumb = input.photoThumbnailBase64?.trim()?.takeIf { it.isNotEmpty() }
            val totalAmount = input.weight * input.rate

            val docRef = db.collection("users")
                .document(uid)
                .collection("entries")
                .document(entryId)
            docPath = docRef.path

            val updates = mapOf<String, Any>(
                "name" to trimmedName,
                "entryDate" to input.entryDate,
                "weight" to input.weight,
                "weightUnit" to input.weightUnit.wireValue,
                "rate" to input.rate,
                "totalAmount" to totalAmount,
                "photoSource" to input.photoSource.wireValue,
                "notes" to (trimmedNotes ?: FieldValue.delete()),
                "localPhotoPath" to (trimmedPath ?: FieldValue.delete()),
                "photoThumbnailBase64" to (trimmedThumb ?: FieldValue.delete()),
                "updatedAt" to FieldValue.serverTimestamp()
            )

            docRef.update(updates).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    override suspend fun deleteEntry(userId: String, entryId: String): Result<Unit> {
        var docPath = "users/$userId/entries/$entryId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Signed-in user changed; refusing cross-user delete." }
            require(entryId.isNotBlank()) { "Entry ID must not be blank for delete." }

            val docRef = db.collection("users")
                .document(uid)
                .collection("entries")
                .document(entryId)
            docPath = docRef.path
            docRef.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    private fun validateInput(input: LedgerEntryInput) {
        val name = input.name.trim()
        require(name.length in 1..120) { "Name must be 1 to 120 characters." }
        require(DATE_REGEX.matches(input.entryDate)) { "Date must be YYYY-MM-DD." }
        require(input.weight > 0.0 && input.weight <= 1_000_000.0) {
            "Weight must be greater than 0 and at most 1,000,000."
        }
        require(input.rate >= 0.0 && input.rate <= 10_000_000.0) {
            "Rate must be between 0 and 10,000,000."
        }
        val total = input.weight * input.rate
        require(total >= 0.0 && total <= 10_000_000_000.0) {
            "Total amount exceeds allowed maximum."
        }
        input.notes?.trim()?.let {
            require(it.length <= 500) { "Notes must be at most 500 characters." }
        }
        input.localPhotoPath?.trim()?.let {
            require(it.length <= 500) { "Local photo path too long." }
        }
        input.photoThumbnailBase64?.trim()?.let {
            require(it.length <= 350_000) { "Photo thumbnail exceeds allowed size." }
        }
    }

    private companion object {
        val DATE_REGEX = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
    }
}
