package com.mdhelper.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.*
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var bubbleView: TextView
    private lateinit var overlayCanvasView: TranslationOverlayView
    private lateinit var translator: Translator
    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private val handler = Handler(Looper.getMainLooper())
    private var isAutoRunning = false
    private var isProcessing = false
    private var isUiCreated = false
    private var lastDetectedText = ""

    private val autoScanRunnable = object : Runnable {
        override fun run() {
            if (!isAutoRunning) return
            if (!isProcessing) {
                captureAndTranslateOverlay()
            }
            // Tự động quét lại mỗi 1.5 giây
            handler.postDelayed(this, 1500)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.VIETNAMESE)
            .build()
        translator = Translation.getClient(options)
        translator.downloadModelIfNeeded()
            .addOnSuccessListener {
                Toast.makeText(this, "Từ điển Offline đã sẵn sàng!", Toast.LENGTH_SHORT).show()
            }
            .addOnFailureListener { e ->
                Toast.makeText(this, "Chưa tải được từ điển: ${e.message}", Toast.LENGTH_LONG).show()
            }

        try {
            createOverlayCanvas()
            createBubble()
            isUiCreated = true
        } catch (e: Exception) {
            Toast.makeText(this, "Lỗi tạo giao diện: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()

        val resultCode = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra("DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("DATA")
        }

        if (resultCode == Activity.RESULT_OK && data != null && mediaProjection == null) {
            try {
                val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                mediaProjection = mpManager.getMediaProjection(resultCode, data)
                mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        stopAutoTranslate()
                        virtualDisplay?.release()
                        imageReader?.close()
                        mediaProjection = null
                    }
                }, handler)
                setupVirtualDisplay()
            } catch (e: Exception) {
                Toast.makeText(this, "Lỗi quyền chụp màn hình: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "md_overlay_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "MD Helper Auto Translate", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
            val notification = Notification.Builder(this, channelId)
                .setContentTitle("MD Helper VN (Auto-Translate)")
                .setContentText("Chạm nút Y để BẬT / TẮT dịch tự động liên tục")
                .setSmallIcon(android.R.drawable.ic_menu_search)
                .build()
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                } else {
                    startForeground(1, notification)
                }
            } catch (e: Exception) {
                startForeground(1, notification)
            }
        }
    }

    private fun setupVirtualDisplay() {
        val metrics = resources.displayMetrics
        imageReader = ImageReader.newInstance(metrics.widthPixels, metrics.heightPixels, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "MDCardAuto", metrics.widthPixels, metrics.heightPixels, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, null
        )
    }

    private fun toggleAutoTranslate() {
        if (isAutoRunning) {
            stopAutoTranslate()
            Toast.makeText(this, "Đã TẮT dịch tự động", Toast.LENGTH_SHORT).show()
        } else {
            if (imageReader == null) {
                Toast.makeText(this, "Chưa có quyền chụp màn hình. Hãy mở lại app.", Toast.LENGTH_LONG).show()
                return
            }
            isAutoRunning = true
            lastDetectedText = ""
            bubbleView.text = "ON"
            bubbleView.setBackgroundColor(Color.parseColor("#CC16A34A"))
            Toast.makeText(this, "Đã BẬT dịch tự động liên tục", Toast.LENGTH_SHORT).show()
            handler.post(autoScanRunnable)
        }
    }

    private fun stopAutoTranslate() {
        isAutoRunning = false
        isProcessing = false
        handler.removeCallbacks(autoScanRunnable)
        if (isUiCreated) {
            bubbleView.text = "Y"
            bubbleView.setBackgroundColor(Color.parseColor("#CC0284C7"))
            overlayCanvasView.clearBoxes()
        }
    }

    private fun captureAndTranslateOverlay() {
        val reader = imageReader ?: return
        isProcessing = true

        // Tạm ẩn lớp dịch trong 150ms để OCR đọc được chữ tiếng Anh gốc bên dưới
        overlayCanvasView.visibility = View.INVISIBLE

        handler.postDelayed({
            try {
                val image = reader.acquireLatestImage()
                if (image == null) {
                    overlayCanvasView.visibility = View.VISIBLE
                    isProcessing = false
                    return@postDelayed
                }

                val planes = image.planes
                val buffer = planes[0].buffer
                val pixelStride = planes[0].pixelStride
                val rowStride = planes[0].rowStride
                val rowPadding = rowStride - pixelStride * image.width

                val fullBitmap = Bitmap.createBitmap(
                    image.width + rowPadding / pixelStride,
                    image.height,
                    Bitmap.Config.ARGB_8888
                )
                fullBitmap.copyPixelsFromBuffer(buffer)
                image.close()

                val inputImage = InputImage.fromBitmap(fullBitmap, 0)
                textRecognizer.process(inputImage)
                    .addOnSuccessListener { visionText ->
                        val ignoreWords = listOf("SAVE", "STANDARD", "CP", "Generate", "Dismantle", "How to Obtain", "Related Cards")
                        val blocks = visionText.textBlocks.filter { block ->
                            val txt = block.text.trim()
                            txt.count { it.isLetter() } >= 4 &&
                                block.boundingBox != null &&
                                ignoreWords.none { txt.equals(it, ignoreCase = true) }
                        }

                        val signature = blocks.joinToString("|") { it.text.trim() }
                        if (signature.isEmpty()) {
                            overlayCanvasView.clearBoxes()
                            overlayCanvasView.visibility = View.VISIBLE
                            lastDetectedText = ""
                            isProcessing = false
                            return@addOnSuccessListener
                        }

                        // Nếu chữ trên màn hình không đổi -> giữ nguyên bản dịch cũ, không dịch lại
                        if (signature == lastDetectedText) {
                            overlayCanvasView.visibility = View.VISIBLE
                            isProcessing = false
                            return@addOnSuccessListener
                        }
                        lastDetectedText = signature

                        val viewW = overlayCanvasView.width.toFloat().takeIf { it > 0 } ?: fullBitmap.width.toFloat()
                        val viewH = overlayCanvasView.height.toFloat().takeIf { it > 0 } ?: fullBitmap.height.toFloat()
                        val scaleX = viewW / fullBitmap.width.toFloat()
                        val scaleY = viewH / fullBitmap.height.toFloat()

                        val results = mutableListOf<TranslatedBox>()
                        var remaining = blocks.size

                        for (block in blocks) {
                            val rect = block.boundingBox!!
                            val scaledRect = RectF(
                                rect.left * scaleX,
                                rect.top * scaleY,
                                rect.right * scaleX,
                                rect.bottom * scaleY
                            )
                            val original = block.text.replace("\n", " ").trim()
                            translator.translate(original)
                                .addOnSuccessListener { viText ->
                                    results.add(TranslatedBox(scaledRect, viText))
                                }
                                .addOnFailureListener {
                                    results.add(TranslatedBox(scaledRect, "[Chưa dịch] $original"))
                                }
                                .addOnCompleteListener {
                                    remaining--
                                    if (remaining == 0) {
                                        overlayCanvasView.updateBoxes(results)
                                        overlayCanvasView.visibility = View.VISIBLE
                                        isProcessing = false
                                    }
                                }
                        }
                    }
                    .addOnFailureListener {
                        overlayCanvasView.visibility = View.VISIBLE
                        isProcessing = false
                    }
            } catch (e: Exception) {
                overlayCanvasView.visibility = View.VISIBLE
                isProcessing = false
            }
        }, 150)
    }

    private fun createOverlayCanvas() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE

        // FLAG_NOT_TOUCHABLE cho phép bạn vẫn chạm chơi game xuyên qua lớp chữ dịch
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }

        overlayCanvasView = TranslationOverlayView(this)
        windowManager.addView(overlayCanvasView, params)
    }

    private fun createBubble() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE

        val params = WindowManager.LayoutParams(
            130, 130, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 20
            y = 300
        }

        bubbleView = TextView(this).apply {
            text = "Y"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#CC0284C7"))
        }

        var initialX = 0; var initialY = 0; var initialTouchX = 0f; var initialTouchY = 0f; var moved = false
        bubbleView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x; initialY = params.y
                    initialTouchX = event.rawX; initialTouchY = event.rawY
                    moved = false; true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (Math.abs(dx) > 10 || Math.abs(dy) > 10) moved = true
                    params.x = initialX + dx; params.y = initialY + dy
                    windowManager.updateViewLayout(bubbleView, params); true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) toggleAutoTranslate()
                    true
                }
                else -> false
            }
        }
        windowManager.addView(bubbleView, params)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAutoTranslate()
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        if (isUiCreated) {
            windowManager.removeView(overlayCanvasView)
            windowManager.removeView(bubbleView)
        }
        translator.close()
        textRecognizer.close()
    }
}

data class TranslatedBox(val rect: RectF, val text: String)

class TranslationOverlayView(context: Context) : View(context) {
    private val boxes = mutableListOf<TranslatedBox>()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E60F172A")
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 26f
    }

    fun updateBoxes(newBoxes: List<TranslatedBox>) {
        boxes.clear()
        boxes.addAll(newBoxes)
        invalidate()
    }

    fun clearBoxes() {
        boxes.clear()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (box in boxes) {
            val r = box.rect
            canvas.drawRoundRect(r, 8f, 8f, bgPaint)

            // Tự động xuống dòng vừa khít chiều rộng khung chữ gốc
            val padding = 8f
            val maxWidth = (r.width() - padding * 2).coerceAtLeast(40f)
            val words = box.text.split(" ")
            val lines = mutableListOf<String>()
            var currentLine = ""

            for (word in words) {
                val test = if (currentLine.isEmpty()) word else "$currentLine $word"
                if (textPaint.measureText(test) <= maxWidth) {
                    currentLine = test
                } else {
                    if (currentLine.isNotEmpty()) lines.add(currentLine)
                    currentLine = word
                }
            }
            if (currentLine.isNotEmpty()) lines.add(currentLine)

            val lineHeight = textPaint.textSize * 1.15f
            var y = r.top + padding + textPaint.textSize * 0.85f
            for (line in lines) {
                if (y > r.bottom) break
                canvas.drawText(line, r.left + padding, y, textPaint)
                y += lineHeight
            }
        }
    }
}
