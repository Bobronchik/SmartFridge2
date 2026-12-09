package com.example.smartfridge.ml

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

data class GeminiRecognizedProduct(
    val name: String,
    val category: String,
    val quantity: Float,
    val shelfLifeDays: Int
)

/** Gemini reviews the full image. Null means unavailable/invalid, so YOLO can be used. */
class GeminiFoodRecognizer(
    private val apiKey: String,
    private val model: String = "gemini-2.5-flash"
) {
    companion object {
        private const val TAG = "GeminiFoodRecognizer"
        private const val MAX_IMAGE_EDGE = 1280
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 12_000
    }

    suspend fun recognize(
        source: Bitmap,
        yoloHints: List<YoloDetection>
    ): List<GeminiRecognizedProduct>? = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            Log.w(TAG, "Gemini API key is not configured; using YOLO fallback")
            return@withContext null
        }

        var scaled: Bitmap? = null
        try {
            val scale = minOf(1f, MAX_IMAGE_EDGE.toFloat() / maxOf(source.width, source.height))
            val image = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    source,
                    (source.width * scale).toInt().coerceAtLeast(1),
                    (source.height * scale).toInt().coerceAtLeast(1),
                    true
                ).also { scaled = it }
            } else source

            val output = ByteArrayOutputStream()
            image.compress(Bitmap.CompressFormat.JPEG, 82, output)
            val imageBase64 = Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
            val hints = yoloHints.sortedByDescending { it.confidence }.take(20)
                .joinToString("; ") { it.label + " (" + String.format(Locale.US, "%.2f", it.confidence) + ")" }
                .ifBlank { "YOLO ничего уверенно не обнаружил" }

            val prompt = """
                Ты анализируешь фотографию содержимого холодильника, снятую камерой сверху.
                Определи только реально видимые съедобные продукты и напитки.
                Не добавляй предметы, которых нет на фото. Не считай упаковку отдельным продуктом.
                Подсказки локальной YOLO-модели (они могут быть ошибочными): $hints
                Используй изображение как главный источник истины, а подсказки YOLO — только для перепроверки.
                Объединяй одинаковые продукты в одну запись и указывай количество целыми числами.
                Не указывай больше 4 одинаковых единиц. Не добавляй мыло, зубную пасту и другие несъедобные вещи.
                Верни строго JSON без Markdown:
                {"products":[{"name":"Яблоко","category":"Фрукты","quantity":2,"shelf_life_days":7}]}
                Если съедобных продуктов не видно, верни {"products":[]}.
                shelf_life_days — оценка срока хранения в холодильнике, целое число от 1 до 30.
            """.trimIndent()

            val parts = JSONArray()
                .put(JSONObject().put("text", prompt))
                .put(JSONObject().put(
                    "inline_data",
                    JSONObject().put("mime_type", "image/jpeg").put("data", imageBase64)
                ))
            val body = JSONObject().put(
                "contents",
                JSONArray().put(JSONObject().put("parts", parts))
            ).put(
                "generationConfig",
                JSONObject().put("temperature", 0.1).put("responseMimeType", "application/json")
            )

            val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$encodedKey")
            val connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }

            try {
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val status = connection.responseCode
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val responseText = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (status !in 200..299) {
                    Log.w(TAG, "Gemini HTTP $status: " + responseText.take(500))
                    return@withContext null
                }

                val response = JSONObject(responseText)
                val candidates = response.optJSONArray("candidates") ?: return@withContext null
                val candidate = candidates.optJSONObject(0) ?: return@withContext null
                val content = candidate.optJSONObject("content") ?: return@withContext null
                val responseParts = content.optJSONArray("parts") ?: return@withContext null
                val responseTextPart = responseParts.optJSONObject(0)?.optString("text").orEmpty()
                val start = responseTextPart.indexOf('{')
                val end = responseTextPart.lastIndexOf('}')
                if (start < 0 || end <= start) return@withContext null

                val products = JSONObject(responseTextPart.substring(start, end + 1))
                    .optJSONArray("products") ?: return@withContext null

                buildList {
                    for (index in 0 until products.length()) {
                        val item = products.optJSONObject(index) ?: continue
                        val name = item.optString("name").trim()
                        if (name.isBlank()) continue
                        val quantity = item.optDouble("quantity", 1.0).toInt().coerceIn(1, 4)
                        add(GeminiRecognizedProduct(
                            name = name,
                            category = item.optString("category", "Продукты").ifBlank { "Продукты" },
                            quantity = quantity.toFloat(),
                            shelfLifeDays = item.optInt("shelf_life_days", 7).coerceIn(1, 30)
                        ))
                    }
                }
            } finally {
                connection.disconnect()
            }
        } catch (error: Exception) {
            Log.w(TAG, "Gemini analysis failed; YOLO fallback will be used", error)
            null
        } finally {
            scaled?.recycle()
        }
    }
}
