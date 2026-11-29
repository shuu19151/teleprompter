package com.shuu19151.teleprompter

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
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
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.core.Preview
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class VideoPromptActivity : AppCompatActivity() {
  companion object {
    const val EXTRA_TITLE = "title"
    const val EXTRA_BODY = "body"
    const val EXTRA_SPEED = "speed"
    const val EXTRA_TEXT_SIZE = "textSize"
    private const val TAG = "VideoPromptActivity"
    private const val VIDEO_PATH = "Movies/Teleprompter"
  }

  private enum class CaptureState { Ready, Starting, Recording, Saving, Error }
  private lateinit var previewView: PreviewView
  private lateinit var promptScroll: ScrollView
  private lateinit var recordButton: Button
  private lateinit var runButton: Button
  private lateinit var flipButton: Button
  private lateinit var statusText: TextView
  private lateinit var timerText: TextView
  private lateinit var recordDot: TextView
  private lateinit var microphoneText: TextView
  private lateinit var cameraActions: LinearLayout
  private lateinit var settingsButton: Button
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
  private val scrollSpeedDpPerSecond by lazy { intent.getIntExtra(EXTRA_SPEED, 20).coerceIn(1, 50) * 2.5f }

  private val scrollFrame = object : Runnable {
    override fun run() {
      if (!scrolling) return
      val now = System.nanoTime()
      if (lastFrameNanos != 0L) {
        val seconds = ((now - lastFrameNanos) / 1_000_000_000f).coerceAtMost(0.05f)
        scrollRemainderPx += scrollSpeedDpPerSecond * resources.displayMetrics.density * seconds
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
      timerText.text = String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60)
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
    setContentView(buildContent())
    onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
      override fun handleOnBackPressed() = requestExit()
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

  private fun buildContent(): View {
    val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
    previewView = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
    root.addView(previewView, FrameLayout.LayoutParams(-1, -1))
    val overlay = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    ViewCompat.setOnApplyWindowInsetsListener(overlay) { view, insets ->
      val safeArea = insets.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
      )
      view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom)
      insets
    }
    root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

    promptScroll = ScrollView(this).apply {
      setBackgroundColor(0x66000000)
      isVerticalScrollBarEnabled = false
      addView(TextView(this@VideoPromptActivity).apply {
        text = intent.getStringExtra(EXTRA_BODY).orEmpty()
        setTextColor(Color.WHITE)
        textSize = intent.getIntExtra(EXTRA_TEXT_SIZE, 24).coerceIn(18, 52).toFloat()
        setLineSpacing(10f, 1.15f)
        setPadding(32, 80, 32, 240)
      }, FrameLayout.LayoutParams(-1, -2))
    }
    val top = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(12), dp(8), dp(12), dp(8))
      setBackgroundColor(0x55000000)
      addView(button("Back", ::requestExit))
      addView(TextView(this@VideoPromptActivity).apply {
        text = intent.getStringExtra(EXTRA_TITLE) ?: "Teleprompter"
        setTextColor(Color.WHITE)
        textSize = 16f
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(16), 0, dp(16), 0)
      }, LinearLayout.LayoutParams(0, -2, 1f))
      flipButton = button("Flip") {
        if (canFlip && !captureInProgress() && !bindingCamera) {
          frontCamera = !frontCamera
          bindCamera()
        }
      }
      addView(flipButton)
    }
    overlay.addView(top, LinearLayout.LayoutParams(-1, -2))

    val promptArea = FrameLayout(this).apply {
      addView(promptScroll, FrameLayout.LayoutParams(-1, 0, Gravity.CENTER))
      addOnLayoutChangeListener { _, _, topEdge, _, bottomEdge, _, _, _, _ ->
        val height = (bottomEdge - topEdge).coerceIn(0, dp(260))
        if (promptScroll.layoutParams.height != height) {
          promptScroll.layoutParams = promptScroll.layoutParams.apply { this.height = height }
        }
      }
    }
    overlay.addView(promptArea, LinearLayout.LayoutParams(-1, 0, 1f))

    val footer = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(12), dp(8), dp(12), dp(10))
      setBackgroundColor(0xAA000000.toInt())
    }
    val statusRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    recordDot = statusLabel().apply {
      text = "●"
      setTextColor(0xFFFF6565.toInt())
      importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
      setPadding(0, 0, dp(6), 0)
    }
    statusText = statusLabel().apply {
      ViewCompat.setAccessibilityLiveRegion(this, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE)
    }
    timerText = statusLabel()
    statusRow.addView(recordDot)
    statusRow.addView(statusText, LinearLayout.LayoutParams(0, -2, 1f))
    statusRow.addView(timerText)
    footer.addView(statusRow)
    microphoneText = statusLabel().apply { text = "No microphone" }
    footer.addView(microphoneText)

    cameraActions = LinearLayout(this).apply {
      addView(button("Retry") {
        if (hasPermission(Manifest.permission.CAMERA)) bindCamera()
        else requestPermissions(includeMicrophone = false)
      })
      settingsButton = button("App settings", ::openAppSettings)
      addView(settingsButton)
    }
    footer.addView(cameraActions)

    val controls = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER
      setPadding(0, dp(4), 0, 0)
    }
    runButton = button("Run") { if (scrolling) stopText() else startText() }
    recordButton = button("Record") { toggleRecording() }.apply { isEnabled = false }
    controls.addView(runButton, LinearLayout.LayoutParams(0, dp(52), 1f))
    controls.addView(recordButton, LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginStart = dp(12) })
    footer.addView(controls)
    overlay.addView(footer, LinearLayout.LayoutParams(-1, -2))
    return root
  }

  private fun statusLabel() = TextView(this).apply {
    setTextColor(Color.WHITE)
    textSize = 13f
  }

  private fun button(label: String, action: () -> Unit) = Button(this).apply {
    text = label
    isAllCaps = false
    setOnClickListener { action() }
  }

  private fun bindCamera() {
    if (!hasPermission(Manifest.permission.CAMERA) || bindingCamera || captureInProgress()) return
    bindingCamera = true
    recordButton.isEnabled = false
    flipButton.isEnabled = false
    val selector = if (frontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
    val future = ProcessCameraProvider.getInstance(this)
    future.addListener({
      try {
        val provider = future.get()
        check(provider.hasCamera(selector)) { "Selected camera is not available." }
        val preferredQualities = listOf(Quality.FHD, Quality.HD)
        val cameraInfo = provider.getCameraInfo(selector)
        val supportedQualities = Recorder.getVideoCapabilities(cameraInfo).getSupportedQualities(DynamicRange.SDR)
        check(preferredQualities.any { it in supportedQualities }) { "This camera does not support 1080p or 720p video." }
        val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
        val recorder = Recorder.Builder()
          .setQualitySelector(QualitySelector.fromOrderedList(preferredQualities))
          .build()
        val capture = VideoCapture.withOutput(recorder)
        provider.unbindAll()
        provider.bindToLifecycle(this, selector, preview, capture)
        cameraProvider = provider
        videoCapture = capture
        canFlip = provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) &&
          provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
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
    if (state == CaptureState.Recording) {
      requestRecordingStop()
      return
    }
    if (state != CaptureState.Ready && state != CaptureState.Error) return
    val capture = videoCapture ?: return
    state = CaptureState.Starting
    statusMessage = null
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
            state = CaptureState.Recording
            recordingStartedAt = SystemClock.elapsedRealtime()
            timerText.removeCallbacks(recordingClock)
            timerText.post(recordingClock)
            startText()
            renderCameraState()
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
    recording?.close()
    recording = null
    timerText.removeCallbacks(recordingClock)
    stopText()
    unlockCaptureOrientation()

    val retained = if (event.hasError()) reconcileInterruptedOutput(event) else true
    val message = when {
      !event.hasError() -> "Video saved to $VIDEO_PATH"
      retained -> "Recording interrupted. Saved usable video in $VIDEO_PATH."
      else -> "Video could not be saved (${event.error})"
    }
    statusMessage = message
    state = if (retained) CaptureState.Ready else CaptureState.Error
    renderCameraState()
    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    if (exitAfterSave) finish()
  }

  private fun renderCameraState() {
    val hasCameraPermission = hasPermission(Manifest.permission.CAMERA)
    val hasMicrophonePermission = hasPermission(Manifest.permission.RECORD_AUDIO)
    microphoneText.visibility = if (hasMicrophonePermission) View.GONE else View.VISIBLE
    cameraActions.visibility = if (!hasCameraPermission || state == CaptureState.Error) View.VISIBLE else View.GONE
    settingsButton.visibility = if (!hasCameraPermission) View.VISIBLE else View.GONE
    recordDot.visibility = if (state == CaptureState.Recording) View.VISIBLE else View.INVISIBLE

    statusText.text = statusMessage ?: when (state) {
      CaptureState.Ready -> if (hasMicrophonePermission) "Ready" else "Ready · No microphone"
      CaptureState.Starting -> "Starting…"
      CaptureState.Recording -> "Recording"
      CaptureState.Saving -> "Saving…"
      CaptureState.Error -> "Camera unavailable"
    }
    recordButton.text = when (state) {
      CaptureState.Starting -> "Starting…"
      CaptureState.Recording -> "Stop"
      CaptureState.Saving -> "Saving…"
      else -> "Record"
    }
    recordButton.isEnabled = videoCapture != null &&
      (state == CaptureState.Ready || state == CaptureState.Recording || state == CaptureState.Error)
    flipButton.isEnabled = canFlip && state == CaptureState.Ready && !bindingCamera
    if (state != CaptureState.Recording) timerText.text = "00:00"
  }

  private fun refreshPermissions() {
    if (!hasPermission(Manifest.permission.CAMERA)) {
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

  private fun captureInProgress() =
    state == CaptureState.Starting || state == CaptureState.Recording || state == CaptureState.Saving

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
    cameraProvider?.unbindAll()
    cameraProvider = null
    videoCapture = null
    canFlip = false
  }

  private fun reconcileInterruptedOutput(event: VideoRecordEvent.Finalize): Boolean {
    val uri = event.outputResults.outputUri
    Log.w(TAG, "Video finalization interrupted (CameraX error ${event.error})")
    if (uri == Uri.EMPTY) return false
    return try {
      val bytes = contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
      if (bytes == 0L) {
        contentResolver.delete(uri, null, null)
        return false
      }
      val metadata = MediaMetadataRetriever()
      val playable = try {
        metadata.setDataSource(this, uri)
        val duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        val hasVideo = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
        duration != null && duration > 0 && hasVideo
      } finally {
        metadata.release()
      }
      if (playable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
      }
      if (!playable && (bytes ?: -1L) >= 0 && event.recordingStats.recordedDurationNanos == 0L) {
        contentResolver.delete(uri, null, null)
        false
      } else playable || bytes != 0L
    } catch (error: Exception) {
      Log.w(TAG, "Could not verify the interrupted video file", error)
      true
    }
  }

  private fun startText() {
    if (scrolling) return
    scrolling = true
    lastFrameNanos = 0L
    scrollRemainderPx = 0f
    runButton.text = "Pause text"
    promptScroll.postOnAnimation(scrollFrame)
  }

  private fun stopText() {
    scrolling = false
    lastFrameNanos = 0L
    scrollRemainderPx = 0f
    promptScroll.removeCallbacks(scrollFrame)
    runButton.text = "Run text"
  }

  private fun hasPermission(permission: String) =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
