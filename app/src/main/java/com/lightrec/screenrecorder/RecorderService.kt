package com.lightrec.screenrecorder

import android.annotation.SuppressLint
import android.app.*
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecorderService : Service() {

    private var projection: MediaProjection? = null
    private var recorder: MediaRecorder? = null
    private var vDisplay: VirtualDisplay? = null

    private var wm: WindowManager? = null
    private var bar: View? = null
    private var timerText: TextView? = null
    private var pauseBtn: TextView? = null

    private var outUri: Uri? = null
    private var outPfd: ParcelFileDescriptor? = null
    private var outFile: File? = null

    private var running = false
    private var paused = false
    private var accumMs = 0L
    private var resumedAt = 0L
    private val handler = Handler(Looper.getMainLooper())

    // Ticks once per second, and only while actively recording (not while paused).
    private val tick = object : Runnable {
        override fun run() {
            updateTimer()
            handler.postDelayed(this, 1000)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() { stopRecording() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (!running) startRecording(intent) else Unit
            ACTION_TOGGLE -> togglePause()
            ACTION_STOP -> stopRecording()
            else -> if (!running) stopSelf()
        }
        return START_NOT_STICKY
    }

    // ---------------------------------------------------------------- start
    private fun startRecording(i: Intent) {
        val audioGranted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val wantAudio = i.getBooleanExtra(X_AUDIO, false) && audioGranted

        createChannel()
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (wantAudio) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(NOTIF_ID, notif, type)
        } else startForeground(NOTIF_ID, notif)

        try {
            val code = i.getIntExtra(X_CODE, Activity.RESULT_CANCELED)
            @Suppress("DEPRECATION")
            val data = i.getParcelableExtra<Intent>(X_DATA) ?: throw IllegalStateException("no projection data")
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = mpm.getMediaProjection(code, data)
            projection!!.registerCallback(projectionCallback, handler) // required on Android 14+

            // ---- size
            val dm = DisplayMetrics()
            (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
                .getDisplay(android.view.Display.DEFAULT_DISPLAY).getRealMetrics(dm)
            var w = dm.widthPixels
            var h = dm.heightPixels
            val target = i.getIntExtra(X_HEIGHT, 0)       // target for the SHORT side
            val short = minOf(w, h)
            if (target in 1 until short) {
                val f = target.toFloat() / short
                w = even((w * f).toInt()); h = even((h * f).toInt())
            } else { w = even(w); h = even(h) }

            // ---- recorder (hardware H.264 encoder => very low CPU)
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
            if (wantAudio) r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            openOutput(r)
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (wantAudio) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioEncodingBitRate(96_000)
                r.setAudioSamplingRate(44_100)
            }
            r.setVideoSize(w, h)
            r.setVideoFrameRate(i.getIntExtra(X_FPS, 30))
            r.setVideoEncodingBitRate(i.getIntExtra(X_BITRATE, 4_000_000))
            r.prepare()
            recorder = r

            vDisplay = projection!!.createVirtualDisplay(
                "LightRec", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null
            )
            r.start()

            running = true; paused = false; accumMs = 0
            resumedAt = SystemClock.elapsedRealtime()
            showBar(i.getBooleanExtra(X_HIDE, true))
            handler.post(tick)
        } catch (e: Exception) {
            Toast.makeText(this, "Could not start: ${e.message}", Toast.LENGTH_LONG).show()
            cleanup(deleteOutput = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun even(v: Int) = v and 1.inv()

    private fun openOutput(r: MediaRecorder) {
        val name = "REC_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ScreenRecorder")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            outUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
            outPfd = contentResolver.openFileDescriptor(outUri!!, "w")
            r.setOutputFile(outPfd!!.fileDescriptor)
        } else {
            val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES)!!.also { it.mkdirs() }
            outFile = File(dir, name)
            r.setOutputFile(outFile!!.absolutePath)
        }
    }

    // ---------------------------------------------------------------- pause / resume
    private fun togglePause() {
        val r = recorder ?: return
        if (!running) return
        try {
            val now = SystemClock.elapsedRealtime()
            if (!paused) {
                r.pause()
                accumMs += now - resumedAt
                paused = true
                handler.removeCallbacks(tick)
            } else {
                r.resume()
                resumedAt = now
                paused = false
                handler.post(tick)
            }
        } catch (_: Exception) { }
        updateTimer()
        pauseBtn?.text = if (paused) "▶" else "❚❚"
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, buildNotification())
    }

    // ---------------------------------------------------------------- stop
    private fun stopRecording() {
        if (!running) { stopSelf(); return }
        running = false
        handler.removeCallbacks(tick)
        var ok = true
        try { recorder?.stop() } catch (_: RuntimeException) { ok = false } // e.g. stopped too quickly
        cleanup(deleteOutput = !ok)
        if (ok) Toast.makeText(this, "Saved to Movies/ScreenRecorder", Toast.LENGTH_SHORT).show()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanup(deleteOutput: Boolean) {
        handler.removeCallbacks(tick)
        removeBar()
        try { recorder?.release() } catch (_: Exception) { }
        recorder = null
        try { vDisplay?.release() } catch (_: Exception) { }
        vDisplay = null
        try { projection?.unregisterCallback(projectionCallback); projection?.stop() } catch (_: Exception) { }
        projection = null
        try { outPfd?.close() } catch (_: Exception) { }
        outPfd = null
        outUri?.let {
            if (deleteOutput) contentResolver.delete(it, null, null)
            else contentResolver.update(it, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        }
        outUri = null
        if (deleteOutput) outFile?.delete()
        outFile = null
    }

    override fun onDestroy() {
        if (running) { running = false; cleanup(true) }
        super.onDestroy()
    }

    // ---------------------------------------------------------------- floating bar
    @SuppressLint("ClickableViewAccessibility")
    private fun showBar(hideFromVideo: Boolean) {
        val dp = resources.displayMetrics.density
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        fun btn(label: String, color: Int, click: () -> Unit) = TextView(this).apply {
            text = label; textSize = 16f; setTextColor(color); gravity = Gravity.CENTER
            setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
            setOnClickListener { click() }
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((12 * dp).toInt(), (2 * dp).toInt(), (6 * dp).toInt(), (2 * dp).toInt())
            background = GradientDrawable().apply { setColor(0xE6212121.toInt()); cornerRadius = 28 * dp }
        }
        timerText = TextView(this).apply { text = "00:00"; textSize = 14f; setTextColor(Color.WHITE) }
        pauseBtn = btn("❚❚", Color.WHITE) { togglePause() }
        val stopBtn = btn("■", 0xFFFF5252.toInt()) { stopRecording() }
        row.addView(timerText); row.addView(pauseBtn); row.addView(stopBtn)

        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (hideFromVideo) flags = flags or WindowManager.LayoutParams.FLAG_SECURE
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            type, flags, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = (16 * dp).toInt(); y = (90 * dp).toInt() }

        // drag by holding the bar (timer / padding area)
        val drag = object : View.OnTouchListener {
            var sx = 0; var sy = 0; var tx = 0f; var ty = 0f
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> { sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY }
                    MotionEvent.ACTION_MOVE -> {
                        lp.x = sx + (e.rawX - tx).toInt(); lp.y = sy + (e.rawY - ty).toInt()
                        try { wm?.updateViewLayout(row, lp) } catch (_: Exception) { }
                    }
                }
                return true
            }
        }
        row.setOnTouchListener(drag)
        timerText!!.setOnTouchListener(drag)

        try { wm!!.addView(row, lp); bar = row } catch (_: Exception) { }
    }

    private fun removeBar() {
        bar?.let { try { wm?.removeView(it) } catch (_: Exception) { } }
        bar = null; timerText = null; pauseBtn = null
    }

    private fun updateTimer() {
        val ms = accumMs + if (!paused) SystemClock.elapsedRealtime() - resumedAt else 0L
        val s = ms / 1000
        val t = if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
        timerText?.text = if (paused) "$t ⏸" else t
    }

    // ---------------------------------------------------------------- notification
    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Recording", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun pi(action: String, req: Int) = PendingIntent.getService(
        this, req, Intent(this, RecorderService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun buildNotification(): Notification {
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        b.setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(if (paused) "Recording paused" else "Recording screen")
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause),
                    if (paused) "Resume" else "Pause", pi(ACTION_TOGGLE, 1)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    "Stop", pi(ACTION_STOP, 2)
                ).build()
            )
        return b.build()
    }

    companion object {
        const val ACTION_START = "com.lightrec.START"
        const val ACTION_TOGGLE = "com.lightrec.TOGGLE"
        const val ACTION_STOP = "com.lightrec.STOP"
        const val X_CODE = "code"
        const val X_DATA = "data"
        const val X_HEIGHT = "height"
        const val X_BITRATE = "bitrate"
        const val X_FPS = "fps"
        const val X_AUDIO = "audio"
        const val X_HIDE = "hide"
        private const val CHANNEL = "rec"
        private const val NOTIF_ID = 42
    }
}
