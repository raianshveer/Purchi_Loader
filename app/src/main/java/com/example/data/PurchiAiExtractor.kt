package com.example.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.example.data.model.WeightUnit
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

data class ExtractedPurchiData(
    val name: String?,
    val entryDate: String?,
    val weight: Double?,
    val weightUnit: WeightUnit?,
    val rate: Double?,
    val notes: String?
)

class PurchiAiExtractor {

    private val purchiSchema = Schema.obj(
        properties = mapOf(
            "name" to Schema.string(
                description = "Item, crop, material, or party/customer name written on the slip or visible in the photo",
                nullable = true
            ),
            "entryDate" to Schema.string(
                description = "Date written on the slip normalized strictly to YYYY-MM-DD (e.g. 2026-12-16), or null if no date is found",
                nullable = true
            ),
            "weight" to Schema.double(
                description = "Numeric weight value (e.g. 42.5), or null if not found",
                nullable = true
            ),
            "weightUnit" to Schema.string(
                description = "Weight unit normalized to one of: kg, g, lb, ton, quintal. Null if unknown.",
                nullable = true
            ),
            "rate" to Schema.double(
                description = "Numeric rate or price per unit (e.g. 28.0), or null if not found",
                nullable = true
            ),
            "notes" to Schema.string(
                description = "Short extra details from the slip such as slip/purchi number, bag count, or remarks (max 200 chars), or null",
                nullable = true
            )
        ),
        optionalProperties = listOf("name", "entryDate", "weight", "weightUnit", "rate", "notes")
    )

    private val sharedSystemInstruction = content {
        text(
            "You extract structured ledger entry details from photos of handwritten or printed slips (purchi), receipts, weighing tickets, or goods. " +
                "Read any visible text in English, Hindi, or Hinglish carefully. " +
                "Map party/item/goods name to `name`, calendar date to `entryDate` (YYYY-MM-DD), numeric weight to `weight`, unit to `weightUnit` (kg, g, lb, ton, or quintal), price/rate per unit to `rate`, and extra slip details to `notes`. " +
                "Never guess or invent numbers that are not in the image; return null for any field not visible."
        )
    }

    private fun buildConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = purchiSchema
        maxOutputTokens = 4096
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private val primaryModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = buildConfig(ThinkingLevel.LOW),
            systemInstruction = sharedSystemInstruction
        )
    }

    private val fallbackModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = buildConfig(ThinkingLevel.MINIMAL),
            systemInstruction = sharedSystemInstruction
        )
    }

    suspend fun extractFromLocalFile(
        localPhotoPath: String,
        todayIsoDate: String
    ): Result<ExtractedPurchiData> {
        var scaledBitmap: Bitmap? = null
        return try {
            scaledBitmap = loadScaledBitmap(localPhotoPath)
                ?: return Result.failure(IllegalStateException("Could not open photo for reading."))

            val prompt = content {
                image(scaledBitmap)
                text(
                    "Extract name, entryDate (YYYY-MM-DD, reference today is $todayIsoDate if year is omitted), weight, weightUnit, rate, and notes from this image."
                )
            }

            val jsonString = runWithFallback { model ->
                val buffer = StringBuilder()
                model.generateContentStream(prompt).collect { chunk ->
                    val delta = chunk.text
                    if (!delta.isNullOrEmpty()) {
                        buffer.append(delta)
                    }
                }
                buffer.toString()
            }

            if (jsonString.isBlank()) {
                return Result.failure(IllegalStateException("AI returned an empty response."))
            }

            val parsed = parseJsonResponse(jsonString)
            Result.success(parsed)
        } catch (e: TimeoutCancellationException) {
            Log.e(TAG, "AI extraction timed out after fallback attempt", e)
            Result.failure(Exception("Reading photo timed out. Please try again."))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "AI extraction failed", e)
            Result.failure(e)
        } finally {
            scaledBitmap?.recycle()
        }
    }

    private suspend fun <T> runWithFallback(
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primaryModel) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallbackModel) }
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private fun parseJsonResponse(jsonString: String): ExtractedPurchiData {
        val json = JSONObject(jsonString)
        val rawName = json.optStringOrNull("name")?.take(120)
        val rawDate = json.optStringOrNull("entryDate")?.takeIf { DATE_REGEX.matches(it) }
        val rawWeight = if (json.has("weight") && !json.isNull("weight")) {
            json.optDouble("weight").takeIf { !it.isNaN() && it > 0.0 && it <= 1_000_000.0 }
        } else {
            null
        }
        val rawRate = if (json.has("rate") && !json.isNull("rate")) {
            json.optDouble("rate").takeIf { !it.isNaN() && it >= 0.0 && it <= 10_000_000.0 }
        } else {
            null
        }
        val rawUnit = normalizeUnit(json.optStringOrNull("weightUnit"))
        val rawNotes = json.optStringOrNull("notes")?.take(500)

        return ExtractedPurchiData(
            name = rawName,
            entryDate = rawDate,
            weight = rawWeight,
            weightUnit = rawUnit,
            rate = rawRate,
            notes = rawNotes
        )
    }

    private fun normalizeUnit(raw: String?): WeightUnit? {
        val normalized = raw?.trim()?.lowercase() ?: return null
        return when {
            normalized in listOf("kg", "kgs", "kilo", "kilos", "kilogram", "kilograms") -> WeightUnit.KG
            normalized in listOf("g", "gm", "gms", "gram", "grams") -> WeightUnit.G
            normalized in listOf("lb", "lbs", "pound", "pounds") -> WeightUnit.LB
            normalized in listOf("ton", "tons", "tonne", "tonnes", "mt") -> WeightUnit.TON
            normalized in listOf("quintal", "quintals", "qtl", "qtls", "q") -> WeightUnit.QUINTAL
            else -> null
        }
    }

    private suspend fun loadScaledBitmap(path: String): Bitmap? = withContext(Dispatchers.IO) {
        val file = File(path)
        if (!file.exists()) return@withContext null
        val decoded = BitmapFactory.decodeFile(file.absolutePath) ?: return@withContext null
        val longest = max(decoded.width, decoded.height)
        if (longest <= MAX_AI_IMAGE_EDGE_PX) return@withContext decoded
        val ratio = MAX_AI_IMAGE_EDGE_PX.toFloat() / longest.toFloat()
        val w = (decoded.width * ratio).roundToInt().coerceAtLeast(1)
        val h = (decoded.height * ratio).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(decoded, w, h, true)
        if (scaled !== decoded) decoded.recycle()
        scaled
    }

    private fun JSONObject.optStringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private companion object {
        const val TAG = "PurchiAiExtractor"
        const val PRIMARY_TIMEOUT_MS = 25_000L
        const val FALLBACK_TIMEOUT_MS = 35_000L
        const val MAX_AI_IMAGE_EDGE_PX = 1280
        val DATE_REGEX = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
        val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
        val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
        val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
            "unavailable",
            "overloaded",
            "high demand",
            "resource exhausted",
            "resource_exhausted",
            "quota",
            "rate limit",
            "too many requests",
            "deadline exceeded"
        )
    }
}
