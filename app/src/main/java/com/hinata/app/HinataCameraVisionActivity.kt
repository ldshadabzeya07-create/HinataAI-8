package com.hinata.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.speech.RecognizerIntent
import android.util.Base64
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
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
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Hinata Open-Ended Smart Lens / Third Eye (v30.0).
 * - Click ONE photo and ask about ANYTHING (objects, scenes, actions, handwriting, printed text,
 *   any language translation, math/code/homework, food, medicine, plants, electronics, gadgets, etc.)
 * - Supports follow-up questions (text OR voice) on the same captured photo!
 * - SINGLE HARD BLOCK: NEVER scans or decodes ANY QR code — immediately shows red Security Alert.
 */
class HinataCameraVisionActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_USER_QUESTION = "extra_user_question"
    }

    private var previewImg: ImageView? = null
    private var statusText: TextView? = null
    private var resultText: TextView? = null
    private var followUpInput: EditText? = null
    private var voiceHelper: HinataVoiceHelper? = null
    private var memoryDb: HinataMemoryDb? = null
    private var lastAnswer: String = ""
    private var userQuestion: String = ""
    private var currentPhotoFile: File? = null
    private var lastBitmap: Bitmap? = null
    private var lastPhotoBase64: String = ""
    @Volatile
    private var isActivityDestroyed: Boolean = false
    private val visionExecutor = Executors.newSingleThreadExecutor()

    private val requestCameraPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchCameraCapture()
        } else {
            val msg = "Camera permission nahi mili. Settings mein Camera allow karein."
            statusText?.text = "Permission Required"
            resultText?.text = msg
            voiceHelper?.speak(msg)
        }
    }

    private val captureFullPhotoLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { savedOk: Boolean ->
        val f = currentPhotoFile
        if (savedOk && f != null && f.exists() && f.length() > 100) {
            statusText?.text = "Photo process ho rahi hai..."
            visionExecutor.execute {
                val bmp = decodeScaledBitmap(f, 1440)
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
                        statusText?.text = "Photo cancel ho gayi"
                        resultText?.text = "Naya Scan dabayein ya band karein."
                    }
                }
            }
            return@registerForActivityResult
        }
        statusText?.text = "Photo cancel ho gayi"
        resultText?.text = "Naya Scan dabayein ya band karein."
    }

    private val captureFallbackPreview = registerForActivityResult(
        ActivityResultContracts.TakePicturePreview()
    ) { bitmap: Bitmap? ->
        if (bitmap == null) {
            statusText?.text = "Photo cancel ho gayi"
            resultText?.text = "Naya Scan dabayein ya band karein."
            return@registerForActivityResult
        }
        statusText?.text = "Photo process ho rahi hai..."
        visionExecutor.execute {
            val b64 = compressToBase64(bitmap)
            runOnUiThread {
                if (isActivityDestroyed) return@runOnUiThread
                setActivePhoto(bitmap, b64)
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
            analyzeWithThirdEye(spoken)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isActivityDestroyed = false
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

    private fun compressToBase64(bitmap: Bitmap): String {
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, baos)
        return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
    }

    private fun setActivePhoto(bitmap: Bitmap, preEncodedBase64: String? = null) {
        lastBitmap = bitmap
        previewImg?.setImageBitmap(bitmap)
        lastPhotoBase64 = preEncodedBase64 ?: compressToBase64(bitmap)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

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
            val longest = maxOf(raw.width, raw.height)
            if (longest > maxDim) {
                val ratio = maxDim.toFloat() / longest.toFloat()
                val scaled = Bitmap.createScaledBitmap(
                    raw,
                    (raw.width * ratio).toInt().coerceAtLeast(1),
                    (raw.height * ratio).toInt().coerceAtLeast(1),
                    true
                )
                if (scaled != raw) raw.recycle()
                scaled
            } else {
                raw
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F0A1E"))
            setPadding(dp(16), dp(24), dp(16), dp(16))
        }

        val header = TextView(this).apply {
            text = "👁️ Hinata Third-Eye Lens"
            textSize = 19f
            setTextColor(Color.parseColor("#E9D5FF"))
            setPadding(0, 0, 0, dp(3))
        }

        val status = TextView(this).apply {
            text = "Ek photo click karein — kuch bhi poochhein (QR Codes blocked)"
            textSize = 12.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, dp(10))
        }
        statusText = status

        val imgBg = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(Color.parseColor("#1A1330"))
            setStroke(dp(1), Color.parseColor("#7C3AED"))
        }

        val img = ImageView(this).apply {
            background = imgBg
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(210)
            ).apply {
                bottomMargin = dp(10)
            }
        }
        previewImg = img

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val resBox = TextView(this).apply {
            text = "Kisi bhi cheez ki photo lein — text, handwriting, language, object, scene, product, math ya gadget sab kuch yahan samjhaya jayega. Sirf QR code security ke liye block hai."
            textSize = 14.5f
            setLineSpacing(dp(4).toFloat(), 1f)
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.parseColor("#18112E"))
                setStroke(dp(1), Color.parseColor("#6D28D9"))
            }
        }
        resultText = resBox
        scroll.addView(resBox)

        // Follow-up question bar (ask anything else about the SAME photo)
        val askRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(2))
        }

        val input = EditText(this).apply {
            hint = "Is photo ke baare mein kuch aur poochhein..."
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.WHITE)
            textSize = 13.5f
            setSingleLine(true)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#1D1438"))
                setStroke(dp(1), Color.parseColor("#7C3AED"))
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                marginEnd = dp(6)
            }
        }
        followUpInput = input

        val micBtn = TextView(this).apply {
            text = "🎙️"
            textSize = 15f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#6D28D9"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                if (lastPhotoBase64.isEmpty()) {
                    statusText?.text = "Pehle photo click karein"
                    return@setOnClickListener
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

        val sendBtn = TextView(this).apply {
            text = "➤"
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#2563EB"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
            setOnClickListener {
                val q = input.text?.toString()?.trim().orEmpty()
                if (q.isNotEmpty() && lastPhotoBase64.isNotEmpty()) {
                    analyzeWithThirdEye(q)
                }
            }
        }

        askRow.addView(input)
        askRow.addView(micBtn)
        askRow.addView(sendBtn)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }

        fun makeBtn(label: String, colorHex: String, onClick: () -> Unit): Button {
            return Button(this).apply {
                text = label
                isAllCaps = false
                setTextColor(Color.WHITE)
                textSize = 12.5f
                background = GradientDrawable().apply {
                    cornerRadius = dp(20).toFloat()
                    setColor(Color.parseColor(colorHex))
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
                setOnClickListener { onClick() }
            }
        }

        btnRow.addView(makeBtn("📷 Naya Scan", "#6D28D9") { launchCameraCapture() })
        btnRow.addView(makeBtn("🔊 Suno", "#2563EB") {
            if (lastAnswer.isNotBlank()) voiceHelper?.speak(lastAnswer)
        })
        btnRow.addView(makeBtn("✕ Band", "#BE123C") {
            voiceHelper?.stop()
            finish()
        })

        root.addView(header)
        root.addView(status)
        root.addView(img)
        root.addView(scroll)
        root.addView(askRow)
        root.addView(btnRow)
        setContentView(root)
    }

    private fun launchCameraCapture() {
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
                statusText?.text = "Camera open nahi ho saka."
            }
        }
    }

    private fun analyzeWithThirdEye(question: String) {
        val prefs = getSharedPreferences("hinata_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("gemini_api_key", "")?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            val msg = "Gemini API key settings mein save karein taaki Hinata Third-Eye kaam kar sake."
            statusText?.text = "API Key Missing"
            resultText?.text = msg
            voiceHelper?.speak(msg)
            return
        }
        val b64 = lastPhotoBase64
        if (b64.isEmpty()) return

        statusText?.text = "Hinata Third-Eye dhyan se dekh rahi hai..."
        statusText?.setTextColor(Color.parseColor("#C4B5FD"))
        resultText?.text = if (question.isNotBlank()) "Sawaal samajh rahi hoon: $question..." else "Photo analyze kar rahi hoon..."

        visionExecutor.execute {
            if (isActivityDestroyed) return@execute
            val userLine = if (question.isNotBlank()) {
                "The user specifically asked: '$question'. Answer that directly and thoroughly using everything visible in the image."
            } else {
                "Give a clear, smart, complete breakdown of EVERYTHING important visible in this photo."
            }

            val prompt = "You are Hinata AI's Third-Eye Visual Assistant (full Google Lens-level general vision) on Android. " +
                "$userLine " +
                "ONLY ONE HARD SECURITY BLOCK: If there is ANY QR code anywhere in the photo (payment QR, UPI QR, website QR, reward/KYC/lottery QR, or unknown QR), " +
                "DO NOT decode, read, or output the QR contents or any link inside it. Immediately start your reply with: " +
                "'QR ALERT: Sir, security ke liye main QR code scan nahi karti — yeh scam ya payment risk ho sakta hai!' " +
                "For EVERYTHING ELSE (no restrictions — objects, scenes, people's actions, handwriting vs printed text, ANY language like English/Hindi/Nepali/Marathi/etc. with accurate translation, math/science/code problems, brands, labels, expiry dates only if clearly visible, plants, animals, clothes, gadgets, food, medicines, tools, colors, condition, practical uses, etc.), " +
                "answer accurately, honestly, and helpfully in clear Roman Hinglish starting with 'Ji Sir!' (NO markdown stars or bullet symbols). " +
                "If something tiny (like a blurry expiry date or unreadable word) is unclear, honestly say it is unclear and suggest a closer photo."

            val models = listOf("gemini-2.5-flash", "gemini-2.5-flash-lite")
            var answer = ""
            for (model in models) {
                try {
                    val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        setRequestProperty("Content-Type", "application/json")
                        connectTimeout = 8000
                        readTimeout = 22000
                        doOutput = true
                    }
                    val parts = JSONArray().apply {
                        put(JSONObject().put("text", prompt))
                        put(
                            JSONObject().put(
                                "inline_data",
                                JSONObject().apply {
                                    put("mime_type", "image/jpeg")
                                    put("data", b64)
                                }
                            )
                        )
                    }
                    val body = JSONObject().apply {
                        put("contents", JSONArray().put(JSONObject().put("parts", parts)))
                        put("generationConfig", JSONObject().apply {
                            put("temperature", 0.25)
                        })
                    }
                    OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
                    if (conn.responseCode in 200..299) {
                        val resp = conn.inputStream.bufferedReader().readText()
                        val txt = JSONObject(resp)
                            .optJSONArray("candidates")
                            ?.optJSONObject(0)
                            ?.optJSONObject("content")
                            ?.optJSONArray("parts")
                            ?.optJSONObject(0)
                            ?.optString("text", "")
                            ?.trim()
                            .orEmpty()
                        if (txt.isNotEmpty()) {
                            answer = txt
                            break
                        }
                    }
                } catch (_: Exception) {}
            }

            if (answer.isEmpty()) {
                answer = "Ji Sir! Photo saaf nahi dikh rahi ya network slow hai — ek baar aur try kar lijiye."
            }

            val isQrBlocked = answer.uppercase().startsWith("QR ALERT") || answer.lowercase().contains("qr code scan nahi karti")
            lastAnswer = answer
            memoryDb?.logDailyInteraction("Third-Eye: " + answer.take(180))
            HinataTaskNotifier.notifyTaskCompleted(
                this,
                question.ifEmpty { "Hinata Third-Eye Scan" },
                answer.take(220)
            )

            runOnUiThread {
                if (isActivityDestroyed) return@runOnUiThread
                if (isQrBlocked) {
                    statusText?.text = "⚠️ QR CODE BLOCKED — Security Alert"
                    statusText?.setTextColor(Color.parseColor("#FDA4AF"))
                    resultText?.background = GradientDrawable().apply {
                        cornerRadius = dp(16).toFloat()
                        setColor(Color.parseColor("#3B0A1A"))
                        setStroke(dp(2), Color.parseColor("#F43F5E"))
                    }
                } else {
                    statusText?.text = "✅ Third-Eye Ready — Kuch aur poochhein!"
                    statusText?.setTextColor(Color.parseColor("#86EFAC"))
                    resultText?.background = GradientDrawable().apply {
                        cornerRadius = dp(16).toFloat()
                        setColor(Color.parseColor("#18112E"))
                        setStroke(dp(1), Color.parseColor("#6D28D9"))
                    }
                }
                resultText?.text = answer
                voiceHelper?.speak(answer)
            }
        }
    }

    override fun onDestroy() {
        isActivityDestroyed = true
        try { visionExecutor.shutdownNow() } catch (_: Exception) {}
        try { currentPhotoFile?.delete() } catch (_: Exception) {}
        currentPhotoFile = null
        try { previewImg?.setImageDrawable(null) } catch (_: Exception) {}
        previewImg = null
        statusText = null
        resultText = null
        followUpInput = null
        lastBitmap = null
        lastPhotoBase64 = ""
        try { memoryDb?.close() } catch (_: Exception) {}
        memoryDb = null
        voiceHelper?.shutdown()
        voiceHelper = null
        super.onDestroy()
    }
}
