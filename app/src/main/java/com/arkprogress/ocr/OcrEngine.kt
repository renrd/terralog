package com.arkprogress.ocr

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions

/** ML Kit 离线中文 OCR 的薄封装（bundle 模型，不依赖 Play 服务）。 */
class OcrEngine {

    private val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())

    /** 返回识别到的每一行文本（已去掉空行），方便逐行与剧本比对。 */
    fun recognize(bitmap: Bitmap, onDone: (List<String>) -> Unit) {
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { text ->
                val lines = text.textBlocks
                    .flatMap { it.lines }
                    .map { it.text.trim() }
                    .filter { it.isNotEmpty() }
                onDone(lines)
            }
            .addOnFailureListener { onDone(emptyList()) }
    }

    fun close() {
        runCatching { recognizer.close() }
    }
}
