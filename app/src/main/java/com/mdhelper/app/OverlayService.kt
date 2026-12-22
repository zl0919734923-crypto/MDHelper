package com.mdhelper.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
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
import android.widget.*
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.concurrent.thread

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var bubbleView: TextView
    private lateinit var panelView: LinearLayout
    private lateinit var resultText: TextView
    private lateinit var inputBox: EditText
    private lateinit var translator: Translator
    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var isPanelOpen = false
    private var isUiCreated = false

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

        try {
            createBubble()
            createPanel()
            isUiCreated = true
        } catch (e: Exception) {
            Toast.makeText(this, "Lỗi tạo bong bóng: ${e.message}", Toast.LENGTH_LONG).show()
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
                        virtualDisplay?.release()
                        imageReader?.close()
                        mediaProjection = null
                    }
                }, Handler(Looper.getMainLooper()))
                setupVirtualDisplay()
            } catch (e: Exception) {
                Toast.makeText(this, "Chưa chụp màn hình được: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "md_overlay_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "MD Helper Overlay", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
            val notification = Notification.Builder(this, channelId)
                .setContentTitle("MD Helper VN (Offline) đang chạy")
                .setContentText("Chạm nút Y để quét tên thẻ bài siêu tốc")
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
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        val dpi = metrics.densityDpi

        imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "MDCardCapture", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, null
        )
    }

    private fun captureAndRecognize() {
        val reader = imageReader
        if (reader == null) {
            showPanelMessage("Chưa có quyền chụp màn hình. Hãy khởi động lại app.")
            return
        }

        panelView.visibility = View.GONE
        bubbleView.visibility = View.GONE

        Handler(Looper.getMainLooper()).postDelayed({
            try {
                val image = reader.acquireLatestImage()
                if (image == null) {
                    showPanelMessage("Chưa lấy được khung hình, hãy bấm Quét lại.")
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
                        val ignoreWords = listOf(
                            "SAVE", "STANDARD", "How to Obtain", "Related Cards",
                            "Cannot Dismantle", "Generate", "Dismantle", "Deck",
                            "Once per turn", "During your", "You can only"
                        )

                        // Lọc lấy dòng tên lá bài (có ít nhất 3 chữ cái, bỏ qua chữ giao diện)
                        val candidate = visionText.textBlocks
                            .flatMap { it.lines }
                            .filter { line ->
                                val box = line.boundingBox
                                val text = line.text.trim()
                                val inCardZone = box == null || (box.top < fullBitmap.height * 0.45 && box.left < fullBitmap.width * 0.65)
                                inCardZone &&
                                    text.count { it.isLetter() } >= 3 &&
                                    !text.startsWith("[") &&
                                    !text.startsWith("【") &&
                                    ignoreWords.none { text.contains(it, ignoreCase = true) }
                            }
                            .sortedBy { it.boundingBox?.top ?: 9999 }
                            .firstOrNull()?.text?.trim()

                        if (!candidate.isNullOrEmpty()) {
                            inputBox.setText(candidate)
                            showPanelMessage("Đã quét: $candidate\nĐang tra & dịch...")
                            searchAndTranslate(candidate)
                        } else {
                            showPanelMessage("Không đọc rõ tên bài. Bạn hãy mở chi tiết lá bài lên rồi bấm Quét lại (hoặc gõ tên ở ô trên).")
                        }
                    }
                    .addOnFailureListener {
                        showPanelMessage("Lỗi nhận diện chữ (OCR).")
                    }
            } catch (e: Exception) {
                showPanelMessage("Lỗi chụp màn hình: ${e.message}")
            }
        }, 200)
    }

    private fun showPanelMessage(msg: String) {
        if (!isUiCreated) return
        bubbleView.visibility = View.VISIBLE
        panelView.visibility = View.VISIBLE
        isPanelOpen = true
        resultText.text = msg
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
            textSize = 22f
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
                    if (!moved) togglePanel()
                    true
                }
                else -> false
            }
        }
        windowManager.addView(bubbleView, params)
    }

    private fun createPanel() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE

        val params = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.88).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            type, 0, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }

        panelView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 28, 28, 28)
            setBackgroundColor(Color.parseColor("#F00F172A"))
            visibility = View.GONE
        }

        inputBox = EditText(this).apply {
            hint = "Tên lá bài (hoặc bấm QUÉT)"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            textSize = 13f
        }

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        val btnScan = Button(this).apply {
            text = "QUÉT MÀN HÌNH"
            setBackgroundColor(Color.parseColor("#16A34A"))
            setTextColor(Color.WHITE)
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f)
            setOnClickListener { captureAndRecognize() }
        }

        val btnSearch = Button(this).apply {
            text = "TÌM"
            textSize = 12f
            setOnClickListener {
                val query = inputBox.text.toString().trim()
                if (query.isNotEmpty()) {
                    resultText.text = "Đang tìm trên YGOPRODeck..."
                    searchAndTranslate(query)
                }
            }
        }

        val btnClose = Button(this).apply {
            text = "ĐÓNG"
            textSize = 12f
            setOnClickListener { togglePanel() }
        }

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.42).toInt()
            )
        }
        resultText = TextView(this).apply {
            text = "Mở chi tiết 1 lá bài rồi bấm QUÉT MÀN HÌNH."
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 14f
            setPadding(0, 12, 0, 12)
        }
        scroll.addView(resultText)

        btnRow.addView(btnScan)
        btnRow.addView(btnSearch)
        btnRow.addView(btnClose)
        panelView.addView(inputBox)
        panelView.addView(btnRow)
        panelView.addView(scroll)
        windowManager.addView(panelView, params)
    }

    private fun togglePanel() {
        isPanelOpen = !isPanelOpen
        panelView.visibility = if (isPanelOpen) View.VISIBLE else View.GONE
    }

    private fun searchAndTranslate(name: String) {
        thread {
            try {
                val encoded = URLEncoder.encode(name, "UTF-8")
                val url = URL("https://db.ygoprodeck.com/api/v7/cardinfo.php?fname=$encoded")
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                val response = conn.inputStream.bufferedReader().use { it.readText() }
                val card = JSONObject(response).getJSONArray("data").getJSONObject(0)

                val cardName = card.getString("name")
                val cardType = card.getString("type")
                val descEn = card.getString("desc")
                val atkDef = if (card.has("atk")) " | ATK: ${card.getInt("atk")} / DEF: ${card.optInt("def", 0)}" else ""

                translator.translate(descEn)
                    .addOnSuccessListener { descVi ->
                        resultText.text = "$cardName\n$cardType$atkDef\n\n[TIẾNG VIỆT]:\n$descVi\n\n[GỐC]:\n$descEn"
                    }
                    .addOnFailureListener {
                        resultText.text = "$cardName\n$cardType$atkDef\n\n(Lỗi dịch, bản gốc):\n$descEn"
                    }
            } catch (e: Exception) {
                resultText.post {
                    resultText.text = "Không tìm thấy lá bài '$name'. Bạn có thể sửa lại tên ở ô trên rồi bấm TÌM."
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        if (isUiCreated) {
            windowManager.removeView(bubbleView)
            windowManager.removeView(panelView)
        }
        translator.close()
        textRecognizer.close()
    }
}
package com.mdhelper.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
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
import android.widget.*
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.concurrent.thread

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var bubbleView: TextView
    private lateinit var panelView: LinearLayout
    private lateinit var resultText: TextView
    private lateinit var inputBox: EditText
    private lateinit var translator: Translator
    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var isPanelOpen = false
    private var isUiCreated = false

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

        try {
            createBubble()
            createPanel()
            isUiCreated = true
        } catch (e: Exception) {
            Toast.makeText(this, "Lỗi tạo bong bóng: ${e.message}", Toast.LENGTH_LONG).show()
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
                        virtualDisplay?.release()
                        imageReader?.close()
                        mediaProjection = null
                    }
                }, Handler(Looper.getMainLooper()))
                setupVirtualDisplay()
            } catch (e: Exception) {
                Toast.makeText(this, "Chưa chụp màn hình được: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "md_overlay_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "MD Helper Overlay", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
            val notification = Notification.Builder(this, channelId)
                .setContentTitle("MD Helper VN (Offline) đang chạy")
                .setContentText("Chạm nút Y để quét tên thẻ bài siêu tốc")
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
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        val dpi = metrics.densityDpi

        imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "MDCardCapture", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, null
        )
    }

    private fun captureAndRecognize() {
        val reader = imageReader
        if (reader == null) {
            showPanelMessage("Chưa có quyền chụp màn hình. Hãy khởi động lại app.")
            return
        }

        panelView.visibility = View.GONE
        bubbleView.visibility = View.GONE

        Handler(Looper.getMainLooper()).postDelayed({
            try {
                val image = reader.acquireLatestImage()
                if (image == null) {
                    showPanelMessage("Chưa lấy được khung hình, hãy bấm Quét lại.")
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
                        val ignoreWords = listOf(
                            "SAVE", "STANDARD", "How to Obtain", "Related Cards",
                            "Cannot Dismantle", "Generate", "Dismantle", "Deck",
                            "Once per turn", "During your", "You can only"
                        )

                        // Lọc lấy dòng tên lá bài (có ít nhất 3 chữ cái, bỏ qua chữ giao diện)
                        val candidate = visionText.textBlocks
                            .flatMap { it.lines }
                            .filter { line ->
                                val box = line.boundingBox
                                val text = line.text.trim()
                                val inCardZone = box == null || (box.top < fullBitmap.height * 0.45 && box.left < fullBitmap.width * 0.65)
                                inCardZone &&
                                    text.count { it.isLetter() } >= 3 &&
                                    !text.startsWith("[") &&
                                    !text.startsWith("【") &&
                                    ignoreWords.none { text.contains(it, ignoreCase = true) }
                            }
                            .sortedBy { it.boundingBox?.top ?: 9999 }
                            .firstOrNull()?.text?.trim()

                        if (!candidate.isNullOrEmpty()) {
                            inputBox.setText(candidate)
                            showPanelMessage("Đã quét: $candidate\nĐang tra & dịch...")
                            searchAndTranslate(candidate)
                        } else {
                            showPanelMessage("Không đọc rõ tên bài. Bạn hãy mở chi tiết lá bài lên rồi bấm Quét lại (hoặc gõ tên ở ô trên).")
                        }
                    }
                    .addOnFailureListener {
                        showPanelMessage("Lỗi nhận diện chữ (OCR).")
                    }
            } catch (e: Exception) {
                showPanelMessage("Lỗi chụp màn hình: ${e.message}")
            }
        }, 200)
    }

    private fun showPanelMessage(msg: String) {
        if (!isUiCreated) return
        bubbleView.visibility = View.VISIBLE
        panelView.visibility = View.VISIBLE
        isPanelOpen = true
        resultText.text = msg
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
            textSize = 22f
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
                    if (!moved) togglePanel()
                    true
                }
                else -> false
            }
        }
        windowManager.addView(bubbleView, params)
    }

    private fun createPanel() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE

        val params = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.88).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            type, 0, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }

        panelView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 28, 28, 28)
            setBackgroundColor(Color.parseColor("#F00F172A"))
            visibility = View.GONE
        }

        inputBox = EditText(this).apply {
            hint = "Tên lá bài (hoặc bấm QUÉT)"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            textSize = 13f
        }

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        val btnScan = Button(this).apply {
            text = "QUÉT MÀN HÌNH"
            setBackgroundColor(Color.parseColor("#16A34A"))
            setTextColor(Color.WHITE)
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f)
            setOnClickListener { captureAndRecognize() }
        }

        val btnSearch = Button(this).apply {
            text = "TÌM"
            textSize = 12f
            setOnClickListener {
                val query = inputBox.text.toString().trim()
                if (query.isNotEmpty()) {
                    resultText.text = "Đang tìm trên YGOPRODeck..."
                    searchAndTranslate(query)
                }
            }
        }

        val btnClose = Button(this).apply {
            text = "ĐÓNG"
            textSize = 12f
            setOnClickListener { togglePanel() }
        }

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.42).toInt()
            )
        }
        resultText = TextView(this).apply {
            text = "Mở chi tiết 1 lá bài rồi bấm QUÉT MÀN HÌNH."
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 14f
            setPadding(0, 12, 0, 12)
        }
        scroll.addView(resultText)

        btnRow.addView(btnScan)
        btnRow.addView(btnSearch)
        btnRow.addView(btnClose)
        panelView.addView(inputBox)
        panelView.addView(btnRow)
        panelView.addView(scroll)
        windowManager.addView(panelView, params)
    }

    private fun togglePanel() {
        isPanelOpen = !isPanelOpen
        panelView.visibility = if (isPanelOpen) View.VISIBLE else View.GONE
    }

    private fun searchAndTranslate(name: String) {
        thread {
            try {
                val encoded = URLEncoder.encode(name, "UTF-8")
                val url = URL("https://db.ygoprodeck.com/api/v7/cardinfo.php?fname=$encoded")
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                val response = conn.inputStream.bufferedReader().use { it.readText() }
                val card = JSONObject(response).getJSONArray("data").getJSONObject(0)

                val cardName = card.getString("name")
                val cardType = card.getString("type")
                val descEn = card.getString("desc")
                val atkDef = if (card.has("atk")) " | ATK: ${card.getInt("atk")} / DEF: ${card.optInt("def", 0)}" else ""

                translator.translate(descEn)
                    .addOnSuccessListener { descVi ->
                        resultText.text = "$cardName\n$cardType$atkDef\n\n[TIẾNG VIỆT]:\n$descVi\n\n[GỐC]:\n$descEn"
                    }
                    .addOnFailureListener {
                        resultText.text = "$cardName\n$cardType$atkDef\n\n(Lỗi dịch, bản gốc):\n$descEn"
                    }
            } catch (e: Exception) {
                resultText.post {
                    resultText.text = "Không tìm thấy lá bài '$name'. Bạn có thể sửa lại tên ở ô trên rồi bấm TÌM."
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        if (isUiCreated) {
            windowManager.removeView(bubbleView)
            windowManager.removeView(panelView)
        }
        translator.close()
        textRecognizer.close()
    }
}
