package com.minhthai.floatclock

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.google.android.material.slider.Slider
import java.util.Calendar
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Dịch vụ nền hiển thị đồng hồ nổi (overlay) kiểu kính mờ.
 *  - Kéo để di chuyển, chạm 1 lần để tắt nhấp nháy, nhấn giữ để mở bảng chỉnh nhanh.
 *  - Báo thức nhấp nháy kèm ghi chú.
 */
class ClockService : Service() {

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs
    private val handler = Handler(Looper.getMainLooper())
    private val themed by lazy { ContextThemeWrapper(this, R.style.Theme_FloatClock) }
    private val dm get() = resources.displayMetrics

    // ---- Đồng hồ ----
    private var chip: LinearLayout? = null
    private var timeView: TextClock? = null
    private var noteView: TextView? = null
    private var batteryView: TextView? = null
    private var chipBg: GradientDrawable? = null
    private var batteryPct = -1
    private var charging = false
    private val batteryReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = readBattery(i)
    }
    private var chipLp: WindowManager.LayoutParams? = null
    private var blinkAnim: ObjectAnimator? = null
    private var lastFiredKey: String? = null

    // ---- Tay nắm thu phóng + tự vào góc khi xoay ngang ----
    private var handleShown = false
    private var resizing = false
    private var landscape = false
    private var moveAnim: ValueAnimator? = null
    private val hideHandle = Runnable { if (!resizing) setHandle(false) }

    /** Cung tròn nhỏ ở góc dưới-phải (giống tay nắm thu phóng thư mục), vẽ đè lên đồng hồ. */
    private val handleDrawable = object : android.graphics.drawable.Drawable() {
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }

        override fun draw(canvas: Canvas) {
            if (!handleShown) return
            val b = bounds
            val r = dp(9f).toFloat()
            val cx = b.right - dp(17f).toFloat()
            val cy = b.bottom - dp(17f).toFloat()
            val box = RectF(cx - r, cy - r, cx + r, cy + r)
            ring.strokeWidth = dp(4.5f).toFloat()
            ring.color = 0x66000000
            canvas.drawArc(box, 0f, 90f, false, ring)
            ring.strokeWidth = dp(2.5f).toFloat()
            ring.color = 0xFFFFFFFF.toInt()
            canvas.drawArc(box, 0f, 90f, false, ring)
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    // ---- Ẩn tạm (chạm đôi) · tự ẩn theo app · phông chữ ----
    private var tempHidden = false
    private var hiddenByApp = false
    private var fgPkg: String? = null
    private var lastEvt = 0L
    private var lastTapAt = 0L
    private val restoreTemp = Runnable { setTempHidden(false) }
    private val appWatch = object : Runnable {
        override fun run() {
            checkForegroundApp()
            handler.postDelayed(this, 1_500)
        }
    }
    private val fontFamilies = listOf(
        "Mặc định" to "sans-serif",
        "Mỏng" to "sans-serif-thin",
        "Gọn" to "sans-serif-condensed",
        "Chữ máy" to "monospace",
        "Có chân" to "serif",
        "Viết tay" to "cursive"
    )

    private fun fontIdx() = prefs.sp.getInt("font", 0).coerceIn(0, fontFamilies.lastIndex)

    // ---- Bảng chỉnh nhanh ----
    private var panel: View? = null

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            Prefs.K_X, Prefs.K_Y, Prefs.K_ENABLED, Prefs.K_LAST_CHECK, "port_x", "port_y", "hide_apps" -> Unit
            Prefs.K_ALARM_ON, Prefs.K_ALARM_H, Prefs.K_ALARM_M -> scheduleAlarm(this)
            else -> applyStyle()
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            checkAlarm()
            handler.postDelayed(this, 5_000)
        }
    }
    private val autoStopBlink = Runnable { stopBlink() }
    private val autoHidePanel = Runnable { hidePanel() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = Prefs(this)
        prefs.sp.registerOnSharedPreferenceChangeListener(prefListener)
        landscape = resources.configuration.orientation ==
                android.content.res.Configuration.ORIENTATION_LANDSCAPE

        val sticky = ContextCompat.registerReceiver(
            this, batteryReceiver, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        if (sticky != null) readBattery(sticky)
    }

    private fun readBattery(i: Intent) {
        val level = i.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
        val status = i.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
        batteryPct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
                status == android.os.BatteryManager.BATTERY_STATUS_FULL
        applyStyle()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()

        if (intent?.action == ACTION_STOP) {
            prefs.enabled = false
            stopSelf()
            return START_NOT_STICKY
        }
        if (!prefs.enabled || !Settings.canDrawOverlays(this)) {
            prefs.enabled = false
            stopSelf()
            return START_NOT_STICKY
        }

        ensureChip()
        scheduleAlarm(this)
        handler.removeCallbacks(tick)
        handler.post(tick)
        handler.removeCallbacks(appWatch)
        handler.post(appWatch)
        if (intent?.action == ACTION_ALARM) checkAlarm()
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        hidePanel() // xoay màn hình: đóng bảng, giữ đồng hồ trong màn hình
        val c = chip ?: return
        val lp = chipLp ?: return
        val nowLandscape = newConfig.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val maxX = max(0, dm.widthPixels - c.width)
        val maxY = max(0, dm.heightPixels - c.height)

        if (nowLandscape && !landscape) {
            // Dọc -> ngang: nhớ chỗ cũ rồi nhảy về góc gần nhất
            landscape = true
            prefs.sp.edit().putInt("port_x", lp.x).putInt("port_y", lp.y).apply()
            val pw = min(dm.widthPixels, dm.heightPixels).toFloat()
            val ph = max(dm.widthPixels, dm.heightPixels).toFloat()
            val right = (lp.x + c.width / 2f) / pw > 0.5f
            val bottom = (lp.y + c.height / 2f) / ph > 0.5f
            lp.x = lp.x.coerceIn(0, maxX)
            lp.y = lp.y.coerceIn(0, maxY)
            c.post {
                val (x, y) = cornerPos(right, bottom)
                animateTo(x, y)
            }
        } else if (!nowLandscape && landscape) {
            // Ngang -> dọc: về đúng vị trí cũ
            landscape = false
            val px = prefs.sp.getInt("port_x", prefs.x).let { if (it >= 0) it else dp(16f) }
            val py = prefs.sp.getInt("port_y", prefs.y).let { if (it >= 0) it else dp(40f) }
            lp.x = lp.x.coerceIn(0, maxX)
            lp.y = lp.y.coerceIn(0, maxY)
            animateTo(px.coerceIn(0, maxX), py.coerceIn(0, maxY))
        } else {
            lp.x = lp.x.coerceIn(0, maxX)
            lp.y = lp.y.coerceIn(0, maxY)
            runCatching { wm.updateViewLayout(c, lp) }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // HyperOS hay giết app khi vuốt khỏi đa nhiệm -> hẹn khởi động lại sau 1,5s
        if (prefs.enabled) scheduleRestart(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        prefs.sp.unregisterOnSharedPreferenceChangeListener(prefListener)
        runCatching { unregisterReceiver(batteryReceiver) }
        blinkAnim?.cancel()
        hidePanel()
        chip?.let { runCatching { wm.removeView(it) } }
        chip = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------ Foreground

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Đồng hồ nổi", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                }
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ClockService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Đồng hồ nổi đang chạy")
            .setContentText("Nhấn giữ đồng hồ để chỉnh nhanh · by Minh Thái")
            .setContentIntent(open)
            .addAction(0, "Tắt", stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        val type = if (Build.VERSION.SDK_INT >= 34) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
        }
        ServiceCompat.startForeground(this, NOTIF_ID, n, type)
    }

    // ------------------------------------------------------------------ Đồng hồ

    private fun dp(v: Float) = (v * dm.density).toInt()

    private fun ensureChip() {
        if (chip != null) {
            applyStyle()
            return
        }
        val root = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18f), dp(8f), dp(18f), dp(8f))
            background = GradientDrawable().apply {
                cornerRadius = dp(22f).toFloat()
            }.also { chipBg = it }
        }
        val time = TextClock(themed).apply {
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            includeFontPadding = false
        }
        val battery = TextView(themed).apply {
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            includeFontPadding = false
            visibility = View.GONE
        }
        val note = TextView(themed).apply {
            gravity = Gravity.CENTER
            maxWidth = dp(240f)
            visibility = View.GONE
            setPadding(0, dp(2f), 0, 0)
        }
        root.addView(time)
        root.addView(battery)
        root.addView(note)
        batteryView = battery

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (prefs.x >= 0) prefs.x else dp(16f)
            y = if (prefs.y >= 0) prefs.y else dp(40f)
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        chip = root
        timeView = time
        noteView = note
        chipLp = lp
        root.foreground = handleDrawable
        attachTouch(root)
        applyStyle()
        runCatching { wm.addView(root, lp) }.onFailure { Log.e(TAG, "addView lỗi", it) }
    }

    private fun applyStyle() {
        val tv = timeView ?: return
        val nv = noteView ?: return
        val c = chip ?: return

        val color = prefs.color
        val size = prefs.size.toFloat()
        val face = weightFace()

        // Nền kính của viên đồng hồ: chữ sáng -> nền tối, chữ tối -> nền sáng; độ đặc theo "Độ mờ kính"
        val lightText = ColorUtils.calculateLuminance(prefs.color) > 0.5
        val bgA = prefs.glass * 255 / 100
        chipBg?.setColor(ColorUtils.setAlphaComponent(if (lightText) 0xFF000000.toInt() else 0xFFFFFFFF.toInt(), bgA))
        chipBg?.setStroke(
            dp(1f),
            ColorUtils.setAlphaComponent(if (lightText) 0xFFFFFFFF.toInt() else 0xFF000000.toInt(), min(bgA, 0x66))
        )

        val fmt = if (prefs.seconds) "HH:mm:ss" else "HH:mm"
        tv.format24Hour = fmt
        tv.format12Hour = fmt
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        tv.setTextColor(color)
        tv.typeface = face

        batteryView?.let { bv ->
            if (prefs.showBattery && batteryPct >= 0) {
                bv.text = (if (charging) "⚡" else "🔋") + " $batteryPct%"
                bv.setTextSize(TypedValue.COMPLEX_UNIT_SP, max(10f, size * 0.5f))
                bv.setTextColor(color)
                bv.typeface = face
                bv.visibility = View.VISIBLE
            } else {
                bv.visibility = View.GONE
            }
        }

        nv.setTextSize(TypedValue.COMPLEX_UNIT_SP, max(11f, size * 0.55f))
        nv.setTextColor(color)
        nv.typeface = face
        nv.text = prefs.note
        nv.visibility = if (blinkAnim != null && prefs.note.isNotBlank()) View.VISIBLE else View.GONE

        chipLp?.let { lp ->
            applyBlur(lp, prefs.blur)
            runCatching { wm.updateViewLayout(c, lp) }
        }
        // Bật/tắt giây, đổi cỡ chữ... làm chữ đổi kích thước: đo lại sau khi chữ đã cập nhật
        c.requestLayout()
        c.post { fitChip() }
    }

    /**
     * Khung đồng hồ ôm vừa chữ: độ rộng giờ tính theo định dạng hiện tại (có hoặc không giây),
     * rồi đặt kích thước cửa sổ đúng bằng khung đã đo và giữ nó trong màn hình.
     */
    private fun fitChip() {
        val c = chip ?: return
        val lp = chipLp ?: return
        val tv = timeView ?: return
        if (hiddenByApp) return

        tv.fontFeatureSettings = "tnum" // chữ số đều nhau, khung không rung mỗi giây
        tv.gravity = Gravity.CENTER_HORIZONTAL
        val sample = if (prefs.seconds) "88:88:88" else "88:88"
        tv.minWidth = kotlin.math.ceil(tv.paint.measureText(sample).toDouble()).toInt()

        c.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        lp.width = c.measuredWidth
        lp.height = c.measuredHeight
        lp.x = lp.x.coerceIn(0, max(0, dm.widthPixels - lp.width))
        lp.y = lp.y.coerceIn(0, max(0, dm.heightPixels - lp.height))
        runCatching { wm.updateViewLayout(c, lp) }
    }

    /** Độ đậm 0..100 -> nét chữ 400..900 (Android 9+), thấp hơn thì chỉ có thường/đậm. */
    private fun weightFace(): android.graphics.Typeface {
        val w = prefs.weight
        val fam = android.graphics.Typeface.create(fontFamilies[fontIdx()].second, android.graphics.Typeface.NORMAL)
        return if (Build.VERSION.SDK_INT >= 28) {
            android.graphics.Typeface.create(fam, 400 + w * 5, false)
        } else if (w >= 50) android.graphics.Typeface.create(fam, android.graphics.Typeface.BOLD) else fam
    }

    private fun applyBlur(lp: WindowManager.LayoutParams, on: Boolean) {
        if (Build.VERSION.SDK_INT < 31) return
        if (on && wm.isCrossWindowBlurEnabled) {
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            lp.blurBehindRadius = 40
        } else {
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
            lp.blurBehindRadius = 0
        }
    }

    // ---- Ẩn tạm bằng chạm đôi ----
    private fun setTempHidden(on: Boolean) {
        tempHidden = on
        handler.removeCallbacks(restoreTemp)
        val c = chip ?: return
        c.pivotX = c.width / 2f
        c.pivotY = c.height / 2f
        val a = if (blinkAnim != null) c.alpha else if (on) 0.35f else 1f
        c.animate().scaleX(if (on) 0.25f else 1f).scaleY(if (on) 0.25f else 1f).alpha(a).setDuration(150).start()
        if (on) handler.postDelayed(restoreTemp, 10_000)
    }

    // ---- Tự ẩn khi đang mở app trong danh sách ----
    private fun hasUsageAccess(): Boolean = runCatching {
        val ops = getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager
        @Suppress("DEPRECATION")
        val mode = ops.checkOpNoThrow(
            android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), packageName
        )
        mode == android.app.AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    private fun checkForegroundApp() {
        val hide = prefs.sp.getStringSet("hide_apps", emptySet()) ?: emptySet()
        if (hide.isEmpty() || !hasUsageAccess()) {
            setHiddenByApp(false)
            return
        }
        runCatching {
            val usm = getSystemService(Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
            val now = System.currentTimeMillis()
            val from = if (lastEvt == 0L) now - 120_000 else lastEvt - 1
            val ev = usm.queryEvents(from, now)
            val e = android.app.usage.UsageEvents.Event()
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e)
                when (e.eventType) {
                    1 -> fgPkg = e.packageName // vào nền trước
                    2 -> if (e.packageName == fgPkg) fgPkg = null // ra nền sau
                }
                lastEvt = max(lastEvt, e.timeStamp)
            }
        }
        val p = fgPkg
        setHiddenByApp(p != null && p in hide)
    }

    private fun setHiddenByApp(h: Boolean) {
        if (h == hiddenByApp) return
        hiddenByApp = h
        val c = chip ?: return
        val lp = chipLp ?: return
        if (h) {
            hidePanel()
            c.visibility = View.GONE
            lp.width = 1
            lp.height = 1
            runCatching { wm.updateViewLayout(c, lp) }
        } else {
            c.visibility = View.VISIBLE
            fitChip()
        }
    }

    private fun setHandle(show: Boolean) {
        handler.removeCallbacks(hideHandle)
        handleShown = show
        chip?.invalidate()
        if (show) handler.postDelayed(hideHandle, 3_000)
    }

    private fun animateTo(x: Int, y: Int) {
        val c = chip ?: return
        val lp = chipLp ?: return
        moveAnim?.cancel()
        val x0 = lp.x
        val y0 = lp.y
        moveAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            addUpdateListener {
                val t = it.animatedValue as Float
                lp.x = (x0 + (x - x0) * t).toInt()
                lp.y = (y0 + (y - y0) * t).toInt()
                runCatching { wm.updateViewLayout(c, lp) }
            }
            start()
        }
    }

    /** Toạ độ của 1 trong 4 góc, chừa lề 12dp và tránh tai thỏ/camera. */
    private fun cornerPos(right: Boolean, bottom: Boolean): Pair<Int, Int> {
        val c = chip
        val w = c?.width ?: 0
        val h = c?.height ?: 0
        val m = dp(12f)
        val cut = if (Build.VERSION.SDK_INT >= 28) c?.rootWindowInsets?.displayCutout else null
        val l = m + (cut?.safeInsetLeft ?: 0)
        val r = m + (cut?.safeInsetRight ?: 0)
        val t = m + (cut?.safeInsetTop ?: 0)
        val b = m + (cut?.safeInsetBottom ?: 0)
        val x = if (right) dm.widthPixels - w - r else l
        val y = if (bottom) dm.heightPixels - h - b else t
        return max(0, x) to max(0, y)
    }

    private fun snapNearestCorner() {
        val c = chip ?: return
        val lp = chipLp ?: return
        val cx = lp.x + c.width / 2f
        val cy = lp.y + c.height / 2f
        val (x, y) = cornerPos(cx > dm.widthPixels / 2f, cy > dm.heightPixels / 2f)
        animateTo(x, y)
    }

    /**
     * Kéo = di chuyển · chạm = tắt nhấp nháy + hiện tay nắm · kéo tay nắm góc dưới-phải = thu phóng ·
     * giữ = mở bảng chỉnh nhanh. Xoay ngang: thả tay là đồng hồ hít vào góc gần nhất.
     */
    private fun attachTouch(v: View) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var startSize = 10
        var startW = 1f
        var moved = false
        var longFired = false
        var ignoreRest = false
        val slop = ViewConfiguration.get(this).scaledTouchSlop

        val longPress = Runnable {
            longFired = true
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            togglePanel()
        }

        v.setOnTouchListener { _, e ->
            val lp = chipLp ?: return@setOnTouchListener false
            if (e.actionMasked != MotionEvent.ACTION_DOWN && ignoreRest) return@setOnTouchListener true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (tempHidden) { // đang ẩn tạm: chạm vào chấm nhỏ để hiện lại ngay
                        setTempHidden(false)
                        ignoreRest = true
                        return@setOnTouchListener true
                    }
                    ignoreRest = false
                    downX = e.rawX
                    downY = e.rawY
                    startX = lp.x
                    startY = lp.y
                    moved = false
                    longFired = false
                    moveAnim?.cancel()
                    val zone = min(dp(34f), min(v.width, v.height) / 2)
                    if (handleShown && e.x > v.width - zone && e.y > v.height - zone) {
                        resizing = true
                        startSize = prefs.size
                        startW = max(1, v.width).toFloat()
                        handler.removeCallbacks(hideHandle)
                    } else {
                        resizing = false
                        setHandle(true)
                        handler.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (resizing) {
                        val d = ((e.rawX - downX) + (e.rawY - downY)) / 2f
                        val ns = (startSize * (startW + d) / startW).roundToInt().coerceIn(10, 60)
                        if (ns != prefs.size) prefs.size = ns
                    } else {
                        val dx = e.rawX - downX
                        val dy = e.rawY - downY
                        if (!moved && hypot(dx, dy) > slop) {
                            moved = true
                            handler.removeCallbacks(longPress)
                        }
                        if (moved) {
                            lp.x = (startX + dx).toInt().coerceIn(0, max(0, dm.widthPixels - v.width))
                            lp.y = (startY + dy).toInt().coerceIn(0, max(0, dm.heightPixels - v.height))
                            runCatching { wm.updateViewLayout(v, lp) }
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPress)
                    if (resizing) {
                        resizing = false
                        setHandle(true)
                    } else if (moved) {
                        if (landscape) {
                            snapNearestCorner() // ngang: hít vào góc, không ghi đè vị trí dọc
                        } else {
                            prefs.x = lp.x
                            prefs.y = lp.y
                        }
                    } else if (!longFired) {
                        if (blinkAnim != null) {
                            stopBlink()
                            lastTapAt = 0L
                        } else if (e.eventTime - lastTapAt < 300) { // chạm đôi -> ẩn tạm 10 giây
                            lastTapAt = 0L
                            setHandle(false)
                            setTempHidden(true)
                        } else {
                            lastTapAt = e.eventTime
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPress)
                    if (resizing) {
                        resizing = false
                        setHandle(true)
                    }
                }
            }
            true
        }
    }

    // ------------------------------------------------------------------ Báo thức nhấp nháy

    private fun checkAlarm() {
        if (!prefs.alarmOn) return
        val now = Calendar.getInstance()
        val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val target = prefs.alarmH * 60 + prefs.alarmM
        val key = "${now.get(Calendar.YEAR)}-${now.get(Calendar.DAY_OF_YEAR)}-$target"
        if (nowMin - target in 0..2 && key != lastFiredKey) {
            lastFiredKey = key
            startBlink()
        }
    }

    private fun startBlink() {
        ensureChip()
        val c = chip ?: return
        blinkAnim?.cancel()
        blinkAnim = ObjectAnimator.ofFloat(c, View.ALPHA, 1f, 0.1f).apply {
            duration = 450
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
        applyStyle()
        handler.removeCallbacks(autoStopBlink)
        handler.postDelayed(autoStopBlink, 10 * 60 * 1000L) // tự tắt sau 10 phút
    }

    private fun stopBlink() {
        handler.removeCallbacks(autoStopBlink)
        if (blinkAnim == null) return
        blinkAnim?.cancel()
        blinkAnim = null
        chip?.alpha = 1f
        applyStyle()
    }

    // ------------------------------------------------------------------ Bảng chỉnh nhanh (nhấn giữ)

    private fun togglePanel() {
        if (panel != null) hidePanel() else showPanel()
    }

    private fun bumpPanelTimer() {
        handler.removeCallbacks(autoHidePanel)
        handler.postDelayed(autoHidePanel, 15_000)
    }

    private fun showPanel() {
        val landscape = dm.widthPixels > dm.heightPixels
        val v = LayoutInflater.from(themed)
            .inflate(if (landscape) R.layout.panel_clock_land else R.layout.panel_clock, null)

        v.findViewById<TextView>(R.id.tvPanelCredit).text = "by Minh Thái · v${BuildConfig.VERSION_NAME}"

        // Kéo thanh chỉnh -> bảng mờ đi để thấy đồng hồ / nội dung phía dưới
        val fade = object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                handler.removeCallbacks(autoHidePanel)
                v.animate().alpha(0.2f).setDuration(120).start()
            }

            override fun onStopTrackingTouch(slider: Slider) {
                v.animate().alpha(1f).setDuration(120).start()
                bumpPanelTimer()
            }
        }

        fun bind(tvId: Int, sId: Int, title: String, unit: String, value: Int, lo: Float, hi: Float, set: (Int) -> Unit) {
            val tv = v.findViewById<TextView>(tvId)
            val s = v.findViewById<Slider>(sId)
            s.value = value.toFloat().coerceIn(lo, hi)
            tv.text = "$title: $value$unit"
            s.addOnSliderTouchListener(fade)
            s.addOnChangeListener { _, x, fromUser ->
                if (fromUser) {
                    set(x.toInt())
                    tv.text = "$title: ${x.toInt()}$unit"
                }
            }
        }
        bind(R.id.tvPanelSize, R.id.sliderPanelSize, "Cỡ chữ", " sp", prefs.size, 10f, 60f) { prefs.size = it }
        bind(R.id.tvPanelOpacity, R.id.sliderPanelOpacity, "Độ đậm chữ", "%", prefs.weight, 0f, 100f) { prefs.weight = it }
        // Nền của chính bảng cũng đổi độ mờ theo thanh "Độ mờ kính"
        fun applyPanelGlass() {
            (v.background?.mutate() as? GradientDrawable)
                ?.setColor(android.graphics.Color.argb(prefs.glass * 255 / 100, 0x20, 0x22, 0x28))
        }
        applyPanelGlass()
        bind(R.id.tvPanelGlass, R.id.sliderPanelGlass, "Độ mờ kính", "%", prefs.glass, 0f, 100f) {
            prefs.glass = it
            applyPanelGlass()
        }

        val swBat = v.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swPanelBattery)
        swBat.isChecked = prefs.showBattery
        swBat.setOnCheckedChangeListener { _, on ->
            prefs.showBattery = on
            bumpPanelTimer()
        }

        // Công tắc "Hiện giây": thêm ngay dưới công tắc pin, mượn kiểu chữ và lề của công tắc pin
        runCatching {
            val parent = swBat.parent as android.view.ViewGroup
            val swSec = com.google.android.material.materialswitch.MaterialSwitch(themed).apply {
                text = "Hiện giây"
                setTextColor(android.graphics.Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, swBat.textSize)
                typeface = swBat.typeface
                isChecked = prefs.seconds
                setOnCheckedChangeListener { _, on ->
                    prefs.seconds = on // service tự cập nhật đồng hồ qua prefListener
                    bumpPanelTimer()
                }
            }
            val src = swBat.layoutParams
            val lp2: android.view.ViewGroup.LayoutParams = when (src) {
                is LinearLayout.LayoutParams -> LinearLayout.LayoutParams(src)
                is android.view.ViewGroup.MarginLayoutParams -> android.view.ViewGroup.MarginLayoutParams(src)
                else -> android.view.ViewGroup.LayoutParams(src)
            }
            // Chừa khoảng trống giữa công tắc pin và nhãn "Hiện giây" để không dính vào nhau
            (lp2 as? android.view.ViewGroup.MarginLayoutParams)?.marginStart = dp(16f)
            parent.addView(swSec, parent.indexOfChild(swBat) + 1, lp2)
        }.onFailure { Log.w(TAG, "Không thêm được công tắc giây: ${it.message}") }

        // Hàng gọn: đổi phông chữ (chạm để chuyển kiểu) + mở danh sách app tự ẩn
        runCatching {
            val parent = swBat.parent as android.view.ViewGroup
            fun smallBtn(label: String, onClick: (TextView) -> Unit): TextView = TextView(themed).apply {
                text = label
                setTextColor(android.graphics.Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
                setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
                background = GradientDrawable().apply {
                    cornerRadius = dp(16f).toFloat()
                    setColor(0x33FFFFFF)
                }
                setOnClickListener {
                    onClick(this)
                    bumpPanelTimer()
                }
            }
            val row = LinearLayout(themed).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16f), dp(4f), dp(16f), dp(4f))
            }
            val bFont = smallBtn("Phông: ${fontFamilies[fontIdx()].first}") { b ->
                val n = (fontIdx() + 1) % fontFamilies.size
                prefs.sp.edit().putInt("font", n).apply() // prefListener tự áp dụng
                b.text = "Phông: ${fontFamilies[n].first}"
            }
            val bApps = smallBtn("Ẩn theo app…") {
                hidePanel()
                runCatching {
                    startActivity(Intent(this, AppPickerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            row.addView(bFont, LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(View(themed), LinearLayout.LayoutParams(dp(10f), 1))
            row.addView(bApps, LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            parent.addView(row, min(parent.childCount, parent.indexOfChild(swBat) + 2))
        }.onFailure { Log.w(TAG, "Không thêm được hàng phông/ẩn theo app: ${it.message}") }

        val colors = v.findViewById<LinearLayout>(R.id.panelColors)
        Swatches.render(colors, prefs.color, if (landscape) 34 else 36, onPick = {
            prefs.color = it
            bumpPanelTimer()
        })

        v.findViewById<View>(R.id.btnPanelHide).setOnClickListener {
            prefs.enabled = false
            stopSelf()
        }
        v.findViewById<View>(R.id.btnPanelSettings).setOnClickListener {
            hidePanel()
            runCatching {
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        v.findViewById<View>(R.id.btnPanelClose).setOnClickListener { hidePanel() }

        val w = if (landscape) (dm.widthPixels * 0.72f).toInt() else (dm.widthPixels * 0.92f).toInt()
        val lp = WindowManager.LayoutParams(
            w,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        // Đặt bảng ở phía đối diện đồng hồ để vừa chỉnh vừa thấy kết quả
        if (landscape) {
            val clockCx = (chipLp?.x ?: 0) + (chip?.width ?: 0) / 2
            val clockOnLeft = clockCx < dm.widthPixels / 2
            lp.gravity = Gravity.CENTER_VERTICAL or (if (clockOnLeft) Gravity.END else Gravity.START)
            lp.x = dp(24f)
        } else {
            val clockOnTop = (chipLp?.y ?: 0) < dm.heightPixels / 2
            lp.gravity = (if (clockOnTop) Gravity.BOTTOM else Gravity.TOP) or Gravity.CENTER_HORIZONTAL
            lp.y = dp(56f)
        }

        runCatching { wm.addView(v, lp) }
            .onSuccess {
                panel = v
                bumpPanelTimer()
            }
            .onFailure { Log.e(TAG, "show panel lỗi", it) }
    }

    private fun hidePanel() {
        handler.removeCallbacks(autoHidePanel)
        panel?.let { runCatching { wm.removeView(it) } }
        panel = null
    }

    // ------------------------------------------------------------------ Companion

    companion object {
        private const val TAG = "ClockService"
        private const val CHANNEL_ID = "clock_service"
        private const val NOTIF_ID = 1001

        const val ACTION_STOP = "com.minhthai.floatclock.STOP"
        const val ACTION_ALARM = "com.minhthai.floatclock.ALARM"
        const val ACTION_RESTART = "com.minhthai.floatclock.RESTART"

        fun start(ctx: Context, action: String? = null) {
            val i = Intent(ctx, ClockService::class.java).setAction(action)
            try {
                ContextCompat.startForegroundService(ctx, i)
            } catch (e: Exception) {
                Log.w(TAG, "Không start được service: ${e.message}")
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, ClockService::class.java))
        }

        private fun canExact(am: AlarmManager) =
            Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()

        private fun setWake(ctx: Context, am: AlarmManager, whenMs: Long, pi: PendingIntent) {
            try {
                if (canExact(am)) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, whenMs, pi)
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, whenMs, pi)
                }
            } catch (e: SecurityException) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, whenMs, pi)
            }
        }

        /** Hẹn báo thức kế tiếp (đánh thức app dù HyperOS đã dọn). */
        fun scheduleAlarm(ctx: Context) {
            val p = Prefs(ctx)
            val am = ctx.getSystemService(AlarmManager::class.java)
            val pi = PendingIntent.getBroadcast(
                ctx, 10,
                Intent(ctx, ClockReceiver::class.java).setAction(ACTION_ALARM),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            if (!p.alarmOn) {
                am.cancel(pi)
                return
            }
            val cal = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, p.alarmH)
                set(Calendar.MINUTE, p.alarmM)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
            }
            setWake(ctx, am, cal.timeInMillis, pi)
        }

        fun scheduleRestart(ctx: Context, delayMs: Long = 1_500) {
            val am = ctx.getSystemService(AlarmManager::class.java)
            val pi = PendingIntent.getBroadcast(
                ctx, 11,
                Intent(ctx, ClockReceiver::class.java).setAction(ACTION_RESTART),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            setWake(ctx, am, System.currentTimeMillis() + delayMs, pi)
        }
    }
}