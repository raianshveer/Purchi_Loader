package com.example.data

import android.content.Context
import com.example.data.model.LedgerEntry
import com.google.firebase.Timestamp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

class GuestLedgerRepository(context: Context) : LedgerDataSource {
    private val appContext = context.applicationContext
    private val storageFile = File(appContext.filesDir, GUEST_STORAGE_FILE)
    private val mutex = Mutex()
    private val _entries = MutableStateFlow<List<LedgerEntry>>(emptyList())

    init {
        _entries.value = readEntriesFromDisk()
    }

    override fun observeEntries(userId: String): Flow<List<LedgerEntry>> = _entries.asStateFlow()

    override suspend fun addEntry(userId: String, input: LedgerEntryInput): Result<Unit> =
        try {
            validateInput(input)
            val now = Timestamp.now()
            val newEntry = LedgerEntry(
                id = "guest_${UUID.randomUUID()}",
                userId = GUEST_USER_ID,
                name = input.name.trim(),
                entryDate = input.entryDate,
                weight = input.weight,
                weightUnit = input.weightUnit.wireValue,
                rate = input.rate,
                totalAmount = input.weight * input.rate,
                photoSource = input.photoSource.wireValue,
                notes = input.notes?.trim()?.takeIf { it.isNotEmpty() },
                localPhotoPath = input.localPhotoPath?.trim()?.takeIf { it.isNotEmpty() },
                photoThumbnailBase64 = input.photoThumbnailBase64?.trim()?.takeIf { it.isNotEmpty() },
                createdAt = now,
                updatedAt = now
            )
            mutex.withLock {
                val updated = sortEntries(_entries.value + newEntry)
                writeEntriesToDisk(updated)
                _entries.value = updated
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    override suspend fun updateEntry(
        userId: String,
        entryId: String,
        input: LedgerEntryInput
    ): Result<Unit> =
        try {
            require(entryId.isNotBlank()) { "Entry ID must not be blank for update." }
            validateInput(input)
            val now = Timestamp.now()
            mutex.withLock {
                val updated = sortEntries(
                    _entries.value.map { existing ->
                        if (existing.id == entryId) {
                            existing.copy(
                                name = input.name.trim(),
                                entryDate = input.entryDate,
                                weight = input.weight,
                                weightUnit = input.weightUnit.wireValue,
                                rate = input.rate,
                                totalAmount = input.weight * input.rate,
                                photoSource = input.photoSource.wireValue,
                                notes = input.notes?.trim()?.takeIf { it.isNotEmpty() },
                                localPhotoPath = input.localPhotoPath?.trim()?.takeIf { it.isNotEmpty() },
                                photoThumbnailBase64 = input.photoThumbnailBase64?.trim()?.takeIf { it.isNotEmpty() },
                                updatedAt = now
                            )
                        } else {
                            existing
                        }
                    }
                )
                writeEntriesToDisk(updated)
                _entries.value = updated
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    override suspend fun deleteEntry(userId: String, entryId: String): Result<Unit> =
        try {
            require(entryId.isNotBlank()) { "Entry ID must not be blank for delete." }
            mutex.withLock {
                val updated = _entries.value.filterNot { it.id == entryId }
                writeEntriesToDisk(updated)
                _entries.value = updated
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    private fun sortEntries(list: List<LedgerEntry>): List<LedgerEntry> =
        list.sortedWith(
            compareByDescending<LedgerEntry> { it.entryDate }
                .thenByDescending { it.createdAt ?: Timestamp(0, 0) }
        )

    private fun readEntriesFromDisk(): List<LedgerEntry> {
        if (!storageFile.exists()) return emptyList()
        return runCatching {
            val raw = storageFile.readText()
            if (raw.isBlank()) return emptyList()
            val jsonArray = JSONArray(raw)
            val items = buildList {
                for (i in 0 until jsonArray.length()) {
                    val obj = jsonArray.getJSONObject(i)
                    add(
                        LedgerEntry(
                            id = obj.optString("id"),
                            userId = GUEST_USER_ID,
                            name = obj.optString("name"),
                            entryDate = obj.optString("entryDate"),
                            weight = obj.optDouble("weight", 0.0),
                            weightUnit = obj.optString("weightUnit", "kg"),
                            rate = obj.optDouble("rate", 0.0),
                            totalAmount = obj.optDouble("totalAmount", 0.0),
                            photoSource = obj.optString("photoSource", "none"),
                            notes = obj.optString("notes").takeIf { it.isNotEmpty() },
                            localPhotoPath = obj.optString("localPhotoPath").takeIf { it.isNotEmpty() },
                            photoThumbnailBase64 = obj.optString("photoThumbnailBase64").takeIf { it.isNotEmpty() },
                            createdAt = Timestamp(obj.optLong("createdAtSec", 0L), 0),
                            updatedAt = Timestamp(obj.optLong("updatedAtSec", 0L), 0)
                        )
                    )
                }
            }
            sortEntries(items)
        }.getOrDefault(emptyList())
    }

    private suspend fun writeEntriesToDisk(entries: List<LedgerEntry>) = withContext(Dispatchers.IO) {
        val jsonArray = JSONArray()
        entries.forEach { entry ->
            jsonArray.put(
                JSONObject().apply {
                    put("id", entry.id)
                    put("name", entry.name)
                    put("entryDate", entry.entryDate)
                    put("weight", entry.weight)
                    put("weightUnit", entry.weightUnit)
                    put("rate", entry.rate)
                    put("totalAmount", entry.totalAmount)
                    put("photoSource", entry.photoSource)
                    entry.notes?.let { put("notes", it) }
                    entry.localPhotoPath?.let { put("localPhotoPath", it) }
                    entry.photoThumbnailBase64?.let { put("photoThumbnailBase64", it) }
                    put("createdAtSec", entry.createdAt?.seconds ?: 0L)
                    put("updatedAtSec", entry.updatedAt?.seconds ?: 0L)
                }
            )
        }
        storageFile.writeText(jsonArray.toString())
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
    }

    companion object {
        const val GUEST_USER_ID = "guest_local_user"
        private const val GUEST_STORAGE_FILE = "guest_ledger_entries.json"
        private val DATE_REGEX = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
    }
}
