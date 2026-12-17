package com.example.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.example.data.model.WeightUnit
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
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

class PurchiAiExtractor(context: Context) {

    private val appContext = context.applicationContext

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
            "You extract structured ledger entry details from photos of Indian agricultural/sugar-mill slips (ganna purchi), mandi receipts, weighing tickets, or goods. " +
                "Read any visible text in English, Hindi, or Hinglish carefully, ignoring any temporary overlay annotations. " +
                "CRITICAL RULES FOR INDIAN SUGAR-MILL / MANDI PURCHIS (e.g. Bajaj Hindusthan Sugar Limited or similar mill gate slips, where dot-matrix printing may be vertically shifted by one line relative to pre-printed Hindi labels): " +
                "1. `name`: Extract the Farmer / Party Name (`कृषक का नाम` / Customer Name). In the middle farmer-details block, the printed lines appear in order: (1st) Farmer Code like `10514/124 ...`, (2nd) Farmer Name like `KULVENDRA KAUR`, (3rd) Father/Husband Name (`पुत्र श्री`), (4th) Village (`ग्राम`), (5th) Bank, (6th) Account No. Always pick the 2nd printed value (the Farmer Name), NEVER the sugar mill header, farmer code, father name, village, or bank name. " +
                "2. `entryDate`: Look for `सप्लाई तिथि` (Supply Date) or `दिनांक एवं पाली` (Date & Shift, stripping any trailing shift letter like A/B/C from `06-12-2026B`). Convert DD-MM-YYYY or DD/MM/YYYY strictly to `YYYY-MM-DD`. " +
                "3. `weight`: In the lower-left weight table, there are up to 5 stacked weights: (1) भरी गाड़ी क्विं. (Gross), (2) खाली गाड़ी क्विं. (Tare), (3) गन्ना मय जूना क्विं., (4) जूना क्विं. (Deduction), (5) शुद्ध गन्ना क्विं. (Net cane weight, e.g. 69.60). Always extract the 5th / final Net Weight (`शुद्ध गन्ना क्विं.`), NEVER the gross/tare/intermediate values. " +
                "4. `weightUnit`: On Indian sugar-mill/mandi slips (`क्विं.` / `क्विंटल` / `Quintal`), ALWAYS use `quintal`. Only use `kg`, `g`, `lb`, or `ton` if the slip explicitly measures in those units. " +
                "5. `rate`: Extract a non-zero rate per unit (`भाव / दर` or `गन्ने की न्यूनतम निर्धारित दर` or handwritten rate) if explicitly greater than 0. If rate is missing, blank, or printed as `0` / `0.00`, return `450`. " +
                "6. `notes`: Short extra details like mill unit/village/token/trolley number (max 200 chars), or null. " +
                "Never guess or invent name, date, or weight if not visible in the image."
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

            if (FirebaseApp.getApps(appContext).isNotEmpty()) {
                val aiResult = runCatching {
                    val prompt = content {
                        image(scaledBitmap)
                        text(
                            "Extract name (2nd line / farmer name in party block), entryDate (YYYY-MM-DD, reference today is $todayIsoDate if year is omitted), " +
                                "weight (the 5th / final net weight e.g. शुद्ध गन्ना क्विं.), weightUnit (default 'quintal' for क्विं./mandi slips), " +
                                "rate (default 450 if rate on slip is blank or 0.00), and notes from this image."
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
                        throw IllegalStateException("AI returned an empty response.")
                    }
                    parseJsonResponse(jsonString)
                }

                aiResult.onSuccess { extracted ->
                    return Result.success(extracted)
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    Log.w(TAG, "Cloud AI extraction failed; falling back to on-device OCR", err)
                }
            }

            OnDevicePurchiOcr.extractFromBitmap(scaledBitmap, todayIsoDate)
        } catch (e: TimeoutCancellationException) {
            Log.e(TAG, "AI extraction timed out", e)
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

    internal fun parseJsonResponse(jsonString: String): ExtractedPurchiData {
        val json = JSONObject(jsonString)
        val rawName = json.optStringOrNull("name")?.take(120)
        val rawDate = normalizeDate(json.optStringOrNull("entryDate"))
        val rawWeight = if (json.has("weight") && !json.isNull("weight")) {
            json.optDouble("weight").takeIf { !it.isNaN() && it > 0.0 && it <= 1_000_000.0 }
        } else {
            null
        }
        val parsedRate = if (json.has("rate") && !json.isNull("rate")) {
            json.optDouble("rate").takeIf { !it.isNaN() && it > 0.0 && it <= 10_000_000.0 }
        } else {
            null
        }
        val resolvedRate = parsedRate ?: DEFAULT_PURCHI_RATE
        val resolvedUnit = normalizeUnit(json.optStringOrNull("weightUnit")) ?: WeightUnit.QUINTAL
        val rawNotes = json.optStringOrNull("notes")?.take(500)

        return ExtractedPurchiData(
            name = rawName,
            entryDate = rawDate,
            weight = rawWeight,
            weightUnit = resolvedUnit,
            rate = resolvedRate,
            notes = rawNotes
        )
    }

    private fun normalizeDate(raw: String?): String? {
        val cleaned = raw?.trim()?.replace(TRAILING_SHIFT_SUFFIX_REGEX, "")?.trim() ?: return null
        if (DATE_REGEX.matches(cleaned)) return cleaned
        val dmyMatch = DMY_DATE_REGEX.matchEntire(cleaned) ?: return null
        val day = dmyMatch.groupValues[1].padStart(2, '0')
        val month = dmyMatch.groupValues[2].padStart(2, '0')
        val year = dmyMatch.groupValues[3]
        return "$year-$month-$day"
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
        const val MAX_AI_IMAGE_EDGE_PX = 1600
        const val DEFAULT_PURCHI_RATE = 450.0
        val DATE_REGEX = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
        val DMY_DATE_REGEX = Regex("^([0-9]{1,2})[-/]([0-9]{1,2})[-/]([0-9]{4})$")
        val TRAILING_SHIFT_SUFFIX_REGEX = Regex("[A-Za-z]+$")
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
