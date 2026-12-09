package com.example.smartfridge.ml

import android.content.Context
import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Stores reviewed camera frames as a local training-candidate dataset.
 * These records do not change model weights; they can be exported for a later YOLO retraining run.
 */
class RecognitionFeedbackStore(context: Context) {
    private val root = File(context.applicationContext.filesDir, "recognition_feedback").apply {
        mkdirs()
    }

    @Synchronized
    fun save(
        bitmap: Bitmap,
        modelDetections: List<RecognizedProduct>,
        correctedLabels: List<String>
    ): File {
        require(correctedLabels.none { it.isBlank() }) { "Corrected labels must not be blank" }
        val id = "${System.currentTimeMillis()}_${UUID.randomUUID()}"
        val imageFile = File(root, "$id.jpg")
        val metadataFile = File(root, "$id.json")

        FileOutputStream(imageFile).use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, output)) {
                "Could not encode feedback image"
            }
        }

        val detections = JSONArray()
        modelDetections.forEach { item ->
            detections.put(JSONObject().apply {
                put("name", item.name)
                put("confidence", item.confidence.toDouble())
                put("left", item.left.toDouble())
                put("top", item.top.toDouble())
                put("right", item.right.toDouble())
                put("bottom", item.bottom.toDouble())
            })
        }

        val corrections = JSONArray()
        correctedLabels.forEach { corrections.put(it.trim()) }

        metadataFile.writeText(JSONObject().apply {
            put("schema_version", 1)
            put("created_at", System.currentTimeMillis())
            put("image", imageFile.name)
            put("model_detections", detections)
            put("corrected_labels", corrections)
            put("review_status", "user_corrected")
        }.toString(2))

        return metadataFile
    }

    fun sampleCount(): Int =
        root.listFiles()?.count { it.extension.equals("json", ignoreCase = true) } ?: 0

    fun directory(): File = root
}
