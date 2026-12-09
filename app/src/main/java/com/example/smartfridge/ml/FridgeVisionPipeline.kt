package com.example.smartfridge.ml

import android.graphics.Bitmap
import android.util.Log
import com.example.smartfridge.data.ProductDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.Locale

data class RecognizedProduct(
    val name: String,
    val category: String,
    val icon: String,
    val brand: String?,
    val quantity: Float,
    val expiresAt: Long,
    val isExactDate: Boolean,
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f,
    val confidence: Float = 0f
)

class FridgeVisionPipeline(
    private val yoloDetectors: List<YOLODetector>,
    private val gemini: GeminiFoodRecognizer,
    private val productDao: ProductDao
) {
    companion object {
        private const val TAG = "FridgeVisionPipeline"
        private val NON_FOOD_LABELS = setOf(
            "Средства гигиены",
            "Канцелярия",
            "Бумажные салфетки",
            "Colgate 75g",
            "Safeguard Soap Bar"
        )
    }

    private val engineMutex = Mutex()

    suspend fun analyze(bitmap: Bitmap): List<RecognizedProduct> =
        withContext(Dispatchers.Default) {
            engineMutex.withLock {
                val detections = yoloDetectors.flatMap { detector ->
                    try {
                        detector.detect(bitmap)
                    } catch (error: Exception) {
                        Log.e(TAG, "YOLO model failed", error)
                        emptyList()
                    }
                }.filterNot { it.label in NON_FOOD_LABELS }

                Log.d(TAG, "Frame ${bitmap.width}x${bitmap.height}: ${detections.size} YOLO detections")

                // Gemini reviews the whole frame and uses local detections as hints.
                // Null means network/key/service failure; an empty list is a valid result.
                val geminiProducts = gemini.recognize(bitmap, detections)
                if (geminiProducts != null) {
                    val catalog = productDao.observeAll().first()
                    return@withLock geminiProducts
                        .groupBy { normalize(it.name) }
                        .values
                        .map { duplicates ->
                            val item = duplicates.first()
                            val catalogProduct = catalog.firstOrNull {
                                normalize(it.name) == normalize(item.name)
                            }
                            RecognizedProduct(
                                name = catalogProduct?.name ?: item.name,
                                category = catalogProduct?.category ?: item.category,
                                icon = catalogProduct?.icon ?: iconFor(item.name),
                                brand = null,
                                quantity = duplicates.sumOf { it.quantity.toInt() }
                                    .coerceIn(1, 4).toFloat(),
                                expiresAt = calculateEstimatedExpiry(
                                    catalogProduct?.defaultShelfLifeDays ?: duplicates.minOf { it.shelfLifeDays }
                                ),
                                isExactDate = false,
                                confidence = 1f
                            )
                        }
                }

                // Offline fallback: group identical YOLO classes into one row.
                val catalog = productDao.observeAll().first()
                detections.groupBy { normalize(it.label) }.values.mapNotNull { sameClass ->
                    val first = sameClass.maxByOrNull { it.confidence } ?: return@mapNotNull null
                    val product = catalog.firstOrNull {
                        normalize(it.name) == normalize(first.label)
                    }
                    RecognizedProduct(
                        name = product?.name ?: first.label,
                        category = product?.category ?: "Продукты",
                        icon = product?.icon ?: iconFor(first.label),
                        brand = null,
                        quantity = sameClass.size.coerceIn(1, 4).toFloat(),
                        expiresAt = calculateEstimatedExpiry(product?.defaultShelfLifeDays ?: 7),
                        isExactDate = false,
                        left = first.left,
                        top = first.top,
                        right = first.right,
                        bottom = first.bottom,
                        confidence = first.confidence
                    )
                }
            }
        }

    private fun normalize(value: String): String =
        value.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private fun iconFor(name: String): String {
        val value = name.lowercase(Locale.ROOT)
        return when {
            "яблок" in value -> "🍎"
            "банан" in value -> "🍌"
            "апельсин" in value -> "🍊"
            "баклажан" in value -> "🍆"
            "помидор" in value || "томат" in value -> "🍅"
            "огур" in value -> "🥒"
            "морков" in value -> "🥕"
            "молок" in value -> "🥛"
            "напит" in value || "cola" in value || "fanta" in value -> "🥤"
            "сыр" in value -> "🧀"
            "хлеб" in value -> "🍞"
            else -> "🥬"
        }
    }

    private fun calculateEstimatedExpiry(days: Int): Long =
        Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, days.coerceIn(1, 30))
            set(Calendar.HOUR_OF_DAY, 23)
            set(Calendar.MINUTE, 59)
            set(Calendar.SECOND, 59)
            set(Calendar.MILLISECOND, 999)
        }.timeInMillis

    suspend fun release() = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            yoloDetectors.forEach { detector ->
                try {
                    detector.close()
                } catch (error: Exception) {
                    Log.w(TAG, "Failed to close YOLO detector", error)
                }
            }
        }
    }
}
