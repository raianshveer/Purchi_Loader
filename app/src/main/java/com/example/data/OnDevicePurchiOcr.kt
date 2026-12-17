package com.example.data

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import com.example.data.model.WeightUnit
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import kotlin.math.abs

internal data class OcrLineBox(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

object OnDevicePurchiOcr {

    suspend fun extractFromBitmap(
        bitmap: Bitmap,
        todayIsoDate: String
    ): Result<ExtractedPurchiData> {
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val latinClient = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val devanagariClient = TextRecognition.getClient(
                DevanagariTextRecognizerOptions.Builder().build()
            )

            val latinText = runCatching { latinClient.process(image).await() }.getOrNull()
            val devanagariText = runCatching { devanagariClient.process(image).await() }.getOrNull()

            runCatching { latinClient.close() }
            runCatching { devanagariClient.close() }

            val latinLines = latinText.toLineBoxes()
            val devanagariLines = devanagariText.toLineBoxes()
            val combinedLines = (latinLines + devanagariLines)
                .sortedWith(compareBy<OcrLineBox> { it.top }.thenBy { it.left })

            if (combinedLines.isEmpty()) {
                return Result.failure(IllegalStateException("Could not detect text in this photo."))
            }

            val parsed = parseLines(
                latinLines = latinLines,
                allLines = combinedLines,
                imageWidth = bitmap.width,
                todayIsoDate = todayIsoDate
            )
            Result.success(parsed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "On-device OCR extraction failed", e)
            Result.failure(e)
        }
    }

    internal fun parseLines(
        latinLines: List<OcrLineBox>,
        allLines: List<OcrLineBox>,
        imageWidth: Int,
        todayIsoDate: String
    ): ExtractedPurchiData {
        val primaryLines = if (latinLines.isNotEmpty()) latinLines else allLines
        val sortedPrimary = primaryLines.sortedWith(compareBy<OcrLineBox> { it.top }.thenBy { it.left })

        val name = extractFarmerOrPartyName(sortedPrimary, allLines, imageWidth)
        val entryDate = extractDate(allLines) ?: todayIsoDate
        val weight = extractNetWeight(sortedPrimary, allLines, imageWidth)
        val unit = extractWeightUnit(allLines)
        val rate = extractRate(allLines) ?: DEFAULT_PURCHI_RATE
        val notes = extractNotes(sortedPrimary)

        return ExtractedPurchiData(
            name = name,
            entryDate = entryDate,
            weight = weight,
            weightUnit = unit,
            rate = rate,
            notes = notes
        )
    }

    private fun extractFarmerOrPartyName(
        primaryLines: List<OcrLineBox>,
        allLines: List<OcrLineBox>,
        imageWidth: Int
    ): String? {
        // 1. Sugar-mill purchi pattern: Farmer Code like "10514/124 51813514910403"
        //    followed immediately below in the same slip column by the 2nd line = Farmer Name.
        val codeLine = primaryLines.firstOrNull { line ->
            FARMER_CODE_REGEX.containsMatchIn(line.text)
        }
        if (codeLine != null) {
            val maxColumnDelta = (imageWidth * 0.42f).toInt().coerceAtLeast(180)
            val candidatesBelow = primaryLines
                .filter { line ->
                    line.top > codeLine.top + 2 &&
                        line.top <= codeLine.bottom + 260 &&
                        abs(line.left - codeLine.left) <= maxColumnDelta
                }
                .sortedBy { it.top }

            for (candidate in candidatesBelow) {
                val cleaned = cleanNameCandidate(candidate.text)
                if (cleaned != null && !isLikelySlipLabel(cleaned)) {
                    return cleaned
                }
            }
        }

        // 2. Explicit Name / Party / Farmer label fallback
        val labelRegex = Regex(
            "(?:कृषक\\s*का\\s*नाम|नाम|farmer\\s*name|party\\s*name|customer\\s*name|name)\\s*[:\\-]?\\s*(.+)",
            RegexOption.IGNORE_CASE
        )
        for (line in allLines) {
            val match = labelRegex.find(line.text)
            if (match != null) {
                val cleaned = cleanNameCandidate(match.groupValues[1])
                if (cleaned != null && !isLikelySlipLabel(cleaned)) {
                    return cleaned
                }
            }
        }

        // 3. Fallback: first clean person/party name line in uppercase letters
        return primaryLines
            .mapNotNull { cleanNameCandidate(it.text) }
            .firstOrNull { candidate ->
                candidate.length in 3..60 &&
                    candidate.contains(' ') &&
                    !isLikelySlipLabel(candidate)
            }
    }

    private fun cleanNameCandidate(raw: String): String? {
        val stripped = raw
            .replace(Regex("^[:.\\-\\s]+"), "")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
        if (stripped.length < 3 || stripped.length > 120) return null
        val letterCount = stripped.count { it.isLetter() }
        val digitCount = stripped.count { it.isDigit() }
        if (letterCount < 3 || digitCount > letterCount / 2) return null
        return stripped
    }

    private fun isLikelySlipLabel(text: String): Boolean {
        val lower = text.lowercase()
        return IGNORED_NAME_TERMS.any { term -> term in lower }
    }

    private fun extractDate(allLines: List<OcrLineBox>): String? {
        // Prefer dates labeled with date keywords first, then any valid DD-MM-YYYY date
        val prioritized = allLines.sortedByDescending { line ->
            val lower = line.text.lowercase()
            if ("तिथि" in lower || "दिनांक" in lower || "date" in lower || "supply" in lower) 1 else 0
        }
        for (line in prioritized) {
            val dmy = DMY_IN_TEXT_REGEX.find(line.text)
            if (dmy != null) {
                val day = dmy.groupValues[1].toIntOrNull()
                val month = dmy.groupValues[2].toIntOrNull()
                val year = dmy.groupValues[3].toIntOrNull()
                if (day in 1..31 && month in 1..12 && year in 2020..2099) {
                    return String.format("%04d-%02d-%02d", year, month, day)
                }
            }
            val iso = ISO_IN_TEXT_REGEX.find(line.text)
            if (iso != null) {
                return iso.value
            }
        }
        return null
    }

    private fun extractNetWeight(
        primaryLines: List<OcrLineBox>,
        allLines: List<OcrLineBox>,
        imageWidth: Int
    ): Double? {
        data class DecimalToken(val value: Double, val line: OcrLineBox)

        val decimalCandidates = primaryLines.flatMap { line ->
            val trimmed = line.text.trim()
            if (DMY_IN_TEXT_REGEX.containsMatchIn(trimmed) || TIME_REGEX.containsMatchIn(trimmed)) {
                emptyList()
            } else {
                DECIMAL_REGEX.findAll(trimmed).mapNotNull { m ->
                    val v = m.value.toDoubleOrNull()
                    if (v != null && v > 0.0 && v <= 5000.0) DecimalToken(v, line) else null
                }.toList()
            }
        }

        // 1. Complete 5-value sugar-mill weighbridge invariant (top-to-bottom):
        //    Gross - Tare = CaneWithBinding, and CaneWithBinding - Binding = NetWeight (e.g. 93.50 - 23.20 = 70.30, 70.30 - 0.70 = 69.60)
        val sameHalfMaxDx = (imageWidth * 0.35f).toInt().coerceAtLeast(150)
        val sortedByTop = decimalCandidates.sortedBy { it.line.top }
        for (i in sortedByTop.indices.reversed()) {
            val net = sortedByTop[i]
            if (net.value < 1.0) continue
            val nearbyAbove = sortedByTop.take(i).filter {
                abs(it.line.centerX - net.line.centerX) <= sameHalfMaxDx &&
                    it.line.top <= net.line.top + 5
            }
            for (j in nearbyAbove.indices) {
                val caneWithBinding = nearbyAbove[j]
                if (caneWithBinding.value <= net.value) continue
                for (k in nearbyAbove.indices) {
                    if (j == k) continue
                    val binding = nearbyAbove[k]
                    val diff = caneWithBinding.value - binding.value
                    if (binding.value in 0.01..(caneWithBinding.value * 0.12) &&
                        abs(diff - net.value) <= 0.06
                    ) {
                        return net.value
                    }
                }
            }
        }

        // 2. Column-of-5 stacked 2-decimal weights rule (5th number = Net Cane Weight)
        if (sortedByTop.size >= 5) {
            for (startIdx in 0..(sortedByTop.size - 5)) {
                val slice = sortedByTop.subList(startIdx, startIdx + 5)
                val xSpread = (slice.maxOf { it.line.centerX } - slice.minOf { it.line.centerX })
                if (xSpread <= sameHalfMaxDx && slice[0].value > slice[1].value && slice[4].value > 1.0) {
                    return slice[4].value
                }
            }
        }

        // 3. Explicit Net / Shuddh Ganna / Weight keyword match
        val netLabelRegex = Regex(
            "(?:शुद्ध\\s*गन्ना|net\\s*wt|net\\s*weight|weight|wt)\\D{0,20}(\\d{1,5}(?:\\.\\d{1,3})?)",
            RegexOption.IGNORE_CASE
        )
        for (line in allLines) {
            val m = netLabelRegex.find(line.text)
            val v = m?.groupValues?.getOrNull(1)?.toDoubleOrNull()
            if (v != null && v > 0.0 && v <= 5000.0) return v
        }

        // 4. Fallback: pick first plausible positive decimal weight > 1.0
        return sortedByTop.lastOrNull { it.value > 1.0 && it.value < 1000.0 }?.value
    }

    private fun extractWeightUnit(allLines: List<OcrLineBox>): WeightUnit {
        val fullText = allLines.joinToString(" ") { it.text }.lowercase()
        return when {
            "क्विं" in fullText || "क्विंटल" in fullText || "quintal" in fullText || "qtl" in fullText ||
                "गन्ना" in fullText || "शुगर" in fullText || "sugar" in fullText -> WeightUnit.QUINTAL
            Regex("\\bton(?:ne)?s?\\b|\\bmt\\b").containsMatchIn(fullText) -> WeightUnit.TON
            Regex("\\bkg\\b|\\bkilo").containsMatchIn(fullText) -> WeightUnit.KG
            Regex("\\blbs?\\b|\\bpounds?\\b").containsMatchIn(fullText) -> WeightUnit.LB
            else -> WeightUnit.QUINTAL
        }
    }

    private fun extractRate(allLines: List<OcrLineBox>): Double? {
        val rateRegex = Regex(
            "(?:भाव\\s*/\\s*दर|न्यूनतम\\s*निर्धारित\\s*दर|rate)\\D{0,20}(\\d{1,5}(?:\\.\\d{1,2})?)",
            RegexOption.IGNORE_CASE
        )
        for (line in allLines) {
            val m = rateRegex.find(line.text)
            val v = m?.groupValues?.getOrNull(1)?.toDoubleOrNull()
            if (v != null && v > 0.0 && v < 10_000.0) {
                return v
            }
        }
        return null
    }

    private fun extractNotes(primaryLines: List<OcrLineBox>): String? {
        val trolley = primaryLines.firstOrNull { "TROLLEY" in it.text.uppercase() }?.text?.trim()
        val village = primaryLines.firstOrNull { "FARM" in it.text.uppercase() || "GRAM" in it.text.uppercase() }?.text?.trim()
        return listOfNotNull(village, trolley).joinToString(" • ").takeIf { it.isNotBlank() }?.take(200)
    }

    private fun Text?.toLineBoxes(): List<OcrLineBox> {
        if (this == null) return emptyList()
        return textBlocks.flatMap { block ->
            block.lines.mapNotNull { line ->
                val box: Rect = line.boundingBox ?: return@mapNotNull null
                val clean = line.text.trim()
                if (clean.isEmpty()) null
                else OcrLineBox(
                    text = clean,
                    left = box.left,
                    top = box.top,
                    right = box.right,
                    bottom = box.bottom
                )
            }
        }
    }

    private const val TAG = "OnDevicePurchiOcr"
    private const val DEFAULT_PURCHI_RATE = 450.0
    private val FARMER_CODE_REGEX = Regex("\\b\\d{3,6}\\s*/\\s*\\d{1,5}\\b")
    private val DMY_IN_TEXT_REGEX = Regex("\\b([0-3]?\\d)\\s*[-/.]\\s*([01]?\\d)\\s*[-/.]\\s*(20\\d{2})\\s*[A-Za-z]?\\b")
    private val ISO_IN_TEXT_REGEX = Regex("\\b20\\d{2}-(?:0[1-9]|1[0-2])-(?:0[1-9]|[12]\\d|3[01])\\b")
    private val TIME_REGEX = Regex("\\b\\d{1,2}:\\d{2}\\s*(?:AM|PM)?\\b", RegexOption.IGNORE_CASE)
    private val DECIMAL_REGEX = Regex("\\b\\d{1,4}\\.\\d{1,3}\\b")
    private val IGNORED_NAME_TERMS = listOf(
        "bajaj", "hindusthan", "sugar", "limited", "palia", "kalan", "ratoon", "early",
        "trolley", "bank", "baroda", "samiti", "mill", "gate", "register", "sap",
        "website", "bhsl", "weight", "rate", "quantal", "quintal", "putra", "gram",
        "पुत्र", "ग्राम", "बैंक", "कृषक", "शुगर", "लिमिटेड", "पर्ची", "टोकन", "सत्र", "गन्ने"
    )
}
