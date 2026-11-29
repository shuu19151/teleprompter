package com.shuu19151.teleprompter

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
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
  }

  private lateinit var previewView: PreviewView
  private lateinit var promptScroll: ScrollView
  private lateinit var recordButton: Button
  private lateinit var runButton: Button
  private lateinit var flipButton: Button
  private var videoCapture: VideoCapture<Recorder>? = null
  private var recording: Recording? = null
  private var finalizingRecording = false
  private var frontCamera = true
  private var scrolling = false
  private var lastFrameNanos = 0L
  private val scrollSpeedPxPerSecond by lazy { 24f + intent.getIntExtra(EXTRA_SPEED, 20) * 3f }

  private val scrollFrame = object : Runnable {
    override fun run() {
      if (!scrolling) return
      val now = System.nanoTime()
      if (lastFrameNanos != 0L) {
        val delta = (now - lastFrameNanos) / 1_000_000_000f
        promptScroll.scrollBy(0, (scrollSpeedPxPerSecond * delta).coerceAtLeast(1f).toInt())
      }
      lastFrameNanos = now
      promptScroll.postOnAnimation(this)
    }
  }

  private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
    if (result[Manifest.permission.CAMERA] == true) bindCamera()
    else {
      Toast.makeText(this, "Camera permission is required", Toast.LENGTH_LONG).show()
      finish()
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    WindowCompat.setDecorFitsSystemWindows(window, false)
    window.statusBarColor = Color.BLACK
    window.navigationBarColor = Color.BLACK
    setContentView(buildContent())
    if (hasPermission(Manifest.permission.CAMERA) && hasPermission(Manifest.permission.RECORD_AUDIO)) bindCamera()
    else permissions.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
  }

  override fun onStop() {
    if (recording != null && !finalizingRecording) {
      finalizingRecording = true
      recordButton.isEnabled = false
      recording?.stop()
    }
    stopText()
    super.onStop()
  }

  private fun buildContent(): View {
    val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
    previewView = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
    root.addView(previewView, FrameLayout.LayoutParams(-1, -1))
    val overlay = FrameLayout(this)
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
    overlay.addView(promptScroll, FrameLayout.LayoutParams(-1, dp(260), Gravity.CENTER))

    val top = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(12), dp(8), dp(12), dp(8))
      setBackgroundColor(0x55000000)
      addView(button("Back") { finish() })
      addView(TextView(this@VideoPromptActivity).apply {
        text = intent.getStringExtra(EXTRA_TITLE) ?: "Teleprompter"
        setTextColor(Color.WHITE)
        textSize = 16f
        setPadding(dp(16), 0, dp(16), 0)
      }, LinearLayout.LayoutParams(0, -2, 1f))
      flipButton = button("Flip") {
        if (recording == null && !finalizingRecording) {
          frontCamera = !frontCamera
          bindCamera()
        }
      }
      addView(flipButton)
    }
    overlay.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

    val controls = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER
      setPadding(dp(12), dp(10), dp(12), dp(10))
      setBackgroundColor(0x88000000.toInt())
    }
    runButton = button("Run") { if (scrolling) stopText() else startText() }
    recordButton = button("Record") { toggleRecording() }.apply { isEnabled = false }
    controls.addView(runButton, LinearLayout.LayoutParams(0, dp(52), 1f))
    controls.addView(recordButton, LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginStart = dp(12) })
    overlay.addView(controls, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
    return root
  }

  private fun button(label: String, action: () -> Unit) = Button(this).apply {
    text = label
    isAllCaps = false
    setOnClickListener { action() }
  }

  private fun bindCamera() {
    recordButton.isEnabled = false
    flipButton.isEnabled = false
    val selector = if (frontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
    val future = ProcessCameraProvider.getInstance(this)
    future.addListener({
      try {
        val provider = future.get()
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
        videoCapture = capture
        recordButton.isEnabled = true
      } catch (error: Exception) {
        Toast.makeText(this, "Could not open camera: ${error.message}", Toast.LENGTH_LONG).show()
      } finally {
        flipButton.isEnabled = true
      }
    }, ContextCompat.getMainExecutor(this))
  }

  private fun toggleRecording() {
    if (finalizingRecording) return
    val active = recording
    if (active != null) {
      finalizingRecording = true
      recordButton.isEnabled = false
      active.stop()
      return
    }
    val capture = videoCapture ?: return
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
          recordButton.text = "Stop"
          flipButton.isEnabled = false
          startText()
        }
        is VideoRecordEvent.Finalize -> {
          recording?.close()
          recording = null
          finalizingRecording = false
          recordButton.text = "Record"
          recordButton.isEnabled = true
          flipButton.isEnabled = true
          stopText()
          if (event.hasError()) {
            val outputUri = event.outputResults.outputUri
            if (outputUri != android.net.Uri.EMPTY) contentResolver.delete(outputUri, null, null)
          }
          val message = if (event.hasError()) {
            "Video could not be saved (${event.error})"
          } else {
            "Video saved to Movies/Teleprompter"
          }
          Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
      }
    }
    recording = startedRecording
  }

  private fun startText() {
    if (scrolling) return
    scrolling = true
    lastFrameNanos = 0L
    runButton.text = "Pause text"
    promptScroll.postOnAnimation(scrollFrame)
  }

  private fun stopText() {
    scrolling = false
    promptScroll.removeCallbacks(scrollFrame)
    runButton.text = "Run text"
  }

  private fun hasPermission(permission: String) =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
