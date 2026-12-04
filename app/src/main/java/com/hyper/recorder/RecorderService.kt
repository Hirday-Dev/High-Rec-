package com.hyper.recorder

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import android.widget.Toast
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

class RecorderService : Service() {

    companion object {
        const val ACTION_START = "com.hyper.recorder.START"
        const val ACTION_STOP = "com.hyper.recorder.STOP"
        const val BROADCAST_STATE = "com.hyper.recorder.STATE_CHANGED"

        const val AUDIO_MUTE = 0
        const val AUDIO_MIC = 1
        const val AUDIO_INTERNAL = 2
        const val AUDIO_BOTH = 3

        const val CHANNEL_ID = "hyper_recorder_capsule_v2"
        const val NOTIF_ID = 108

        @Volatile
        var isRecording = false

        @Volatile
        var recordingStartTimeMs = 0L

        fun getSupportedMaxShortSide(useHevc: Boolean): Int {
            val mime = if (useHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            var maxShort = 1080
            for (info in list.codecInfos) {
                if (!info.isEncoder) continue
                if (!info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) continue
                try {
                    val caps = info.getCapabilitiesForType(mime).videoCapabilities ?: continue
                    if (caps.isSizeSupported(2160, 3840) || caps.isSizeSupported(3840, 2160)) {
                        maxShort = max(maxShort, 2160)
                    } else if (caps.isSizeSupported(1440, 2560) || caps.isSizeSupported(2560, 1440)) {
                        maxShort = max(maxShort, 1440)
                    }
                } catch (_: Exception) {
                }
            }
            return maxShort
        }

        fun getSupportedMaxFps(useHevc: Boolean, width: Int, height: Int): Int {
            val mime = if (useHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            var maxFps = 60
            for (info in list.codecInfos) {
                if (!info.isEncoder) continue
                if (!info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) continue
                try {
                    val caps = info.getCapabilitiesForType(mime).videoCapabilities ?: continue
                    if (caps.isSizeSupported(width, height)) {
                        val upper = caps.getSupportedFrameRatesFor(width, height).upper.toInt()
                        if (upper > maxFps) maxFps = upper
                    }
                } catch (_: Exception) {
                }
            }
            return maxFps
        }
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var mediaMuxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var videoUri: Uri? = null

    private var internalAudioRecord: AudioRecord? = null
    private var micAudioRecord: AudioRecord? = null

    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    private val running = AtomicBoolean(false)
    private val muxerLock = Any()
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private var expectAudio = false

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
                    val fps = intent.getIntExtra("FPS", 60)
                    val resLabel = intent.getStringExtra("RES_LABEL") ?: "1080p"
                    val useCapsule = intent.getBooleanExtra("USE_CAPSULE", true)

                    recordingStartTimeMs = System.currentTimeMillis()
                    startForeground(
                        NOTIF_ID,
                        buildDynamicIslandNotification(resLabel, fps, useCapsule),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                    startCapture(intent)
                }
            }
            ACTION_STOP -> stopAndSaveRecording()
        }
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startCapture(intent: Intent) {
        val resultCode = intent.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra("RESULT_DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra("RESULT_DATA")
        }

        if (resultData == null) {
            stopSelf()
            return
        }

        val targetShortEdge = intent.getIntExtra("RES_SHORT", 1080)
        val requestedFps = intent.getIntExtra("FPS", 60)
        val bitrateMbps = intent.getIntExtra("BITRATE_MBPS", 20)
        val useHevc = intent.getBooleanExtra("USE_HEVC", true)
        val audioMode = intent.getIntExtra("AUDIO_MODE", AUDIO_INTERNAL)
        val isStereo = intent.getBooleanExtra("AUDIO_STEREO", true)

        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)

            val rawW = metrics.widthPixels
            val rawH = metrics.heightPixels
            val isPortrait = rawH >= rawW
            val screenShort = min(rawW, rawH)
            val screenLong = max(rawW, rawH)

            val maxSupportedShort = getSupportedMaxShortSide(useHevc)
            val effectiveShort = min(targetShortEdge, maxSupportedShort)
            val scaledShort = ((effectiveShort / 16) * 16).coerceAtLeast(480)
            val scaledLong = (((scaledShort.toLong() * screenLong) / screenShort).toInt() / 16 * 16).coerceAtLeast(640)

            val outWidth = if (isPortrait) scaledShort else scaledLong
            val outHeight = if (isPortrait) scaledLong else scaledShort
            val density = metrics.densityDpi

            val maxEncoderFps = getSupportedMaxFps(useHevc, outWidth, outHeight)
            val effectiveFps = min(requestedFps, maxEncoderFps).coerceAtLeast(30)

            val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = pm.getMediaProjection(resultCode, resultData)?.apply {
                registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
            }

            if (mediaProjection == null) {
                stopSelf()
                return
            }

            val fileName = "HyperRec_${outHeight}p_${effectiveFps}fps_${System.currentTimeMillis()}.mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/HyperRecorder")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }

            videoUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            pfd = videoUri?.let { contentResolver.openFileDescriptor(it, "rw") }
            if (pfd == null) {
                stopSelf()
                return
            }

            mediaMuxer = MediaMuxer(pfd!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            videoTrackIndex = -1
            audioTrackIndex = -1
            muxerStarted = false

            // 1. Configure Hardware Video Encoder
            val videoMime = if (useHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val videoFormat = MediaFormat.createVideoFormat(videoMime, outWidth, outHeight).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateMbps * 1_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, effectiveFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (Build.VERSION.SDK_INT >= 30) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }

            videoEncoder = MediaCodec.createEncoderByType(videoMime).apply {
                configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = createInputSurface()
                start()
            }

            // 2. Configure Audio Pipeline (Mute, Mic, Internal, or Both + Mono/Stereo)
            val hasRecordPerm = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            expectAudio = (audioMode != AUDIO_MUTE) && hasRecordPerm

            val sampleRate = 48000
            val channelCount = if (isStereo) 2 else 1
            val channelMask = if (isStereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            val bufferSize = max(minBuf * 2, 4096 * channelCount)

            if (expectAudio) {
                try {
                    val audioFormat = MediaFormat.createAudioFormat(
                        MediaFormat.MIMETYPE_AUDIO_AAC,
                        sampleRate,
                        channelCount
                    ).apply {
                        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                        setInteger(MediaFormat.KEY_BIT_RATE, if (isStereo) 192_000 else 128_000)
                        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bufferSize * 2)
                    }

                    audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                        configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        start()
                    }

                    val pcmFormat = AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build()

                    if (audioMode == AUDIO_INTERNAL || audioMode == AUDIO_BOTH) {
                        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection!!)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                            .build()

                        internalAudioRecord = AudioRecord.Builder()
                            .setAudioFormat(pcmFormat)
                            .setBufferSizeInBytes(bufferSize)
                            .setAudioPlaybackCaptureConfig(captureConfig)
                            .build()
                    }

                    if (audioMode == AUDIO_MIC || audioMode == AUDIO_BOTH) {
                        micAudioRecord = AudioRecord.Builder()
                            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                            .setAudioFormat(pcmFormat)
                            .setBufferSizeInBytes(bufferSize)
                            .build()
                    }

                    if (internalAudioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                        internalAudioRecord?.release()
                        internalAudioRecord = null
                    }
                    if (micAudioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                        micAudioRecord?.release()
                        micAudioRecord = null
                    }

                    if (internalAudioRecord == null && micAudioRecord == null) {
                        expectAudio = false
                        audioEncoder?.stop()
                        audioEncoder?.release()
                        audioEncoder = null
                    }
                } catch (_: Exception) {
                    expectAudio = false
                    internalAudioRecord?.release()
                    micAudioRecord?.release()
                    internalAudioRecord = null
                    micAudioRecord = null
                    audioEncoder?.release()
                    audioEncoder = null
                }
            }

            // 3. Create VirtualDisplay to mirror screen directly into Hardware Encoder Surface
            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "HyperRecorderDisplay",
                outWidth,
                outHeight,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface,
                null,
                null
            )

            running.set(true)
            isRecording = true
            sendBroadcast(Intent(BROADCAST_STATE).setPackage(packageName))

            // 4. Start Video & Audio Encoding Threads locked to same nanosecond clock
            val startNano = System.nanoTime()

            videoThread = Thread({
                drainVideoEncoder()
            }, "HyperVideoDrain").apply { start() }

            if (expectAudio) {
                internalAudioRecord?.startRecording()
                micAudioRecord?.startRecording()
                audioThread = Thread({
                    pumpAndDrainAudio(sampleRate, channelCount, bufferSize, startNano)
                }, "HyperAudioPump").apply { start() }
            }

        } catch (e: Exception) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(this, "Recorder error: ${e.message}", Toast.LENGTH_LONG).show()
            }
            stopAndSaveRecording()
        }
    }

    private fun drainVideoEncoder() {
        val encoder = videoEncoder ?: return
        val bufferInfo = MediaCodec.BufferInfo()

        while (running.get() || muxerStarted) {
            val outIndex = try {
                encoder.dequeueOutputBuffer(bufferInfo, 10_000L)
            } catch (_: Exception) {
                break
            }

            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    if (videoTrackIndex == -1 && mediaMuxer != null) {
                        videoTrackIndex = mediaMuxer!!.addTrack(encoder.outputFormat)
                        tryStartMuxerLocked()
                    }
                }
            } else if (outIndex >= 0) {
                val encodedData = encoder.getOutputBuffer(outIndex)
                if (encodedData != null) {
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        bufferInfo.size = 0
                    }
                    if (bufferInfo.size > 0) {
                        synchronized(muxerLock) {
                            if (muxerStarted && videoTrackIndex >= 0 && mediaMuxer != null) {
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                try {
                                    mediaMuxer!!.writeSampleData(videoTrackIndex, encodedData, bufferInfo)
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                }
                try {
                    encoder.releaseOutputBuffer(outIndex, false)
                } catch (_: Exception) {
                }

                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break
                }
            } else if (!running.get()) {
                break
            }
        }
    }

    private fun pumpAndDrainAudio(sampleRate: Int, channelCount: Int, bufferSize: Int, startNano: Long) {
        val encoder = audioEncoder ?: return
        val intRec = internalAudioRecord
        val micRec = micAudioRecord

        val chunkBytes = 2048 * channelCount
        val intBuf = ByteArray(chunkBytes)
        val micBuf = ByteArray(chunkBytes)
        val mixBuf = ByteArray(chunkBytes)
        val bufferInfo = MediaCodec.BufferInfo()

        var totalSamplesWritten = 0L

        while (running.get()) {
            var bytesRead = 0
            if (intRec != null && micRec != null) {
                val r1 = intRec.read(intBuf, 0, chunkBytes)
                val r2 = micRec.read(micBuf, 0, chunkBytes)
                bytesRead = min(r1, r2)
                if (bytesRead > 0) {
                    var i = 0
                    while (i + 1 < bytesRead) {
                        val s1 = ((intBuf[i + 1].toInt() shl 8) or (intBuf[i].toInt() and 0xFF)).toShort().toInt()
                        val s2 = ((micBuf[i + 1].toInt() shl 8) or (micBuf[i].toInt() and 0xFF)).toShort().toInt()
                        val mixed = (s1 + s2).coerceIn(-32768, 32767)
                        mixBuf[i] = (mixed and 0xFF).toByte()
                        mixBuf[i + 1] = ((mixed shr 8) and 0xFF).toByte()
                        i += 2
                    }
                }
            } else if (intRec != null) {
                bytesRead = intRec.read(mixBuf, 0, chunkBytes)
            } else if (micRec != null) {
                bytesRead = micRec.read(mixBuf, 0, chunkBytes)
            }

            if (bytesRead > 0) {
                val inIndex = try {
                    encoder.dequeueInputBuffer(10_000L)
                } catch (_: Exception) {
                    -1
                }
                if (inIndex >= 0) {
                    val inputBuffer: ByteBuffer? = encoder.getInputBuffer(inIndex)
                    inputBuffer?.clear()
                    inputBuffer?.put(mixBuf, 0, bytesRead)

                    val ptsUs = (startNano / 1000L) + (totalSamplesWritten * 1_000_000L / sampleRate)
                    val samplesInChunk = bytesRead / (2 * channelCount)
                    totalSamplesWritten += samplesInChunk

                    try {
                        encoder.queueInputBuffer(inIndex, 0, bytesRead, ptsUs, 0)
                    } catch (_: Exception) {
                    }
                }
            }

            drainAudioOutput(encoder, bufferInfo)
        }

        try {
            val inIndex = encoder.dequeueInputBuffer(10_000L)
            if (inIndex >= 0) {
                val ptsUs = (startNano / 1000L) + (totalSamplesWritten * 1_000_000L / sampleRate)
                encoder.queueInputBuffer(inIndex, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            drainAudioOutput(encoder, bufferInfo)
        } catch (_: Exception) {
        }
    }

    private fun drainAudioOutput(encoder: MediaCodec, bufferInfo: MediaCodec.BufferInfo) {
        while (true) {
            val outIndex = try {
                encoder.dequeueOutputBuffer(bufferInfo, 0L)
            } catch (_: Exception) {
                break
            }

            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    if (audioTrackIndex == -1 && mediaMuxer != null) {
                        audioTrackIndex = mediaMuxer!!.addTrack(encoder.outputFormat)
                        tryStartMuxerLocked()
                    }
                }
            } else if (outIndex >= 0) {
                val encodedData = encoder.getOutputBuffer(outIndex)
                if (encodedData != null) {
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        bufferInfo.size = 0
                    }
                    if (bufferInfo.size > 0) {
                        synchronized(muxerLock) {
                            if (muxerStarted && audioTrackIndex >= 0 && mediaMuxer != null) {
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                try {
                                    mediaMuxer!!.writeSampleData(audioTrackIndex, encodedData, bufferInfo)
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                }
                try {
                    encoder.releaseOutputBuffer(outIndex, false)
                } catch (_: Exception) {
                }
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break
                }
            } else {
                break
            }
        }
    }

    private fun tryStartMuxerLocked() {
        if (!muxerStarted && videoTrackIndex >= 0 && (!expectAudio || audioTrackIndex >= 0)) {
            try {
                mediaMuxer?.start()
                muxerStarted = true
            } catch (_: Exception) {
            }
        }
    }

    private fun stopAndSaveRecording() {
        if (!isRecording && !running.get()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        isRecording = false
        running.set(false)

        try {
            videoEncoder?.signalEndOfInputStream()
        } catch (_: Exception) {
        }

        try {
            videoThread?.join(900)
        } catch (_: Exception) {
        }
        try {
            audioThread?.join(900)
        } catch (_: Exception) {
        }

        try {
            internalAudioRecord?.stop()
            internalAudioRecord?.release()
        } catch (_: Exception) {
        }
        internalAudioRecord = null

        try {
            micAudioRecord?.stop()
            micAudioRecord?.release()
        } catch (_: Exception) {
        }
        micAudioRecord = null

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null

        try {
            videoEncoder?.stop()
            videoEncoder?.release()
        } catch (_: Exception) {
        }
        videoEncoder = null

        try {
            audioEncoder?.stop()
            audioEncoder?.release()
        } catch (_: Exception) {
        }
        audioEncoder = null

        try {
            inputSurface?.release()
        } catch (_: Exception) {
        }
        inputSurface = null

        synchronized(muxerLock) {
            try {
                if (muxerStarted) {
                    mediaMuxer?.stop()
                }
                mediaMuxer?.release()
            } catch (_: Exception) {
            }
            mediaMuxer = null
            muxerStarted = false
        }

        try {
            pfd?.close()
        } catch (_: Exception) {
        }
        pfd = null

        videoUri?.let { uri ->
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                contentResolver.update(uri, values, null, null)
            } catch (_: Exception) {
            }
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(this, "Saved to Movies/HyperRecorder", Toast.LENGTH_LONG).show()
            }
        }
        videoUri = null

        sendBroadcast(Intent(BROADCAST_STATE).setPackage(packageName))
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildDynamicIslandNotification(resLabel: String, fps: Int, useCapsule: Boolean): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val channel = NotificationChannel(
            CHANNEL_ID,
            "HyperRecorder Live Capsule",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Live status bar pill & Dynamic Island timer"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)

        val stopIntent = Intent(this, RecorderService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            10,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openAppPending = PendingIntent.getActivity(
            this,
            11,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val focusExtras = Bundle().apply {
            putBoolean("miui.focus.enable", true)
            putString("miui.focus.ticker", "REC • $resLabel $fps FPS")
        }

        if (useCapsule && Build.VERSION.SDK_INT >= 31) {
            try {
                val caller = Person.Builder()
                    .setName("REC • $resLabel ${fps}FPS")
                    .setImportant(true)
                    .build()

                return Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.presence_video_online)
                    .setContentTitle("Screen Recording • $resLabel ${fps}FPS")
                    .setContentText("Tap Stop to save recording")
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setUsesChronometer(true)
                    .setWhen(recordingStartTimeMs)
                    .setShowWhen(true)
                    .setColor(Color.parseColor("#EF4444"))
                    .setColorized(true)
                    .setCategory(Notification.CATEGORY_CALL)
                    .setStyle(Notification.CallStyle.forOngoingCall(caller, stopPending))
                    .setContentIntent(openAppPending)
                    .addExtras(focusExtras)
                    .build()
            } catch (_: Exception) {
            }
        }

        val stopAction = Notification.Action.Builder(
            android.R.drawable.ic_media_pause,
            "STOP & SAVE",
            stopPending
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("REC • $resLabel ${fps}FPS")
            .setContentText("Tap STOP & SAVE when finished")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setUsesChronometer(true)
            .setWhen(recordingStartTimeMs)
            .setShowWhen(true)
            .setColor(Color.parseColor("#EF4444"))
            .setColorized(true)
            .setCategory(Notification.CATEGORY_STOPWATCH)
            .setContentIntent(openAppPending)
            .addAction(stopAction)
            .addExtras(focusExtras)
            .build()
    }
}
