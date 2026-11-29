package com.jastasma.filmcam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.*
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var sims: List<FilmSim>
    private var simIndex = 0
    private val sim get() = sims[simIndex]

    private lateinit var glView: AspectGLSurfaceView
    private lateinit var renderer: PreviewRenderer
    private lateinit var simName: TextView
    private lateinit var simCamera: TextView
    private lateinit var simBadge: TextView
    private lateinit var simStrip: LinearLayout
    private lateinit var simScroll: HorizontalScrollView
    private lateinit var btnFlash: TextView
    private lateinit var btnGrain: TextView
    private lateinit var btnDate: TextView
    private lateinit var btnFlip: TextView
    private lateinit var shutter: ImageButton
    private lateinit var thumb: ImageView
    private lateinit var status: TextView
    private lateinit var flashOverlay: View

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private lateinit var cameraExecutor: ExecutorService
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var flashMode = ImageCapture.FLASH_MODE_OFF
    private var grainOn = true
    private var dateOn = false
    private var lastUri: Uri? = null
    private var developing = 0
    private val developMutex = Mutex()

    private val prefs by lazy { getSharedPreferences("filmcam", MODE_PRIVATE) }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            if (res[Manifest.permission.CAMERA] == true) startCamera()
            else toast("Camera permission is needed to take photos")
        }

    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val rot = when (o) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                imageCapture?.targetRotation = rot
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        cameraExecutor = Executors.newSingleThreadExecutor()

        sims = FilmSim.loadAll(this)
        simIndex = prefs.getInt("sim", 0).coerceIn(0, sims.size - 1)
        grainOn = prefs.getBoolean("grain", true)

        glView = findViewById(R.id.viewfinder)
        simName = findViewById(R.id.simName)
        simCamera = findViewById(R.id.simCamera)
        simBadge = findViewById(R.id.simBadge)
        simStrip = findViewById(R.id.simStrip)
        simScroll = findViewById(R.id.simScroll)
        btnFlash = findViewById(R.id.btnFlash)
        btnGrain = findViewById(R.id.btnGrain)
        btnDate = findViewById(R.id.btnDate)
        btnFlip = findViewById(R.id.btnFlip)
        shutter = findViewById(R.id.shutter)
        thumb = findViewById(R.id.thumb)
        status = findViewById(R.id.status)
        flashOverlay = findViewById(R.id.flashOverlay)

        glView.setEGLContextClientVersion(2)
        glView.preserveEGLContextOnPause = true
        renderer = PreviewRenderer(glView) { onSurfaceTextureReady() }
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY

        buildSimStrip()
        selectSim(simIndex, fromUser = false)
        setupControls()
        setupGestures()

        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) needed += Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (needed.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) {
            startCamera()
        } else permissionLauncher.launch(needed.toTypedArray())
    }

    // ------------------------------------------------------------------ UI

    private fun buildSimStrip() {
        val dp = resources.displayMetrics.density
        sims.forEachIndexed { i, s ->
            val chip = TextView(this).apply {
                text = s.name
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 13f
                setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
                setBackgroundResource(R.drawable.chip)
                setOnClickListener { selectSim(i, fromUser = true) }
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginStart = (4 * dp).toInt(); lp.marginEnd = (4 * dp).toInt()
            simStrip.addView(chip, lp)
        }
    }

    private fun selectSim(i: Int, fromUser: Boolean) {
        simIndex = (i + sims.size) % sims.size
        prefs.edit().putInt("sim", simIndex).apply()
        dateOn = sim.dateStamp
        for (k in 0 until simStrip.childCount) simStrip.getChildAt(k).isSelected = k == simIndex
        simName.text = sim.name
        simCamera.text = "inspired by ${sim.camera}"
        simBadge.text = sim.tag
        refreshToggles()
        // building a LUT takes ~20 ms; do it off the UI thread
        lifecycleScope.launch {
            withContext(Dispatchers.Default) { sim.lut() }
            renderer.setSim(sim, grainOn)
        }
        simStrip.getChildAt(simIndex)?.let { chip ->
            simScroll.post { simScroll.smoothScrollTo(chip.left - (simScroll.width - chip.width) / 2, 0) }
        }
        if (fromUser) glView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun refreshToggles() {
        btnGrain.isSelected = grainOn && sim.grain > 0f
        btnGrain.alpha = if (sim.grain > 0f) 1f else 0.4f
        btnDate.isSelected = dateOn
        btnFlash.text = when (flashMode) {
            ImageCapture.FLASH_MODE_ON -> "FLASH ON"
            ImageCapture.FLASH_MODE_AUTO -> "FLASH AUTO"
            else -> "FLASH OFF"
        }
        btnFlash.isSelected = flashMode != ImageCapture.FLASH_MODE_OFF
    }

    private fun setupControls() {
        shutter.setOnClickListener { takePhoto() }
        btnGrain.setOnClickListener {
            if (sim.grain <= 0f) { toast("${sim.name} has no grain"); return@setOnClickListener }
            grainOn = !grainOn
            prefs.edit().putBoolean("grain", grainOn).apply()
            renderer.setGrain(sim, grainOn)
            refreshToggles()
        }
        btnDate.setOnClickListener { dateOn = !dateOn; refreshToggles() }
        btnFlash.setOnClickListener {
            flashMode = when (flashMode) {
                ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_AUTO
                ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
                else -> ImageCapture.FLASH_MODE_OFF
            }
            imageCapture?.flashMode = flashMode
            refreshToggles()
        }
        btnFlip.setOnClickListener {
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
                CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
            bindCamera()
        }
        thumb.setOnClickListener {
            val uri = lastUri ?: return@setOnClickListener
            try {
                startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "image/jpeg")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
            } catch (e: Exception) { toast("No gallery app found") }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (abs(vx) > abs(vy) && abs(vx) > 600) {
                    selectSim(simIndex + if (vx < 0) 1 else -1, fromUser = true); return true
                }
                return false
            }
            override fun onSingleTapUp(e: MotionEvent): Boolean { focusAt(e.x, e.y); return true }
        })
        glView.setOnTouchListener { _, ev -> detector.onTouchEvent(ev) }
    }

    private fun focusAt(x: Float, y: Float) {
        val cam = camera ?: return
        val display = glView.display ?: return
        val factory = DisplayOrientedMeteringPointFactory(
            display, cam.cameraInfo, glView.width.toFloat(), glView.height.toFloat())
        val action = FocusMeteringAction.Builder(factory.createPoint(x, y)).build()
        cam.cameraControl.startFocusAndMetering(action)
    }

    // ------------------------------------------------------------------ camera

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun onSurfaceTextureReady() = bindCamera()

    private fun bindCamera() {
        val provider = cameraProvider ?: return
        val st = renderer.surfaceTexture ?: return
        val ratio = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY).build()

        val preview = Preview.Builder().setResolutionSelector(ratio).build()
        preview.setSurfaceProvider(ContextCompat.getMainExecutor(this)) { request ->
            st.setDefaultBufferSize(request.resolution.width, request.resolution.height)
            val surface = android.view.Surface(st)
            request.provideSurface(surface, ContextCompat.getMainExecutor(this)) { surface.release() }
        }

        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(ratio)
            .setFlashMode(flashMode)
            .setTargetRotation(Surface.ROTATION_0)
            .build()
        imageCapture = capture

        try {
            var selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
            if (!provider.hasCamera(selector)) {
                lensFacing = CameraSelector.LENS_FACING_BACK
                selector = CameraSelector.DEFAULT_BACK_CAMERA
            }
            provider.unbindAll()
            camera = provider.bindToLifecycle(this, selector, preview, capture)
        } catch (e: Exception) {
            Log.e(TAG, "bind failed", e)
            toast("Could not open camera: ${e.message}")
        }
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        shutter.isEnabled = false
        glView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        flashOverlay.alpha = 1f
        flashOverlay.animate().alpha(0f).setDuration(220).start()

        val snapSim = sim
        val opts = PhotoProcessor.Options(
            grain = grainOn,
            dateStamp = dateOn,
            mirror = lensFacing == CameraSelector.LENS_FACING_FRONT,
        )
        capture.takePicture(cameraExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val buf = image.planes[0].buffer
                val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                val rotation = image.imageInfo.rotationDegrees
                image.close()
                runOnUiThread { shutter.isEnabled = true; develop(bytes, rotation, snapSim, opts) }
            }

            override fun onError(e: ImageCaptureException) {
                Log.e(TAG, "capture failed", e)
                runOnUiThread { shutter.isEnabled = true; toast("Capture failed: ${e.message}") }
            }
        })
    }

    private fun develop(bytes: ByteArray, rotation: Int, s: FilmSim, opts: PhotoProcessor.Options) {
        developing++
        showStatus()
        lifecycleScope.launch {
            try {
                val res = developMutex.withLock {
                    withContext(Dispatchers.Default) {
                        PhotoProcessor.process(applicationContext, bytes, rotation, s, opts)
                    }
                }
                lastUri = res.uri
                thumb.setImageBitmap(res.thumbnail)
            } catch (e: Throwable) {
                Log.e(TAG, "develop failed", e)
                toast("Could not save photo: ${e.message}")
            } finally {
                developing--
                showStatus()
            }
        }
    }

    private fun showStatus() {
        if (developing > 0) {
            status.text = if (developing == 1) "Developing…" else "Developing $developing photos…"
            status.visibility = View.VISIBLE
        } else status.visibility = View.GONE
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onResume() {
        super.onResume()
        glView.onResume()
        orientationListener.enable()
        bindCamera()
    }

    override fun onPause() {
        orientationListener.disable()
        cameraProvider?.unbindAll()
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        glView.queueEvent { renderer.release() }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object { private const val TAG = "FilmCam" }
}
