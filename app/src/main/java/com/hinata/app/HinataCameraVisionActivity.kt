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
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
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
import android.os.Build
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
        private const val MAX_VISION_DIM = 1800
        private const val VISION_JPEG_QUALITY = 85
        private val CALC_INTENT_RX = Regex(
            "(?:\\b(?:jod|jodo|jodna|total|sum|plus|hisab|hisaab|amount|calculate|calculation|add\\s+karo|add\\s+all|grand\\s+total)\\b|\\u091C\\u094B\\u0921\\u093C|\\u091C\\u094B\\u0921\\u093C\\u094B|\\u091F\\u094B\\u091F\\u0932|\\u0939\\u093F\\u0938\\u093E\\u092C)",
            RegexOption.IGNORE_CASE
        )
        private val ALL_ROWS_TTS_RX = Regex(
            "(?:sab\\s*padh|saara\\s*padh|sab\\s*padh\\s*ke\\s*batao|ek\\s*ek\\s*(?:karke\\s*)?(?:padh|bata)|read\\s+all|read\\s+every|\\u0938\\u092C\\s*\\u092A\\u0922\\u093C)",
            RegexOption.IGNORE_CASE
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

    private fun enhanceLedgerBitmap(src: Bitmap): Bitmap {
        val safeSrc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && src.config == Bitmap.Config.HARDWARE) {
            try { src.copy(Bitmap.Config.ARGB_8888, false) ?: src } catch (_: Exception) { src }
        } else {
            src
        }
        return try {
            val w = safeSrc.width
            val h = safeSrc.height
            if (w < 3 || h < 3) {
                if (safeSrc !== src) safeSrc else src
            } else {
                // Contrast (~1.25x) + gentle shadow lift (+14) to make faded pen ink stand out on dim/wrinkled paper
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(out)
                val contrast = 1.25f
                val shadowLift = 14f
                val translate = 128f * (1f - contrast) + shadowLift
                val cm = ColorMatrix(
                    floatArrayOf(
                        contrast, 0f, 0f, 0f, translate,
                        0f, contrast, 0f, 0f, translate,
                        0f, 0f, contrast, 0f, translate,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
                val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG).apply {
                    colorFilter = ColorMatrixColorFilter(cm)
                }
                canvas.drawBitmap(safeSrc, 0f, 0f, paint)
                if (safeSrc !== src) {
                    try { safeSrc.recycle() } catch (_: Exception) {}
                }
                applyFastUnsharp3x3(out)
                out
            }
        } catch (_: Throwable) {
            if (safeSrc !== src) {
                try { safeSrc.recycle() } catch (_: Exception) {}
            }
            src
        }
    }

    private fun applyFastUnsharp3x3(bmp: Bitmap) {
        val w = bmp.width
        val h = bmp.height
        if (w < 3 || h < 3) return
        var prevRow = IntArray(w)
        var currRow = IntArray(w)
        var nextRow = IntArray(w)
        val outRow = IntArray(w)
        bmp.getPixels(prevRow, 0, w, 0, 0, w, 1)
        bmp.getPixels(currRow, 0, w, 0, 1, w, 1)
        val alphaMask = 0xFF shl 24
        for (y in 1 until h - 1) {
            if (isActivityDestroyed) return
            bmp.getPixels(nextRow, 0, w, 0, y + 1, w, 1)
            outRow[0] = currRow[0]
            outRow[w - 1] = currRow[w - 1]
            for (x in 1 until w - 1) {
                val c = currRow[x]
                val t = prevRow[x]
                val b = nextRow[x]
                val l = currRow[x - 1]
                val r = currRow[x + 1]
                val tl = prevRow[x - 1]
                val tr = prevRow[x + 1]
                val bl = nextRow[x - 1]
                val br = nextRow[x + 1]

                val cR = (c ushr 16) and 0xFF
                val cG = (c ushr 8) and 0xFF
                val cB = c and 0xFF

                val blurR = (((t ushr 16) and 0xFF) + ((b ushr 16) and 0xFF) + ((l ushr 16) and 0xFF) + ((r ushr 16) and 0xFF) +
                    ((tl ushr 16) and 0xFF) + ((tr ushr 16) and 0xFF) + ((bl ushr 16) and 0xFF) + ((br ushr 16) and 0xFF) + cR) / 9
                val blurG = (((t ushr 8) and 0xFF) + ((b ushr 8) and 0xFF) + ((l ushr 8) and 0xFF) + ((r ushr 8) and 0xFF) +
                    ((tl ushr 8) and 0xFF) + ((tr ushr 8) and 0xFF) + ((bl ushr 8) and 0xFF) + ((br ushr 8) and 0xFF) + cG) / 9
                val blurB = ((t and 0xFF) + (b and 0xFF) + (l and 0xFF) + (r and 0xFF) +
                    (tl and 0xFF) + (tr and 0xFF) + (bl and 0xFF) + (br and 0xFF) + cB) / 9

                val nR = ((cR * 3 - blurR) shr 1).coerceIn(0, 255)
                val nG = ((cG * 3 - blurG) shr 1).coerceIn(0, 255)
                val nB = ((cB * 3 - blurB) shr 1).coerceIn(0, 255)
                outRow[x] = (c and alphaMask) or (nR shl 16) or (nG shl 8) or nB
            }
            bmp.setPixels(outRow, 0, w, 0, y, w, 1)
            val recyclePrev = prevRow
            prevRow = currRow
            currRow = nextRow
            nextRow = recyclePrev
        }
    }

    private fun compressToBase64(bitmap: Bitmap): String {
        val ready = scaleBitmapIfNeeded(bitmap, MAX_VISION_DIM)
        val enhanced = enhanceLedgerBitmap(ready)
        val baos = ByteArrayOutputStream()
        enhanced.compress(Bitmap.CompressFormat.JPEG, VISION_JPEG_QUALITY, baos)
        if (enhanced !== ready && enhanced !== bitmap) {
            try { enhanced.recycle() } catch (_: Exception) {}
        }
        if (ready !== bitmap) {
            try { ready.recycle() } catch (_: Exception) {}
        }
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
            text = "Lucy Camera"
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

        setStatusState("Lucy Camera dekh rahi hai...", "#8AB4F8")
        resultText?.background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(Color.parseColor("#16181D"))
            setStroke(dp(1), Color.parseColor("#262932"))
        }
        resultText?.text = if (question.isNotBlank()) "सवाल देख रही हूँ: $question..." else "फ़ोटो समझ रही हूँ..."

        visionExecutor.execute {
            if (isActivityDestroyed) return@execute
            val isCalcMode = question.isNotBlank() && CALC_INTENT_RX.containsMatchIn(question)
            val isWarmCompanion = prefs.getBoolean("warm_companion_mode", false)

            val prompt = if (isCalcMode) {
                "You are a precision OCR amount-column extractor for Lucy Camera. " +
                    "ONLY ONE HARD SECURITY BLOCK: If ANY QR code (payment QR, UPI QR, website QR, or unknown QR) appears anywhere in the photo, DO NOT decode it and immediately return STRICT JSON: {\"qr_detected\":true,\"amounts\":[],\"unclear_count\":0}. " +
                    "TASK (User query: '$question'): Extract ONLY the rupee/amount values from the right-hand amount column into strict JSON {\"amounts\": [6778, 8024, ...], \"unclear_count\": 0} (also include \"qr_detected\": false). " +
                    "STRICTLY IGNORE all dates (DD-MM-YYYY / DD/MM/YY / D-M-YY), serial numbers (1-, 2-, 3-...), item counts, page numbers, phone numbers, and any existing handwritten total at the bottom. " +
                    "NEVER compute the sum yourself. Transcribe every amount verbatim in standard English digits (0-9) as plain numbers. " +
                    "If a digit looks smudged or uncertain, give your best reading and increment unclear_count. " +
                    "Reply STRICTLY with valid JSON ONLY (NO markdown, NO prose): {\"qr_detected\":false,\"amounts\":[6778,8024],\"unclear_count\":0}."
            } else {
                val userLine = if (question.isNotBlank()) {
                    "The user asked: '$question'. Lead immediately with the direct answer using what is clearly visible in the image (including small printed/handwritten text)."
                } else {
                    "Identify what is shown in this photo and give the most direct, useful explanation (reading prominent text/labels accurately)."
                }
                val brevityRule = if (isWarmCompanion) {
                    "Keep it warm, clear, and concise in 2 to 4 natural sentences."
                } else {
                    "ZERO RAMBLING RULE: Lead immediately with the direct answer in 1 to 3 crisp sentences (or a clean compact numbered list when reading bills/notes/steps). NEVER add filler intros (like 'जी सर! मैं साफ-साफ पढ़ पा रही हूँ...'), off-topic chatter, or unnecessary follow-up offers unless asked. Stay 100% on topic."
                }
                "You are Lucy, a sharp, precise female visual assistant on Android (also recognize Hinata or Lusi if spoken). " +
                    "$userLine " +
                    "ONLY ONE HARD SECURITY BLOCK: If there is ANY QR code anywhere in the photo (payment QR, UPI QR, website QR, reward/KYC/lottery QR, or unknown QR), " +
                    "DO NOT decode, read, or output the QR contents or any link inside it. Immediately start your reply with: " +
                    "'QR ALERT: सुरक्षा के लिए मैं QR कोड स्कैन नहीं करती — यह स्कैम या पेमेंट रिस्क हो सकता है!' " +
                    "$brevityRule " +
                    "Always write all numbers, dates, times, and rupee amounts in standard English digits (0-9), NEVER Devanagari numerals. " +
                    "Use clean Hindi (or English words for brand/tech labels) with feminine grammar (देख रही हूँ, पढ़ रही हूँ, बता रही हूँ — NEVER masculine रहा हूँ) and NO markdown asterisks."
            }

            var answer = ""
            var usedModel = ""
            var lastHttpCode = 0
            var lastApiErrorMsg = ""
            var lastApiStatus = ""
            var blockReason = ""
            var sawNetworkError = false
            val visionStartedMs = System.currentTimeMillis()
            val overallDeadlineMs = visionStartedMs + 19500L

            var discoveryAttempted = false
            var fatalKeyOrQuota = false
            val triedModels = linkedSetOf<String>()
            val initialQueue = ArrayDeque<String>(HinataAiRouter.getOrderedModels(this@HinataCameraVisionActivity).take(3))

            fun executeVisionAttempt(model: String, omitThinkingConfig: Boolean, useJsonMime: Boolean): Int {
                var conn: HttpURLConnection? = null
                try {
                    val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                    val activeConn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                        setRequestProperty("Accept", "application/json")
                        setRequestProperty("x-goog-api-key", apiKey.trim())
                        connectTimeout = 4500
                        readTimeout = 8500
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
                    val genCfg = HinataAiRouter.buildGenerationConfig(
                        model = model,
                        omitThinking = omitThinkingConfig,
                        responseMimeType = if (useJsonMime) "application/json" else null
                    )
                    val body = JSONObject().apply {
                        put("contents", JSONArray().put(JSONObject().put("parts", parts)))
                        if (genCfg != null && genCfg.length() > 0) {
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

            while ((initialQueue.isNotEmpty() || !discoveryAttempted) &&
                answer.isEmpty() &&
                !fatalKeyOrQuota &&
                !isActivityDestroyed &&
                System.currentTimeMillis() < overallDeadlineMs &&
                triedModels.size < 4
            ) {
                if (initialQueue.isEmpty()) {
                    discoveryAttempted = true
                    val discovered = HinataAiRouter.discoverAndCacheModelsBlocking(this@HinataCameraVisionActivity, apiKey, forceRefresh = true)
                    for (dm in discovered) {
                        if (dm !in triedModels && !HinataAiRouter.isOnCooldown(dm) && dm !in initialQueue) {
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

                var code = executeVisionAttempt(model, omitThinkingConfig = false, useJsonMime = isCalcMode)
                if (code == 400 && answer.isEmpty()) {
                    code = executeVisionAttempt(model, omitThinkingConfig = true, useJsonMime = false)
                }
                if (answer.isNotEmpty()) break

                val lowErr = "$lastApiStatus $lastApiErrorMsg".lowercase()
                when (code) {
                    404, 410 -> HinataAiRouter.markDeprecated(model)
                    401 -> fatalKeyOrQuota = true
                    403 -> {
                        if (lowErr.contains("api_key_invalid") || lowErr.contains("api key not valid") || lowErr.contains("suspended")) {
                            fatalKeyOrQuota = true
                        }
                    }
                    429 -> {
                        HinataAiRouter.markCooldown(model)
                        fatalKeyOrQuota = true
                    }
                    500, 502, 503, 504, -2 -> HinataAiRouter.markCooldown(model)
                }
            }

            if (answer.isNotEmpty() && usedModel.isNotEmpty()) {
                HinataAiRouter.recordWorkingModel(this@HinataCameraVisionActivity, usedModel)
            }

            var isErrorState = false
            if (answer.isEmpty()) {
                isErrorState = true
                answer = when {
                    lastHttpCode == 401 || lastHttpCode == 403 ->
                        "Gemini API key invalid ya blocked hai (HTTP $lastHttpCode)${if (lastApiErrorMsg.isNotEmpty()) ": ${lastApiErrorMsg.take(80)}" else ""} — Settings mein apni API key aur Gemini API access check karein."
                    lastHttpCode == 429 ->
                        "API quota limit hit ho gayi hai (HTTP 429) — thodi der baad try karein ya API quota check karein."
                    lastHttpCode == 503 ->
                        "Gemini server par abhi heavy load hai (HTTP 503) — kuch seconds baad dobara try karein."
                    lastHttpCode == 404 ->
                        "Lucy Camera model API key par available nahi mila (HTTP 404) — API key ya AI Studio access check karein."
                    lastHttpCode > 0 -> {
                        val hint = lastApiErrorMsg.take(90)
                        if (hint.isNotEmpty()) {
                            "Camera API error aaya (HTTP $lastHttpCode): $hint"
                        } else {
                            "Camera API se response nahi mila (HTTP $lastHttpCode) — API key/model check karein."
                        }
                    }
                    blockReason.isNotEmpty() ->
                        "Gemini safety filter ne response roka ($blockReason)."
                    sawNetworkError ->
                        "Internet slow ya offline lag raha hai — connection check karke dobara try karein."
                    else ->
                        "Response nahi aa saka — ek baar phir try karein."
                }
            }

            val elapsedSec = ((System.currentTimeMillis() - visionStartedMs).coerceAtLeast(100L) / 1000.0)
            var displayAnswer = CommandParser.normalizeDigitsToEnglish(answer)
            var speakAnswer = displayAnswer
            var isQrBlocked = displayAnswer.uppercase().startsWith("QR ALERT") ||
                displayAnswer.lowercase().contains("qr code scan nahi karti") ||
                displayAnswer.lowercase().contains("qr कोड स्कैन नहीं करती")

            if (!isErrorState && !isQrBlocked && isCalcMode && answer.isNotBlank()) {
                val speakAllRows = ALL_ROWS_TTS_RX.containsMatchIn(question)
                val calcOut = computeLedgerAmountsFromJson(answer, speakAllRows)
                if (calcOut.qrDetected) {
                    isQrBlocked = true
                    displayAnswer = "QR ALERT: सुरक्षा के लिए मैं QR कोड स्कैन नहीं करती — यह स्कैम या पेमेंट रिस्क हो सकता है!"
                    speakAnswer = displayAnswer
                } else if (calcOut.displayText.isNotEmpty()) {
                    displayAnswer = CommandParser.normalizeDigitsToEnglish(calcOut.displayText)
                    speakAnswer = CommandParser.normalizeDigitsToEnglish(calcOut.speakText)
                }
            }

            lastAnswer = displayAnswer
            memoryDb?.logDailyInteraction("Camera: " + displayAnswer.take(260))
            if (!isErrorState && !isQrBlocked && displayAnswer.isNotBlank()) {
                try {
                    val p = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
                    val histArr = try {
                        JSONArray(p.getString("pending_unified_history_v1", "[]") ?: "[]")
                    } catch (_: Exception) {
                        JSONArray()
                    }
                    histArr.put(JSONObject().apply {
                        put("q", CommandParser.normalizeDigitsToEnglish(question.ifBlank { "Lucy Camera Scan" }))
                        put("a", displayAnswer)
                        put("ts", System.currentTimeMillis())
                    })
                    val trimmedHist = JSONArray()
                    val startIdx = (histArr.length() - 12).coerceAtLeast(0)
                    for (hi in startIdx until histArr.length()) {
                        trimmedHist.put(histArr.opt(hi))
                    }
                    p.edit()
                        .putString("last_vision_summary", displayAnswer.replace(Regex("\\s+"), " ").trim().take(280))
                        .putLong("last_vision_at_ms", System.currentTimeMillis())
                        .putString("pending_unified_history_v1", trimmedHist.toString())
                        .apply()
                } catch (_: Exception) {}
            }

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
                resultText?.text = displayAnswer
                resultText?.post {
                    if (!isActivityDestroyed) {
                        voiceHelper?.speak(speakAnswer)
                    }
                }
            }
        }
    }

    private data class CameraCalcOutcome(
        val qrDetected: Boolean = false,
        val displayText: String = "",
        val speakText: String = ""
    )

    private fun tryComputeExactCameraCalculation(rawJsonResp: String): CameraCalcOutcome {
        val clean = CommandParser.normalizeDigitsToEnglish(
            rawJsonResp
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
        )
        val jsonStart = clean.indexOf('{')
        val jsonEnd = clean.lastIndexOf('}')
        if (jsonStart < 0 || jsonEnd <= jsonStart) return CameraCalcOutcome()
        val jsonSlice = clean.substring(jsonStart, jsonEnd + 1)
        return try {
            val root = JSONObject(jsonSlice)
            if (root.optBoolean("qr_detected", false)) {
                return CameraCalcOutcome(qrDetected = true)
            }
            val arr = root.optJSONArray("items") ?: return CameraCalcOutcome()
            if (arr.length() == 0) return CameraCalcOutcome()

            val parsedRows = mutableListOf<String>()
            var totalBd = java.math.BigDecimal.ZERO
            var validCount = 0
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val rawVal = obj.opt("value") ?: continue
                val bd: java.math.BigDecimal = when (rawVal) {
                    is Number -> try { java.math.BigDecimal(rawVal.toString()) } catch (_: Exception) { continue }
                    is String -> {
                        val numClean = rawVal.replace(",", "").replace(Regex("[^0-9.\\-]"), "").trim()
                        if (numClean.isEmpty()) continue
                        try { java.math.BigDecimal(numClean) } catch (_: Exception) { continue }
                    }
                    else -> continue
                }
                validCount++
                totalBd = totalBd.add(bd)
                val idxLabel = CommandParser.normalizeDigitsToEnglish(obj.optString("index", validCount.toString()).trim().ifEmpty { validCount.toString() })
                val itemLabel = CommandParser.normalizeDigitsToEnglish(obj.optString("label", "").trim())
                val formattedVal = formatIndianNumber(bd)
                if (itemLabel.isNotEmpty()) {
                    parsedRows.add("$idxLabel. $itemLabel: $formattedVal")
                } else {
                    parsedRows.add("$idxLabel. $formattedVal")
                }
            }
            if (validCount == 0) return CameraCalcOutcome()

            val formattedTotal = formatIndianNumber(totalBd)
            val unclearNote = CommandParser.normalizeDigitsToEnglish(root.optString("unclear_note", "").trim())
            val disp = buildString {
                append("Total: ").append(formattedTotal).append(" (").append(validCount).append(" items)\n\n")
                append(parsedRows.joinToString("\n"))
                if (unclearNote.isNotEmpty()) {
                    append("\n\nNote: ").append(unclearNote)
                }
            }
            val spk = "Total $formattedTotal hua hai, $validCount items ka."
            CameraCalcOutcome(qrDetected = false, displayText = disp, speakText = spk)
        } catch (_: Exception) {
            CameraCalcOutcome()
        }
    }

    private fun formatIndianNumber(rawBd: java.math.BigDecimal): String {
        val bd = rawBd.stripTrailingZeros()
        val isNeg = bd.signum() < 0
        val absBd = bd.abs()
        val plain = absBd.toPlainString()
        val dotIdx = plain.indexOf('.')
        val intPart = if (dotIdx >= 0) plain.substring(0, dotIdx) else plain
        val decPart = if (dotIdx >= 0) plain.substring(dotIdx) else ""
        val groupedInt = if (intPart.length <= 3) {
            intPart
        } else {
            val lastThree = intPart.substring(intPart.length - 3)
            val head = intPart.substring(0, intPart.length - 3)
            val sbHead = StringBuilder()
            var cnt = 0
            for (i in head.length - 1 downTo 0) {
                sbHead.append(head[i])
                cnt++
                if (cnt == 2 && i > 0) {
                    sbHead.append(',')
                    cnt = 0
                }
            }
            sbHead.reverse().append(',').append(lastThree).toString()
        }
        return (if (isNeg) "-" else "") + groupedInt + decPart
    }

    private data class LedgerCalcOutcome(
        val qrDetected: Boolean = false,
        val displayText: String = "",
        val speakText: String = ""
    )

    private fun parseLedgerNumber(rawVal: Any?): java.math.BigDecimal? {
        if (rawVal == null || rawVal == JSONObject.NULL) return null
        if (rawVal is Number) {
            val d = rawVal.toDouble()
            if (!d.isFinite()) return null
            return try {
                java.math.BigDecimal.valueOf(d)
            } catch (_: Exception) {
                null
            }
        }
        val clean = CommandParser.normalizeDigitsToEnglish(rawVal.toString())
            .replace(Regex("[^0-9.\\-]"), "")
            .trim()
        if (clean.isEmpty() || clean == "-" || clean == ".") return null
        return try {
            java.math.BigDecimal(clean)
        } catch (_: Exception) {
            null
        }
    }

    private fun formatIndianBigDecimal(bd: java.math.BigDecimal): String {
        if (bd.compareTo(java.math.BigDecimal.ZERO) == 0) return "0"
        val cleanBd = bd.stripTrailingZeros()
        val plain = if (cleanBd.scale() <= 0) {
            cleanBd.setScale(0, java.math.RoundingMode.UNNECESSARY).toPlainString()
        } else {
            cleanBd.toPlainString()
        }
        val isNeg = plain.startsWith("-")
        val unsigned = if (isNeg) plain.substring(1) else plain
        val dotIdx = unsigned.indexOf('.')
        val intPart = if (dotIdx >= 0) unsigned.substring(0, dotIdx) else unsigned
        val decPart = if (dotIdx >= 0) unsigned.substring(dotIdx) else ""
        val groupedInt = if (intPart.length <= 3) {
            intPart
        } else {
            val lastThree = intPart.substring(intPart.length - 3)
            val rest = intPart.substring(0, intPart.length - 3)
            val sbHead = StringBuilder()
            var cnt = 0
            for (i in rest.length - 1 downTo 0) {
                sbHead.append(rest[i])
                cnt++
                if (cnt == 2 && i > 0) {
                    sbHead.append(',')
                    cnt = 0
                }
            }
            sbHead.reverse().append(',').append(lastThree).toString()
        }
        return (if (isNeg) "-" else "") + groupedInt + decPart
    }

    private fun computeLedgerAmountsFromJson(rawJsonResp: String, speakAllRows: Boolean): LedgerCalcOutcome {
        val stripped = rawJsonResp.trim()
            .removePrefix("```json").removePrefix("```")
            .removeSuffix("```").trim()
        val start = stripped.indexOf('{')
        val end = stripped.lastIndexOf('}')
        if (start < 0 || end <= start) return LedgerCalcOutcome()
        val jsonSlice = stripped.substring(start, end + 1)
        return try {
            val root = JSONObject(jsonSlice)
            if (root.optBoolean("qr_detected", false)) {
                return LedgerCalcOutcome(qrDetected = true)
            }
            val unclearCount = root.optInt("unclear_count", 0).coerceAtLeast(0)
            val parsedAmounts = mutableListOf<java.math.BigDecimal>()

            val amountsArr = root.optJSONArray("amounts")
            if (amountsArr != null) {
                for (i in 0 until amountsArr.length()) {
                    val bd = parseLedgerNumber(amountsArr.opt(i)) ?: continue
                    if (bd.compareTo(java.math.BigDecimal.ZERO) > 0) {
                        parsedAmounts.add(bd)
                    }
                }
            } else {
                val itemsArr = root.optJSONArray("items") ?: return LedgerCalcOutcome()
                for (i in 0 until itemsArr.length()) {
                    val itemObj = itemsArr.optJSONObject(i) ?: continue
                    val bd = parseLedgerNumber(itemObj.opt("value")) ?: continue
                    if (bd.compareTo(java.math.BigDecimal.ZERO) > 0) {
                        parsedAmounts.add(bd)
                    }
                }
            }

            if (parsedAmounts.isEmpty()) return LedgerCalcOutcome()

            var sum = java.math.BigDecimal.ZERO
            for (amt in parsedAmounts) {
                sum = sum.add(amt)
            }
            val formattedTotal = formatIndianBigDecimal(sum)
            val dispSb = StringBuilder()
            dispSb.append("Total Amount: \u20B9").append(formattedTotal)
                .append(" (").append(parsedAmounts.size).append(" amounts)")
            if (unclearCount > 0) {
                dispSb.append("\nNote: ").append(unclearCount).append(" faint digit(s) detected — verify once.")
            }
            dispSb.append("\n\nExtracted Amounts:")
            for (i in parsedAmounts.indices) {
                dispSb.append('\n').append(i + 1).append(". \u20B9").append(formatIndianBigDecimal(parsedAmounts[i]))
            }
            val disp = CommandParser.normalizeDigitsToEnglish(dispSb.toString())
            val spk = if (speakAllRows) {
                val rowCsv = parsedAmounts.joinToString(", ") { formatIndianBigDecimal(it) }
                CommandParser.normalizeDigitsToEnglish(
                    "Total amount $formattedTotal rupaye hai. Amounts hain: $rowCsv."
                )
            } else {
                CommandParser.normalizeDigitsToEnglish("Total amount $formattedTotal rupaye hai.")
            }
            LedgerCalcOutcome(qrDetected = false, displayText = disp, speakText = spk)
        } catch (_: Exception) {
            LedgerCalcOutcome()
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
