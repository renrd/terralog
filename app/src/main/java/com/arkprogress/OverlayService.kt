package com.arkprogress

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.arkprogress.data.AutoState
import com.arkprogress.data.Stage
import com.arkprogress.data.Story
import kotlin.math.abs

/**
 * 外置悬浮窗：在官方方舟上方显示当前剧情进度，并提供「标记已看 / 上一节 / 识别存档 / 直接存档」。
 *
 * 只绘制自己的窗口，不注入、不读取游戏、不模拟点击。
 */
class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var root: FrameLayout
    private lateinit var bubble: LinearLayout
    private lateinit var panel: LinearLayout
    private lateinit var params: WindowManager.LayoutParams

    private lateinit var panelActivity: TextView
    private lateinit var panelStage: TextView
    private lateinit var panelLine: TextView
    private lateinit var sectionsRow: LinearLayout
    private lateinit var recentScroll: HorizontalScrollView
    private lateinit var recentRow: LinearLayout
    private lateinit var saveConfirmRow: LinearLayout
    private lateinit var saveConfirmText: TextView
    private var pendingSavePage: String? = null
    private var pendingSaveNote: String = ""
    private lateinit var btnMark: TextView
    private lateinit var btnPrev: TextView
    private lateinit var btnNextSection: TextView
    private lateinit var btnSave: TextView

    private var expanded = false

    private val app: App get() = App.of(this)
    private val overlayPrefs by lazy { getSharedPreferences("overlay", MODE_PRIVATE) }
    private val settings by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val onProgressChanged: () -> Unit = { runOnMain { render() } }
    private val onAutoStateChanged: () -> Unit = { runOnMain { handleAutoStateChanged() } }

    private var pendingRecognizeSave = false
    private var lastAutoRevision = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startInForeground()

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        buildViews()

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val (initialX, initialY) = initialPosition()
            x = initialX
            y = initialY
        }
        savePosition()

        windowManager.addView(root, params)
        app.progress.addListener(onProgressChanged)
        AutoState.addListener(onAutoStateChanged)
        render()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        app.progress.removeListener(onProgressChanged)
        AutoState.removeListener(onAutoStateChanged)
        if (::root.isInitialized) {
            runCatching { windowManager.removeViewImmediate(root) }
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    // ---- 前台通知 ----

    private fun startInForeground() {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(this, App.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("泰拉日志悬浮窗")
            .setContentText("记录剧情进度 · 点击打开应用")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(0, "关闭悬浮窗", stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    // ---- 视图 ----

    private fun buildViews() {
        root = FrameLayout(this)

        bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = bubbleBackground()
            contentDescription = "泰拉日志"
        }
        attachBubbleTouch()

        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = panelBackground()
            elevation = dp(10).toFloat()
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        panelActivity = TextView(this).apply {
            setTextColor(0xFFC6B084.toInt())
            textSize = 11f
            letterSpacing = 0.12f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val collapseButton = TextView(this).apply {
            text = "收起"
            textSize = 12f
            setTextColor(0xFF8C949E.toInt())
            setPadding(dp(10), dp(6), dp(2), dp(6))
            setOnClickListener { collapse() }
        }
        val appIcon = TextView(this).apply {
            text = "▦"
            textSize = 14f
            setTextColor(0xFFC6B084.toInt())
            setPadding(dp(8), dp(2), dp(8), dp(2))
            contentDescription = "打开应用"
            setOnClickListener { openApp() }
        }
        header.addView(panelActivity, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(appIcon)
        header.addView(space(dp(12)))
        header.addView(collapseButton)
        attachDrag(header)
        panel.addView(header)

        panelStage = TextView(this).apply {
            setTextColor(0xFFE4E8ED.toInt())
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(4), 0, 0)
        }
        panel.addView(panelStage)

        sectionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        panel.addView(sectionsRow)

        recentScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(6), 0, 0)
        }
        recentRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        recentScroll.addView(recentRow)
        panel.addView(recentScroll)

        panelLine = TextView(this).apply {
            setTextColor(0xFF8C949E.toInt())
            textSize = 11f
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.02f
            setPadding(0, dp(8), 0, 0)
        }
        panel.addView(panelLine)

        // 覆盖确认：避免把存档误存到错误的位置。
        saveConfirmRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        saveConfirmText = TextView(this).apply {
            setTextColor(0xFFC6B084.toInt())
            textSize = 10f
        }
        saveConfirmRow.addView(saveConfirmText)
        val confirmButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        val btnConfirm = actionButton("确认存档", BtnTone.SOLID_GOLD) { confirmPendingSave() }
        val btnCancel = actionButton("取消") { cancelPendingSave() }
        confirmButtons.addView(btnConfirm, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        confirmButtons.addView(space(dp(8)))
        confirmButtons.addView(btnCancel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        saveConfirmRow.addView(confirmButtons)
        panel.addView(saveConfirmRow)

        // 第 1 行：剧情导航（上一节 / 下一节）
        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        btnPrev = actionButton("‹ 上一节") { previousSection() }
        btnNextSection = actionButton("下一节 ›") { nextSection() }
        navRow.addView(btnPrev, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        navRow.addView(space(dp(8)))
        navRow.addView(btnNextSection, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(navRow)

        // 第 2 行：进度标记（整行，主按钮）
        val markRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        btnMark = actionButton("标记已看", BtnTone.ACCENT) {
            val pageTitle = app.progress.currentPageTitle ?: return@actionButton
            val nowDone = app.progress.toggleDone(pageTitle)
            if (nowDone && settings.getBoolean(KEY_AUTO_ADVANCE, true)) {
                advanceFrom(pageTitle)
            }
        }
        markRow.addView(btnMark, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(markRow)

        // 第 3 行：存档（识别 / 不识别）
        val saveRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        btnSave = actionButton("识别存档", BtnTone.GOLD) { requestSave() }
        val btnDirectSave = actionButton("直接存档") { directSave() }
        saveRow.addView(btnSave, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        saveRow.addView(space(dp(8)))
        saveRow.addView(btnDirectSave, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(saveRow)

        val panelParams = LinearLayout.LayoutParams(dp(276), LinearLayout.LayoutParams.WRAP_CONTENT)
        root.addView(bubble, FrameLayout.LayoutParams(dp(30), dp(30)))
        root.addView(panel, panelParams)
        panel.visibility = View.GONE
    }

    private enum class BtnTone { GHOST, ACCENT, GOLD, SOLID_GOLD }

    private fun actionButton(
        label: String,
        tone: BtnTone = BtnTone.GHOST,
        onClick: () -> Unit,
    ): TextView =
        TextView(this).apply {
            text = label
            textSize = 13f
            letterSpacing = 0.02f
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(10), dp(6), dp(10))
            background = when (tone) {
                BtnTone.GHOST -> ghostButtonBackground(0x662C333A, 0x22E4E8ED)
                BtnTone.ACCENT -> ghostButtonBackground(0x80C6B084.toInt(), 0x33C6B084)
                BtnTone.GOLD -> ghostButtonBackground(0x80C6B084.toInt(), 0x33C6B084)
                BtnTone.SOLID_GOLD -> RippleDrawable(
                    ColorStateList.valueOf(0x401A1710),
                    rounded(0xFFC6B084.toInt(), 2),
                    null,
                )
            }
            setTextColor(
                when (tone) {
                    BtnTone.GHOST -> 0xFFE4E8ED.toInt()
                    BtnTone.ACCENT -> 0xFFC6B084.toInt()
                    BtnTone.GOLD -> 0xFFC6B084.toInt()
                    BtnTone.SOLID_GOLD -> 0xFF1A1710.toInt()
                },
            )
            setOnClickListener { onClick() }
        }

    private fun ghostButtonBackground(strokeColor: Int, rippleColor: Int): Drawable {
        val shape = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(2).toFloat()
            setColor(Color.TRANSPARENT)
            setStroke(dp(1), strokeColor)
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), shape, null)
    }

    private fun space(width: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(width, 1)
    }

    // ---- 拖动 ----

    private var dragStartX = 0
    private var dragStartY = 0
    private var dragFromRawX = 0f
    private var dragFromRawY = 0f
    private var dragging = false

    private fun attachDrag(view: View) {
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = params.x
                    dragStartY = params.y
                    dragFromRawX = event.rawX
                    dragFromRawY = event.rawY
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - dragFromRawX
                    val dy = event.rawY - dragFromRawY
                    if (!dragging && (abs(dx) > dp(4) || abs(dy) > dp(4))) dragging = true
                    if (dragging) moveTo(dragStartX + dx.toInt(), dragStartY + dy.toInt())
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) savePosition()
                }
            }
            true
        }
    }

    private fun attachBubbleTouch() {
        var downRawX = 0f
        var downRawY = 0f
        var moved = false
        bubble.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragStartX = params.x
                    dragStartY = params.y
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!moved && (abs(dx) > dp(6) || abs(dy) > dp(6))) moved = true
                    if (moved) moveTo(dragStartX + dx.toInt(), dragStartY + dy.toInt())
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) snapCollapsedToEdge() else expand()
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (moved) snapCollapsedToEdge()
                }
            }
            true
        }
    }

    /** 收起态吸附到最近的一侧，只露出半个圆点。 */
    private fun snapCollapsedToEdge(sideOverride: Int? = null) {
        val screen = screenSize()
        val half = dp(DOT_SIZE_DP / 2)
        val side = sideOverride
            ?: if (params.x + root.width / 2 < screen.first / 2) -1 else 1
        val maxY = (screen.second - dp(DOT_SIZE_DP)).coerceAtLeast(0)
        params.y = params.y.coerceIn(0, maxY)
        params.x = if (side < 0) -half else screen.first - half
        overlayPrefs.edit().putInt(KEY_SIDE, side).putInt(KEY_Y, params.y).apply()
        runCatching { windowManager.updateViewLayout(root, params) }
    }

    private fun moveTo(x: Int, y: Int) {
        val screen = screenSize()
        val maxX = (screen.first - root.width).coerceAtLeast(0)
        val maxY = (screen.second - root.height).coerceAtLeast(0)
        params.x = x.coerceIn(0, maxX)
        params.y = y.coerceIn(0, maxY)
        windowManager.updateViewLayout(root, params)
    }

    private fun savePosition() {
        overlayPrefs.edit().putInt(KEY_X, params.x).putInt(KEY_Y, params.y).apply()
    }

    /**
     * 读取上次位置；收起态吸附在屏幕侧边，只露出半个圆点。
     * 位置无效时回到右侧默认位置。
     */
    private fun initialPosition(): Pair<Int, Int> {
        val screen = screenSize()
        val half = dp(DOT_SIZE_DP / 2)
        val side = overlayPrefs.getInt(KEY_SIDE, 1)
        val savedY = overlayPrefs.getInt(KEY_Y, Int.MIN_VALUE)
        val defaultY = dp(120)
        val y = if (savedY == Int.MIN_VALUE) {
            defaultY
        } else {
            savedY.coerceIn(0, (screen.second - dp(DOT_SIZE_DP)).coerceAtLeast(0))
        }
        val x = if (side < 0) -half else screen.first - half
        return x to y
    }

    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = resources.displayMetrics
            metrics.widthPixels to metrics.heightPixels
        }
    }

    // ---- 展开 / 收起 ----

    private fun expand() {
        expanded = true
        bubble.visibility = View.GONE
        panel.visibility = View.VISIBLE
        val screen = screenSize()
        val panelWidth = dp(276)
        val side = overlayPrefs.getInt(KEY_SIDE, 1)
        params.x = if (side < 0) dp(8) else (screen.first - panelWidth - dp(8)).coerceAtLeast(dp(8))
        params.y = params.y.coerceIn(0, (screen.second - dp(200)).coerceAtLeast(0))
        runCatching { windowManager.updateViewLayout(root, params) }
        // 面板变高后如超出屏幕，再往上收一下。
        root.post {
            val maxY = (screenSize().second - root.height).coerceAtLeast(0)
            if (params.y > maxY) {
                params.y = maxY
                runCatching { windowManager.updateViewLayout(root, params) }
            }
        }
        render()
    }

    private fun collapse() {
        expanded = false
        val screen = screenSize()
        val side = if (params.x + dp(276) / 2 < screen.first / 2) -1 else 1
        panel.visibility = View.GONE
        bubble.visibility = View.VISIBLE
        snapCollapsedToEdge(side)
        render()
    }

    // ---- 渲染 ----

    private fun render() {
        // 确认框还在时，如果用户切了行动前/行动后（或换了剧情），
        // 把确认目标跟着更新，而不是把确认框收掉。
        val currentForConfirm = app.progress.currentPageTitle
        if (pendingSavePage != null) {
            if (currentForConfirm == null) {
                cancelPendingSave()
            } else if (pendingSavePage != currentForConfirm) {
                showSaveConfirm(currentForConfirm, pendingSaveNote)
            }
        }
        val story = app.progress.currentPageTitle?.let { app.catalog.story(it) }
        if (story == null) {
            panelActivity.text = "未选择剧情"
            panelStage.text = "先从应用里的剧情目录选择剧情"
            panelLine.text = ""
            sectionsRow.visibility = View.GONE
            recentScroll.visibility = View.GONE
            btnMark.visibility = View.GONE
            btnPrev.visibility = View.GONE
            btnNextSection.visibility = View.GONE
            return
        }

        sectionsRow.visibility = View.VISIBLE
        btnMark.visibility = View.VISIBLE
        btnPrev.visibility = View.VISIBLE
        btnNextSection.visibility = View.VISIBLE

        val chapter = app.catalog.chapterOf(story)
        val stage = app.catalog.stageOf(story)
        val entry = app.progress.entry(story.pageTitle)
        val sectionLabel = story.sectionLabel
        val line = entry?.lineIndex ?: 0

        panelActivity.text = chapter.label
        panelStage.text = "${stage.title} · $sectionLabel"
        panelLine.text = if (line > 0) {
            "上次：$sectionLabel · 第 $line 行"
        } else {
            "上次：$sectionLabel · 未记行号"
        }
        btnMark.text = if (entry?.done == true) "取消已看" else "标记已看"
        rebuildSections(stage, story)
        rebuildRecent(story)
    }

    private fun rebuildSections(stage: Stage, current: Story) {
        sectionsRow.removeAllViews()
        for (story in stage.stories) {
            val done = app.progress.isDone(story.pageTitle)
            val selected = story.pageTitle == current.pageTitle
            val chip = TextView(this).apply {
                text = (if (done) "● " else "○ ") + story.sectionLabel
                textSize = 11f
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setTextColor(
                    when {
                        selected -> 0xFFC6B084.toInt()
                        done -> 0xFFA89A78.toInt()
                        else -> 0xFF8C949E.toInt()
                    }
                )
                background = if (selected) chipSelectedBackground() else chipBackground()
                setOnClickListener {
                    // 切换行动前/后时，如果正在等待确认存档，确认框要跟着换目标，
                    // 不能因为重绘而消失。
                    val note = pendingSaveNote
                    val hadConfirm = pendingSavePage != null
                    app.progress.setCurrent(story.pageTitle)
                    if (hadConfirm) {
                        showSaveConfirm(story.pageTitle, note)
                    }
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) }
            sectionsRow.addView(chip, lp)
        }
    }

    // ---- 动作 ----

    /** 回到目录顺序里的上一节剧情（行动后 → 行动前 → 上一关）。 */
    private fun previousSection() {
        val pageTitle = app.progress.currentPageTitle ?: run {
            toast("没有当前剧情")
            return
        }
        val story = app.catalog.story(pageTitle) ?: run {
            toast("目录里找不到当前剧情")
            return
        }
        val position = app.catalog.positionOf(story)
        if (position <= 0) {
            toast("已经是第一节了")
            return
        }
        val previous = app.catalog.stories[position - 1]
        app.progress.setCurrent(previous.pageTitle)
        toast("已回到：${previous.title} · ${previous.sectionLabel}")
    }

    /** 前进到目录顺序里的下一节剧情。 */
    private fun nextSection() {
        val pageTitle = app.progress.currentPageTitle ?: run {
            toast("没有当前剧情")
            return
        }
        val story = app.catalog.story(pageTitle) ?: run {
            toast("目录里找不到当前剧情")
            return
        }
        val position = app.catalog.positionOf(story)
        if (position >= app.catalog.stories.size - 1) {
            toast("已经是最后一节了")
            return
        }
        val next = app.catalog.stories[position + 1]
        app.progress.setCurrent(next.pageTitle)
        toast("已到：${next.title} · ${next.sectionLabel}")
    }

    /** 不识别画面，直接按当前选择存档（和 App 里的「存档」一致）。 */
    private fun directSave() {
        val pageTitle = app.progress.currentPageTitle ?: run {
            toast("先选剧情，或用「识别存档」识别当前画面")
            return
        }
        val story = app.catalog.story(pageTitle) ?: run {
            toast("目录里找不到当前剧情")
            return
        }
        val chapter = app.catalog.chapterOf(story)
        val line = app.progress.entry(pageTitle)?.lineIndex ?: 0
        val existing = app.progress.saveFor(chapter.label)
        if (existing != null && (existing.pageTitle != pageTitle || existing.lineIndex != line)) {
            showSaveConfirm(pageTitle, "（直接存档）")
        } else {
            performSave(pageTitle, chapter.label, line)
        }
    }

    private fun advanceFrom(pageTitle: String) {
        val current = app.catalog.story(pageTitle)
        val next = app.catalog.nextUnread(current) { app.progress.isDone(it) }
        if (next == null) {
            toast("后面没有未读剧情了")
            return
        }
        app.progress.setCurrent(next.pageTitle)
    }

    /**
     * 识别存档：有录屏会话时先识别当前画面，识别成功后才让你确认存档；
     * 没开录屏或识别失败时不给存档，避免把旧位置误存进去。
     */
    private fun requestSave() {
        if (!AutoState.running) {
            panelLine.text = "识别未开启：先在应用里开启「屏幕识别」"
            toast("请先在应用里开启「屏幕识别」，再回来点「识别存档」")
            return
        }
        pendingRecognizeSave = true
        lastAutoRevision = AutoState.revision
        saveConfirmRow.visibility = View.GONE
        pendingSavePage = null
        panelLine.text = "识别中…识别完再确认存档"
        // 识别时先隐藏自己的悬浮窗，避免把面板文字读进 OCR。
        // 延迟一点点再截帧，确保合成器已经把悬浮窗从画面里移除。
        hideForRecognition()
        mainHandler.postDelayed({
            if (pendingRecognizeSave) {
                startService(
                    Intent(this, ScreenCaptureService::class.java)
                        .setAction(ScreenCaptureService.ACTION_RECOGNIZE),
                )
            }
        }, HIDE_BEFORE_CAPTURE_MS)
        mainHandler.postDelayed({
            if (pendingRecognizeSave) {
                pendingRecognizeSave = false
                restoreOverlay()
                panelLine.text = "识别超时，请重试"
                toast("识别超时，请重试")
            }
        }, RECOGNIZE_TIMEOUT_MS)
    }

    private fun handleAutoStateChanged() {
        if (!pendingRecognizeSave) return
        if (AutoState.revision == lastAutoRevision) return
        lastAutoRevision = AutoState.revision
        val status = AutoState.status
        if (status == "识别中…") return
        restoreOverlay()
        if (!AutoState.running) {
            pendingRecognizeSave = false
            toast("识别已停止")
            return
        }
        pendingRecognizeSave = false

        // 只有真正识别成功才进入确认；失败就明确提示，不拿旧位置凑数。
        val success = status.startsWith("识别") || status.startsWith("已认出")
        if (!success) {
            panelLine.text = "识别失败：$status"
            toast("识别失败：$status")
            return
        }
        val pageTitle = app.progress.currentPageTitle
        if (pageTitle == null) {
            toast("没认出关卡，请停在关卡标题界面再点一次")
            return
        }
        showSaveConfirm(pageTitle, "（识别完成）")
    }

    private fun showSaveConfirm(pageTitle: String, note: String) {
        val story = app.catalog.story(pageTitle) ?: run {
            toast("目录里找不到当前剧情")
            return
        }
        val chapter = app.catalog.chapterOf(story)
        val stage = app.catalog.stageOf(story)
        val line = app.progress.entry(pageTitle)?.lineIndex ?: 0
        val existing = app.progress.saveFor(chapter.label)
        val action = if (existing != null && (existing.pageTitle != pageTitle || existing.lineIndex != line)) {
            "覆盖"
        } else {
            "新增"
        }
        pendingSavePage = pageTitle
        pendingSaveNote = note
        saveConfirmText.text =
            "将${action}存档：${chapter.label} · ${stage.title} · ${story.sectionLabel} · 第 $line 行$note"
        saveConfirmRow.visibility = View.VISIBLE
        Log.d("TerraLogOverlay", "confirm shown for $pageTitle ($action)")
    }

    private fun confirmPendingSave() {
        val pageTitle = pendingSavePage ?: return
        val story = app.catalog.story(pageTitle) ?: return cancelPendingSave()
        val chapter = app.catalog.chapterOf(story)
        val line = app.progress.entry(pageTitle)?.lineIndex ?: 0
        performSave(pageTitle, chapter.label, line)
    }

    private fun cancelPendingSave() {
        Log.d("TerraLogOverlay", "confirm cancelled")
        saveConfirmRow.visibility = View.GONE
        pendingSavePage = null
        pendingSaveNote = ""
        pendingRecognizeSave = false
        restoreOverlay()
    }

    private fun performSave(pageTitle: String, chapterKey: String, line: Int) {
        val existed = app.progress.saveFor(chapterKey) != null
        app.progress.save(chapterKey, pageTitle, line)
        saveConfirmRow.visibility = View.GONE
        pendingSavePage = null
        pendingSaveNote = ""
        pendingRecognizeSave = false
        restoreOverlay()
        toast(if (existed) "已更新存档：$chapterKey" else "已新增存档：$chapterKey")
    }

    private fun hideForRecognition() {
        if (::root.isInitialized) root.visibility = View.GONE
    }

    private fun restoreOverlay() {
        if (::root.isInitialized) root.visibility = View.VISIBLE
    }

    private fun openApp() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    // ---- 视觉 ----

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics,
    ).toInt()

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }

    /** 收起态：明日方舟式嵌套棱形，透明底，只留金色线条。 */
    private fun bubbleBackground(): Drawable = DiamondDrawable(
        strokeColor = 0xFFC6B084.toInt(),
        strokeWidth = dp(2).toFloat(),
    )
    private fun panelBackground() = rounded(0xF20F1317.toInt(), 4, 0x59C6B084)
    private fun chipBackground() = rounded(0xFF1E242A.toInt(), 2)
    private fun chipSelectedBackground() = rounded(0x33C6B084, 2, 0xFFC6B084.toInt())

    companion object {
        const val ACTION_STOP = "com.arkprogress.action.STOP_OVERLAY"
        private const val NOTIFICATION_ID = 1001
        private const val KEY_X = "overlay_x"
        private const val KEY_Y = "overlay_y"
        private const val KEY_SIDE = "overlay_side"
        private const val DOT_SIZE_DP = 30
        private const val KEY_AUTO_ADVANCE = "auto_advance"
        private const val RECOGNIZE_TIMEOUT_MS = 12_000L
        private const val HIDE_BEFORE_CAPTURE_MS = 300L
    }

    private fun shortSection(section: String): String = when {
        section == "BEG" -> "前"
        section == "END" -> "后"
        section == "NBT" -> "剧"
        section == "ENTRY" -> "序"
        section.startsWith("BEG/") -> "前" + section.removePrefix("BEG/")
        section.startsWith("END/") -> "后" + section.removePrefix("END/")
        section.startsWith("NBT/") -> "剧" + section.removePrefix("NBT/")
        section.isEmpty() -> "剧"
        section.length <= 3 -> section
        else -> section.take(3)
    }

    /** 已存档的其他章节：点一下就能切过去，各自的行号/已看记录都保留。 */
    private fun rebuildRecent(current: Story) {
        recentRow.removeAllViews()
        val currentChapter = app.catalog.chapterOf(current).label
        val others = app.progress.saves()
            .filter { it.chapterKey != currentChapter }
            .mapNotNull { app.catalog.story(it.pageTitle) }
        recentScroll.visibility = if (others.isEmpty()) View.GONE else View.VISIBLE
        if (others.isEmpty()) return

        val label = TextView(this).apply {
            text = "存档"
            setTextColor(0xFF8C949E.toInt())
            textSize = 10f
            letterSpacing = 0.1f
            setPadding(0, dp(4), dp(6), dp(4))
        }
        recentRow.addView(label)

        for (story in others) {
            val stage = app.catalog.stageOf(story)
            val chip = TextView(this).apply {
                text = stage.first.key.substringBefore(' ') + " " + shortSection(story.section)
                textSize = 10f
                setTextColor(0xFF8C949E.toInt())
                letterSpacing = 0.04f
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = chipBackground()
                setOnClickListener { app.progress.setCurrent(story.pageTitle) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) }
            recentRow.addView(chip, lp)
        }
    }
}

/** 明日方舟式棱形：外框 + 内侧细线 + 中心小菱形，透明填充。 */
private class DiamondDrawable(
    private val strokeColor: Int,
    private val strokeWidth: Float,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    override fun draw(canvas: Canvas) {
        val bounds = bounds
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        val outer = minOf(bounds.width(), bounds.height()) / 2f - strokeWidth

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = strokeWidth
        paint.color = strokeColor
        paint.alpha = 255
        diamond(cx, cy, outer)
        canvas.drawPath(path, paint)

        paint.strokeWidth = strokeWidth / 2f
        paint.alpha = 0xB0
        diamond(cx, cy, outer * 0.60f)
        canvas.drawPath(path, paint)

        paint.style = Paint.Style.FILL
        paint.strokeWidth = 0f
        paint.alpha = 255
        diamond(cx, cy, outer * 0.22f)
        canvas.drawPath(path, paint)
    }

    private fun diamond(cx: Float, cy: Float, r: Float) {
        path.reset()
        path.moveTo(cx, cy - r)
        path.lineTo(cx + r, cy)
        path.lineTo(cx, cy + r)
        path.lineTo(cx - r, cy)
        path.close()
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}


