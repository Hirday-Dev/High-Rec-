package com.hyper.recorder

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var projectionManager: MediaProjectionManager

    // Settings state
    private var selectedResShort = 1080        // 1080, 1440, 2160
    private var selectedFps = 60               // 60, 90, 120
    private var selectedCountdown = 0          // 0, 3, 5, 10
    private var selectedAudioMode = RecorderService.AUDIO_INTERNAL // 0=Mute, 1=Mic, 2=Internal, 3=Both
    private var selectedStereo = true          // false=Mono, true=Stereo
    private var selectedBitrateMbps = 20       // 5..50
    private var useHevc = true
    private var useCapsule = true
    private var creatorName = "Crafted by Hirday"
    private var creatorQuote = "“Designed & built by Hirday — thank you for using HyperRecorder.”"

    private var maxSupportedRes = 1080

    // UI references
    private lateinit var recorderTabContainer: ScrollView
    private lateinit var videosTabContainer: LinearLayout
    private lateinit var videosListLayout: LinearLayout
    private lateinit var tabRecorderBtn: TextView
    private lateinit var tabVideosBtn: TextView

    private lateinit var recordBtn: Button
    private lateinit var statusBanner: TextView
    private lateinit var countdownOverlay: LinearLayout
    private lateinit var countdownBigText: TextView
    private lateinit var cancelCountdownBtn: Button
    private lateinit var bitrateValueText: TextView
    private lateinit var bitrateSeekBar: SeekBar
    private lateinit var creditTitleText: TextView
    private lateinit var creditQuoteText: TextView

    private var countdownTimer: CountDownTimer? = null
    private var isCountingDown = false

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateRecordButtonUI()
            loadRecordedVideos()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("hyper_recorder_prefs", Context.MODE_PRIVATE)
        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        loadSavedPrefs()
        maxSupportedRes = RecorderService.getSupportedMaxShortSide(useHevc)
        if (selectedResShort > maxSupportedRes) {
            selectedResShort = maxSupportedRes
        }

        requestAllPermissions()
        setContentView(buildRootLayout())
        updateRecordButtonUI()
        loadRecordedVideos()
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(RecorderService.BROADCAST_STATE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(stateReceiver, filter)
        }
        updateRecordButtonUI()
        loadRecordedVideos()
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(stateReceiver)
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        countdownTimer?.cancel()
        super.onDestroy()
    }

    private fun loadSavedPrefs() {
        selectedResShort = prefs.getInt("res_short", 1080)
        selectedFps = prefs.getInt("fps", 60)
        selectedCountdown = prefs.getInt("countdown", 3)
        selectedAudioMode = prefs.getInt("audio_mode", RecorderService.AUDIO_INTERNAL)
        selectedStereo = prefs.getBoolean("audio_stereo", true)
        selectedBitrateMbps = prefs.getInt("bitrate_mbps", 20)
        useHevc = prefs.getBoolean("use_hevc", true)
        useCapsule = prefs.getBoolean("use_capsule", true)
        creatorName = prefs.getString("creator_name", "Crafted by Hirday") ?: "Crafted by Hirday"
        creatorQuote = prefs.getString(
            "creator_quote",
            "“Designed & built by Hirday — thank you for using HyperRecorder.”"
        ) ?: "“Designed & built by Hirday — thank you for using HyperRecorder.”"
    }

    private fun savePrefs() {
        prefs.edit()
            .putInt("res_short", selectedResShort)
            .putInt("fps", selectedFps)
            .putInt("countdown", selectedCountdown)
            .putInt("audio_mode", selectedAudioMode)
            .putBoolean("audio_stereo", selectedStereo)
            .putInt("bitrate_mbps", selectedBitrateMbps)
            .putBoolean("use_hevc", useHevc)
            .putBoolean("use_capsule", useCapsule)
            .putString("creator_name", creatorName)
            .putString("creator_quote", creatorQuote)
            .apply()
    }

    private fun requestAllPermissions() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
            perms.add(Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 101)
        }
    }

    private fun buildRootLayout(): FrameLayout {
        val rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0A0C10"))
        }

        val mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        mainColumn.addView(buildHeaderBar())

        recorderTabContainer = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            isVerticalScrollBarEnabled = false
        }
        recorderTabContainer.addView(buildRecorderContent())

        videosTabContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setPadding(44, 24, 44, 24)
        }
        videosTabContainer.addView(buildVideosTabContent())

        mainColumn.addView(recorderTabContainer)
        mainColumn.addView(videosTabContainer)
        rootFrame.addView(mainColumn)

        countdownOverlay = buildCountdownOverlay()
        rootFrame.addView(countdownOverlay)

        return rootFrame
    }

    private fun buildHeaderBar(): LinearLayout {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 68, 44, 24)
            setBackgroundColor(Color.parseColor("#0F1218"))
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val appTitle = TextView(this).apply {
            text = "HYPER RECORDER"
            textSize = 22f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
            setTextColor(Color.WHITE)
        }

        val appTag = TextView(this).apply {
            text = "By Hirday • Dynamic Island Capsule • Zero Ads"
            textSize = 11.5f
            setTextColor(Color.parseColor("#7DD3FC"))
            setPadding(0, 4, 0, 0)
        }

        titleCol.addView(appTitle)
        titleCol.addView(appTag)
        topRow.addView(titleCol)
        header.addView(topRow)

        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(8, 8, 8, 8)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#181C25"))
                cornerRadius = 28f
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = 28
            layoutParams = lp
        }

        tabRecorderBtn = TextView(this).apply {
            text = "RECORDER & SETTINGS"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 26, 0, 26)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { switchTab(showVideos = false) }
        }

        tabVideosBtn = TextView(this).apply {
            text = "RECORDED VIDEOS"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 26, 0, 26)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { switchTab(showVideos = true) }
        }

        tabBar.addView(tabRecorderBtn)
        tabBar.addView(tabVideosBtn)
        header.addView(tabBar)

        updateTabStyles(showVideos = false)
        return header
    }

    private fun switchTab(showVideos: Boolean) {
        recorderTabContainer.visibility = if (showVideos) View.GONE else View.VISIBLE
        videosTabContainer.visibility = if (showVideos) View.VISIBLE else View.GONE
        updateTabStyles(showVideos)
        if (showVideos) {
            loadRecordedVideos()
        }
    }

    private fun updateTabStyles(showVideos: Boolean) {
        tabRecorderBtn.setTextColor(if (!showVideos) Color.WHITE else Color.parseColor("#8B949E"))
        tabRecorderBtn.background = if (!showVideos) {
            GradientDrawable().apply {
                setColor(Color.parseColor("#2563EB"))
                cornerRadius = 22f
            }
        } else null

        tabVideosBtn.setTextColor(if (showVideos) Color.WHITE else Color.parseColor("#8B949E"))
        tabVideosBtn.background = if (showVideos) {
            GradientDrawable().apply {
                setColor(Color.parseColor("#2563EB"))
                cornerRadius = 22f
            }
        } else null
    }

    private fun buildRecorderContent(): LinearLayout {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 28, 44, 64)
        }

        val heroCard = makeCard()
        statusBanner = TextView(this).apply {
            text = "Ready • Bubble-free recording via top status pill"
            textSize = 13f
            setTextColor(Color.parseColor("#93C5FD"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 28)
        }

        recordBtn = Button(this).apply {
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 42, 0, 42)
            setOnClickListener { onRecordButtonClicked() }
        }

        heroCard.addView(statusBanner)
        heroCard.addView(recordBtn)
        content.addView(heroCard)

        // 1. Resolution Selector
        val resCard = makeCard()
        resCard.addView(makeSectionTitle("VIDEO RESOLUTION"))
        val resNote = TextView(this).apply {
            text = when {
                maxSupportedRes >= 2160 -> "Hardware supports up to 4K (2160p)"
                maxSupportedRes >= 1440 -> "Hardware supports up to 2K (1440p) • 4K not supported on chip"
                else -> "Hardware supports up to 1080p Full HD"
            }
            textSize = 11.5f
            setTextColor(Color.parseColor("#8B949E"))
            setPadding(0, 4, 0, 20)
        }
        resCard.addView(resNote)

        val resOptions = mutableListOf(
            "1080p" to 1080
        )
        if (maxSupportedRes >= 1440) resOptions.add("2K (1440p)" to 1440)
        if (maxSupportedRes >= 2160) resOptions.add("4K (2160p)" to 2160)

        resCard.addView(
            buildChipGroup(resOptions, selectedResShort) { chosen ->
                selectedResShort = chosen
                savePrefs()
            }
        )
        content.addView(resCard)

        // 2. Frame Rate Selector
        val fpsCard = makeCard()
        fpsCard.addView(makeSectionTitle("FRAME RATE (FPS)"))
        fpsCard.addView(makeSubHint("Higher FPS gives ultra-smooth gameplay capture"))
        fpsCard.addView(
            buildChipGroup(
                listOf("60 FPS" to 60, "90 FPS" to 90, "120 FPS" to 120),
                selectedFps
            ) { chosen ->
                selectedFps = chosen
                savePrefs()
            }
        )
        content.addView(fpsCard)

        // 3. Start Countdown Timer
        val timerCard = makeCard()
        timerCard.addView(makeSectionTitle("START COUNTDOWN TIMER"))
        timerCard.addView(makeSubHint("Delay before capture begins after pressing Record"))
        timerCard.addView(
            buildChipGroup(
                listOf("Instant" to 0, "3 sec" to 3, "5 sec" to 5, "10 sec" to 10),
                selectedCountdown
            ) { chosen ->
                selectedCountdown = chosen
                savePrefs()
            }
        )
        content.addView(timerCard)

        // 4. Audio Source & Channels
        val audioCard = makeCard()
        audioCard.addView(makeSectionTitle("AUDIO SOURCE"))
        audioCard.addView(makeSubHint("48kHz AAC hardware-synced clock (zero drift)"))
        audioCard.addView(
            buildChipGroup(
                listOf(
                    "Mute" to RecorderService.AUDIO_MUTE,
                    "Mic" to RecorderService.AUDIO_MIC,
                    "Internal" to RecorderService.AUDIO_INTERNAL,
                    "Both" to RecorderService.AUDIO_BOTH
                ),
                selectedAudioMode
            ) { chosen ->
                selectedAudioMode = chosen
                savePrefs()
            }
        )

        val channelHeader = makeSectionTitle("AUDIO CHANNEL")
        (channelHeader.layoutParams as LinearLayout.LayoutParams).topMargin = 32
        audioCard.addView(channelHeader)
        audioCard.addView(
            buildChipGroup(
                listOf("Mono (1ch)" to false, "Stereo (Default)" to true),
                selectedStereo
            ) { chosen ->
                selectedStereo = chosen
                savePrefs()
            }
        )
        content.addView(audioCard)

        // 5. Video Bitrate Slider + Quick Presets
        val bitrateCard = makeCard()
        val brTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brTitle = TextView(this).apply {
            text = "VIDEO BITRATE"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
            setTextColor(Color.parseColor("#CBD5E1"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        bitrateValueText = TextView(this).apply {
            text = "$selectedBitrateMbps Mbps"
            textSize = 15f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
        }
        brTopRow.addView(brTitle)
        brTopRow.addView(bitrateValueText)
        bitrateCard.addView(brTopRow)

        bitrateSeekBar = SeekBar(this).apply {
            max = 45
            progress = (selectedBitrateMbps - 5).coerceIn(0, 45)
            setPadding(0, 28, 0, 24)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    selectedBitrateMbps = progress + 5
                    bitrateValueText.text = "$selectedBitrateMbps Mbps"
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    savePrefs()
                }
            })
        }
        bitrateCard.addView(bitrateSeekBar)

        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val presets = listOf(5, 10, 15, 20, 35)
        presets.forEachIndexed { index, mbps ->
            val btn = TextView(this).apply {
                text = "${mbps}M"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(0, 20, 0, 20)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#212634"))
                    cornerRadius = 18f
                    setStroke(2, Color.parseColor("#334155"))
                }
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                if (index < presets.lastIndex) lp.rightMargin = 12
                layoutParams = lp
                setOnClickListener {
                    selectedBitrateMbps = mbps
                    bitrateSeekBar.progress = mbps - 5
                    bitrateValueText.text = "$mbps Mbps"
                    savePrefs()
                }
            }
            presetRow.addView(btn)
        }
        bitrateCard.addView(presetRow)
        content.addView(bitrateCard)

        // 6. Encoder & HyperOS Dynamic Island Capsule Settings
        val advCard = makeCard()
        advCard.addView(makeSectionTitle("HARDWARE ENGINE & HYPEROS PILL"))

        val hevcSwitch = Switch(this).apply {
            text = "HEVC (H.265) Best Quality Encoder"
            textSize = 14.5f
            setTextColor(Color.WHITE)
            isChecked = useHevc
            setPadding(0, 24, 0, 20)
            setOnCheckedChangeListener { _, checked ->
                useHevc = checked
                savePrefs()
            }
        }

        val capsuleSwitch = Switch(this).apply {
            text = "HyperOS Dynamic Island Status Pill"
            textSize = 14.5f
            setTextColor(Color.WHITE)
            isChecked = useCapsule
            setPadding(0, 16, 0, 20)
            setOnCheckedChangeListener { _, checked ->
                useCapsule = checked
                savePrefs()
            }
        }

        val notifHelperBtn = TextView(this).apply {
            text = "Not seeing the Dynamic Island pill? Tap to check App Notification settings ->"
            textSize = 12f
            setTextColor(Color.parseColor("#60A5FA"))
            setPadding(0, 8, 0, 4)
            setOnClickListener { openNotificationSettings() }
        }

        advCard.addView(hevcSwitch)
        advCard.addView(capsuleSwitch)
        advCard.addView(notifHelperBtn)
        content.addView(advCard)

        // 7. Hirday's Creator Credits Card
        content.addView(buildCreditsCard())

        return content
    }

    private fun buildCreditsCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(44, 44, 44, 44)
            background = GradientDrawable().apply {
                colors = intArrayOf(
                    Color.parseColor("#141926"),
                    Color.parseColor("#1B1528")
                )
                orientation = GradientDrawable.Orientation.TL_BR
                cornerRadius = 32f
                setStroke(3, Color.parseColor("#3B82F6"))
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = 12
            layoutParams = lp
            setOnClickListener { showEditCreatorDialog() }
        }

        val badge = TextView(this).apply {
            text = "✦ CREATOR CREDITS ✦"
            textSize = 10.5f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.22f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, 0, 0, 12)
        }

        creditTitleText = TextView(this).apply {
            text = creatorName
            textSize = 22f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)
            letterSpacing = 0.05f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        creditQuoteText = TextView(this).apply {
            text = creatorQuote
            textSize = 12.5f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.ITALIC)
            setTextColor(Color.parseColor("#A5B4FC"))
            gravity = Gravity.CENTER
            setPadding(0, 14, 0, 14)
        }

        val editHint = TextView(this).apply {
            text = "(Tap card to customize credits)"
            textSize = 10.5f
            setTextColor(Color.parseColor("#64748B"))
        }

        card.addView(badge)
        card.addView(creditTitleText)
        card.addView(creditQuoteText)
        card.addView(editHint)
        return card
    }

    private fun showEditCreatorDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val nameInput = EditText(this).apply {
            setText(creatorName)
            hint = "Creator title (e.g. Crafted by Hirday)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        }
        val quoteInput = EditText(this).apply {
            setText(creatorQuote)
            hint = "Thankful credit line"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        box.addView(nameInput)
        box.addView(quoteInput)

        AlertDialog.Builder(this)
            .setTitle("Customize Credits")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val newName = nameInput.text.toString().trim()
                val newQuote = quoteInput.text.toString().trim()
                if (newName.isNotEmpty()) {
                    creatorName = newName
                    creditTitleText.text = creatorName
                }
                if (newQuote.isNotEmpty()) {
                    creatorQuote = newQuote
                    creditQuoteText.text = creatorQuote
                }
                savePrefs()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openNotificationSettings() {
        try {
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
            startActivity(intent)
        } catch (_: Exception) {
        }
    }

    private fun buildVideosTabContent(): LinearLayout {
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 24)
        }

        val heading = TextView(this).apply {
            text = "Saved Recordings"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val refreshBtn = TextView(this).apply {
            text = "Refresh"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(24, 14, 24, 14)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#181C25"))
                cornerRadius = 18f
            }
            setOnClickListener { loadRecordedVideos() }
        }

        topBar.addView(heading)
        topBar.addView(refreshBtn)
        wrapper.addView(topBar)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        videosListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        scroll.addView(videosListLayout)
        wrapper.addView(scroll)
        return wrapper
    }

    private fun loadRecordedVideos() {
        if (!::videosListLayout.isInitialized) return
        videosListLayout.removeAllViews()

        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT
        )

        val selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
        val selectionArgs = arrayOf("%HyperRecorder%")
        val sortOrder = "${MediaStore.Video.Media.DATE_ADDED} DESC"

        var count = 0
        try {
            contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
                val wCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.WIDTH)
                val hCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.HEIGHT)

                while (cursor.moveToNext()) {
                    count++
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: "Recording.mp4"
                    val durationMs = cursor.getLong(durCol)
                    val sizeBytes = cursor.getLong(sizeCol)
                    val dateSec = cursor.getLong(dateCol)
                    val w = cursor.getInt(wCol)
                    val h = cursor.getInt(hCol)
                    val contentUri = ContentUris.withAppendedId(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        id
                    )
                    videosListLayout.addView(
                        buildVideoItemCard(contentUri, name, durationMs, sizeBytes, dateSec, w, h)
                    )
                }
            }
        } catch (_: Exception) {
        }

        if (count == 0) {
            val emptyView = TextView(this).apply {
                text = "No recordings yet.
Videos you record will appear right here with one-tap playback."
                textSize = 14f
                setTextColor(Color.parseColor("#8B949E"))
                gravity = Gravity.CENTER
                setPadding(32, 120, 32, 120)
            }
            videosListLayout.addView(emptyView)
        }
    }

    private fun buildVideoItemCard(
        uri: Uri,
        name: String,
        durationMs: Long,
        sizeBytes: Long,
        dateSec: Long,
        width: Int,
        height: Int
    ): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#141821"))
                cornerRadius = 26f
                setStroke(2, Color.parseColor("#212736"))
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = 22
            layoutParams = lp
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val thumbView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = 18f
            }
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(150, 150)
            try {
                val bmp = contentResolver.loadThumbnail(uri, Size(240, 240), null)
                setImageBitmap(bmp)
            } catch (_: Exception) {
                setImageResource(android.R.drawable.ic_media_play)
            }
        }

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleView = TextView(this).apply {
            text = name
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }

        val secs = (durationMs / 1000).toInt()
        val durStr = String.format(Locale.US, "%02d:%02d", secs / 60, secs % 60)
        val mbStr = String.format(Locale.US, "%.1f MB", sizeBytes / (1024.0 * 1024.0))
        val resStr = if (width > 0 && height > 0) "${width}×${height} • " else ""

        val metaView = TextView(this).apply {
            text = "$resStr$durStr • $mbStr"
            textSize = 12f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, 8, 0, 6)
        }

        val dateStr = SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.getDefault()).format(Date(dateSec * 1000L))
        val dateView = TextView(this).apply {
            text = dateStr
            textSize = 11f
            setTextColor(Color.parseColor("#8B949E"))
        }

        infoCol.addView(titleView)
        infoCol.addView(metaView)
        infoCol.addView(dateView)

        topRow.addView(thumbView)
        topRow.addView(infoCol)
        card.addView(topRow)

        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = 24
            layoutParams = lp
        }

        val playBtn = makeSmallActionBtn("▶ Play", "#2563EB") {
            val playIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivity(playIntent)
            } catch (_: Exception) {
                Toast.makeText(this, "No video player found", Toast.LENGTH_SHORT).show()
            }
        }

        val shareBtn = makeSmallActionBtn("Share", "#1E293B") {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Share Recording"))
        }

        val deleteBtn = makeSmallActionBtn("Delete", "#3F1D24") {
            AlertDialog.Builder(this)
                .setTitle("Delete Recording?")
                .setMessage("Delete $name permanently from your gallery?")
                .setPositiveButton("Delete") { _, _ ->
                    try {
                        contentResolver.delete(uri, null, null)
                        loadRecordedVideos()
                    } catch (_: Exception) {
                        Toast.makeText(this, "Unable to delete file", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        (playBtn.layoutParams as LinearLayout.LayoutParams).rightMargin = 14
        (shareBtn.layoutParams as LinearLayout.LayoutParams).rightMargin = 14

        actionsRow.addView(playBtn)
        actionsRow.addView(shareBtn)
        actionsRow.addView(deleteBtn)
        card.addView(actionsRow)

        return card
    }

    private fun makeSmallActionBtn(label: String, bgHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 20, 0, 20)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = 18f
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onClick() }
        }
    }

    private fun buildCountdownOverlay(): LinearLayout {
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#EE0A0C10"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = true
        }

        val hint = TextView(this).apply {
            text = "RECORDING STARTS IN"
            textSize = 14f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.16f
            setTextColor(Color.parseColor("#38BDF8"))
        }

        countdownBigText = TextView(this).apply {
            text = "3"
            textSize = 96f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 24, 0, 48)
        }

        cancelCountdownBtn = Button(this).apply {
            text = "CANCEL"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(64, 28, 64, 28)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#334155"))
                cornerRadius = 24f
            }
            setOnClickListener {
                countdownTimer?.cancel()
                isCountingDown = false
                countdownOverlay.visibility = View.GONE
            }
        }

        overlay.addView(hint)
        overlay.addView(countdownBigText)
        overlay.addView(cancelCountdownBtn)
        return overlay
    }

    private fun onRecordButtonClicked() {
        if (RecorderService.isRecording) {
            val stopIntent = Intent(this, RecorderService::class.java).apply {
                action = RecorderService.ACTION_STOP
            }
            startService(stopIntent)
            Handler(Looper.getMainLooper()).postDelayed({
                updateRecordButtonUI()
                loadRecordedVideos()
            }, 450)
        } else if (!isCountingDown) {
            startActivityForResult(projectionManager.createScreenCaptureIntent(), 202)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 202 && resultCode == RESULT_OK && data != null) {
            if (selectedCountdown <= 0) {
                launchRecorderService(resultCode, data)
            } else {
                startCountdownThenRecord(selectedCountdown, resultCode, data)
            }
        }
    }

    private fun startCountdownThenRecord(seconds: Int, resultCode: Int, data: Intent) {
        isCountingDown = true
        countdownBigText.text = seconds.toString()
        countdownOverlay.visibility = View.VISIBLE

        countdownTimer?.cancel()
        countdownTimer = object : CountDownTimer(seconds * 1000L, 250L) {
            override fun onTick(millisUntilFinished: Long) {
                val secLeft = ((millisUntilFinished + 999L) / 1000L).toInt().coerceAtLeast(1)
                countdownBigText.text = secLeft.toString()
            }

            override fun onFinish() {
                isCountingDown = false
                countdownOverlay.visibility = View.GONE
                launchRecorderService(resultCode, data)
            }
        }.start()
    }

    private fun launchRecorderService(resultCode: Int, data: Intent) {
        val resLabel = when (selectedResShort) {
            2160 -> "4K"
            1440 -> "2K"
            else -> "1080p"
        }

        val serviceIntent = Intent(this, RecorderService::class.java).apply {
            action = RecorderService.ACTION_START
            putExtra("RESULT_CODE", resultCode)
            putExtra("RESULT_DATA", data)
            putExtra("RES_SHORT", selectedResShort)
            putExtra("RES_LABEL", resLabel)
            putExtra("FPS", selectedFps)
            putExtra("BITRATE_MBPS", selectedBitrateMbps)
            putExtra("USE_HEVC", useHevc)
            putExtra("AUDIO_MODE", selectedAudioMode)
            putExtra("AUDIO_STEREO", selectedStereo)
            putExtra("USE_CAPSULE", useCapsule)
        }
        startForegroundService(serviceIntent)

        Handler(Looper.getMainLooper()).postDelayed({
            updateRecordButtonUI()
            moveTaskToBack(true)
        }, 250)
    }

    private fun updateRecordButtonUI() {
        val active = RecorderService.isRecording
        recordBtn.text = if (active) "STOP & SAVE RECORDING" else "START SCREEN RECORDING"
        recordBtn.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (active) "#DC2626" else "#2563EB"))
            cornerRadius = 28f
        }
        statusBanner.text = if (active) {
            "LIVE • Control Stop from top Dynamic Island / status pill"
        } else {
            val resName = when (selectedResShort) {
                2160 -> "4K"
                1440 -> "2K"
                else -> "1080p"
            }
            "Ready • $resName • ${selectedFps}FPS • ${selectedBitrateMbps}Mbps"
        }
    }

    private fun makeCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(38, 36, 38, 36)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#131720"))
                cornerRadius = 28f
                setStroke(2, Color.parseColor("#1E2533"))
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = 24
            layoutParams = lp
        }
    }

    private fun makeSectionTitle(textStr: String): TextView {
        return TextView(this).apply {
            text = textStr
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
            setTextColor(Color.parseColor("#CBD5E1"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }

    private fun makeSubHint(textStr: String): TextView {
        return TextView(this).apply {
            text = textStr
            textSize = 11.5f
            setTextColor(Color.parseColor("#8B949E"))
            setPadding(0, 4, 0, 20)
        }
    }

    private fun <T> buildChipGroup(
        options: List<Pair<String, T>>,
        initialValue: T,
        onSelect: (T) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = 14
            layoutParams = lp
        }

        val chipViews = mutableListOf<Pair<TextView, T>>()

        fun refreshChips(selectedVal: T) {
            chipViews.forEach { (tv, value) ->
                val isSelected = (value == selectedVal)
                tv.setTextColor(if (isSelected) Color.WHITE else Color.parseColor("#94A3B8"))
                tv.background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (isSelected) "#2563EB" else "#1C222E"))
                    cornerRadius = 20f
                    setStroke(2, Color.parseColor(if (isSelected) "#60A5FA" else "#2A3344"))
                }
            }
        }

        options.forEachIndexed { index, (label, value) ->
            val chip = TextView(this).apply {
                text = label
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(12, 24, 12, 24)
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                if (index < options.lastIndex) lp.rightMargin = 12
                layoutParams = lp
                setOnClickListener {
                    refreshChips(value)
                    onSelect(value)
                }
            }
            chipViews.add(chip to value)
            row.addView(chip)
        }

        refreshChips(initialValue)
        return row
    }
}
