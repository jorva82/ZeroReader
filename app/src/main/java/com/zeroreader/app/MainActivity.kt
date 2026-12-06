package com.zeroreader.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PointF
import android.net.Uri
import android.os.Bundle
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import kotlin.math.hypot

class MainActivity : AppCompatActivity() {

    private val engine = BookEngine()
    private var currentPage = 0
    private var nightMode = false
    private var currentBookKey = ""

    private lateinit var rootLayout: FrameLayout
    private lateinit var pageImageView: ImageView
    private lateinit var epubWebView: WebView
    private lateinit var topBar: LinearLayout
    private lateinit var txtPageInfo: TextView

    private val imageMatrix = Matrix()
    private val matrixValues = FloatArray(9)
    private var baseScale = 1f
    private var currentZoom = 1f
    private val lastTouch = PointF()
    private val startTouch = PointF()
    private var isDragging = false

    private lateinit var scaleDetector: ScaleGestureDetector
    private lateinit var gestureDetector: GestureDetector

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        rootLayout = findViewById(R.id.rootLayout)
        pageImageView = findViewById(R.id.pageImageView)
        epubWebView = findViewById(R.id.epubWebView)
        topBar = findViewById(R.id.topBar)
        txtPageInfo = findViewById(R.id.txtPageInfo)

        epubWebView.settings.apply {
            javaScriptEnabled = false
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
        }

        setupTouchGestures()

        findViewById<Button>(R.id.btnOpen).setOnClickListener { openFilePicker() }
        findViewById<Button>(R.id.btnRotate).setOnClickListener { toggleOrientation() }
        findViewById<Button>(R.id.btnTheme).setOnClickListener { toggleTheme() }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 100)
        }
    }

    private fun setupTouchGestures() {
        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                val targetZoom = (currentZoom * factor).coerceIn(1f, 4f)
                val appliedFactor = targetZoom / currentZoom
                currentZoom = targetZoom

                imageMatrix.postScale(appliedFactor, appliedFactor, detector.focusX, detector.focusY)
                constrainMatrix()
                pageImageView.imageMatrix = imageMatrix
                return true
            }
        })

        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                pageImageView.drawable?.let { drawable ->
                    fitBitmapToView(drawable.intrinsicWidth, drawable.intrinsicHeight)
                }
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                handlePageTap(e.x)
                return true
            }
        })

        pageImageView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            gestureDetector.onTouchEvent(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouch.set(event.x, event.y)
                    startTouch.set(event.x, event.y)
                    isDragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!scaleDetector.isInProgress && currentZoom > 1.02f && event.pointerCount == 1) {
                        val dx = event.x - lastTouch.x
                        val dy = event.y - lastTouch.y
                        if (hypot(event.x - startTouch.x, event.y - startTouch.y) > 10f) {
                            isDragging = true
                        }
                        if (isDragging) {
                            imageMatrix.postTranslate(dx, dy)
                            constrainMatrix()
                            pageImageView.imageMatrix = imageMatrix
                        }
                        lastTouch.set(event.x, event.y)
                    }
                }
            }
            true
        }

        val epubTapDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                handlePageTap(e.x)
                return true
            }
        })
        epubWebView.setOnTouchListener { _, event ->
            epubTapDetector.onTouchEvent(event)
            false
        }
    }

    private fun handlePageTap(tapX: Float) {
        if (currentZoom > 1.05f && engine.currentFormat != BookEngine.Format.EPUB) return

        val width = resources.displayMetrics.widthPixels
        when {
            tapX < width * 0.28f -> {
                if (currentPage > 0) {
                    currentPage--
                    renderCurrentPage()
                }
            }
            tapX > width * 0.72f -> {
                if (currentPage < engine.totalPages - 1) {
                    currentPage++
                    renderCurrentPage()
                }
            }
            else -> {
                topBar.visibility = if (topBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
    }

    private fun toggleOrientation() {
        val currentOrientation = resources.configuration.orientation
        requestedOrientation = if (currentOrientation == Configuration.ORIENTATION_PORTRAIT) {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        rootLayout.post {
            if (engine.totalPages > 0) {
                renderCurrentPage()
            }
        }
    }

    private fun openFilePicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, 200)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 200 && resultCode == Activity.RESULT_OK) {
            data?.data?.let { uri -> loadBookFromUri(uri) }
        }
    }

    private fun loadBookFromUri(uri: Uri) {
        txtPageInfo.text = "Cargando..."
        val fileName = getFileName(uri) ?: uri.toString()

        Thread {
            try {
                // Limpiar archivos temporales anteriores para proteger el almacenamiento eMMC
                cacheDir.listFiles()?.forEach { it.delete() }
                val cacheFile = File(cacheDir, "active_book.bin")

                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(cacheFile).use { output -> input.copyTo(output) }
                }

                val opened = engine.openFile(cacheFile, fileName)
                runOnUiThread {
                    if (opened) {
                        currentBookKey = fileName
                        val prefs = getSharedPreferences("ZeroReaderPrefs", MODE_PRIVATE)
                        currentPage = prefs.getInt(currentBookKey, 0).coerceIn(0, engine.totalPages - 1)
                        renderCurrentPage()
                    } else {
                        txtPageInfo.text = "0 / 0"
                        Toast.makeText(this, "No se pudo abrir (¿RAR5 o archivo dañado?)", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                runOnUiThread {
                    txtPageInfo.text = "0 / 0"
                    Toast.makeText(this, "Error leyendo archivo: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun renderCurrentPage() {
        if (engine.totalPages == 0) return

        try {
            txtPageInfo.text = "${currentPage + 1} / ${engine.totalPages}"
            getSharedPreferences("ZeroReaderPrefs", MODE_PRIVATE)
                .edit().putInt(currentBookKey, currentPage).apply()

            if (engine.currentFormat == BookEngine.Format.EPUB) {
                pageImageView.visibility = View.GONE
                epubWebView.visibility = View.VISIBLE
                val html = engine.renderEpubChapter(currentPage, nightMode)
                epubWebView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
            } else {
                epubWebView.visibility = View.GONE
                pageImageView.visibility = View.VISIBLE
                val viewW = rootLayout.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
                val viewH = rootLayout.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels

                val bmp: Bitmap? = engine.renderImagePage(currentPage, viewW, viewH)
                pageImageView.setImageBitmap(bmp)
                if (bmp != null) {
                    fitBitmapToView(bmp.width, bmp.height)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "Error al mostrar página: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun fitBitmapToView(bmpW: Int, bmpH: Int) {
        val viewW = (rootLayout.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels).toFloat()
        val viewH = (rootLayout.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels).toFloat()

        baseScale = minOf(viewW / bmpW.toFloat(), viewH / bmpH.toFloat())
        currentZoom = 1f

        val dx = (viewW - bmpW * baseScale) / 2f
        val dy = (viewH - bmpH * baseScale) / 2f

        imageMatrix.reset()
        imageMatrix.postScale(baseScale, baseScale)
        imageMatrix.postTranslate(dx, dy)
        pageImageView.imageMatrix = imageMatrix
    }

    private fun constrainMatrix() {
        val drawable = pageImageView.drawable ?: return
        val viewW = rootLayout.width.toFloat()
        val viewH = rootLayout.height.toFloat()

        imageMatrix.getValues(matrixValues)
        val scaleX = matrixValues[Matrix.MSCALE_X]
        val transX = matrixValues[Matrix.MTRANS_X]
        val transY = matrixValues[Matrix.MTRANS_Y]

        val contentW = drawable.intrinsicWidth * scaleX
        val contentH = drawable.intrinsicHeight * scaleX

        val deltaX = when {
            contentW <= viewW -> (viewW - contentW) / 2f - transX
            transX > 0f -> -transX
            transX + contentW < viewW -> viewW - (transX + contentW)
            else -> 0f
        }

        val deltaY = when {
            contentH <= viewH -> (viewH - contentH) / 2f - transY
            transY > 0f -> -transY
            transY + contentH < viewH -> viewH - (transY + contentH)
            else -> 0f
        }

        imageMatrix.postTranslate(deltaX, deltaY)
    }

    private fun toggleTheme() {
        nightMode = !nightMode
        rootLayout.setBackgroundColor(if (nightMode) Color.parseColor("#181818") else Color.parseColor("#F4ECD8"))
        if (engine.currentFormat == BookEngine.Format.EPUB) {
            renderCurrentPage()
        }
    }

    private fun getFileName(uri: Uri): String? {
        try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIndex >= 0) return cursor.getString(nameIndex)
            }
        } catch (_: Exception) {}
        return uri.lastPathSegment
    }

    override fun onDestroy() {
        engine.close()
        super.onDestroy()
    }
}
