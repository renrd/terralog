package com.arkprogress

import android.app.Activity
import android.app.ActivityManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.arkprogress.data.AutoState
import com.arkprogress.ocr.OcrEngine
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private val app: App by lazy { App.of(this) }
    private val settings: SharedPreferences by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val overlayPrefs: SharedPreferences by lazy { getSharedPreferences("overlay", MODE_PRIVATE) }

    private lateinit var tvOverlayPermStatus: TextView
    private lateinit var btnOverlayPerm: TextView
    private lateinit var tvNotifPermStatus: TextView
    private lateinit var btnNotifPerm: TextView
    private lateinit var tvBatteryStatus: TextView
    private lateinit var btnBattery: TextView
    private lateinit var tvServiceStatus: TextView

    private lateinit var tvCurrentActivity: TextView
    private lateinit var tvCurrentStage: TextView
    private lateinit var tvCurrentLine: TextView
    private lateinit var btnCatalog: TextView
    private lateinit var btnNextUnread: TextView
    private lateinit var btnMark: TextView
    private lateinit var btnSave: TextView
    private lateinit var btnOverlayToggle: TextView

    private lateinit var tvSaveCount: TextView
    private lateinit var tvSaveEmpty: TextView
    private lateinit var saveList: LinearLayout

    private lateinit var switchAutoAdvance: Switch
    private lateinit var switchAutoUpdate: Switch
    private lateinit var switchAutoOverlay: Switch
    private lateinit var btnResetPos: TextView

    private lateinit var tvCatalogInfo: TextView
    private lateinit var btnCheckCatalog: TextView
    private lateinit var btnExport: TextView
    private lateinit var btnImport: TextView

    private lateinit var switchAuto: Switch
    private lateinit var switchAutoRequest: Switch
    private lateinit var tvAutoStatus: TextView
    private lateinit var tvCropTop: TextView
    private lateinit var seekCropTop: SeekBar
    private lateinit var tvCropBottom: TextView
    private lateinit var seekCropBottom: SeekBar
    private lateinit var btnAutoTest: TextView
    private var updatingAutoSwitch = false

    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri == null) return@registerForActivityResult
            runCatching {
                contentResolver.openOutputStream(uri)?.use {
                    it.write(app.progress.toJson().toString(2).toByteArray(Charsets.UTF_8))
                } ?: throw IllegalStateException("无法写入文件")
            }.onSuccess { toast("进度已导出") }
                .onFailure { toast("导出失败：${it.message}") }
        }

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val text = runCatching {
                contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.getOrNull()
            if (text.isNullOrBlank()) {
                toast("读取失败")
                return@registerForActivityResult
            }
            val json = runCatching { JSONObject(text) }.getOrElse {
                toast("不是有效的 JSON：${it.message}")
                return@registerForActivityResult
            }
            confirmImport(json)
        }

    private val notificationLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshStatus() }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                val intent = Intent(this, ScreenCaptureService::class.java)
                    .putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                    .putExtra(ScreenCaptureService.EXTRA_DATA, data)
                ContextCompat.startForegroundService(this, intent)
            } else {
                updatingAutoSwitch = true
                switchAuto.isChecked = false
                updatingAutoSwitch = false
                toast("已取消录屏授权")
            }
            // 录屏授权流程结束后再开悬浮窗，避免小圆点压住系统授权框。
            maybeAutoStartOverlay()
        }

    private val autoListener: () -> Unit = { runOnUiThread { refreshAutoCard() } }

    private val progressListener: () -> Unit = {
        refreshCurrent()
        refreshStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()
        setupListeners()
        autoCheckCatalog()
        if (savedInstanceState == null) {
            // 打开 App 时自动弹录屏授权、自动开启悬浮窗，省得下拉点。
            window.decorView.postDelayed({
                maybeAutoRequestProjection()
                maybeAutoStartOverlayIfNoProjectionPrompt()
            }, 500)
        }
    }

    private fun maybeAutoRequestProjection() {
        if (AutoState.running) return
        if (!settings.getBoolean(KEY_AUTO_REQUEST, true)) return
        if (isFinishing || isDestroyed) return
        updatingAutoSwitch = true
        switchAuto.isChecked = true
        updatingAutoSwitch = false
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun maybeAutoStartOverlayIfNoProjectionPrompt() {
        val willPrompt = settings.getBoolean(KEY_AUTO_REQUEST, true) && !AutoState.running
        if (!willPrompt) maybeAutoStartOverlay()
    }

    private fun maybeAutoStartOverlay() {
        if (!settings.getBoolean(KEY_AUTO_OVERLAY, true)) return
        if (!Settings.canDrawOverlays(this)) return
        if (isOverlayRunning()) return
        ContextCompat.startForegroundService(this, Intent(this, OverlayService::class.java))
        refreshStatus()
    }

    override fun onStart() {
        super.onStart()
        app.progress.addListener(progressListener)
        AutoState.addListener(autoListener)
        refreshAutoCard()
    }

    override fun onStop() {
        app.progress.removeListener(progressListener)
        AutoState.removeListener(autoListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        refreshCurrent()
        refreshAutoCard()
    }

    private fun bindViews() {
        tvOverlayPermStatus = findViewById(R.id.tvOverlayPermStatus)
        btnOverlayPerm = findViewById(R.id.btnOverlayPerm)
        tvNotifPermStatus = findViewById(R.id.tvNotifPermStatus)
        btnNotifPerm = findViewById(R.id.btnNotifPerm)
        tvBatteryStatus = findViewById(R.id.tvBatteryStatus)
        btnBattery = findViewById(R.id.btnBattery)
        tvServiceStatus = findViewById(R.id.tvServiceStatus)

        tvCurrentActivity = findViewById(R.id.tvCurrentActivity)
        tvCurrentStage = findViewById(R.id.tvCurrentStage)
        tvCurrentLine = findViewById(R.id.tvCurrentLine)
        btnCatalog = findViewById(R.id.btnCatalog)
        btnNextUnread = findViewById(R.id.btnNextUnread)
        btnMark = findViewById(R.id.btnMark)
        btnSave = findViewById(R.id.btnSave)
        btnOverlayToggle = findViewById(R.id.btnOverlayToggle)

        tvSaveCount = findViewById(R.id.tvSaveCount)
        tvSaveEmpty = findViewById(R.id.tvSaveEmpty)
        saveList = findViewById(R.id.saveList)

        switchAutoAdvance = findViewById(R.id.switchAutoAdvance)
        switchAutoUpdate = findViewById(R.id.switchAutoUpdate)
        switchAutoOverlay = findViewById(R.id.switchAutoOverlay)
        btnResetPos = findViewById(R.id.btnResetPos)

        tvCatalogInfo = findViewById(R.id.tvCatalogInfo)
        btnCheckCatalog = findViewById(R.id.btnCheckCatalog)
        btnExport = findViewById(R.id.btnExport)
        btnImport = findViewById(R.id.btnImport)

        switchAuto = findViewById(R.id.switchAuto)
        switchAutoRequest = findViewById(R.id.switchAutoRequest)
        tvAutoStatus = findViewById(R.id.tvAutoStatus)
        tvCropTop = findViewById(R.id.tvCropTop)
        seekCropTop = findViewById(R.id.seekCropTop)
        tvCropBottom = findViewById(R.id.tvCropBottom)
        seekCropBottom = findViewById(R.id.seekCropBottom)
        btnAutoTest = findViewById(R.id.btnAutoTest)
    }

    private fun setupListeners() {
        btnOverlayPerm.setOnClickListener {
            if (Settings.canDrawOverlays(this)) {
                toast("悬浮窗权限已授予")
            } else {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName"),
                    ),
                )
            }
        }

        btnNotifPerm.setOnClickListener {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                toast("当前系统无需通知权限")
            } else if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            } else {
                toast("通知权限已授予")
            }
        }

        btnBattery.setOnClickListener {
            if (isIgnoringBattery()) {
                toast("已忽略电池优化")
                return@setOnClickListener
            }
            val direct = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName"),
            )
            runCatching { startActivity(direct) }.onFailure {
                runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                    .onFailure { toast("无法打开电池优化设置") }
            }
        }

        btnCatalog.setOnClickListener {
            startActivity(Intent(this, CatalogActivity::class.java))
        }

        btnNextUnread.setOnClickListener {
            val current = app.progress.currentPageTitle?.let { app.catalog.story(it) }
                ?: run {
                    toast("请先在剧情目录中选择一条剧情")
                    return@setOnClickListener
                }
            val next = app.catalog.nextUnread(current) { app.progress.isDone(it) }
            if (next == null) {
                toast("后面没有未读剧情了")
            } else {
                app.progress.setCurrent(next.pageTitle)
                refreshCurrent()
            }
        }

        btnMark.setOnClickListener {
            val pageTitle = app.progress.currentPageTitle ?: run {
                toast("请先在剧情目录中选择一条剧情")
                return@setOnClickListener
            }
            val nowDone = app.progress.toggleDone(pageTitle)
            if (nowDone && settings.getBoolean(KEY_AUTO_ADVANCE, true)) {
                val current = app.catalog.story(pageTitle)
                val next = app.catalog.nextUnread(current) { app.progress.isDone(it) }
                if (next != null) app.progress.setCurrent(next.pageTitle)
            }
            refreshCurrent()
        }

        btnOverlayToggle.setOnClickListener {
            if (isOverlayRunning()) {
                stopService(Intent(this, OverlayService::class.java))
                toast("已停止悬浮窗")
                refreshStatus()
                window.decorView.postDelayed({ refreshStatus() }, 400)
                return@setOnClickListener
            }
            if (!Settings.canDrawOverlays(this)) {
                toast("请先授予悬浮窗权限")
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName"),
                    ),
                )
                return@setOnClickListener
            }
            ContextCompat.startForegroundService(this, Intent(this, OverlayService::class.java))
            toast("正在开启悬浮窗…")
            refreshStatus()
            // 服务启动是异步的，稍后再刷新一次状态。
            window.decorView.postDelayed({ refreshStatus() }, 800)
        }

        btnSave.setOnClickListener { saveCurrent() }

        switchAutoAdvance.isChecked = settings.getBoolean(KEY_AUTO_ADVANCE, true)
        switchAutoAdvance.setOnCheckedChangeListener { _, checked ->
            settings.edit().putBoolean(KEY_AUTO_ADVANCE, checked).apply()
        }

        switchAutoOverlay.isChecked = settings.getBoolean(KEY_AUTO_OVERLAY, true)
        switchAutoOverlay.setOnCheckedChangeListener { _, checked ->
            settings.edit().putBoolean(KEY_AUTO_OVERLAY, checked).apply()
        }

        switchAutoUpdate.isChecked = settings.getBoolean(CatalogUpdater.KEY_AUTO_UPDATE, true)
        switchAutoUpdate.setOnCheckedChangeListener { _, checked ->
            settings.edit().putBoolean(CatalogUpdater.KEY_AUTO_UPDATE, checked).apply()
            if (checked) autoCheckCatalog()
        }

        btnResetPos.setOnClickListener {
            overlayPrefs.edit().remove("overlay_x").remove("overlay_y").apply()
            toast("悬浮窗位置已重置，重新开启后生效")
        }

        btnExport.setOnClickListener {
            exportLauncher.launch("terralog-progress.json")
        }

        btnImport.setOnClickListener {
            importLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
        }

        btnCheckCatalog.setOnClickListener { checkCatalogNow() }

        setupAuto()
    }

    private fun setupAuto() {
        switchAutoRequest.isChecked = settings.getBoolean(KEY_AUTO_REQUEST, true)
        switchAutoRequest.setOnCheckedChangeListener { _, checked ->
            settings.edit().putBoolean(KEY_AUTO_REQUEST, checked).apply()
        }
        seekCropTop.progress = settings.getInt(ScreenCaptureService.KEY_CROP_TOP, 58)
        seekCropBottom.progress = settings.getInt(ScreenCaptureService.KEY_CROP_BOTTOM, 94)
        settings.edit()
            .putInt(ScreenCaptureService.KEY_CROP_TOP, seekCropTop.progress)
            .putInt(ScreenCaptureService.KEY_CROP_BOTTOM, seekCropBottom.progress)
            .apply()
        updateCropLabels()

        switchAuto.setOnCheckedChangeListener { _, checked ->
            if (updatingAutoSwitch) return@setOnCheckedChangeListener
            if (checked) {
                val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                projectionLauncher.launch(manager.createScreenCaptureIntent())
            } else {
                // 主动停止时清掉保存的授权令牌，避免下次启动又被自动拉起。
                if (AutoState.running) {
                    startService(
                        Intent(this, ScreenCaptureService::class.java)
                            .setAction(ScreenCaptureService.ACTION_STOP),
                    )
                }
                refreshAutoCard()
            }
        }

        seekCropTop.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                if (seekCropBottom.progress <= progress + 5) {
                    seekCropBottom.progress = (progress + 6).coerceAtMost(100)
                    settings.edit().putInt(ScreenCaptureService.KEY_CROP_BOTTOM, seekCropBottom.progress).apply()
                }
                settings.edit().putInt(ScreenCaptureService.KEY_CROP_TOP, progress).apply()
                updateCropLabels()
            }

            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })

        seekCropBottom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val clamped = progress.coerceAtLeast(seekCropTop.progress + 5).coerceAtMost(100)
                if (clamped != progress) bar.progress = clamped else {
                    settings.edit().putInt(ScreenCaptureService.KEY_CROP_BOTTOM, clamped).apply()
                    updateCropLabels()
                }
            }

            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })

        btnAutoTest.setOnClickListener { runOcrSelfTest() }
    }

    private fun updateCropLabels() {
        tvCropTop.text = "对白上沿 ${seekCropTop.progress}%"
        tvCropBottom.text = "对白下沿 ${seekCropBottom.progress}%"
    }

    private fun refreshAutoCard() {
        if (!::switchAuto.isInitialized) return
        updatingAutoSwitch = true
        switchAuto.isChecked = AutoState.running
        updatingAutoSwitch = false
        tvAutoStatus.text = buildString {
            append(AutoState.status)
            if (AutoState.lastText.isNotBlank()) append("\n识别文本：").append(AutoState.lastText)
        }
    }

    private fun runOcrSelfTest() {
        val bitmap = Bitmap.createBitmap(1000, 220, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 64f
        }
        canvas.drawText("霜星：博士，请跟我来。", 40f, 130f, paint)
        tvAutoStatus.text = "OCR 测试中…"
        val engine = OcrEngine()
        engine.recognize(bitmap) { lines ->
            engine.close()
            runOnUiThread {
                tvAutoStatus.text = if (lines.isEmpty()) {
                    "OCR 测试：失败"
                } else {
                    "OCR 测试：" + lines.joinToString(" / ")
                }
            }
        }
    }

    private fun refreshStatus() {
        val overlayGranted = Settings.canDrawOverlays(this)
        tvOverlayPermStatus.text = if (overlayGranted) "已授予" else "未授予"
        btnOverlayPerm.text = if (overlayGranted) "已授权" else "去授权"

        val notifGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        tvNotifPermStatus.text = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> "无需"
            notifGranted -> "已授予"
            else -> "未授予"
        }
        btnNotifPerm.text = if (notifGranted) "已授权" else "去授权"

        tvBatteryStatus.text = if (isIgnoringBattery()) "已忽略" else "未忽略"
        btnBattery.text = if (isIgnoringBattery()) "已设置" else "去设置"

        val running = isOverlayRunning()
        tvServiceStatus.text = if (running) "运行中" else "未运行"
        btnOverlayToggle.text = if (running) "停止悬浮窗" else "开启悬浮窗"

        refreshCatalogInfo()
    }

    private fun refreshCurrent() {
        refreshSaves()
        val pageTitle = app.progress.currentPageTitle
        val story = pageTitle?.let { app.catalog.story(it) }
        if (story == null) {
            tvCurrentActivity.text = "未选择剧情"
            tvCurrentStage.text = "从剧情目录选择正在观看的剧情，悬浮窗会同步显示"
            tvCurrentLine.text = "上次：—"
            return
        }
        val chapter = app.catalog.chapterOf(story)
        val stage = app.catalog.stageOf(story)
        val entry = app.progress.entry(story.pageTitle)
        tvCurrentActivity.text = "${chapter.activity.ifBlank { chapter.name }} · ${stage.title}"
        tvCurrentStage.text = buildString {
            append(story.sectionLabel)
            append(if (entry?.done == true) " · 已标记" else " · 未标记")
        }
        val line = entry?.lineIndex ?: 0
        tvCurrentLine.text = if (line > 0) {
            "上次：${story.sectionLabel} · 第 $line 行"
        } else {
            "上次：${story.sectionLabel} · 未记行号"
        }
    }

    /** 把当前选中的剧情位置存进所属章节；同章节覆盖，不同章节/活动新增。 */
    private fun saveCurrent() {
        val pageTitle = app.progress.currentPageTitle ?: run {
            toast("先在剧情目录选择，或开启自动识别并停在关卡界面，让它自动认出章节")
            return
        }
        val story = app.catalog.story(pageTitle) ?: run {
            toast("剧情目录里找不到当前节点，可能已更新")
            return
        }
        val chapter = app.catalog.chapterOf(story)
        val stage = app.catalog.stageOf(story)
        val line = app.progress.entry(pageTitle)?.lineIndex ?: 0
        val existing = app.progress.saveFor(chapter.label)
        if (existing != null && (existing.pageTitle != pageTitle || existing.lineIndex != line)) {
            AlertDialog.Builder(this)
                .setTitle("覆盖存档")
                .setMessage("将覆盖：${chapter.label} · ${stage.title} · ${story.sectionLabel} · 第 $line 行")
                .setNegativeButton("取消", null)
                .setPositiveButton("覆盖") { _, _ -> performSave(pageTitle, chapter.label, line) }
                .show()
            return
        }
        performSave(pageTitle, chapter.label, line)
    }

    private fun performSave(pageTitle: String, chapterKey: String, line: Int) {
        val existed = app.progress.saveFor(chapterKey) != null
        app.progress.save(chapterKey, pageTitle, line)
        refreshCurrent()
        toast(if (existed) "已更新存档：$chapterKey" else "已新增存档：$chapterKey")
    }

    private fun refreshSaves() {
        saveList.removeAllViews()
        var shown = 0
        for (save in app.progress.saves()) {
            val story = app.catalog.story(save.pageTitle) ?: continue
            val chapter = app.catalog.chapterOf(story)
            val stage = app.catalog.stageOf(story)
            val entry = app.progress.entry(save.pageTitle)
            val current = app.progress.currentPageTitle == save.pageTitle

            val row = layoutInflater.inflate(R.layout.item_recent, saveList, false)
            row.findViewById<TextView>(R.id.tvRecentTitle).text = chapter.label

            val line = entry?.lineIndex ?: 0
            row.findViewById<TextView>(R.id.tvRecentSub).text = buildString {
                append(stage.title).append(" · ").append(story.sectionLabel)
                if (line > 0) append(" · 第 ").append(line).append(" 行")
                if (entry?.done == true) append(" · 已看")
            }

            val badge = row.findViewById<TextView>(R.id.tvRecentBadge)
            badge.text = if (current) "当前" else "切换"
            badge.setTextColor(if (current) 0xFFE8C470.toInt() else 0xFF98A2B3.toInt())

            row.setOnClickListener {
                app.progress.setCurrent(save.pageTitle)
                refreshCurrent()
            }
            val undo = row.findViewById<TextView>(R.id.btnRecentUndo)
            undo.visibility = if (app.progress.canUndoSave(save.chapterKey)) View.VISIBLE else View.GONE
            undo.setOnClickListener {
                val restored = app.progress.undoSave(save.chapterKey)
                if (restored != null) {
                    refreshCurrent()
                    toast("已回退存档：${restored.pageTitle} · 第 ${restored.lineIndex} 行")
                } else {
                    toast("没有可回退的存档")
                }
            }
            row.findViewById<TextView>(R.id.btnRecentRemove).setOnClickListener {
                app.progress.removeSave(save.chapterKey)
                toast("已删除存档（行号记录保留）")
                refreshSaves()
            }
            saveList.addView(row)
            shown++
        }
        tvSaveCount.text = if (shown > 0) "$shown 个" else ""
        tvSaveEmpty.visibility = if (shown == 0) View.VISIBLE else View.GONE
    }

    private fun refreshCatalogInfo() {
        val catalog = app.catalog
        val source = if (app.hasRemoteCatalog) "在线更新目录" else "内置目录"
        val date = catalog.generatedAt.ifBlank { "—" }
        tvCatalogInfo.text = "$source · $date · ${catalog.size} 条"
    }

    private fun autoCheckCatalog() {
        Thread {
            val result = runCatching { CatalogUpdater.autoCheck(app) }.getOrNull() ?: return@Thread
            runOnUiThread {
                refreshCatalogInfo()
                refreshCurrent()
                if (result.updated) toast(result.message)
            }
        }.start()
    }

    private fun checkCatalogNow() {
        btnCheckCatalog.isEnabled = false
        btnCheckCatalog.text = "检查中…"
        Thread {
            val outcome = runCatching { CatalogUpdater.checkAndUpdate(app) }
            runOnUiThread {
                btnCheckCatalog.isEnabled = true
                btnCheckCatalog.text = "检查更新"
                refreshCatalogInfo()
                refreshCurrent()
                outcome.onSuccess { toast(it.message) }
                    .onFailure { toast("更新失败：${it.message}") }
            }
        }.start()
    }

    private fun confirmImport(json: JSONObject) {
        AlertDialog.Builder(this)
            .setTitle("导入进度")
            .setMessage("导入会覆盖当前本机进度，确定继续吗？")
            .setNegativeButton("取消", null)
            .setPositiveButton("覆盖导入") { _, _ ->
                runCatching { app.progress.replaceAll(json) }
                    .onSuccess {
                        refreshCurrent()
                        toast("导入完成")
                    }
                    .onFailure { toast("导入失败：${it.message}") }
            }
            .show()
    }

    private fun isIgnoringBattery(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun isOverlayRunning(): Boolean {
        val am = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        return am.getRunningServices(Int.MAX_VALUE).any {
            it.service.className == OverlayService::class.java.name
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val KEY_AUTO_ADVANCE = "auto_advance"
        private const val KEY_AUTO_REQUEST = "auto_request_projection"
        private const val KEY_AUTO_OVERLAY = "auto_start_overlay"
    }
}



