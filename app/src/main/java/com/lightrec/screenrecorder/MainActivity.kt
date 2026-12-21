package com.lightrec.screenrecorder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.*

class MainActivity : Activity() {

    private val resLabels = arrayOf("Native (device)", "1080p", "720p", "480p", "360p")
    private val resValues = intArrayOf(0, 1080, 720, 480, 360)
    private val brLabels = arrayOf("1 Mbps", "2 Mbps", "4 Mbps", "6 Mbps", "8 Mbps", "12 Mbps", "16 Mbps", "24 Mbps")
    private val brValues = intArrayOf(1, 2, 4, 6, 8, 12, 16, 24)
    private val fpsLabels = arrayOf("15 fps", "24 fps", "30 fps", "60 fps")
    private val fpsValues = intArrayOf(15, 24, 30, 60)

    private lateinit var resSp: Spinner
    private lateinit var brSp: Spinner
    private lateinit var fpsSp: Spinner
    private lateinit var audioSw: Switch
    private lateinit var hideSw: Switch
    private var askedPerms = false

    private val prefs by lazy { getSharedPreferences("p", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        val pad = (20 * dp).toInt()

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        col.addView(TextView(this).apply {
            text = "LightRec"; textSize = 28f; setTextColor(Color.BLACK)
        })
        col.addView(TextView(this).apply {
            text = "Lightweight screen recorder (hardware encoder)"; textSize = 13f
            setPadding(0, 0, 0, pad)
        })

        resSp = spinner(col, "Resolution", resLabels, prefs.getInt("res", 2))
        brSp = spinner(col, "Bitrate", brLabels, prefs.getInt("br", 2))
        fpsSp = spinner(col, "Frame rate", fpsLabels, prefs.getInt("fps", 2))

        audioSw = Switch(this).apply {
            text = "Record microphone"; isChecked = prefs.getBoolean("audio", false)
            setPadding(0, pad / 2, 0, pad / 4)
        }
        hideSw = Switch(this).apply {
            text = "Try to hide floating bar from video"; isChecked = prefs.getBoolean("hide", true)
            setPadding(0, pad / 4, 0, pad / 2)
        }
        col.addView(audioSw); col.addView(hideSw)

        col.addView(Button(this).apply {
            text = "Start recording"
            setOnClickListener { askedPerms = false; proceed() }
        })
        col.addView(TextView(this).apply {
            text = "Use the floating bar (drag it anywhere) or the notification to pause, resume or stop. " +
                "Videos are saved to Movies/ScreenRecorder."
            textSize = 12f; gravity = Gravity.START; setPadding(0, pad, 0, 0)
        })
        setContentView(ScrollView(this).apply { addView(col) })
    }

    private fun spinner(parent: LinearLayout, title: String, items: Array<String>, sel: Int): Spinner {
        parent.addView(TextView(this).apply { text = title; textSize = 13f; setPadding(0, 16, 0, 0) })
        val sp = Spinner(this)
        sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
        sp.setSelection(sel)
        parent.addView(sp)
        return sp
    }

    private fun proceed() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Allow \"display over other apps\" for the floating bar", Toast.LENGTH_LONG).show()
            startActivityForResult(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")), REQ_OVERLAY
            )
            return
        }
        val need = ArrayList<String>()
        if (audioSw.isChecked && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) need += Manifest.permission.POST_NOTIFICATIONS
        if (need.isNotEmpty() && !askedPerms) {
            askedPerms = true
            requestPermissions(need.toTypedArray(), REQ_PERMS)
            return
        }
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (code == REQ_PERMS) proceed()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_OVERLAY -> if (Settings.canDrawOverlays(this)) proceed()
            REQ_CAPTURE -> if (resultCode == RESULT_OK && data != null) {
                prefs.edit()
                    .putInt("res", resSp.selectedItemPosition)
                    .putInt("br", brSp.selectedItemPosition)
                    .putInt("fps", fpsSp.selectedItemPosition)
                    .putBoolean("audio", audioSw.isChecked)
                    .putBoolean("hide", hideSw.isChecked)
                    .apply()
                val i = Intent(this, RecorderService::class.java).apply {
                    action = RecorderService.ACTION_START
                    putExtra(RecorderService.X_CODE, resultCode)
                    putExtra(RecorderService.X_DATA, data)
                    putExtra(RecorderService.X_HEIGHT, resValues[resSp.selectedItemPosition])
                    putExtra(RecorderService.X_BITRATE, brValues[brSp.selectedItemPosition] * 1_000_000)
                    putExtra(RecorderService.X_FPS, fpsValues[fpsSp.selectedItemPosition])
                    putExtra(RecorderService.X_AUDIO, audioSw.isChecked)
                    putExtra(RecorderService.X_HIDE, hideSw.isChecked)
                }
                startForegroundService(i)
                finish() // free the UI's memory while recording
            }
        }
    }

    companion object {
        const val REQ_CAPTURE = 1
        const val REQ_OVERLAY = 2
        const val REQ_PERMS = 3
    }
}
