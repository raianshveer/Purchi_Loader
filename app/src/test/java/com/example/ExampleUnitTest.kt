package com.example

import com.example.data.OcrLineBox
import com.example.data.OnDevicePurchiOcr
import com.example.data.model.WeightUnit
import org.junit.Assert.assertEquals
import org.junit.Test

class ExampleUnitTest {

    @Test
    fun `on-device OCR extracts sugarcane purchi farmer name date net weight quintal and default rate`() {
        val sampleLines = listOf(
            OcrLineBox("बजाज हिन्दुस्थान शुगर लिमिटेड", left = 180, top = 20, right = 620, bottom = 50),
            OcrLineBox("06-12-2026B", left = 520, top = 130, right = 660, bottom = 155),
            OcrLineBox("TROLLEY-63", left = 520, top = 190, right = 660, bottom = 215),
            OcrLineBox("10514/124 51813514910403", left = 240, top = 260, right = 600, bottom = 285),
            OcrLineBox("KULVENDRA KAUR", left = 240, top = 290, right = 480, bottom = 315),
            OcrLineBox("MEJOR SINGH", left = 240, top = 320, right = 460, bottom = 345),
            OcrLineBox("BIJORIYA FARM", left = 240, top = 350, right = 470, bottom = 375),
            OcrLineBox("BANK OF BARODA-PALIA KALA", left = 240, top = 380, right = 600, bottom = 405),
            OcrLineBox("8643", left = 240, top = 410, right = 320, bottom = 435),
            OcrLineBox("93.50", left = 270, top = 460, right = 360, bottom = 485),
            OcrLineBox("0.00", left = 540, top = 460, right = 620, bottom = 485),
            OcrLineBox("23.20", left = 270, top = 490, right = 360, bottom = 515),
            OcrLineBox("70.30", left = 270, top = 520, right = 360, bottom = 545),
            OcrLineBox("0.70", left = 270, top = 550, right = 360, bottom = 575),
            OcrLineBox("शुद्ध गन्ना क्विं.", left = 80, top = 580, right = 240, bottom = 605),
            OcrLineBox("69.60", left = 270, top = 580, right = 360, bottom = 605),
            OcrLineBox("31320", left = 1100, top = 560, right = 1200, bottom = 595)
        )

        val result = OnDevicePurchiOcr.parseLines(
            latinLines = sampleLines,
            allLines = sampleLines,
            imageWidth = 1400,
            todayIsoDate = "2026-12-17"
        )

        assertEquals("KULVENDRA KAUR", result.name)
        assertEquals("2026-12-06", result.entryDate)
        assertEquals(69.60, result.weight ?: 0.0, 0.001)
        assertEquals(WeightUnit.QUINTAL, result.weightUnit)
        assertEquals(450.0, result.rate ?: 0.0, 0.001)
    }
}
