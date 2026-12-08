package com.arkprogress

import android.app.Activity
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.arkprogress.data.AutoState
import com.arkprogress.data.ScriptRepository
import com.arkprogress.data.Sections
import com.arkprogress.data.StageIdentifier
import com.arkprogress.data.TextMatcher
import com.arkprogress.ocr.OcrEngine
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 按需识别：录屏会话常驻（授权后保持），但**只在用户点「识别」时**截一帧处理。
 *
 * 流程：截一帧 → 先认画面上的关卡标题（若与当前不同则切换）→
 * 已有当前剧情时再裁对白区域做 OCR，与 PRTS 剧本匹配后更新行号。
 *
 * 不做定时识别，避免后台不断改行号、覆盖掉正确存档。图像只在内存中处理，不落盘。
 */
class ScreenCaptureService : Service() {

    private val app: App get() = App.of(this)
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var screenWidth = 0
    private var screenHeight = 0

    @Volatile
    private var recognizeRequested = false

    private lateinit var scripts: ScriptRepository
    private val ocr by lazy { OcrEngine() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        scripts = ScriptRepository(File(filesDir, "scripts"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            AutoState.update(running = false, status = "未开启", lastText = "")
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RECOGNIZE) {
            if (projection != null) {
                recognizeRequested = true
                AutoState.update(status = "识别中…")
            } else {
                AutoState.update(status = "自动识别未开启")
            }
            return START_NOT_STICKY
        }
        val data = @Suppress("DEPRECATION") intent?.getParcelableExtra<Intent>(EXTRA_DATA)
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_OK) ?: Activity.RESULT_OK
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundNotification()
        startCapture(resultCode, data)
        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(this, App.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("泰拉日志 · 录屏识别")
            .setContentText("已就绪，点悬浮窗「识别」时读取画面")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(0, "停止", stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        if (projection != null) return
        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mediaProjection = manager.getMediaProjection(resultCode, data)
            if (mediaProjection == null) {
                AutoState.update(running = false, status = "录屏授权失效，请重新开启")
                stopSelf()
                return
            }
            projection = mediaProjection
            mediaProjection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    // 系统/用户撤销了录屏，令牌作废，交给下次手动开启。
                    stopSelf()
                }
            }, mainHandler)

            val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
            val (w, h) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = windowManager.currentWindowMetrics.bounds
                bounds.width() to bounds.height()
            } else {
                val metrics = resources.displayMetrics
                metrics.widthPixels to metrics.heightPixels
            }
            screenWidth = w
            screenHeight = h

            val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            imageReader = reader
            reader.setOnImageAvailableListener({ r -> onFrame(r) }, mainHandler)

            virtualDisplay = mediaProjection.createVirtualDisplay(
                "TerraLogCapture",
                w,
                h,
                resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                null,
            )

            AutoState.update(running = true, status = "录屏已就绪 · 点「识别」读画面", lastText = "")
        } catch (e: Exception) {
            Log.w(TAG, "startCapture failed", e)
            runCatching { virtualDisplay?.release() }
            runCatching { imageReader?.close() }
            virtualDisplay = null
            imageReader = null
            projection = null
            AutoState.update(running = false, status = "录屏授权失效，请重新开启", lastText = "")
            stopSelf()
        }
    }

    private fun onFrame(reader: ImageReader) {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        // 不做定时识别：没有「识别」请求就丢弃这一帧。
        if (!recognizeRequested || busy.get()) {
            image.close()
            return
        }
        recognizeRequested = false
        busy.set(true)

        val bitmap = runCatching { imageToBitmap(image) }.getOrNull()
        image.close()
        if (bitmap == null) {
            busy.set(false)
            return
        }
        worker.execute { recognizeOnce(bitmap) }
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val paddedWidth = image.width + rowPadding / pixelStride
        val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(buffer)
        if (paddedWidth == image.width) return padded
        val cropped = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
        padded.recycle()
        return cropped
    }

    /** 用户点「识别存档」后的一次性处理。 */
    private fun recognizeOnce(bitmap: Bitmap) {
        try {
            recognizeRegion(bitmap, 0)
        } catch (e: Exception) {
            Log.w(TAG, "recognizeOnce failed", e)
            AutoState.update(status = "识别异常：${e.message}")
            busy.set(false)
        }
    }

    /**
     * 依次尝试候选区域：右上关卡信息 → 更宽的右上区域 → 中间剧情卡片。
     * 不同分辨率的手机都能靠区域比例 + 游戏内容区自适应。
     */
    private fun recognizeRegion(bitmap: Bitmap, index: Int) {
        if (index >= REGION_CANDIDATES.size) {
            fallbackToDialogue(bitmap)
            return
        }
        val (region, isStoryCard) = REGION_CANDIDATES[index]
        val crop = cropPercentOfContent(bitmap, region)
        ocr.recognize(scaleForOcr(crop)) { lines ->
            val joined = lines.joinToString(" ").trim()
            Log.d(TAG, "region $index (${if (isStoryCard) "story" else "header"}): ${joined.take(140)}")
            val stage = StageIdentifier.identify(lines, app.catalog)
            Log.d(TAG, "stage match: ${stage?.pageTitle ?: "null"}")

            if (stage != null) {
                // 同一关卡时保留用户手动选的行动前/行动后，不要被默认值重置。
                val currentStory = app.progress.currentPageTitle?.let { app.catalog.story(it) }
                val matchedStory = app.catalog.story(stage.pageTitle)
                val sameStage = currentStory != null && matchedStory != null &&
                    currentStory.key == matchedStory.key
                val targetPage = if (sameStage) currentStory!!.pageTitle else stage.pageTitle
                if (targetPage != app.progress.currentPageTitle) {
                    app.progress.setCurrent(targetPage)
                }
                val target = app.catalog.story(targetPage) ?: matchedStory
                AutoState.update(
                    status = "已认出：${target?.title} · ${Sections.label(target?.section ?: stage.section)}",
                    lastText = joined.take(40),
                )
                busy.set(false)
                return@recognize
            }
            recognizeRegion(bitmap, index + 1)
        }
    }

    private fun fallbackToDialogue(bitmap: Bitmap) {
        val current = app.progress.currentPageTitle
        if (current == null) {
            AutoState.update(status = "未认出关卡，请对准关卡标题或剧情卡片")
            busy.set(false)
            return
        }
        val cropped = cropDialogueArea(bitmap)
        if (cropped.width < 8 || cropped.height < 8) {
            AutoState.update(status = "裁剪区域太小，调整对白区域")
            busy.set(false)
            return
        }
        val scaled = scaleToWidth(cropped, 1000)
        ocr.recognize(scaled) { textLines -> onDialogueResult(current, textLines) }
    }

    private fun onDialogueResult(pageTitle: String, ocrLines: List<String>) {
        val joined = ocrLines.joinToString(" ").trim()
        if (joined.length < 4) {
            AutoState.update(status = "未识别到文字")
            busy.set(false)
            return
        }
        worker.execute {
            try {
                val scriptLines = scripts.linesFor(pageTitle)
                if (scriptLines.isEmpty()) {
                    AutoState.update(status = "剧本获取失败，检查网络", lastText = joined.take(40))
                    return@execute
                }
                // 对白框可能有两三行，逐行匹配取最高分。
                var best: TextMatcher.Match? = null
                for (line in ocrLines) {
                    val candidate = TextMatcher.match(line, scriptLines) ?: continue
                    if (best == null || candidate.score > best!!.score) best = candidate
                }
                val match = best
                if (match == null) {
                    AutoState.update(status = "未匹配到台词", lastText = joined.take(40))
                    return@execute
                }
                app.progress.setLine(pageTitle, match.line.index)
                AutoState.update(
                    status = "识别：第 ${match.line.index} 行 · ${(match.score * 100).toInt()}%",
                    lastText = joined.take(40),
                )
            } finally {
                busy.set(false)
            }
        }
    }

    /**
     * 游戏画面按 16:9 渲染；宽屏手机会有黑边。
     * 这里先算出实际内容区，再按比例裁剪，避免把黑边/系统栏算进去。
     */
    private fun contentBounds(width: Int, height: Int): IntArray {
        val target = 16f / 9f
        return if (width.toFloat() / height > target) {
            val cw = (height * target).toInt()
            intArrayOf((width - cw) / 2, 0, cw, height)
        } else {
            val ch = (width / target).toInt()
            intArrayOf(0, (height - ch) / 2, width, ch)
        }
    }

    private fun cropPercentOfContent(bitmap: Bitmap, region: FloatArray): Bitmap {
        val bounds = contentBounds(bitmap.width, bitmap.height)
        val left = (bounds[0] + region[0] * bounds[2]).toInt()
        val top = (bounds[1] + region[1] * bounds[3]).toInt()
        val right = (bounds[0] + region[2] * bounds[2]).toInt()
        val bottom = (bounds[1] + region[3] * bounds[3]).toInt()
        val x = left.coerceIn(0, bitmap.width - 1)
        val y = top.coerceIn(0, bitmap.height - 1)
        val width = (right - x).coerceIn(1, bitmap.width - x)
        val height = (bottom - y).coerceIn(1, bitmap.height - y)
        return Bitmap.createBitmap(bitmap, x, y, width, height)
    }

    private fun cropDialogueArea(bitmap: Bitmap): Bitmap {
        val top = prefs.getInt(KEY_CROP_TOP, 58).coerceIn(0, 99) / 100f
        val bottom = prefs.getInt(KEY_CROP_BOTTOM, 94).coerceIn(1, 100) / 100f
        val left = prefs.getInt(KEY_CROP_LEFT, 4).coerceIn(0, 99) / 100f
        val right = prefs.getInt(KEY_CROP_RIGHT, 96).coerceIn(1, 100) / 100f
        val bounds = contentBounds(bitmap.width, bitmap.height)
        val x = (bounds[0] + left * bounds[2]).toInt().coerceIn(0, bitmap.width - 1)
        val y = (bounds[1] + top * bounds[3]).toInt().coerceIn(0, bitmap.height - 1)
        val width = (bounds[0] + right * bounds[2]).toInt().let { (it - x).coerceIn(1, bitmap.width - x) }
        val height = (bounds[1] + bottom * bounds[3]).toInt().let { (it - y).coerceIn(1, bitmap.height - y) }
        return Bitmap.createBitmap(bitmap, x, y, width, height)
    }

    /** 小区域放大到固定宽度再 OCR，文字更清楚。 */
    private fun scaleForOcr(bitmap: Bitmap, targetWidth: Int = 1200): Bitmap {
        val ratio = targetWidth.toFloat() / bitmap.width
        val w = targetWidth
        val h = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, w, h, true)
    }

    private fun scaleToWidth(bitmap: Bitmap, targetWidth: Int): Bitmap {
        if (bitmap.width <= targetWidth) return bitmap
        val height = (bitmap.height * targetWidth.toDouble() / bitmap.width).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, targetWidth, height, true)
    }

    private fun stopCapture() {
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        runCatching { projection?.stop() }
        virtualDisplay = null
        imageReader = null
        projection = null
        runCatching { ocr.close() }
        AutoState.update(running = false, status = "未开启", lastText = "")
    }

    override fun onDestroy() {
        stopCapture()
        worker.shutdownNow()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "result_data"
        const val ACTION_STOP = "com.arkprogress.action.STOP_CAPTURE"
        const val ACTION_RECOGNIZE = "com.arkprogress.action.RECOGNIZE_NOW"
        private const val TAG = "TerraLogCapture"
        private const val NOTIFICATION_ID = 1002

        // 关卡信息（战斗/地图界面右上）：OPERATION 代码 + 关卡名 + 推荐等级
        // 剧情卡片（纯剧情关中间）：REC / DS-ST-1 / STORY / 关卡名
        // 比例都相对游戏内容区，宽屏/不同分辨率的手机都能用。
        private val REGION_CANDIDATES = listOf(
            floatArrayOf(0.60f, 0.03f, 1.00f, 0.45f) to false,
            floatArrayOf(0.50f, 0.02f, 1.00f, 0.55f) to false,
            floatArrayOf(0.14f, 0.28f, 0.62f, 0.75f) to true,
            floatArrayOf(0.25f, 0.28f, 0.75f, 0.75f) to true,
        )

        const val KEY_CROP_TOP = "crop_top"
        const val KEY_CROP_BOTTOM = "crop_bottom"
        const val KEY_CROP_LEFT = "crop_left"
        const val KEY_CROP_RIGHT = "crop_right"
    }
}
