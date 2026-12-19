package com.hinata.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextWatcher
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.Executors

/**
 * Hinata Open-Ended Smart Lens / Third Eye (v34.0).
 * - Click ONE photo and ask about ANYTHING (objects, scenes, actions, handwriting, printed text,
 *   any language translation, math/code/homework, food, medicine, plants, electronics, gadgets, etc.)
 * - Supports follow-up questions (text OR voice) on the same captured photo!
 * - SINGLE HARD BLOCK: NEVER scans or decodes ANY QR code — immediately shows red Security Alert.
 */
class HinataCameraVisionActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_USER_QUESTION = "extra_user_question"
        private const val MAX_VISION_DIM = 1024
        private const val VISION_JPEG_QUALITY = 78
        private const val KEY_CAMERA_WORKING_MODEL = "camera_working_model_v42"
        private const val KEY_CAMERA_WORKING_TS = "camera_working_model_ts_v42"
        private val VISION_MODELS = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3.8-flash",
            "gemini-3.1-flash-lite",
            "gemini-2.5-flash-lite",
            "gemini-2.5-flash"
        )
    }

    private var previewImg: ImageView? = null
    private var statusDot: View? = null
    private var statusText: TextView? = null
    private var resultText: TextView? = null
    private var followUpInput: EditText? = null
    private var actionBtn: ImageButton? = null
    private var voiceHelper: HinataVoiceHelper? = null
    private var memoryDb: HinataMemoryDb? = null
    private var lastAnswer: String = ""
    private var userQuestion: String = ""
    private var currentPhotoFile: File? = null
    private var lastBitmap: Bitmap? = null
    private var lastPhotoBase64: String = ""
    @Volatile
    private var isActivityDestroyed: Boolean = false
    private var isResumedForNotifier: Boolean = false
    private val visionExecutor = Executors.newSingleThreadExecutor()

    private val requestCameraPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchCameraCapture()
        } else {
            val msg = "Camera permission nahi mili. Settings mein Camera allow karein."
            setStatusState("Permission required", "#F43F5E")
            resultText?.text = msg
            voiceHelper?.speak(msg)
        }
    }

    private val captureFullPhotoLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { savedOk: Boolean ->
        val f = currentPhotoFile
        if (savedOk && f != null && f.exists() && f.length() > 100) {
            setStatusState("Photo process ho rahi hai...", "#8AB4F8")
            visionExecutor.execute {
                val bmp = decodeScaledBitmap(f, MAX_VISION_DIM)
                if (bmp != null && !isActivityDestroyed) {
                    val b64 = compressToBase64(bmp)
                    runOnUiThread {
                        if (isActivityDestroyed) return@runOnUiThread
                        setActivePhoto(bmp, b64)
                        analyzeWithThirdEye(userQuestion)
                    }
                } else {
                    runOnUiThread {
                        if (isActivityDestroyed) return@runOnUiThread
                        setStatusState("Photo cancel ho gayi", "#9AA0A6")
                        resultText?.text = "Nayi photo click karne ke liye neeche camera icon dabayein."
                    }
                }
            }
            return@registerForActivityResult
        }
        setStatusState("Photo cancel ho gayi", "#9AA0A6")
        resultText?.text = "Nayi photo click karne ke liye neeche camera icon dabayein."
    }

    private val captureFallbackPreview = registerForActivityResult(
        ActivityResultContracts.TakePicturePreview()
    ) { bitmap: Bitmap? ->
        if (bitmap == null) {
            setStatusState("Photo cancel ho gayi", "#9AA0A6")
            resultText?.text = "Nayi photo click karne ke liye neeche camera icon dabayein."
            return@registerForActivityResult
        }
        setStatusState("Photo process ho rahi hai...", "#8AB4F8")
        visionExecutor.execute {
            val scaled = scaleBitmapIfNeeded(bitmap, MAX_VISION_DIM)
            val b64 = compressToBase64(scaled)
            runOnUiThread {
                if (isActivityDestroyed) return@runOnUiThread
                setActivePhoto(scaled, b64)
                analyzeWithThirdEye(userQuestion)
            }
        }
    }

    private val voiceFollowUpLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val spoken = res.data
            ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()
            ?.trim()
            .orEmpty()
        if (spoken.isNotEmpty() && lastPhotoBase64.isNotEmpty()) {
            followUpInput?.setText(spoken)
            followUpInput?.setSelection(spoken.length)
            analyzeWithThirdEye(spoken)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isActivityDestroyed = false
        try {
            window.statusBarColor = Color.parseColor("#0B0C0E")
            window.navigationBarColor = Color.parseColor("#0B0C0E")
        } catch (_: Exception) {}

        userQuestion = intent?.getStringExtra(EXTRA_USER_QUESTION)?.trim().orEmpty()
        voiceHelper = HinataVoiceHelper(this)
        memoryDb = HinataMemoryDb(this)
        buildUi()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchCameraCapture()
        } else {
            requestCameraPerm.launch(Manifest.permission.CAMERA)
        }
    }

    private fun scaleBitmapIfNeeded(raw: Bitmap, maxDim: Int): Bitmap {
        val longest = maxOf(raw.width, raw.height)
        if (longest <= maxDim) return raw
        val ratio = maxDim.toFloat() / longest.toFloat()
        return Bitmap.createScaledBitmap(
            raw,
            (raw.width * ratio).toInt().coerceAtLeast(1),
            (raw.height * ratio).toInt().coerceAtLeast(1),
            true
        )
    }

    private fun compressToBase64(bitmap: Bitmap): String {
        val ready = scaleBitmapIfNeeded(bitmap, MAX_VISION_DIM)
        val baos = ByteArrayOutputStream()
        ready.compress(Bitmap.CompressFormat.JPEG, VISION_JPEG_QUALITY, baos)
        return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
    }

    private fun setActivePhoto(bitmap: Bitmap, preEncodedBase64: String? = null) {
        lastBitmap = bitmap
        previewImg?.setImageBitmap(bitmap)
        lastPhotoBase64 = preEncodedBase64 ?: compressToBase64(bitmap)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun setStatusState(message: String, hexColor: String) {
        statusText?.text = message
        val c = Color.parseColor(hexColor)
        statusText?.setTextColor(c)
        (statusDot?.background as? GradientDrawable)?.setColor(c)
    }

    private fun hideKeyboard() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            followUpInput?.windowToken?.let { imm?.hideSoftInputFromWindow(it, 0) }
        } catch (_: Exception) {}
    }

    private fun decodeScaledBitmap(file: File, maxDim: Int): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            var scale = 1
            while (opts.outWidth / scale > maxDim * 2 || opts.outHeight / scale > maxDim * 2) {
                scale *= 2
            }
            val decOpts = BitmapFactory.Options().apply { inSampleSize = scale }
            val raw = BitmapFactory.decodeFile(file.absolutePath, decOpts) ?: return null
            val scaled = scaleBitmapIfNeeded(raw, maxDim)
            if (scaled != raw) raw.recycle()

            val rotDeg = try {
                when (ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } catch (_: Exception) {
                0f
            }

            if (rotDeg != 0f) {
                val matrix = Matrix().apply { postRotate(rotDeg) }
                val rotated = Bitmap.createBitmap(scaled, 0, 0, scaled.width, scaled.height, matrix, true)
                if (rotated != scaled) scaled.recycle()
                rotated
            } else {
                scaled
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun makeVectorIcon(kind: String, colorHex: String, sizeDp: Int = 20): Drawable {
        val px = dp(sizeDp)
        val strokeColor = Color.parseColor(colorHex)
        return object : Drawable() {
            private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = strokeColor
                style = Paint.Style.STROKE
                strokeWidth = dp(2).toFloat().coerceAtLeast(3f)
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = strokeColor
                style = Paint.Style.FILL
            }

            override fun getIntrinsicWidth(): Int = px
            override fun getIntrinsicHeight(): Int = px

            override fun draw(canvas: Canvas) {
                val w = bounds.width().takeIf { it > 0 }?.toFloat() ?: px.toFloat()
                val h = bounds.height().takeIf { it > 0 }?.toFloat() ?: px.toFloat()
                val cx = bounds.left + w * 0.5f
                val cy = bounds.top + h * 0.5f
                val u = minOf(w, h) / 24f

                when (kind) {
                    "camera" -> {
                        val body = RectF(cx - 9f * u, cy - 5.5f * u, cx + 9f * u, cy + 7.5f * u)
                        canvas.drawRoundRect(body, 2.5f * u, 2.5f * u, strokePaint)
                        val hump = Path().apply {
                            moveTo(cx - 4.5f * u, cy - 5.5f * u)
                            lineTo(cx - 2.8f * u, cy - 8.2f * u)
                            lineTo(cx + 2.8f * u, cy - 8.2f * u)
                            lineTo(cx + 4.5f * u, cy - 5.5f * u)
                        }
                        canvas.drawPath(hump, strokePaint)
                        canvas.drawCircle(cx, cy + 1f * u, 3.2f * u, strokePaint)
                    }
                    "mic" -> {
                        val capsule = RectF(cx - 3f * u, cy - 8.5f * u, cx + 3f * u, cy + 0.5f * u)
                        canvas.drawRoundRect(capsule, 3f * u, 3f * u, strokePaint)
                        val arcRect = RectF(cx - 6f * u, cy - 5f * u, cx + 6f * u, cy + 4.2f * u)
                        canvas.drawArc(arcRect, 15f, 150f, false, strokePaint)
                        canvas.drawLine(cx, cy + 4.4f * u, cx, cy + 8.5f * u, strokePaint)
                        canvas.drawLine(cx - 3.2f * u, cy + 8.5f * u, cx + 3.2f * u, cy + 8.5f * u, strokePaint)
                    }
                    "send" -> {
                        val arrow = Path().apply {
                            moveTo(cx, cy - 7f * u)
                            lineTo(cx, cy + 7f * u)
                            moveTo(cx - 5.5f * u, cy - 1.5f * u)
                            lineTo(cx, cy - 7f * u)
                            lineTo(cx + 5.5f * u, cy - 1.5f * u)
                        }
                        canvas.drawPath(arrow, strokePaint)
                    }
                    else -> {
                        canvas.drawLine(cx - 5f * u, cy - 5f * u, cx + 5f * u, cy + 5f * u, strokePaint)
                        canvas.drawLine(cx + 5f * u, cy - 5f * u, cx - 5f * u, cy + 5f * u, strokePaint)
                        canvas.drawCircle(cx, cy, 0.5f, fillPaint)
                    }
                }
            }

            override fun setAlpha(alpha: Int) {
                strokePaint.alpha = alpha
                fillPaint.alpha = alpha
            }

            override fun setColorFilter(colorFilter: ColorFilter?) {
                strokePaint.colorFilter = colorFilter
                fillPaint.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setBackgroundColor(Color.parseColor("#0B0C0E"))
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        // Minimal Pro Header: Left ("Hinata Camera" + live status dot) | Right (single circular X)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(12)
            }
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#8AB4F8"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(8)
            }
        }
        statusDot = dot

        val headerTitle = TextView(this).apply {
            text = "Hinata Camera"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F1F3F5"))
        }

        titleRow.addView(dot)
        titleRow.addView(headerTitle)

        val status = TextView(this).apply {
            text = "Camera ready (QR codes blocked)"
            textSize = 12f
            setTextColor(Color.parseColor("#9AA0A6"))
            setPadding(dp(16), dp(2), 0, 0)
        }
        statusText = status

        titleCol.addView(titleRow)
        titleCol.addView(status)

        val closeBtn = ImageButton(this).apply {
            contentDescription = "Close Camera"
            setImageDrawable(makeVectorIcon("close", "#F1F3F5", 16))
            scaleType = ImageView.ScaleType.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#16181D"))
                setStroke(dp(1), Color.parseColor("#262932"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
            setOnClickListener {
                voiceHelper?.stop()
                finish()
            }
        }

        topBar.addView(titleCol)
        topBar.addView(closeBtn)

        // Clean Rounded Photo Preview Card
        val previewCard = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#16181D"))
                setStroke(dp(1), Color.parseColor("#262932"))
            }
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(220)
            ).apply {
                bottomMargin = dp(12)
            }
        }

        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        previewImg = img
        previewCard.addView(img)

        // Scrollable Clean OLED Answer Card
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val resBox = TextView(this).apply {
            text = "Kisi bhi cheez ki photo lein — laptop text, notes, objects, labels ya kisi bhi bhasha ka translation yahan turant milega. Sirf QR codes security ke liye blocked hain."
            textSize = 14.5f
            setLineSpacing(dp(4).toFloat(), 1f)
            setTextColor(Color.parseColor("#F1F3F5"))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#16181D"))
                setStroke(dp(1), Color.parseColor("#262932"))
            }
        }
        resultText = resBox
        scroll.addView(resBox)

        // Bottom Sleek Rounded-Pill Bar: [Camera] ["Kuch poochhein..."] [Soft-Blue Mic / Send]
        val bottomPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(Color.parseColor("#16181D"))
                setStroke(dp(1), Color.parseColor("#262932"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(52)
            ).apply {
                topMargin = dp(12)
            }
        }

        val camBtn = ImageButton(this).apply {
            contentDescription = "Take Photo"
            setImageDrawable(makeVectorIcon("camera", "#8AB4F8", 20))
            scaleType = ImageView.ScaleType.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#1C1F26"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                voiceHelper?.stop()
                hideKeyboard()
                launchCameraCapture()
            }
        }

        val input = EditText(this).apply {
            hint = "Kuch poochhein..."
            setHintTextColor(Color.parseColor("#9AA0A6"))
            setTextColor(Color.parseColor("#F1F3F5"))
            textSize = 14f
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = null
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        followUpInput = input

        val micDraw = makeVectorIcon("mic", "#FFFFFF", 19)
        val sendDraw = makeVectorIcon("send", "#FFFFFF", 19)

        val actBtn = ImageButton(this).apply {
            contentDescription = "Voice or Send Question"
            setImageDrawable(micDraw)
            scaleType = ImageView.ScaleType.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#4285F4"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        }
        actionBtn = actBtn

        fun submitOrListen() {
            voiceHelper?.stop()
            val q = input.text?.toString()?.trim().orEmpty()
            if (q.isNotEmpty()) {
                if (lastPhotoBase64.isEmpty()) {
                    setStatusState("Pehle photo click karein", "#FBBF24")
                    return
                }
                hideKeyboard()
                input.setText("")
                analyzeWithThirdEye(q)
            } else {
                if (lastPhotoBase64.isEmpty()) {
                    setStatusState("Pehle photo click karein", "#FBBF24")
                    return
                }
                try {
                    val vi = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                        putExtra(RecognizerIntent.EXTRA_PROMPT, "Is photo ke baare mein bolein...")
                    }
                    voiceFollowUpLauncher.launch(vi)
                } catch (_: Exception) {}
            }
        }

        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val hasText = !s.isNullOrBlank()
                actBtn.setImageDrawable(if (hasText) sendDraw else micDraw)
            }
        })

        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                submitOrListen()
                true
            } else {
                false
            }
        }

        actBtn.setOnClickListener { submitOrListen() }

        bottomPill.addView(camBtn)
        bottomPill.addView(input)
        bottomPill.addView(actBtn)

        root.addView(topBar)
        root.addView(previewCard)
        root.addView(scroll)
        root.addView(bottomPill)
        setContentView(root)
    }

    private fun launchCameraCapture() {
        voiceHelper?.stop()
        try {
            val dir = File(cacheDir, "camera_scans").apply { mkdirs() }
            val photoFile = File(dir, "scan_${System.currentTimeMillis()}.jpg")
            currentPhotoFile = photoFile
            val uri: Uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", photoFile)
            captureFullPhotoLauncher.launch(uri)
        } catch (_: Exception) {
            try {
                captureFallbackPreview.launch(null)
            } catch (_: Exception) {
                setStatusState("Camera open nahi ho saka", "#F43F5E")
            }
        }
    }

    private fun analyzeWithThirdEye(question: String) {
        voiceHelper?.stop()
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "")?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            val msg = "सेटिंग्स में अपनी जेमिनी API key सेव करें ताकि हिनाता कैमरा काम कर सके।"
            setStatusState("API Key Missing", "#F43F5E")
            resultText?.text = msg
            voiceHelper?.speak(msg)
            return
        }
        val b64 = lastPhotoBase64
        if (b64.isEmpty()) return

        setStatusState("Hinata Camera dekh rahi hai...", "#8AB4F8")
        resultText?.background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(Color.parseColor("#16181D"))
            setStroke(dp(1), Color.parseColor("#262932"))
        }
        resultText?.text = if (question.isNotBlank()) "सवाल देख रही हूँ: $question..." else "फ़ोटो समझ रही हूँ..."

        visionExecutor.execute {
            if (isActivityDestroyed) return@execute
            val userLine = if (question.isNotBlank()) {
                "The user specifically asked: '$question'. Answer that directly and accurately using everything visible in the image, including small text on screens, paper, or labels."
            } else {
                "Give a clear, crisp explanation of everything important visible in this photo, reading any prominent screen, laptop, book, or printed text accurately."
            }

            val prompt = "You are Hinata AI, a warm, intelligent female visual assistant on Android. " +
                "$userLine " +
                "ONLY ONE HARD SECURITY BLOCK: If there is ANY QR code anywhere in the photo (payment QR, UPI QR, website QR, reward/KYC/lottery QR, or unknown QR), " +
                "DO NOT decode, read, or output the QR contents or any link inside it. Immediately start your reply with: " +
                "'QR ALERT: सर, सुरक्षा के लिए मैं QR कोड स्कैन नहीं करती — यह स्कैम या पेमेंट रिस्क हो सकता है!' " +
                "VOICE & LANGUAGE RULE FOR EVERYTHING ELSE: " +
                "Always reply in warm, natural spoken Hindi written in clean Devanagari script for Hindi words (keep brand names, product labels, book titles, or app names in clear English like Zillion, High School Jeev Vigyan, Android). " +
                "Start warmly with 'जी सर!' and STRICTLY use feminine first-person Hindi grammar for yourself (e.g., 'देख पा रही हूँ', 'पढ़ पा रही हूँ', 'बता रही हूँ' — NEVER masculine 'पढ़ पा रहा हूँ' or 'रहा हूँ'). " +
                "Keep your answer crisp, natural, and conversational in 2 to 4 sentences unless the user explicitly asks to read the full detailed text. NO markdown stars, asterisks, or bullet symbols. " +
                "If a tiny corner is genuinely blurry, mention honestly which part isn't clear."

            var answer = ""
            var usedModel = ""
            var lastHttpCode = 0
            var lastApiErrorMsg = ""
            var lastApiStatus = ""
            var blockReason = ""
            var sawNetworkError = false
            val visionStartedMs = System.currentTimeMillis()
            val overallDeadlineMs = visionStartedMs + 18500L

            val cachedModel = prefs.getString(KEY_CAMERA_WORKING_MODEL, "")?.trim().orEmpty()
            val cachedTs = prefs.getLong(KEY_CAMERA_WORKING_TS, 0L)
            val useCached = cachedModel.isNotEmpty() && (visionStartedMs - cachedTs) < 12L * 3600L * 1000L

            val triedModels = linkedSetOf<String>()
            val initialQueue = ArrayDeque<String>().apply {
                if (useCached) add(cachedModel)
                for (m in VISION_MODELS) {
                    if (m != cachedModel) add(m)
                }
            }

            fun executeVisionAttempt(model: String, omitThinkingConfig: Boolean): Int {
                var conn: HttpURLConnection? = null
                try {
                    val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=${Uri.encode(apiKey)}")
                    val activeConn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                        setRequestProperty("Accept", "application/json")
                        connectTimeout = 4500
                        readTimeout = 7500
                        doOutput = true
                    }
                    conn = activeConn
                    val parts = JSONArray().apply {
                        put(JSONObject().put("text", prompt))
                        put(
                            JSONObject().put(
                                "inlineData",
                                JSONObject().apply {
                                    put("mimeType", "image/jpeg")
                                    put("data", b64)
                                }
                            )
                        )
                    }
                    val genCfg = JSONObject()
                    if (!omitThinkingConfig) {
                        when {
                            model.contains("gemini-3") || model.contains("gemini-4") -> {
                                genCfg.put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL"))
                            }
                            model.contains("2.5") -> {
                                genCfg.put("temperature", 0.2)
                                genCfg.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                            }
                            else -> {
                                genCfg.put("temperature", 0.2)
                            }
                        }
                    }
                    val body = JSONObject().apply {
                        put("contents", JSONArray().put(JSONObject().put("parts", parts)))
                        if (genCfg.length() > 0) {
                            put("generationConfig", genCfg)
                        }
                    }
                    OutputStreamWriter(activeConn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
                    val code = activeConn.responseCode
                    if (code in 200..299) {
                        val resp = activeConn.inputStream.bufferedReader().use { it.readText() }
                        val json = JSONObject(resp)
                        val pf = json.optJSONObject("promptFeedback")
                        val br = pf?.optString("blockReason", "")?.trim().orEmpty()
                        if (br.isNotEmpty()) blockReason = br

                        val cand = json.optJSONArray("candidates")?.optJSONObject(0)
                        val candParts = cand?.optJSONObject("content")?.optJSONArray("parts")
                        val sb = StringBuilder()
                        if (candParts != null) {
                            for (pIdx in 0 until candParts.length()) {
                                val pt = candParts.optJSONObject(pIdx)?.optString("text", "")?.trim().orEmpty()
                                if (pt.isNotEmpty()) {
                                    if (sb.isNotEmpty()) sb.append('\n')
                                    sb.append(pt)
                                }
                            }
                        }
                        val txt = sb.toString().trim()
                        if (txt.isNotEmpty()) {
                            answer = txt
                            usedModel = model
                        }
                        return code
                    } else {
                        lastHttpCode = code
                        val errText = try {
                            activeConn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                        } catch (_: Exception) {
                            ""
                        }
                        if (errText.isNotEmpty()) {
                            try {
                                val errObj = JSONObject(errText).optJSONObject("error")
                                val parsedMsg = errObj?.optString("message", "")?.trim().orEmpty()
                                val parsedSt = errObj?.optString("status", "")?.trim().orEmpty()
                                if (parsedMsg.isNotEmpty()) lastApiErrorMsg = parsedMsg
                                if (parsedSt.isNotEmpty()) lastApiStatus = parsedSt
                            } catch (_: Exception) {}
                        }
                        return code
                    }
                } catch (_: SocketTimeoutException) {
                    sawNetworkError = true
                    return -2
                } catch (_: IOException) {
                    sawNetworkError = true
                    return -1
                } catch (ex: Exception) {
                    if (lastApiErrorMsg.isEmpty()) {
                        lastApiErrorMsg = ex.message?.trim().orEmpty()
                    }
                    return -1
                } finally {
                    try { conn?.disconnect() } catch (_: Exception) {}
                }
            }

            fun discoverActiveModels(): List<String> {
                var conn: HttpURLConnection? = null
                return try {
                    val url = URL("https://generativelanguage.googleapis.com/v1beta/models?key=${Uri.encode(apiKey)}")
                    val activeConn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        setRequestProperty("Accept", "application/json")
                        connectTimeout = 4000
                        readTimeout = 4500
                    }
                    conn = activeConn
                    if (activeConn.responseCode !in 200..299) return emptyList()
                    val respStr = activeConn.inputStream.bufferedReader().use { it.readText() }
                    val arr = JSONObject(respStr).optJSONArray("models") ?: return emptyList()
                    val cands = mutableListOf<String>()
                    for (i in 0 until arr.length()) {
                        val m = arr.optJSONObject(i) ?: continue
                        val name = m.optString("name", "").removePrefix("models/").trim()
                        val methods = m.optJSONArray("supportedGenerationMethods")?.toString().orEmpty()
                        val low = name.lowercase()
                        if (low.startsWith("gemini") &&
                            methods.contains("generateContent") &&
                            !low.contains("tts") &&
                            !low.contains("embedding") &&
                            !low.contains("imagen") &&
                            !low.contains("veo") &&
                            !low.contains("aqa") &&
                            !low.contains("robotics") &&
                            !low.contains("live") &&
                            !low.contains("native-audio") &&
                            !low.contains("2.0")
                        ) {
                            cands.add(name)
                        }
                    }
                    cands.sortedByDescending { id ->
                        val low = id.lowercase()
                        when {
                            low.contains("3.5-flash-lite") -> 100
                            low.contains("3.8-flash") -> 95
                            low.contains("3.") && low.contains("flash-lite") -> 90
                            low.contains("3.") && low.contains("flash") -> 85
                            low.contains("4.") && low.contains("flash") -> 82
                            low.contains("2.5-flash-lite") -> 75
                            low.contains("2.5-flash") -> 65
                            low.contains("flash") -> 50
                            else -> 10
                        }
                    }
                } catch (_: Exception) {
                    emptyList()
                } finally {
                    try { conn?.disconnect() } catch (_: Exception) {}
                }
            }

            var discoveryAttempted = false
            var fatalKeyOrQuota = false

            while ((initialQueue.isNotEmpty() || !discoveryAttempted) &&
                answer.isEmpty() &&
                !fatalKeyOrQuota &&
                !isActivityDestroyed &&
                System.currentTimeMillis() < overallDeadlineMs &&
                triedModels.size < 6
            ) {
                if (initialQueue.isEmpty()) {
                    discoveryAttempted = true
                    val discovered = discoverActiveModels()
                    for (dm in discovered) {
                        if (dm !in triedModels && dm !in initialQueue) {
                            initialQueue.add(dm)
                        }
                    }
                    if (initialQueue.isEmpty()) break
                }
                val model = initialQueue.removeFirst()
                if (!triedModels.add(model)) continue

                runOnUiThread {
                    if (!isActivityDestroyed) {
                        setStatusState("Analyzing ($model)...", "#8AB4F8")
                    }
                }

                var code = executeVisionAttempt(model, omitThinkingConfig = false)
                if (code == 400 && answer.isEmpty()) {
                    code = executeVisionAttempt(model, omitThinkingConfig = true)
                }
                if (answer.isNotEmpty()) break

                val lowErr = "$lastApiStatus $lastApiErrorMsg".lowercase()
                when (code) {
                    401 -> fatalKeyOrQuota = true
                    403 -> {
                        if (lowErr.contains("api_key_invalid") || lowErr.contains("api key not valid") || lowErr.contains("suspended")) {
                            fatalKeyOrQuota = true
                        }
                    }
                    429 -> fatalKeyOrQuota = true
                    503 -> {
                        try { Thread.sleep(320L) } catch (_: InterruptedException) { break }
                    }
                }
            }

            if (answer.isNotEmpty() && usedModel.isNotEmpty()) {
                prefs.edit()
                    .putString(KEY_CAMERA_WORKING_MODEL, usedModel)
                    .putLong(KEY_CAMERA_WORKING_TS, System.currentTimeMillis())
                    .apply()
            }

            var isErrorState = false
            if (answer.isEmpty()) {
                isErrorState = true
                answer = when {
                    lastHttpCode == 401 || lastHttpCode == 403 ->
                        "Ji Sir! Gemini API key invalid ya blocked hai (HTTP $lastHttpCode)${if (lastApiErrorMsg.isNotEmpty()) ": ${lastApiErrorMsg.take(80)}" else ""} — Settings mein apni API key aur Gemini API access check karein."
                    lastHttpCode == 429 ->
                        "Ji Sir! API quota limit ho gayi hai (HTTP 429) — thodi der baad try karein ya API quota check karein."
                    lastHttpCode == 503 ->
                        "Ji Sir! Gemini server par abhi heavy load hai (HTTP 503) — kuch seconds baad dobara try karein."
                    lastHttpCode == 404 ->
                        "Ji Sir! Camera Vision model API key par available nahi mila (HTTP 404) — API key ya AI Studio access check karein."
                    lastHttpCode > 0 -> {
                        val hint = lastApiErrorMsg.take(90)
                        if (hint.isNotEmpty()) {
                            "Ji Sir! Camera API error aaya (HTTP $lastHttpCode): $hint"
                        } else {
                            "Ji Sir! Camera API se response nahi mila (HTTP $lastHttpCode) — API key/model check karein."
                        }
                    }
                    blockReason.isNotEmpty() ->
                        "Ji Sir! Gemini safety filter ne response roka ($blockReason)."
                    sawNetworkError ->
                        "Ji Sir! Internet slow ya offline lag raha hai — connection check karke dobara try karein."
                    else ->
                        "Ji Sir! Response nahi aa saka — ek baar phir try karein."
                }
            }

            val elapsedSec = ((System.currentTimeMillis() - visionStartedMs).coerceAtLeast(100L) / 1000.0)
            val lowAns = answer.lowercase()
            val isQrBlocked = answer.uppercase().startsWith("QR ALERT") ||
                lowAns.contains("qr code scan nahi karti") ||
                lowAns.contains("qr कोड स्कैन नहीं करती")
            lastAnswer = answer
            memoryDb?.logDailyInteraction("Camera: " + answer.take(180))

            runOnUiThread {
                if (isActivityDestroyed) return@runOnUiThread
                when {
                    isQrBlocked -> {
                        setStatusState("QR CODE BLOCKED — Security Alert", "#FDA4AF")
                        resultText?.background = GradientDrawable().apply {
                            cornerRadius = dp(18).toFloat()
                            setColor(Color.parseColor("#3B0A1A"))
                            setStroke(dp(2), Color.parseColor("#F43F5E"))
                        }
                    }
                    isErrorState -> {
                        setStatusState(
                            if (lastHttpCode > 0) "API Error (HTTP $lastHttpCode)" else "Connection Issue",
                            "#FBBF24"
                        )
                    }
                    else -> {
                        val secStr = String.format(java.util.Locale.US, "%.1fs", elapsedSec)
                        val modelLabel = usedModel.ifEmpty { "Camera AI" }
                        setStatusState("Ready • $modelLabel ($secStr)", "#34A853")
                    }
                }
                resultText?.text = answer
                resultText?.post {
                    if (!isActivityDestroyed) {
                        voiceHelper?.speak(answer)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isResumedForNotifier) {
            isResumedForNotifier = true
            HinataTaskNotifier.onActivityResumed("HinataCameraVisionActivity")
        }
    }

    override fun onPause() {
        voiceHelper?.stop()
        if (isResumedForNotifier) {
            isResumedForNotifier = false
            HinataTaskNotifier.onActivityPaused("HinataCameraVisionActivity")
        }
        super.onPause()
    }

    override fun onDestroy() {
        isActivityDestroyed = true
        if (isResumedForNotifier) {
            isResumedForNotifier = false
            HinataTaskNotifier.onActivityPaused("HinataCameraVisionActivity")
        } else {
            HinataTaskNotifier.isCameraVisionForeground = false
        }
        try { visionExecutor.shutdownNow() } catch (_: Exception) {}
        try { currentPhotoFile?.delete() } catch (_: Exception) {}
        currentPhotoFile = null
        try { previewImg?.setImageDrawable(null) } catch (_: Exception) {}
        previewImg = null
        statusDot = null
        statusText = null
        resultText = null
        followUpInput = null
        actionBtn = null
        lastBitmap = null
        lastPhotoBase64 = ""
        try { memoryDb?.close() } catch (_: Exception) {}
        memoryDb = null
        voiceHelper?.shutdown()
        voiceHelper = null
        super.onDestroy()
    }
}
