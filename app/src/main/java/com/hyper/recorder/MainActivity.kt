package com.hyper.recorder

import android.Manifest
import android.app.*
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import android.view.WindowManager
import android.widget.*

class MainActivity : Activity() {

    private lateinit var projectionManager: MediaProjectionManager
    private lateinit var recordBtn: Button
    private lateinit var statusText: TextView
    private lateinit var hevcSwitch: Switch
    private lateinit var highBitrateSwitch: Switch
    private lateinit var micSwitch: Switch

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        requestNeededPermissions()
        setContentView(buildCleanUI())
        updateButtonState()
    }

    override fun onResume() {
        super.onResume()
        updateButtonState()
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        requestPermissions(perms.toTypedArray(), 101)
    }

    private fun buildCleanUI(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D0F14"))
            setPadding(64, 120, 64, 64)
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val title = TextView(this).apply {
            text = "HyperRecorder"
            textSize = 28f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        }

        val subtitle = TextView(this).apply {
            text = "60 FPS Hardware Encoder • Bubble-Free • Zero Ads"
            textSize = 13f
            setTextColor(Color.parseColor("#9AA0A6"))
            setPadding(0, 12, 0, 72)
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#181B22"))
                cornerRadius = 36f
            }
        }

        hevcSwitch = Switch(this).apply {
            text = "HEVC (H.265) Hardware Encoder"
            textSize = 16f
            setTextColor(Color.WHITE)
            isChecked = true
            setPadding(0, 24, 0, 24)
        }

        highBitrateSwitch = Switch(this).apply {
            text = "Ultra Bitrate (35 Mbps / 60 FPS)"
            textSize = 16f
            setTextColor(Color.WHITE)
            isChecked = true
            setPadding(0, 24, 0, 24)
        }

        micSwitch = Switch(this).apply {
            text = "Record Audio (48kHz AAC Synced)"
            textSize = 16f
            setTextColor(Color.WHITE)
            isChecked = true
            setPadding(0, 24, 0, 24)
        }

        card.addView(hevcSwitch)
        card.addView(highBitrateSwitch)
        card.addView(micSwitch)

        statusText = TextView(this).apply {
            text = "Ready to record. Control stop from the top status pill."
            textSize = 14f
            setTextColor(Color.parseColor("#8AB4F8"))
            gravity = Gravity.CENTER
            setPadding(0, 64, 0, 40)
        }

        recordBtn = Button(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 42, 0, 42)
            setOnClickListener { toggleRecording() }
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(card)
        root.addView(statusText)
        root.addView(recordBtn)
        return root
    }

    private fun updateButtonState() {
        val active = RecorderService.isRecording
        recordBtn.text = if (active) "STOP & SAVE RECORDING" else "START SCREEN RECORDING"
        recordBtn.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (active) "#E53935" else "#2563EB"))
            cornerRadius = 32f
        }
        statusText.text = if (active) {
            "Recording active in top pill • No floating bubble"
        } else {
            "Videos save directly to Gallery (Movies/HyperRecorder)"
        }
    }

    private fun toggleRecording() {
        if (RecorderService.isRecording) {
            val stopIntent = Intent(this, RecorderService::class.java).apply {
                action = RecorderService.ACTION_STOP
            }
            startService(stopIntent)
            Handler(Looper.getMainLooper()).postDelayed({ updateButtonState() }, 400)
        } else {
            startActivityForResult(projectionManager.createScreenCaptureIntent(), 200)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 200 && resultCode == RESULT_OK && data != null) {
            val serviceIntent = Intent(this, RecorderService::class.java).apply {
                action = RecorderService.ACTION_START
                putExtra("RESULT_CODE", resultCode)
                putExtra("RESULT_DATA", data)
                putExtra("USE_HEVC", hevcSwitch.isChecked)
                putExtra("HIGH_BITRATE", highBitrateSwitch.isChecked)
                putExtra("USE_MIC", micSwitch.isChecked)
            }
            startForegroundService(serviceIntent)
            Handler(Looper.getMainLooper()).postDelayed({
                updateButtonState()
                moveTaskToBack(true)
            }, 350)
        }
    }
}

class RecorderService : Service() {

    companion object {
        const val ACTION_START = "com.hyper.recorder.START"
        const val ACTION_STOP = "com.hyper.recorder.STOP"
        const val CHANNEL_ID = "hyper_recorder_island_channel"
        const val NOTIF_ID = 77
        var isRecording = false
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var mediaRecorder: MediaRecorder? = null
    private var videoUri: Uri? = null
    private var pfd: ParcelFileDescriptor? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopAndSaveRecording()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (!isRecording) {
                    startForeground(
                        NOTIF_ID,
                        buildDynamicIslandNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                    startCapture(intent)
                }
            }
            ACTION_STOP -> stopAndSaveRecording()
        }
        return START_NOT_STICKY
    }

    private fun startCapture(intent: Intent) {
        val resultCode = intent.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED)
        val resultData: Intent? = intent.getParcelableExtra("RESULT_DATA")
        val useHevc = intent.getBooleanExtra("USE_HEVC", true)
        val highBitrate = intent.getBooleanExtra("HIGH_BITRATE", true)
        val useMic = intent.getBooleanExtra("USE_MIC", true)

        if (resultData == null) {
            stopSelf()
            return
        }

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)

        val width = (metrics.widthPixels / 2) * 2
        val height = (metrics.heightPixels / 2) * 2
        val density = metrics.densityDpi

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "HyperRec_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/HyperRecorder")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        videoUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        pfd = videoUri?.let { contentResolver.openFileDescriptor(it, "rw") }

        val hasMicPerm = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val recordAudio = useMic && hasMicPerm

        mediaRecorder = (if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()).apply {
            if (recordAudio) {
                setAudioSource(MediaRecorder.AudioSource.MIC)
            }
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)

            setVideoEncoder(
                if (useHevc) MediaRecorder.VideoEncoder.HEVC
                else MediaRecorder.VideoEncoder.H264
            )
            setVideoSize(width, height)
            setVideoFrameRate(60)
            setVideoEncodingBitRate(if (highBitrate) 35_000_000 else 20_000_000)

            if (recordAudio) {
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(48000)
                setAudioEncodingBitRate(192000)
                setAudioChannels(2)
            }

            setOutputFile(pfd!!.fileDescriptor)
            prepare()
        }

        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = pm.getMediaProjection(resultCode, resultData)?.apply {
            registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
        }

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "HyperRecorderSurface",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            mediaRecorder!!.surface,
            null,
            null
        )

        mediaRecorder?.start()
        isRecording = true
    }

    private fun stopAndSaveRecording() {
        if (!isRecording) {
            stopSelf()
            return
        }
        isRecording = false

        try {
            mediaRecorder?.stop()
        } catch (_: Exception) {
        }
        mediaRecorder?.release()
        mediaRecorder = null

        virtualDisplay?.release()
        virtualDisplay = null

        mediaProjection?.unregisterCallback(projectionCallback)
        mediaProjection?.stop()
        mediaProjection = null

        try {
            pfd?.close()
        } catch (_: Exception) {
        }

        videoUri?.let { uri ->
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            contentResolver.update(uri, values, null, null)
            Toast.makeText(this, "Saved to Gallery (Movies/HyperRecorder)", Toast.LENGTH_LONG).show()
        }

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildDynamicIslandNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "HyperRecorder Live Status",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Live recording timer in status pill"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)

        val stopIntent = Intent(this, RecorderService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openAppPending = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopAction = Notification.Action.Builder(
            android.R.drawable.ic_media_pause,
            "STOP & SAVE",
            stopPending
        ).build()

        val extras = Bundle().apply {
            putBoolean("miui.focus.enable", true)
        }

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("Recording 60 FPS")
            .setContentText("Tap STOP & SAVE when finished")
            .setOngoing(true)
            .setUsesChronometer(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setColor(Color.parseColor("#E53935"))
            .setColorized(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openAppPending)
            .addAction(stopAction)
            .addExtras(extras)
            .build()
    }
}
