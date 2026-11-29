package com.shuu19151.teleprompter

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.io.FileNotFoundException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

class VideoPromptActivity : AppCompatActivity() {
  companion object {
    const val EXTRA_TITLE = "title"
    const val EXTRA_BODY = "body"
    const val EXTRA_SPEED = "speed"
    const val EXTRA_TEXT_SIZE = "textSize"
    private const val TAG = "VideoPromptActivity"
    private const val VIDEO_PATH = "Movies/Teleprompter"
    private const val PREFS = "video_prompt"
    private const val KEY_COUNTDOWN = "countdownSeconds"
    private const val SPEED_MIN = 1
    private const val SPEED_MAX = 50
    // Same range as the reading screen (reader-layout.js).
    private const val SIZE_MIN = 24
    private const val SIZE_MAX = 56
    private const val COUNTDOWN_MAX = 10
    private const val GUIDE_RATIO = 0.28f
    private const val SKIP_RATIO = 0.3f
    // Dark theme tokens from src/style.css.
    private const val PAPER = 0xFF211E1A.toInt()
    private const val SHEET = 0xF228241F.toInt()
    private const val LINE_STRONG = 0xFF4A433A.toInt()
    private const val INK = 0xFFEFE6D6.toInt()
    private const val MUTED = 0xFFA3998B.toInt()
    private const val RUST = 0xFFE8834D.toInt()
    private const val RECORD_RED = 0xFFE5484D.toInt()
    private const val SCRIM = 0xB3211E1A.toInt()
  }

  private enum class CaptureState { Ready, Countdown, Starting, Recording, Saving, Error }
  private enum class OutputResult { Usable, Empty, Unverified }
  private lateinit var previewView: PreviewView
  private lateinit var overlay: LinearLayout
  private lateinit var mainColumn: LinearLayout
  private lateinit var dock: LinearLayout
  private lateinit var promptArea: FrameLayout
  private lateinit var promptScroll: ScrollView
  private lateinit var promptText: TextView
  private lateinit var guideLine: View
  private lateinit var guideArrow: TextView
  private lateinit var countdownText: TextView
  private lateinit var backButton: ImageButton
  private lateinit var recordButton: FrameLayout
  private lateinit var recordShape: View
  private lateinit var flipButton: ImageButton
  private lateinit var idleSettingsButton: ImageButton
  private lateinit var recordingSettingsButton: ImageButton
  private lateinit var playButton: ImageButton
  private lateinit var statusText: TextView
  private lateinit var timerText: TextView
  private lateinit var microphoneText: TextView
  private lateinit var cameraActions: LinearLayout
  private lateinit var appSettingsButton: TextView
  private lateinit var buttonRow: LinearLayout
  private lateinit var zoomRow: LinearLayout
  private lateinit var sheet: ScrollView
  private lateinit var zoomSlider: SeekBar
  private lateinit var zoomValue: TextView
  private lateinit var zoomSettingRow: View
  private lateinit var countdownSlider: SeekBar
  private var cameraProvider: ProcessCameraProvider? = null
  private var videoCapture: VideoCapture<Recorder>? = null
  private var recording: Recording? = null
  private var state = CaptureState.Ready
  private var statusMessage: String? = null
  private var bindingCamera = false
  private var frontCamera = true
  private var canFlip = false
  private var initialPermissionCheck = true
  private var requestingPermissions = false
  private var orientationBeforeCapture: Int? = null
  private var exitConfirmation: AlertDialog? = null
  private var exitAfterSave = false
  private var recordingStartedAt = 0L
  private var scrolling = false
  private var lastFrameNanos = 0L
  private var scrollRemainderPx = 0f
  private var speed = 20
  private var textSizeSp = 32
  private var countdownSeconds = 3
  private var countdownRemaining = 0
  private var camera: Camera? = null
  private var zoomRatio = 1f
  private var minZoom = 1f
  private var maxZoom = 1f
  private var zoomPresets = emptyList<Float>()
  private var pinching = false
  private var touchingScript = false
  // Character offset and fraction of its line that sit on the guide, kept across reflows.
  private var pendingAnchor: Pair<Int, Float>? = null
  private val bodyFont: Typeface by lazy { resources.getFont(R.font.literata_regular) }
  private val uiFont: Typeface by lazy { resources.getFont(R.font.jetbrains_mono_regular) }

  private val scaleDetector by lazy {
    ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
      override fun onScale(detector: ScaleGestureDetector): Boolean {
        setZoom(zoomRatio * detector.scaleFactor)
        return true
      }
    }).apply { isQuickScaleEnabled = false }
  }

  private val countdownTick = object : Runnable {
    override fun run() {
      if (state != CaptureState.Countdown) return
      if (countdownRemaining <= 0) {
        countdownText.visibility = View.GONE
        startRecording()
        return
      }
      countdownText.text = countdownRemaining.toString()
      countdownText.visibility = View.VISIBLE
      countdownRemaining -= 1
      countdownText.postDelayed(this, 1000)
    }
  }

  private val scrollFrame = object : Runnable {
    override fun run() {
      if (!scrolling) return
      if (!promptScroll.canScrollVertically(1)) {
        stopText()
        return
      }
      val now = System.nanoTime()
      if (lastFrameNanos != 0L && !touchingScript) {
        val seconds = ((now - lastFrameNanos) / 1_000_000_000f).coerceAtMost(0.05f)
        scrollRemainderPx += speed * 2.5f * resources.displayMetrics.density * seconds
        val wholePixels = scrollRemainderPx.toInt()
        if (wholePixels > 0) {
          promptScroll.scrollBy(0, wholePixels)
          scrollRemainderPx -= wholePixels
        }
      }
      lastFrameNanos = now
      promptScroll.postOnAnimation(this)
    }
  }

  private val recordingClock = object : Runnable {
    override fun run() {
      if (state != CaptureState.Recording) return
      val seconds = (SystemClock.elapsedRealtime() - recordingStartedAt) / 1000
      timerText.text = String.format(Locale.US, "● %02d:%02d", seconds / 60, seconds % 60)
      timerText.postDelayed(this, 1000 - (SystemClock.elapsedRealtime() - recordingStartedAt) % 1000)
    }
  }

  private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
    requestingPermissions = false
    refreshPermissions()
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    WindowCompat.setDecorFitsSystemWindows(window, false)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    // Edge-to-edge ignores bar colors on Android 15+, so only control icons and scrim.
    WindowCompat.getInsetsController(window, window.decorView).apply {
      isAppearanceLightStatusBars = false
      isAppearanceLightNavigationBars = false
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false
    speed = intent.getIntExtra(EXTRA_SPEED, 20).coerceIn(SPEED_MIN, SPEED_MAX)
    textSizeSp = intent.getIntExtra(EXTRA_TEXT_SIZE, 32).coerceIn(SIZE_MIN, SIZE_MAX)
    countdownSeconds = getSharedPreferences(PREFS, MODE_PRIVATE).getInt(KEY_COUNTDOWN, 3)
      .coerceIn(0, COUNTDOWN_MAX)
    publishResult()
    setContentView(buildContent())
    applyOrientation()
    onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
      override fun handleOnBackPressed() {
        if (sheet.visibility == View.VISIBLE) showSettings(false) else requestExit()
      }
    })
    renderCameraState()
  }

  override fun onResume() {
    super.onResume()
    if (initialPermissionCheck) {
      initialPermissionCheck = false
      requestPermissions(includeMicrophone = true)
    }
    refreshPermissions()
  }

  override fun onPause() {
    exitConfirmation?.dismiss()
    cancelCountdown()
    requestRecordingStop()
    stopText()
    super.onPause()
  }

  override fun onDestroy() {
    stopText()
    timerText.removeCallbacks(recordingClock)
    releaseCamera()
    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    super.onDestroy()
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    rememberAnchor()
    super.onConfigurationChanged(newConfig)
    applyOrientation()
  }

  // Two fingers zoom the camera; one finger keeps scrolling the script and pressing buttons.
  override fun dispatchTouchEvent(event: MotionEvent): Boolean {
    scaleDetector.onTouchEvent(event)
    if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && !pinching) {
      pinching = true
      val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
      super.dispatchTouchEvent(cancel)
      cancel.recycle()
    }
    if (pinching) {
      if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
        pinching = false
      }
      return true
    }
    return super.dispatchTouchEvent(event)
  }

  private fun buildContent(): View {
    val root = FrameLayout(this).apply { setBackgroundColor(PAPER) }
    previewView = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
    root.addView(previewView, FrameLayout.LayoutParams(-1, -1))
    // Dims the preview only, so white text stays readable. The recording is not affected.
    root.addView(View(this).apply { setBackgroundColor(0x4D000000) }, FrameLayout.LayoutParams(-1, -1))
    val safeArea = FrameLayout(this)
    ViewCompat.setOnApplyWindowInsetsListener(safeArea) { view, insets ->
      val bars = insets.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
      )
      view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
      insets
    }
    root.addView(safeArea, FrameLayout.LayoutParams(-1, -1))

    overlay = LinearLayout(this)
    safeArea.addView(overlay, FrameLayout.LayoutParams(-1, -1))
    mainColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    mainColumn.addView(buildTopBar(), LinearLayout.LayoutParams(-1, -2))
    mainColumn.addView(buildPromptArea(), LinearLayout.LayoutParams(-1, 0, 1f))
    overlay.addView(mainColumn)
    dock = buildDock()
    overlay.addView(dock)

    sheet = buildSheet()
    safeArea.addView(sheet)
    return root
  }

  private fun buildTopBar() = LinearLayout(this).apply {
    gravity = Gravity.CENTER_VERTICAL
    setPadding(dp(16), dp(8), dp(16), dp(8))
    backButton = iconButton(R.drawable.ic_video_back, "Back") { requestExit() }
    addView(backButton, LinearLayout.LayoutParams(dp(48), dp(48)))
    addView(label(intent.getStringExtra(EXTRA_TITLE) ?: "Teleprompter", 13f).apply {
      gravity = Gravity.CENTER
      maxLines = 1
      ellipsize = TextUtils.TruncateAt.END
      setShadowLayer(6f, 0f, 1f, Color.BLACK)
      setPadding(dp(12), 0, dp(12), 0)
    }, LinearLayout.LayoutParams(0, -2, 1f))
    addView(View(this@VideoPromptActivity), LinearLayout.LayoutParams(dp(48), dp(48)))
  }

  private fun buildPromptArea(): View {
    promptText = TextView(this).apply {
      text = intent.getStringExtra(EXTRA_BODY).orEmpty()
      typeface = bodyFont
      setTextColor(Color.WHITE)
      textSize = textSizeSp.toFloat()
      gravity = Gravity.CENTER_HORIZONTAL
      setLineSpacing(0f, 1.25f)
      setShadowLayer(8f, 0f, 2f, 0xE6000000.toInt())
      setPadding(dp(28), 0, dp(28), 0)
      addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> restoreAnchor() }
    }
    val tapDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
      override fun onDown(event: MotionEvent) = true
      override fun onSingleTapUp(event: MotionEvent): Boolean {
        if (scrolling) stopText() else if (state == CaptureState.Recording) startText()
        return true
      }
    })
    promptScroll = ScrollView(this).apply {
      isVerticalScrollBarEnabled = false
      isVerticalFadingEdgeEnabled = true
      setFadingEdgeLength(dp(56))
      overScrollMode = View.OVER_SCROLL_NEVER
      addView(promptText, FrameLayout.LayoutParams(-1, -2))
      setOnTouchListener { _, event ->
        tapDetector.onTouchEvent(event)
        touchingScript = event.actionMasked != MotionEvent.ACTION_UP &&
          event.actionMasked != MotionEvent.ACTION_CANCEL
        false
      }
    }
    guideLine = View(this).apply { setBackgroundColor(RUST) }
    guideArrow = label("▶", 18f).apply { setTextColor(RUST) }
    countdownText = label("", 96f).apply {
      gravity = Gravity.CENTER
      setShadowLayer(12f, 0f, 2f, Color.BLACK)
      visibility = View.GONE
      ViewCompat.setAccessibilityLiveRegion(this, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE)
    }
    promptArea = FrameLayout(this).apply {
      addView(promptScroll, FrameLayout.LayoutParams(-1, -1))
      addView(guideLine, FrameLayout.LayoutParams(-1, dp(2)).apply {
        marginStart = dp(28)
        marginEnd = dp(20)
      })
      addView(guideArrow, FrameLayout.LayoutParams(-2, dp(28)).apply { marginStart = dp(8) })
      addView(countdownText, FrameLayout.LayoutParams(-1, -1))
      addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ -> placeGuide(bottom - top) }
    }
    return promptArea
  }

  // The first line starts on the guide and the last line can still reach it.
  private fun placeGuide(height: Int) {
    val guide = (height * GUIDE_RATIO).toInt()
    if (height <= 0 || (promptText.paddingTop == guide && promptText.paddingBottom == height - guide)) return
    promptArea.post {
      promptText.setPadding(dp(28), guide, dp(28), height - guide)
      guideLine.translationY = (guide - dp(2)).toFloat()
      guideArrow.translationY = (guide - dp(15)).toFloat()
    }
  }

  private fun buildDock() = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    gravity = Gravity.CENTER
    setPadding(dp(16), dp(4), dp(16), dp(12))
    statusText = label("", 12f).apply {
      gravity = Gravity.CENTER
      background = rounded(SCRIM, 12)
      setPadding(dp(12), dp(6), dp(12), dp(6))
      ViewCompat.setAccessibilityLiveRegion(this, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE)
    }
    addView(statusText, LinearLayout.LayoutParams(-2, -2))
    microphoneText = label("No microphone", 12f).apply {
      setTextColor(RUST)
      setShadowLayer(6f, 0f, 1f, Color.BLACK)
    }
    addView(microphoneText, LinearLayout.LayoutParams(-2, -2))
    cameraActions = LinearLayout(this@VideoPromptActivity).apply {
      gravity = Gravity.CENTER
      addView(textButton("Retry") {
        if (hasPermission(Manifest.permission.CAMERA)) bindCamera()
        else requestPermissions(includeMicrophone = false)
      })
      appSettingsButton = textButton("App settings", ::openAppSettings)
      addView(appSettingsButton, LinearLayout.LayoutParams(-2, dp(40)).apply { marginStart = dp(8) })
    }
    addView(cameraActions, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
    zoomRow = LinearLayout(this@VideoPromptActivity).apply { gravity = Gravity.CENTER }
    addView(zoomRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })

    timerText = label("● 00:00", 12f).apply {
      gravity = Gravity.CENTER
      background = rounded(SCRIM, 12)
      setPadding(dp(8), dp(6), dp(8), dp(6))
    }
    idleSettingsButton = iconButton(R.drawable.ic_video_tune, "Prompt settings") { showSettings(true) }
    recordingSettingsButton = iconButton(R.drawable.ic_video_tune, "Prompt settings") { showSettings(true) }
    flipButton = iconButton(R.drawable.ic_video_flip, "Switch camera") {
      if (canFlip && !captureInProgress() && !bindingCamera) {
        frontCamera = !frontCamera
        bindCamera()
      }
    }
    recordShape = View(this@VideoPromptActivity)
    recordButton = FrameLayout(this@VideoPromptActivity).apply {
      background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setStroke(dp(4), Color.WHITE)
      }
      addView(recordShape, FrameLayout.LayoutParams(dp(58), dp(58), Gravity.CENTER))
      isClickable = true
      isFocusable = true
      isEnabled = false
      setOnClickListener { toggleRecording() }
    }
    val leftSlot = FrameLayout(this@VideoPromptActivity).apply {
      addView(idleSettingsButton, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
      addView(timerText, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
    }
    val rightSlot = FrameLayout(this@VideoPromptActivity).apply {
      addView(flipButton, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
      addView(recordingSettingsButton, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
    }
    buttonRow = LinearLayout(this@VideoPromptActivity).apply {
      gravity = Gravity.CENTER
      addView(leftSlot, LinearLayout.LayoutParams(dp(96), dp(56)))
      addView(recordButton, LinearLayout.LayoutParams(dp(76), dp(76)).apply {
        setMargins(dp(20), dp(8), dp(20), dp(8))
      })
      addView(rightSlot, LinearLayout.LayoutParams(dp(96), dp(56)))
    }
    addView(buttonRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
  }

  private fun buildSheet(): ScrollView {
    val content = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(20), dp(8), dp(20), dp(12))
    }
    content.addView(LinearLayout(this).apply {
      gravity = Gravity.CENTER_VERTICAL
      addView(label("Prompt settings", 14f), LinearLayout.LayoutParams(0, -2, 1f))
      addView(iconButton(R.drawable.ic_video_close, "Close settings") { showSettings(false) },
        LinearLayout.LayoutParams(dp(40), dp(40)))
    })
    addSetting(content, "Size", SIZE_MAX - SIZE_MIN, textSizeSp - SIZE_MIN) { progress, value ->
      val size = SIZE_MIN + progress
      value.text = size.toString()
      if (size != textSizeSp) {
        rememberAnchor()
        textSizeSp = size
        promptText.textSize = size.toFloat()
        publishResult()
      }
    }
    addSetting(content, "Speed", SPEED_MAX - SPEED_MIN, speed - SPEED_MIN) { progress, value ->
      speed = SPEED_MIN + progress
      value.text = speed.toString()
      publishResult()
    }
    val zoom = addSetting(content, "Zoom", 100, 0) { _, value -> value.text = zoomLabel(zoomRatio) }
    zoomSettingRow = zoom.first
    zoomSlider = zoom.second
    zoomValue = zoom.third
    zoomSlider.setOnSeekBarChangeListener(seekListener { progress ->
      // Logarithmic steps feel even across the whole zoom range.
      setZoom(minZoom * (maxZoom / minZoom).pow(progress / 100f), moveSlider = false)
    })
    countdownSlider = addSetting(content, "Countdown", COUNTDOWN_MAX, countdownSeconds) { progress, value ->
      countdownSeconds = progress
      value.text = "${progress}s"
      getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt(KEY_COUNTDOWN, progress).apply()
    }.second

    playButton = iconButton(R.drawable.ic_video_play, "Run text") { if (scrolling) stopText() else startText() }
    content.addView(LinearLayout(this).apply {
      gravity = Gravity.CENTER
      val buttons = listOf(
        iconButton(R.drawable.ic_video_restart, "Back to start") { promptScroll.scrollTo(0, 0) },
        iconButton(R.drawable.ic_video_rewind, "Rewind text") { skipText(-1) },
        playButton,
        iconButton(R.drawable.ic_video_forward, "Forward text") { skipText(1) }
      )
      buttons.forEach {
        addView(it, LinearLayout.LayoutParams(dp(48), dp(48)).apply { setMargins(dp(10), 0, dp(10), 0) })
      }
    }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

    return ScrollView(this).apply {
      background = rounded(SHEET, 20)
      isClickable = true
      visibility = View.GONE
      addView(content, FrameLayout.LayoutParams(-1, -2))
    }
  }

  private fun addSetting(
    parent: LinearLayout,
    name: String,
    range: Int,
    initial: Int,
    onChange: (Int, TextView) -> Unit
  ): Triple<View, SeekBar, TextView> {
    val value = label("", 13f).apply { gravity = Gravity.END }
    val slider = SeekBar(this).apply {
      max = range
      progress = initial
      progressTintList = ColorStateList.valueOf(RUST)
      thumbTintList = ColorStateList.valueOf(RUST)
      progressBackgroundTintList = ColorStateList.valueOf(MUTED)
      contentDescription = name
    }
    slider.setOnSeekBarChangeListener(seekListener { onChange(it, value) })
    onChange(initial, value)
    val row = LinearLayout(this).apply {
      gravity = Gravity.CENTER_VERTICAL
      addView(label(name, 12f).apply { setTextColor(MUTED) }, LinearLayout.LayoutParams(dp(88), -2))
      addView(slider, LinearLayout.LayoutParams(0, dp(44), 1f))
      addView(value, LinearLayout.LayoutParams(dp(48), -2))
    }
    parent.addView(row)
    return Triple(row, slider, value)
  }

  private fun seekListener(onUser: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
    override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
      if (fromUser) onUser(progress)
    }
    override fun onStartTrackingTouch(bar: SeekBar) = Unit
    override fun onStopTrackingTouch(bar: SeekBar) = Unit
  }

  // Portrait stacks the controls under the script; landscape moves them to the right side.
  private fun applyOrientation() {
    val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    overlay.orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
    mainColumn.layoutParams =
      if (landscape) LinearLayout.LayoutParams(0, -1, 1f) else LinearLayout.LayoutParams(-1, 0, 1f)
    dock.layoutParams =
      if (landscape) LinearLayout.LayoutParams(dp(220), -1) else LinearLayout.LayoutParams(-1, -2)
    buttonRow.orientation = if (landscape) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
    sheet.layoutParams = if (landscape) {
      FrameLayout.LayoutParams(dp(360), -2, Gravity.END or Gravity.BOTTOM)
    } else {
      FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM)
    }
  }

  private fun showSettings(show: Boolean) {
    sheet.visibility = if (show) View.VISIBLE else View.GONE
    dock.visibility = if (show) View.INVISIBLE else View.VISIBLE
  }

  // Sends speed and size back to the reading screen when this screen closes.
  private fun publishResult() {
    setResult(RESULT_OK, Intent().putExtra(EXTRA_SPEED, speed).putExtra(EXTRA_TEXT_SIZE, textSizeSp))
  }

  private fun rememberAnchor() {
    if (pendingAnchor != null) return
    val layout = promptText.layout ?: return
    val y = promptScroll.scrollY
    val line = layout.getLineForVertical(y)
    val height = (layout.getLineBottom(line) - layout.getLineTop(line)).coerceAtLeast(1)
    pendingAnchor = layout.getLineStart(line) to ((y - layout.getLineTop(line)).toFloat() / height)
  }

  private fun restoreAnchor() {
    val anchor = pendingAnchor ?: return
    promptScroll.post {
      val layout = promptText.layout ?: return@post
      val line = layout.getLineForOffset(anchor.first)
      val height = layout.getLineBottom(line) - layout.getLineTop(line)
      promptScroll.scrollTo(0, layout.getLineTop(line) + (anchor.second * height).roundToInt())
      pendingAnchor = null
    }
  }

  private fun skipText(direction: Int) {
    promptScroll.scrollBy(0, (direction * promptScroll.height * SKIP_RATIO).toInt())
  }

  private fun observeZoom(bound: Camera) {
    bound.cameraInfo.zoomState.observe(this) { zoom ->
      zoomRatio = zoom.zoomRatio
      if (minZoom != zoom.minZoomRatio || maxZoom != zoom.maxZoomRatio || zoomRow.childCount == 0) {
        minZoom = zoom.minZoomRatio
        maxZoom = zoom.maxZoomRatio
        buildZoomChips()
      }
      renderZoom(moveSlider = false)
    }
  }

  private fun setZoom(ratio: Float, moveSlider: Boolean = true) {
    val active = camera ?: return
    zoomRatio = ratio.coerceIn(minZoom, maxZoom)
    active.cameraControl.setZoomRatio(zoomRatio)
    renderZoom(moveSlider)
  }

  // Offers only the presets this lens supports.
  private fun buildZoomChips() {
    zoomRow.removeAllViews()
    val wide = if (minZoom < 0.99f) listOf(minZoom) else emptyList()
    zoomPresets = wide + listOf(1f, 2f, 5f).filter { it >= minZoom && it <= maxZoom }
    if (zoomPresets.size > 1) {
      zoomPresets.forEach { preset ->
        zoomRow.addView(textButton(zoomLabel(preset)) { setZoom(preset) },
          LinearLayout.LayoutParams(dp(42), dp(40)).apply { setMargins(dp(2), 0, dp(2), 0) })
      }
    }
    zoomSettingRow.visibility = if (maxZoom > minZoom) View.VISIBLE else View.GONE
    renderZoom(moveSlider = true)
  }

  private fun renderZoom(moveSlider: Boolean) {
    zoomValue.text = zoomLabel(zoomRatio)
    if (moveSlider && maxZoom > minZoom) {
      zoomSlider.progress = (ln(zoomRatio / minZoom) / ln(maxZoom / minZoom) * 100f).roundToInt()
    }
    val selected = zoomPresets.indexOfLast { zoomRatio >= it - 0.01f }
    for (index in 0 until zoomRow.childCount) {
      val chip = zoomRow.getChildAt(index) as TextView
      chip.text = zoomLabel(if (index == selected) zoomRatio else zoomPresets[index])
      chip.setTextColor(if (index == selected) RUST else INK)
    }
  }

  private fun zoomLabel(ratio: Float): String {
    val rounded = (ratio * 10).roundToInt() / 10f
    return if (rounded % 1f == 0f) "${rounded.toInt()}×" else String.format(Locale.US, "%.1f×", rounded)
  }

  private fun label(value: String, size: Float) = TextView(this).apply {
    text = value
    textSize = size
    typeface = uiFont
    setTextColor(INK)
  }

  private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radiusDp).toFloat()
  }

  private fun pressable(radiusDp: Int) =
    RippleDrawable(ColorStateList.valueOf(LINE_STRONG), rounded(SCRIM, radiusDp), null)

  private fun textButton(value: String, action: () -> Unit) = label(value, 12f).apply {
    gravity = Gravity.CENTER
    background = pressable(20)
    minHeight = dp(40)
    setPadding(dp(4), 0, dp(4), 0)
    isClickable = true
    isFocusable = true
    setOnClickListener { action() }
  }

  private fun iconButton(icon: Int, description: String, action: () -> Unit) = ImageButton(this).apply {
    setImageResource(icon)
    imageTintList = ColorStateList.valueOf(INK)
    background = pressable(24)
    contentDescription = description
    setOnClickListener { action() }
  }

  private fun bindCamera() {
    if (!hasPermission(Manifest.permission.CAMERA) || bindingCamera || captureInProgress()) return
    bindingCamera = true
    recordButton.isEnabled = false
    flipButton.isEnabled = false
    camera?.cameraInfo?.zoomState?.removeObservers(this)
    camera = null
    val future = ProcessCameraProvider.getInstance(this)
    future.addListener({
      try {
        val provider = future.get()
        val hasFront = provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
        val hasBack = provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
        check(hasFront || hasBack) { "No camera is available." }
        // Fall back to the other lens when the preferred one does not exist.
        if (frontCamera && !hasFront) frontCamera = false
        else if (!frontCamera && !hasBack) frontCamera = true
        val selector = if (frontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val preferredQualities = listOf(Quality.FHD, Quality.HD)
        val cameraInfo = provider.getCameraInfo(selector)
        val supportedQualities = Recorder.getVideoCapabilities(cameraInfo).getSupportedQualities(DynamicRange.SDR)
        check(preferredQualities.any { it in supportedQualities }) { "This camera does not support 1080p or 720p video." }
        // Match the 16:9 recording so the preview shows the recorded framing.
        val previewResolution = ResolutionSelector.Builder()
          .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
          .build()
        val preview = Preview.Builder().setResolutionSelector(previewResolution).build()
          .also { it.surfaceProvider = previewView.surfaceProvider }
        val recorder = Recorder.Builder()
          .setQualitySelector(QualitySelector.fromOrderedList(preferredQualities))
          .build()
        val capture = VideoCapture.Builder(recorder)
          .setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
          .build()
        provider.unbindAll()
        val bound = provider.bindToLifecycle(this, selector, preview, capture)
        camera = bound
        zoomRow.removeAllViews()
        observeZoom(bound)
        cameraProvider = provider
        videoCapture = capture
        canFlip = hasFront && hasBack
        statusMessage = null
        state = CaptureState.Ready
      } catch (error: Exception) {
        videoCapture = null
        state = CaptureState.Error
        statusMessage = error.message ?: "Could not open camera"
        Toast.makeText(this, "Could not open camera: ${error.message}", Toast.LENGTH_LONG).show()
      } finally {
        bindingCamera = false
        renderCameraState()
      }
    }, ContextCompat.getMainExecutor(this))
  }

  private fun toggleRecording() {
    when (state) {
      CaptureState.Recording -> requestRecordingStop()
      CaptureState.Countdown -> cancelCountdown()
      CaptureState.Ready, CaptureState.Error -> startCountdown()
      else -> Unit
    }
  }

  private fun startCountdown() {
    if (videoCapture == null) return
    stopText()
    showSettings(false)
    state = CaptureState.Countdown
    statusMessage = null
    countdownRemaining = countdownSeconds
    renderCameraState()
    countdownTick.run()
  }

  private fun cancelCountdown() {
    if (state != CaptureState.Countdown) return
    countdownText.removeCallbacks(countdownTick)
    countdownText.visibility = View.GONE
    state = CaptureState.Ready
    renderCameraState()
  }

  private fun startRecording() {
    val capture = videoCapture ?: return cancelCountdown()
    state = CaptureState.Starting
    renderCameraState()
    lockCaptureOrientation()
    capture.targetRotation = previewView.display?.rotation ?: Surface.ROTATION_0
    try {
      val name = "Teleprompter-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}"
      val values = ContentValues().apply {
        put(MediaStore.Video.Media.DISPLAY_NAME, name)
        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
        put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Teleprompter")
      }
      val output = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
        .setContentValues(values)
        .build()
      var pending = capture.output.prepareRecording(this, output)
      if (hasPermission(Manifest.permission.RECORD_AUDIO)) pending = pending.withAudioEnabled()
      val startedRecording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
        when (event) {
          is VideoRecordEvent.Start -> {
            // A stop requested while starting must not be overwritten by a late Start.
            if (state == CaptureState.Starting) {
              state = CaptureState.Recording
              recordingStartedAt = SystemClock.elapsedRealtime()
              timerText.removeCallbacks(recordingClock)
              timerText.post(recordingClock)
              startText()
              renderCameraState()
            }
          }
          is VideoRecordEvent.Finalize -> finishRecording(event)
        }
      }
      recording = startedRecording
    } catch (error: Exception) {
      recording = null
      unlockCaptureOrientation()
      state = CaptureState.Error
      statusMessage = error.message ?: "Could not start recording"
      renderCameraState()
      Toast.makeText(this, "Could not start recording: ${error.message}", Toast.LENGTH_LONG).show()
    }
  }

  private fun requestRecordingStop() {
    val active = recording ?: return
    if (state == CaptureState.Saving) return
    state = CaptureState.Saving
    renderCameraState()
    active.stop()
  }

  private fun finishRecording(event: VideoRecordEvent.Finalize) {
    exitConfirmation?.dismiss()
    exitConfirmation = null
    recording?.close()
    recording = null
    timerText.removeCallbacks(recordingClock)
    stopText()
    unlockCaptureOrientation()

    val result = if (event.hasError()) reconcileInterruptedOutput(event) else OutputResult.Usable
    val message = when {
      !event.hasError() -> "Video saved to $VIDEO_PATH"
      result == OutputResult.Usable -> "Recording interrupted. Saved usable video in $VIDEO_PATH."
      result == OutputResult.Unverified -> "Recording interrupted. Check the video in $VIDEO_PATH; it may be damaged."
      else -> "Video could not be saved (${event.error})"
    }
    statusMessage = message
    state = if (result == OutputResult.Usable) CaptureState.Ready else CaptureState.Error
    renderCameraState()
    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    if (exitAfterSave) finish()
  }

  private fun renderCameraState() {
    val hasCameraPermission = hasPermission(Manifest.permission.CAMERA)
    val hasMicrophonePermission = hasPermission(Manifest.permission.RECORD_AUDIO)
    microphoneText.visibility = if (hasMicrophonePermission) View.GONE else View.VISIBLE
    countdownSlider.isEnabled = !captureInProgress()
    cameraActions.visibility = if (!hasCameraPermission || state == CaptureState.Error) View.VISIBLE else View.GONE
    appSettingsButton.visibility = if (!hasCameraPermission) View.VISIBLE else View.GONE
    val message = statusMessage ?: when (state) {
      CaptureState.Starting -> "Starting…"
      CaptureState.Saving -> "Saving…"
      CaptureState.Error -> "Camera unavailable"
      else -> null
    }
    statusText.text = message.orEmpty()
    statusText.visibility = if (message == null) View.GONE else View.VISIBLE

    val idle = state == CaptureState.Ready || state == CaptureState.Error
    val capturing = state == CaptureState.Starting || state == CaptureState.Recording ||
      state == CaptureState.Saving
    backButton.visibility = if (idle) View.VISIBLE else View.INVISIBLE
    idleSettingsButton.visibility = if (idle) View.VISIBLE else View.INVISIBLE
    flipButton.visibility = if (idle) View.VISIBLE else View.INVISIBLE
    timerText.visibility = if (capturing) View.VISIBLE else View.INVISIBLE
    recordingSettingsButton.visibility = if (capturing) View.VISIBLE else View.INVISIBLE

    // A red circle starts the recording; a red square stops it.
    val active = capturing || state == CaptureState.Countdown
    recordShape.background = rounded(RECORD_RED, if (active) 6 else 29)
    recordShape.scaleX = if (active) 0.6f else 1f
    recordShape.scaleY = recordShape.scaleX
    recordButton.contentDescription = when (state) {
      CaptureState.Countdown -> "Cancel countdown"
      CaptureState.Starting, CaptureState.Recording -> "Stop recording"
      else -> "Record"
    }
    recordButton.isEnabled = videoCapture != null &&
      (idle || state == CaptureState.Countdown || state == CaptureState.Recording)
    recordButton.alpha = if (recordButton.isEnabled) 1f else 0.4f
    flipButton.isEnabled = canFlip && state == CaptureState.Ready && !bindingCamera
    flipButton.alpha = if (flipButton.isEnabled) 1f else 0.4f
    if (state != CaptureState.Recording && state != CaptureState.Saving) timerText.text = "● 00:00"
  }

  private fun refreshPermissions() {
    if (!hasPermission(Manifest.permission.CAMERA)) {
      cancelCountdown()
      releaseCamera()
      state = CaptureState.Error
      statusMessage = "Camera permission required"
      renderCameraState()
      return
    }
    if (videoCapture == null && !bindingCamera && !captureInProgress()) bindCamera()
    else renderCameraState()
  }

  private fun requestPermissions(includeMicrophone: Boolean) {
    if (requestingPermissions) return
    val missing = mutableListOf<String>()
    if (!hasPermission(Manifest.permission.CAMERA)) missing += Manifest.permission.CAMERA
    if (includeMicrophone && !hasPermission(Manifest.permission.RECORD_AUDIO)) {
      missing += Manifest.permission.RECORD_AUDIO
    }
    if (missing.isEmpty()) return
    requestingPermissions = true
    permissions.launch(missing.toTypedArray())
  }

  private fun openAppSettings() {
    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
  }

  private fun requestExit() {
    when (state) {
      CaptureState.Countdown -> cancelCountdown()
      CaptureState.Starting, CaptureState.Recording -> {
        if (exitConfirmation?.isShowing == true) return
        exitConfirmation = AlertDialog.Builder(this)
          .setTitle("Stop recording?")
          .setMessage("The current video will be stopped and saved before leaving.")
          .setNegativeButton("Keep recording", null)
          .setPositiveButton("Stop and leave") { _, _ ->
            exitAfterSave = true
            requestRecordingStop()
          }
          .show()
      }
      CaptureState.Saving -> {
        exitAfterSave = true
        Toast.makeText(this, "Saving video before leaving…", Toast.LENGTH_SHORT).show()
      }
      else -> finish()
    }
  }

  private fun captureInProgress() = state != CaptureState.Ready && state != CaptureState.Error

  private fun lockCaptureOrientation() {
    if (orientationBeforeCapture != null) return
    orientationBeforeCapture = requestedOrientation
    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
  }

  private fun unlockCaptureOrientation() {
    val previous = orientationBeforeCapture ?: return
    orientationBeforeCapture = null
    requestedOrientation = previous
  }

  private fun releaseCamera() {
    camera?.cameraInfo?.zoomState?.removeObservers(this)
    camera = null
    cameraProvider?.unbindAll()
    cameraProvider = null
    videoCapture = null
    canFlip = false
  }

  private fun reconcileInterruptedOutput(event: VideoRecordEvent.Finalize): OutputResult {
    val uri = event.outputResults.outputUri
    Log.w(TAG, "Video finalization interrupted (CameraX error ${event.error})")
    if (uri == Uri.EMPTY) return OutputResult.Empty
    return try {
      val bytes = contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
      if (bytes == 0L) {
        contentResolver.delete(uri, null, null)
        return OutputResult.Empty
      }
      val playable = isPlayableVideo(uri)
      if (!playable && event.recordingStats.recordedDurationNanos == 0L) {
        contentResolver.delete(uri, null, null)
        return OutputResult.Empty
      }
      // Never leave a kept file hidden as pending.
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
      }
      if (playable) OutputResult.Usable else OutputResult.Unverified
    } catch (error: FileNotFoundException) {
      Log.w(TAG, "The interrupted video file does not exist", error)
      OutputResult.Empty
    } catch (error: Exception) {
      Log.w(TAG, "Could not verify the interrupted video file", error)
      OutputResult.Unverified
    }
  }

  private fun isPlayableVideo(uri: Uri): Boolean {
    val metadata = MediaMetadataRetriever()
    return try {
      metadata.setDataSource(this, uri)
      val duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
      val hasVideo = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
      duration != null && duration > 0 && hasVideo
    } catch (error: Exception) {
      Log.w(TAG, "Could not read the video metadata", error)
      false
    } finally {
      metadata.release()
    }
  }

  private fun startText() {
    if (scrolling) return
    scrolling = true
    lastFrameNanos = 0L
    scrollRemainderPx = 0f
    playButton.setImageResource(R.drawable.ic_video_pause)
    playButton.contentDescription = "Pause text"
    promptScroll.postOnAnimation(scrollFrame)
  }

  private fun stopText() {
    scrolling = false
    lastFrameNanos = 0L
    scrollRemainderPx = 0f
    promptScroll.removeCallbacks(scrollFrame)
    playButton.setImageResource(R.drawable.ic_video_play)
    playButton.contentDescription = "Run text"
  }

  private fun hasPermission(permission: String) =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}