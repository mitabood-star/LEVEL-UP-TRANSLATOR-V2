package com.levelup.translator.ocr

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await
import kotlin.math.max

enum class CaptureRoiPreset(val labelAr: String, val labelEn: String) {
    BOTTOM_SUBTITLES("منطقة الترجمة السفلية", "Bottom Subtitle Zone"),
    FULL_SCREEN("كامل الشاشة", "Full Screen"),
    TOP_HUD("الشريط العلوي والمهام", "Top HUD & Objectives")
}

data class OcrResult(
    val rawText: String,
    val blockCount: Int,
    val isSignificantChange: Boolean
)

class GameTextOcrEngine {

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private var lastNormalizedText: String = ""

    suspend fun recognizeGameText(
        sourceBitmap: Bitmap,
        roiPreset: CaptureRoiPreset
    ): OcrResult {
        val cropped = cropToRegionOfInterest(sourceBitmap, roiPreset)
        val ocrBitmap = if (cropped.width < 1800 || cropped.height < 700) {
            Bitmap.createScaledBitmap(cropped, cropped.width * 2, cropped.height * 2, true)
        } else {
            cropped
        }

        return try {
            val visionText = recognizer.process(InputImage.fromBitmap(ocrBitmap, 0)).await()
            val seenLines = linkedSetOf<String>()

            val cleanedLines = visionText.textBlocks
                .flatMap { it.lines }
                .map { it.text.trim().replace(Regex("\\s+"), " ") }
                .filter { line ->
                    val normalizedLine = line.lowercase()
                        .replace(Regex("[^a-z0-9']"), " ")
                        .replace(Regex("\\s+"), " ")
                        .trim()
                    val letters = normalizedLine.count { it in 'a'..'z' }
                    val words = normalizedLine.split(' ').filter(String::isNotBlank)
                    val repeatedWordNoise = words.size >= 5 &&
                        (words.groupingBy { it }.eachCount().values.maxOrNull() ?: 0) >= 4
                    val repeatedChunkNoise =
                        Regex("(?i)([a-z]{1,3})\\1{3,}").containsMatchIn(line.replace(" ", ""))
                    val unique = normalizedLine.isNotBlank() && seenLines.add(normalizedLine)

                    // More tolerant than the previous 4..120 chars / 48% Latin ratio:
                    // short objective labels and mixed HUD strings are retained.
                    line.length in 2..180 &&
                        letters >= 2 &&
                        !repeatedWordNoise &&
                        !repeatedChunkNoise &&
                        unique
                }

            val combined = cleanedLines.joinToString("\n").trim()
            val normalized = combined.lowercase().replace(Regex("\\s+"), " ").trim()
            val isSignificant = normalized.isNotBlank() && normalized != lastNormalizedText
            if (isSignificant) lastNormalizedText = normalized

            OcrResult(
                rawText = combined,
                blockCount = visionText.textBlocks.size,
                isSignificantChange = isSignificant
            )
        } finally {
            if (ocrBitmap !== cropped && !ocrBitmap.isRecycled) ocrBitmap.recycle()
            if (cropped !== sourceBitmap && !cropped.isRecycled) cropped.recycle()
        }
    }

    fun resetDeduplication() {
        lastNormalizedText = ""
    }

    fun close() {
        recognizer.close()
    }

    private fun cropToRegionOfInterest(bitmap: Bitmap, preset: CaptureRoiPreset): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0 || preset == CaptureRoiPreset.FULL_SCREEN) return bitmap

        return when (preset) {
            CaptureRoiPreset.BOTTOM_SUBTITLES -> {
                // The old crop covered only 22% of height and 68% of width.
                // This captures the full-width lower 48%, including subtitles and lower objectives.
                val top = (h * 0.52f).toInt().coerceIn(0, max(0, h - 1))
                Bitmap.createBitmap(bitmap, 0, top, w, (h - top).coerceAtLeast(1))
            }
            CaptureRoiPreset.TOP_HUD -> {
                // Wider top HUD region so objective text near either edge is not clipped.
                val cropHeight = (h * 0.48f).toInt().coerceIn(1, h)
                Bitmap.createBitmap(bitmap, 0, 0, w, cropHeight)
            }
            CaptureRoiPreset.FULL_SCREEN -> bitmap
        }
    }
}
