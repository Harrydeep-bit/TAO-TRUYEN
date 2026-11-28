package com.harrydeep.taotruyen

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var web: WebView
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsMissingData = false
    private var cameraUri: Uri? = null
    private var lastChunkIndex = -1
    private val bg = Executors.newCachedThreadPool()

    companion object {
        const val REQ_PICK = 11
        const val REQ_CAMERA = 12
        const val REQ_VOICE = 13
        const val MAX_SIDE = 1280
        const val THUMB_SIDE = 360
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#4A2FC4")

        web = WebView(this)
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webViewClient = WebViewClient()
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(Bridge(), "Android")
        web.loadUrl("file:///android_asset/index.html")

        initTts()
    }

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val r = tts?.setLanguage(Locale("vi", "VN")) ?: TextToSpeech.LANG_NOT_SUPPORTED
                ttsReady = r >= 0
                ttsMissingData = r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        val i = utteranceId?.removePrefix("c")?.toIntOrNull() ?: return
                        js("window.onSpeakProgress && onSpeakProgress($i)")
                    }

                    override fun onDone(utteranceId: String?) {
                        val i = utteranceId?.removePrefix("c")?.toIntOrNull() ?: return
                        if (i == lastChunkIndex) js("window.onSpeakDone && onSpeakDone()")
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        js("window.onSpeakDone && onSpeakDone()")
                    }
                })
            }
        }
    }

    private fun js(code: String) {
        runOnUiThread { web.evaluateJavascript(code, null) }
    }

    private fun toast(msg: String) {
        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    }

    // ---------------- Images ----------------

    private fun loadBitmap(uri: Uri, maxSide: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        var sample = 1
        while (opts.outWidth / (sample * 2) >= maxSide || opts.outHeight / (sample * 2) >= maxSide) sample *= 2
        val opts2 = BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts2) } ?: return null

        // rotate by EXIF
        try {
            val orientation = contentResolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } ?: ExifInterface.ORIENTATION_NORMAL
            val deg = when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (deg != 0f) {
                val m = Matrix().apply { postRotate(deg) }
                bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            }
        } catch (ignored: Exception) {
        }

        val scale = maxSide.toFloat() / maxOf(bmp.width, bmp.height)
        if (scale < 1f) {
            bmp = Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
        }
        return bmp
    }

    private fun toB64(bmp: Bitmap, quality: Int): String {
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun processImages(uris: List<Uri>) {
        bg.execute {
            val arr = JSONArray()
            for (u in uris) {
                try {
                    val big = loadBitmap(u, MAX_SIDE) ?: continue
                    val scale = THUMB_SIDE.toFloat() / maxOf(big.width, big.height)
                    val small = if (scale < 1f) Bitmap.createScaledBitmap(big, (big.width * scale).toInt().coerceAtLeast(1), (big.height * scale).toInt().coerceAtLeast(1), true) else big
                    arr.put(JSONObject().put("data", toB64(big, 85)).put("thumb", toB64(small, 75)))
                } catch (e: Exception) {
                    toast("Không đọc được một ảnh: ${e.message}")
                }
            }
            js("window.onImages && onImages(${arr})")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_PICK -> if (resultCode == RESULT_OK && data != null) {
                val list = mutableListOf<Uri>()
                val clip = data.clipData
                if (clip != null) {
                    for (i in 0 until clip.itemCount) list.add(clip.getItemAt(i).uri)
                } else data.data?.let { list.add(it) }
                if (list.isNotEmpty()) processImages(list.take(4))
            }
            REQ_CAMERA -> {
                val u = cameraUri
                if (resultCode == RESULT_OK && u != null) processImages(listOf(u))
                else if (u != null) try { contentResolver.delete(u, null, null) } catch (ignored: Exception) {}
                cameraUri = null
            }
            REQ_VOICE -> if (resultCode == RESULT_OK && data != null) {
                val res = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                val text = res?.firstOrNull() ?: ""
                if (text.isNotEmpty()) js("window.onVoice && onVoice(${JSONObject.quote(text)})")
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("window.handleBack ? handleBack() : false") { r ->
            if (r != "true") finish()
        }
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        bg.shutdown()
        super.onDestroy()
    }

    // ---------------- AI calls ----------------

    private fun httpPost(url: String, headers: Map<String, String>, body: String): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 30000
        c.readTimeout = 180000
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        c.disconnect()
        return Pair(code, text)
    }

    private fun apiError(code: Int, text: String): String {
        val msg = try {
            JSONObject(text).optJSONObject("error")?.optString("message") ?: text
        } catch (ignored: Exception) { text }
        return when (code) {
            400 -> if (msg.contains("API key", true)) "API key không đúng. Anh kiểm tra lại trong Cài đặt." else "Yêu cầu bị từ chối: $msg"
            401, 403 -> "API key không đúng hoặc chưa được cấp quyền. ($msg)"
            404 -> "Không tìm thấy model. ($msg)"
            429 -> "Đã dùng hết lượt miễn phí tạm thời. Anh đợi khoảng 1 phút rồi thử lại. ($msg)"
            500, 502, 503, 529 -> "Máy chủ AI đang bận. Anh thử lại sau ít phút."
            else -> "Lỗi $code: $msg"
        }
    }

    private fun callGemini(key: String, model: String, prompt: String, images: JSONArray): String {
        val parts = JSONArray()
        for (i in 0 until images.length()) {
            parts.put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", images.getString(i))))
        }
        parts.put(JSONObject().put("text", prompt))
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", JSONObject().put("temperature", 0.95))
            .toString()

        val models = listOf(model.trim(), "gemini-flash-latest", "gemini-2.5-flash").filter { it.isNotEmpty() }.distinct()
        var lastErr = ""
        for (m in models) {
            val (code, text) = httpPost(
                "https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent",
                mapOf("x-goog-api-key" to key), body
            )
            if (code == 404) { lastErr = apiError(code, text); continue }
            if (code !in 200..299) throw Exception(apiError(code, text))
            val j = JSONObject(text)
            val cands = j.optJSONArray("candidates")
            if (cands == null || cands.length() == 0) {
                val reason = j.optJSONObject("promptFeedback")?.optString("blockReason") ?: ""
                throw Exception("AI không viết được truyện này" + (if (reason.isNotEmpty()) " (lý do: $reason)" else "") + ". Anh thử đổi mô tả hoặc ảnh khác.")
            }
            val c0 = cands.getJSONObject(0)
            val ps = c0.optJSONObject("content")?.optJSONArray("parts")
            val sb = StringBuilder()
            if (ps != null) for (i in 0 until ps.length()) {
                val p = ps.getJSONObject(i)
                if (p.optBoolean("thought", false)) continue
                sb.append(p.optString("text", ""))
            }
            if (sb.isBlank()) throw Exception("AI trả về nội dung trống (${c0.optString("finishReason")}). Anh thử lại.")
            return sb.toString()
        }
        throw Exception(lastErr.ifEmpty { "Không tìm thấy model Gemini phù hợp." })
    }

    private fun callClaude(key: String, model: String, prompt: String, images: JSONArray): String {
        val content = JSONArray()
        for (i in 0 until images.length()) {
            content.put(
                JSONObject().put("type", "image").put(
                    "source", JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", images.getString(i))
                )
            )
        }
        content.put(JSONObject().put("type", "text").put("text", prompt))
        val body = JSONObject()
            .put("model", model.ifBlank { "claude-sonnet-5-5" })
            .put("max_tokens", 8000)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
            .toString()
        val (code, text) = httpPost(
            "https://api.anthropic.com/v1/messages",
            mapOf("x-api-key" to key, "anthropic-version" to "2023-06-01"), body
        )
        if (code !in 200..299) throw Exception(apiError(code, text))
        val arr = JSONObject(text).optJSONArray("content") ?: throw Exception("Claude trả về nội dung trống.")
        val sb = StringBuilder()
        for (i in 0 until arr.length()) {
            val b = arr.getJSONObject(i)
            if (b.optString("type") == "text") sb.append(b.optString("text"))
        }
        if (sb.isBlank()) throw Exception("Claude trả về nội dung trống.")
        return sb.toString()
    }

    // ---------------- Storage ----------------

    private fun storiesFile() = File(filesDir, "stories.json")
    private fun prefs() = getSharedPreferences("taotruyen", Context.MODE_PRIVATE)

    // ---------------- JS bridge ----------------

    inner class Bridge {

        @JavascriptInterface
        fun pickImages() = runOnUiThread {
            val i = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent.createChooser(i, "Chọn ảnh"), REQ_PICK)
            } catch (e: ActivityNotFoundException) {
                toast("Không mở được thư viện ảnh")
            }
        }

        @JavascriptInterface
        fun takePhoto() = runOnUiThread {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "TaoTruyen_${System.currentTimeMillis()}.jpg")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/TaoTruyen")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw Exception("không tạo được file ảnh")
                cameraUri = uri
                val i = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                    putExtra(MediaStore.EXTRA_OUTPUT, uri)
                    addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                }
                @Suppress("DEPRECATION")
                startActivityForResult(i, REQ_CAMERA)
            } catch (e: Exception) {
                toast("Không mở được máy ảnh: ${e.message}")
            }
        }

        @JavascriptInterface
        fun startVoice() = runOnUiThread {
            val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "vi-VN")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Anh nói nội dung câu chuyện…")
            }
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(i, REQ_VOICE)
            } catch (e: ActivityNotFoundException) {
                toast("Máy chưa có chức năng nhận giọng nói (cần ứng dụng Google)")
            }
        }

        @JavascriptInterface
        fun ttsStatus(): String = when {
            ttsReady -> "ok"
            ttsMissingData -> "missing"
            else -> "loading"
        }

        @JavascriptInterface
        fun installVoice() = runOnUiThread {
            try {
                startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
            } catch (e: Exception) {
                toast("Anh vào Cài đặt > Ngôn ngữ > Chuyển văn bản thành giọng nói để cài giọng tiếng Việt")
            }
        }

        /** chunksJson: JSON array of strings */
        @JavascriptInterface
        fun speak(chunksJson: String, startIndex: Int, rate: Float) {
            val t = tts ?: return
            if (!ttsReady) { toast("Giọng đọc tiếng Việt chưa sẵn sàng"); return }
            val arr = JSONArray(chunksJson)
            t.stop()
            t.setSpeechRate(rate)
            lastChunkIndex = arr.length() - 1
            val max = TextToSpeech.getMaxSpeechInputLength() - 10
            for (i in startIndex until arr.length()) {
                var s = arr.getString(i)
                if (s.length > max) s = s.substring(0, max)
                t.speak(s, TextToSpeech.QUEUE_ADD, null, "c$i")
            }
        }

        @JavascriptInterface
        fun stopSpeak() {
            tts?.stop()
        }

        @JavascriptInterface
        fun generate(reqJson: String, cbId: String) {
            bg.execute {
                try {
                    val req = JSONObject(reqJson)
                    val provider = req.optString("provider", "gemini")
                    val key = req.optString("key").trim()
                    if (key.isEmpty()) throw Exception("Anh chưa nhập API key. Vào tab Cài đặt để nhập.")
                    val images = req.optJSONArray("images") ?: JSONArray()
                    val prompt = req.getString("prompt")
                    val model = req.optString("model")
                    val text = if (provider == "claude") callClaude(key, model, prompt, images)
                    else callGemini(key, model, prompt, images)
                    js("onGenResult(${JSONObject.quote(cbId)}, true, ${JSONObject.quote(text)})")
                } catch (e: java.net.UnknownHostException) {
                    js("onGenResult(${JSONObject.quote(cbId)}, false, ${JSONObject.quote("Không có mạng. Anh kiểm tra wifi hoặc 4G.")})")
                } catch (e: java.net.SocketTimeoutException) {
                    js("onGenResult(${JSONObject.quote(cbId)}, false, ${JSONObject.quote("Chờ quá lâu không thấy trả lời. Anh thử lại.")})")
                } catch (e: Exception) {
                    js("onGenResult(${JSONObject.quote(cbId)}, false, ${JSONObject.quote(e.message ?: e.toString())})")
                }
            }
        }

        @JavascriptInterface
        fun loadStories(): String = try {
            val f = storiesFile()
            if (f.exists()) f.readText(Charsets.UTF_8) else "[]"
        } catch (ignored: Exception) { "[]" }

        @JavascriptInterface
        fun saveStories(json: String) {
            try {
                val f = storiesFile()
                val tmp = File(filesDir, "stories.tmp")
                tmp.writeText(json, Charsets.UTF_8)
                if (!tmp.renameTo(f)) { f.writeText(json, Charsets.UTF_8); tmp.delete() }
            } catch (e: Exception) {
                toast("Không lưu được truyện: ${e.message}")
            }
        }

        @JavascriptInterface
        fun getSettings(): String = prefs().getString("settings", "{}") ?: "{}"

        @JavascriptInterface
        fun saveSettings(json: String) {
            prefs().edit().putString("settings", json).apply()
        }

        @JavascriptInterface
        fun showToast(msg: String) = toast(msg)

        @JavascriptInterface
        fun copy(text: String) = runOnUiThread {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("truyen", text))
            Toast.makeText(this@MainActivity, "Đã sao chép truyện", Toast.LENGTH_SHORT).show()
        }

        @JavascriptInterface
        fun share(text: String) = runOnUiThread {
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(i, "Chia sẻ truyện"))
        }

        @JavascriptInterface
        fun openUrl(url: String) = runOnUiThread {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (e: Exception) {
                toast("Không mở được trang web")
            }
        }
    }
}
