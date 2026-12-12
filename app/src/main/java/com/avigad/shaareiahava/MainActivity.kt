package com.avigad.shaareiahava

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.MediaStore
import org.json.JSONObject
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import java.io.File

/**
 * Thin native shell around the web app on GitHub Pages, so design and wording updates arrive without
 * reinstalling. A copy bundled in the APK is used when the site can't be reached.
 * The `Android` bridge saves / shares the generated PDFs and keeps the settings on the phone.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        const val REMOTE_URL = "https://avigadyair.github.io/shaarei-ahava/index.html"
        const val LOCAL_URL = "https://appassets.androidplatform.net/assets/web/index.html"
        private val ALLOWED_HOSTS = setOf("avigadyair.github.io", "appassets.androidplatform.net")
    }

    private lateinit var web: WebView
    private val main = Handler(Looper.getMainLooper())
    private var usingLocal = false
    private var remoteLoaded = false
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        fileCallback?.onReceiveValue(if (uris.isNullOrEmpty()) null else uris.toTypedArray())
        fileCallback = null
    }

    private var pickKind = "pay"
    private val contactPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val uri = r.data?.data
        if (r.resultCode != RESULT_OK || uri == null) return@registerForActivityResult
        try {
            contentResolver.query(uri, arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val name = c.getString(0) ?: ""
                    val phone = c.getString(1) ?: ""
                    web.evaluateJavascript("window.onContact && window.onContact(${JSONObject.quote(pickKind)},${JSONObject.quote(name)},${JSONObject.quote(phone)})", null)
                }
            }
        } catch (_: Exception) { toast("לא הצלחתי לקרוא את איש הקשר") }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#EFE9DF"))
        setContentView(web)

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
        }
        web.addJavascriptInterface(Bridge(), "Android")

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                val types = params.acceptTypes.flatMap { it.split(",") }.map { it.trim() }.filter { it.isNotEmpty() }
                picker.launch(if (types.isEmpty()) arrayOf("*/*") else types.toTypedArray())
                return true
            }
        }

        web.webViewClient = object : WebViewClientCompat() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                assetLoader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host ?: return true
                if (host in ALLOWED_HOSTS) return false
                try { startActivity(Intent(Intent.ACTION_VIEW, request.url)) } catch (_: ActivityNotFoundException) {}
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (!usingLocal && url.startsWith(REMOTE_URL.substringBefore("index.html"))) {
                    // a filter or captive portal may answer with its own page: make sure our app really loaded
                    view.evaluateJavascript("typeof window.SHA_APP") { r ->
                        if (r == null || r.contains("undefined")) loadLocal() else remoteLoaded = true
                    }
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: androidx.webkit.WebResourceErrorCompat) {
                if (request.isForMainFrame && !usingLocal) loadLocal()
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                if (request.isForMainFrame && !usingLocal) loadLocal()
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            // אחרי מעבר לעותק המובנה (אין רשת) ההיסטוריה מכילה את דף השגיאה — יוצאים במקום לחזור אליו
            override fun handleOnBackPressed() { if (!usingLocal && web.canGoBack()) web.goBack() else finish() }
        })

        web.loadUrl(REMOTE_URL + "?t=" + (System.currentTimeMillis() / 60000))
        main.postDelayed({ if (!remoteLoaded && !usingLocal) loadLocal() }, 12000)
    }

    private fun loadLocal() {
        if (usingLocal) return
        usingLocal = true
        web.stopLoading()
        web.loadUrl(LOCAL_URL)
    }

    private fun cleanName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|]"), " ").trim().ifEmpty { "מסמך.pdf" }

    private fun toast(t: String) = main.post { Toast.makeText(this, t, Toast.LENGTH_LONG).show() }

    inner class Bridge {
        private val prefs = getSharedPreferences("sha", MODE_PRIVATE)

        @JavascriptInterface fun getItem(key: String): String? = prefs.getString(key, null)
        @JavascriptInterface fun setItem(key: String, value: String) { prefs.edit().putString(key, value).apply() }

        /** Saves a file to Downloads › שערי אהבה and opens it. */
        @JavascriptInterface
        fun saveFile(b64: String, name: String, mime: String) {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            val file = cleanName(name)
            try {
                val uri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, file)
                        put(MediaStore.Downloads.MIME_TYPE, mime)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/שערי אהבה")
                    }
                    val u = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("no uri")
                    contentResolver.openOutputStream(u)!!.use { it.write(bytes) }
                    u
                } else {
                    val dir = File(getExternalFilesDir(null), "docs").apply { mkdirs() }
                    val f = File(dir, file).apply { writeBytes(bytes) }
                    FileProvider.getUriForFile(this@MainActivity, "$packageName.files", f)
                }
                // באנדרואיד 8-9 הקובץ נשמר בתיקייה של האפליקציה, לא בהורדות
                toast(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "נשמר בהורדות › שערי אהבה" else "הקובץ נפתח. כדי לשמור עותק קבוע – ׳שיתוף׳ ושמירה")
                openFile(uri, mime)
            } catch (e: Exception) {
                toast("השמירה נכשלה – נסי ׳שיתוף׳ במקום")
            }
        }

        /** Opens the phone's contact list; the choice comes back to window.onContact(kind, name, phone). */
        @JavascriptInterface
        fun pickContact(kind: String) {
            pickKind = kind
            main.post {
                try { contactPicker.launch(Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI)) }
                catch (_: ActivityNotFoundException) { toast("לא נמצאה אפליקציית אנשי קשר") }
            }
        }

        /** Sends the PDF straight to a WhatsApp chat with this number (international digits, e.g. 9725...). */
        @JavascriptInterface
        fun sendWhatsApp(b64: String, name: String, phone: String, text: String) {
            val uri = cacheFile(b64, name)
            val base = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, text)
                putExtra("jid", "$phone@s.whatsapp.net")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            main.post {
                for (pkg in listOf("com.whatsapp", "com.whatsapp.w4b")) {
                    try { startActivity(Intent(base).setPackage(pkg)); return@post } catch (_: ActivityNotFoundException) {}
                }
                startActivity(Intent.createChooser(base, "שליחה"))
            }
        }

        /** Opens an email app with the address, subject, text and the PDF attached. */
        @JavascriptInterface
        fun sendEmail(b64: String, name: String, email: String, subject: String, text: String) {
            val uri = cacheFile(b64, name)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_EMAIL, arrayOf(email))
                putExtra(Intent.EXTRA_SUBJECT, subject)
                putExtra(Intent.EXTRA_TEXT, text)
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                selector = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
            }
            main.post {
                try { startActivity(Intent.createChooser(send, "שליחה במייל")) }
                catch (_: ActivityNotFoundException) { toast("לא נמצאה אפליקציית מייל") }
            }
        }

        /** Opens the share sheet (WhatsApp, mail, Drive…) with the file attached. */
        @JavascriptInterface
        fun shareFile(b64: String, name: String, mime: String) {
            val uri = cacheFile(b64, name)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            main.post { startActivity(Intent.createChooser(send, "שיתוף")) }
        }
    }

    private fun cacheFile(b64: String, name: String): Uri {
        val dir = File(cacheDir, "pdf").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val f = File(dir, cleanName(name)).apply { writeBytes(Base64.decode(b64, Base64.DEFAULT)) }
        return FileProvider.getUriForFile(this, "$packageName.files", f)
    }

    private fun openFile(uri: Uri, mime: String) {
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        main.post { try { startActivity(view) } catch (_: ActivityNotFoundException) {} }
    }
}
