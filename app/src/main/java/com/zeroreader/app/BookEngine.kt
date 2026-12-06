package com.zeroreader.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.github.junrar.Archive
import org.jsoup.Jsoup
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipFile

class BookEngine {

    enum class Format { PDF, CBZ, CBR, EPUB, NONE }

    var currentFormat = Format.NONE
    var totalPages = 0
        private set

    private var pdfRenderer: PdfRenderer? = null
    private var fileDescriptor: ParcelFileDescriptor? = null
    private var zipFile: ZipFile? = null
    private var entriesList: List<String> = emptyList()
    private var rarFile: File? = null
    private var lastBitmap: Bitmap? = null

    fun openFile(file: File): Boolean {
        close()
        val ext = file.extension.lowercase()
        return try {
            when (ext) {
                "pdf" -> {
                    currentFormat = Format.PDF
                    fileDescriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    pdfRenderer = PdfRenderer(fileDescriptor!!)
                    totalPages = pdfRenderer!!.pageCount
                    true
                }
                "cbz" -> {
                    currentFormat = Format.CBZ
                    zipFile = ZipFile(file)
                    entriesList = zipFile!!.entries().asSequence()
                        .filter { !it.isDirectory && isImage(it.name) }
                        .map { it.name }
                        .sorted()
                        .toList()
                    totalPages = entriesList.size
                    totalPages > 0
                }
                "cbr" -> {
                    currentFormat = Format.CBR
                    rarFile = file
                    val archive = Archive(file)
                    entriesList = archive.fileHeaders
                        .filter { !it.isDirectory && isImage(it.fileName) }
                        .map { it.fileName }
                        .sorted()
                    archive.close()
                    totalPages = entriesList.size
                    totalPages > 0
                }
                "epub" -> {
                    currentFormat = Format.EPUB
                    zipFile = ZipFile(file)
                    entriesList = zipFile!!.entries().asSequence()
                        .filter { !it.isDirectory && (it.name.endsWith(".html", true) || it.name.endsWith(".xhtml", true)) }
                        .map { it.name }
                        .sorted()
                        .toList()
                    totalPages = entriesList.size
                    totalPages > 0
                }
                else -> false
            }
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun renderImagePage(index: Int, viewWidth: Int, viewHeight: Int): Bitmap? {
        if (index !in 0 until totalPages) return null
        lastBitmap?.recycle()
        lastBitmap = null

        val safeW = if (viewWidth > 0) viewWidth else 1024
        val safeH = if (viewHeight > 0) viewHeight else 600

        val bmp = when (currentFormat) {
            Format.PDF -> renderPdfPage(index, safeW, safeH)
            Format.CBZ -> renderCbzPage(index, safeW, safeH)
            Format.CBR -> renderCbrPage(index, safeW, safeH)
            else -> null
        }
        lastBitmap = bmp
        return bmp
    }

    private fun renderPdfPage(index: Int, targetW: Int, targetH: Int): Bitmap? {
        val page = pdfRenderer?.openPage(index) ?: return null
        // Factor 1.35x permite hacer zoom sin pixelar manteniendo bajo consumo de RAM
        val maxW = (targetW * 1.35f).toInt()
        val maxH = (targetH * 1.35f).toInt()
        val scale = minOf(maxW.toFloat() / page.width, maxH.toFloat() / page.height)
        val w = (page.width * scale).toInt().coerceAtLeast(1)
        val h = (page.height * scale).toInt().coerceAtLeast(1)

        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        page.close()
        return bitmap
    }

    private fun renderCbzPage(index: Int, targetW: Int, targetH: Int): Bitmap? {
        val entry = zipFile?.getEntry(entriesList[index]) ?: return null
        val bytes = zipFile!!.getInputStream(entry).use { it.readBytes() }
        return decodeSampledBitmap(bytes, targetW, targetH)
    }

    private fun renderCbrPage(index: Int, targetW: Int, targetH: Int): Bitmap? {
        val file = rarFile ?: return null
        val targetName = entriesList[index]
        val archive = Archive(file)
        var result: Bitmap? = null
        for (header in archive.fileHeaders) {
            if (header.fileName == targetName) {
                val out = ByteArrayOutputStream()
                archive.extractFile(header, out)
                result = decodeSampledBitmap(out.toByteArray(), targetW, targetH)
                break
            }
        }
        archive.close()
        return result
    }

    fun renderEpubChapter(index: Int, nightMode: Boolean): String {
        if (currentFormat != Format.EPUB || index !in 0 until totalPages) return ""
        val entry = zipFile?.getEntry(entriesList[index]) ?: return ""
        val rawHtml = zipFile!!.getInputStream(entry).bufferedReader().use { it.readText() }
        val cleanBody = Jsoup.parse(rawHtml).body().html()

        val bg = if (nightMode) "#181818" else "#F4ECD8"
        val fg = if (nightMode) "#D0D0D0" else "#222222"

        return """
            <!DOCTYPE html>
            <html>
            <head>
            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=4.0, user-scalable=yes">
            <style>
                body {
                    background-color: $bg;
                    color: $fg;
                    font-family: Georgia, serif;
                    font-size: 19px;
                    line-height: 1.65;
                    padding: 48px 20px 24px 20px;
                    margin: 0;
                    text-align: justify;
                }
                img { max-width: 100%; height: auto; }
            </style>
            </head>
            <body>$cleanBody</body>
            </html>
        """.trimIndent()
    }

    private fun decodeSampledBitmap(data: ByteArray, targetW: Int, targetH: Int): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, options)

        var inSampleSize = 1
        // Conservamos hasta 1.5x la resolución de pantalla para soportar zoom nítido sin OOM
        val reqW = (targetW * 1.5f).toInt()
        val reqH = (targetH * 1.5f).toInt()
        if (options.outHeight > reqH || options.outWidth > reqW) {
            val halfHeight = options.outHeight / 2
            val halfWidth = options.outWidth / 2
            while ((halfHeight / inSampleSize) >= reqH && (halfWidth / inSampleSize) >= reqW) {
                inSampleSize *= 2
            }
        }

        val decodeOptions = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            this.inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(data, 0, data.size, decodeOptions)
    }

    private fun isImage(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp")
    }

    fun close() {
        lastBitmap?.recycle()
        lastBitmap = null
        pdfRenderer?.close()
        pdfRenderer = null
        fileDescriptor?.close()
        fileDescriptor = null
        zipFile?.close()
        zipFile = null
        rarFile = null
        entriesList = emptyList()
        totalPages = 0
        currentFormat = Format.NONE
    }
}
