package com.dongwonqcells.transportlog

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.*
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.net.URLConnection

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var cameraPhotoUri: Uri? = null
    private var lastBackPressTime = 0L

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null

        if (result.resultCode != Activity.RESULT_OK) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }

        val data = result.data
        val uris = mutableListOf<Uri>()
        if (data?.clipData != null) {
            val count = data.clipData!!.itemCount
            for (i in 0 until count) {
                uris.add(data.clipData!!.getItemAt(i).uri)
            }
        } else if (data?.data != null) {
            uris.add(data.data!!)
        } else if (cameraPhotoUri != null) {
            uris.add(cameraPhotoUri!!)
        }

        callback.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
        cameraPhotoUri = null
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(this, "카메라 권한이 거부되었습니다. 앨범에서 선택할 수 있습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 상단 상태바·하단 기본키 겹침 방지
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.WHITE
        window.navigationBarColor = Color.WHITE

        val rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
        }
        webView = WebView(this)
        rootContainer.addView(
            webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(rootContainer)

        WindowCompat.getInsetsController(window, rootContainer).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomPadding = if (ime.bottom > bars.bottom) ime.bottom else bars.bottom
            view.setPadding(bars.left, bars.top, bars.right, bottomPadding)
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(rootContainer)

        // 한글 파일명·하위 폴더까지 안정적으로 여는 커스텀 Asset 로더
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.PathHandler { path ->
                try {
                    val cleanPath = path.trimStart('/')
                    val stream = try {
                        assets.open(cleanPath)
                    } catch (_: Exception) {
                        assets.open(Uri.decode(cleanPath))
                    }
                    val mime = when {
                        cleanPath.endsWith(".html", true) || cleanPath.endsWith(".htm", true) -> "text/html"
                        cleanPath.endsWith(".js", true) -> "application/javascript"
                        cleanPath.endsWith(".css", true) -> "text/css"
                        cleanPath.endsWith(".json", true) -> "application/json"
                        cleanPath.endsWith(".png", true) -> "image/png"
                        cleanPath.endsWith(".jpg", true) || cleanPath.endsWith(".jpeg", true) -> "image/jpeg"
                        cleanPath.endsWith(".svg", true) -> "image/svg+xml"
                        else -> URLConnection.guessContentTypeFromName(cleanPath) ?: "application/octet-stream"
                    }
                    val encoding = if (
                        mime.startsWith("text/") ||
                        mime.contains("javascript") ||
                        mime.contains("json") ||
                        mime.contains("xml")
                    ) "UTF-8" else null
                    WebResourceResponse(mime, encoding, stream)
                } catch (_: Exception) {
                    null
                }
            })
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                val isCapture = fileChooserParams?.isCaptureEnabled == true
                val acceptTypes = fileChooserParams?.acceptTypes ?: arrayOf("*/*")
                val isImageOnly = acceptTypes.any { it.contains("image") }

                try {
                    if (isCapture && isImageOnly) {
                        if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA)
                            != PackageManager.PERMISSION_GRANTED
                        ) {
                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        }
                        val photoFile = createCameraTempFile()
                        cameraPhotoUri = FileProvider.getUriForFile(
                            this@MainActivity,
                            "${applicationContext.packageName}.fileprovider",
                            photoFile
                        )
                        val cameraIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                            putExtra(MediaStore.EXTRA_OUTPUT, cameraPhotoUri)
                            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                        }
                        fileChooserLauncher.launch(cameraIntent)
                        return true
                    }

                    val contentIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = if (isImageOnly) "image/*" else "*/*"
                        if (fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                    }

                    val chooser = Intent.createChooser(contentIntent, "파일 또는 사진 선택")
                    fileChooserLauncher.launch(chooser)
                    return true
                } catch (e: Exception) {
                    this@MainActivity.filePathCallback = null
                    Toast.makeText(this@MainActivity, "파일 선택기를 열 수 없습니다.", Toast.LENGTH_SHORT).show()
                    return false
                }
            }
        }

        // assets(하위 폴더 포함) 또는 res/raw에서 HTML 파일 자동 탐색 후 실행
        loadBundledHtmlApp()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("window.handleAndroidBack && window.handleAndroidBack()") { result ->
                    if (result != "true") {
                        val now = System.currentTimeMillis()
                        if (now - lastBackPressTime < 2000) {
                            finish()
                        } else {
                            lastBackPressTime = now
                            Toast.makeText(this@MainActivity, "한 번 더 누르면 앱이 종료됩니다.", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        })
    }

    private fun loadBundledHtmlApp() {
        val foundAsset = findHtmlInAssets("")
        if (foundAsset != null) {
            val uriBuilder = Uri.Builder()
                .scheme("https")
                .authority("appassets.androidplatform.net")
                .appendPath("assets")
            foundAsset.split("/").forEach { segment ->
                if (segment.isNotEmpty()) uriBuilder.appendPath(segment)
            }
            webView.loadUrl(uriBuilder.build().toString())
            return
        }

        val rawId = listOf("index", "app", "main")
            .map { resources.getIdentifier(it, "raw", packageName) }
            .firstOrNull { it != 0 } ?: 0
        if (rawId != 0) {
            val html = resources.openRawResource(rawId).bufferedReader(Charsets.UTF_8).use { it.readText() }
            webView.loadDataWithBaseURL("https://appassets.androidplatform.net/", html, "text/html", "UTF-8", null)
            return
        }

        val rootAssets = try { assets.list("")?.joinToString(", ") ?: "없음" } catch (_: Exception) { "없음" }
        val errHtml = """
            <html><body style="font-family:sans-serif;padding:24px;line-height:1.6;">
            <h3 style="color:#DC2626;">앱 화면 파일(index.html)을 찾을 수 없습니다</h3>
            <p>GitHub 저장소의 <b>app/src/main/assets/</b> 폴더에 <b>index.html</b> 파일을 넣어주세요.</p>
            <p style="font-size:13px;color:#64748B;">현재 assets 내용: $rootAssets</p>
            </body></html>
        """.trimIndent()
        webView.loadDataWithBaseURL(null, errHtml, "text/html", "UTF-8", null)
    }

    private fun findHtmlInAssets(dir: String): String? {
        val entries = try { assets.list(dir) ?: emptyArray() } catch (_: Exception) { emptyArray() }
        for (name in entries) {
            if (name.equals("index.html", ignoreCase = true)) {
                return if (dir.isEmpty()) name else "$dir/$name"
            }
        }
        for (name in entries) {
            if (name.endsWith(".html", ignoreCase = true) || name.endsWith(".htm", ignoreCase = true)) {
                return if (dir.isEmpty()) name else "$dir/$name"
            }
        }
        val skipDirs = setOf("webkit", "images", "sounds", "geoid_height_map", "dexopt")
        for (name in entries) {
            if (dir.isEmpty() && name in skipDirs) continue
            val subPath = if (dir.isEmpty()) name else "$dir/$name"
            val subEntries = try { assets.list(subPath) } catch (_: Exception) { null }
            if (subEntries != null && subEntries.isNotEmpty()) {
                val found = findHtmlInAssets(subPath)
                if (found != null) return found
            }
        }
        return null
    }

    private fun createCameraTempFile(): File {
        val dir = File(cacheDir, "camera").apply { if (!exists()) mkdirs() }
        return File(dir, "receipt_${System.currentTimeMillis()}.jpg")
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun shareFile(base64Data: String, fileName: String, mimeType: String, shareText: String) {
            runOnUiThread {
                try {
                    val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                    val dir = File(cacheDir, "exports").apply { if (!exists()) mkdirs() }
                    val outFile = File(dir, fileName)
                    FileOutputStream(outFile).use { it.write(bytes) }

                    val uri = FileProvider.getUriForFile(
                        this@MainActivity,
                        "${applicationContext.packageName}.fileprovider",
                        outFile
                    )
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = mimeType
                        putExtra(Intent.EXTRA_STREAM, uri)
                        if (shareText.isNotBlank()) putExtra(Intent.EXTRA_TEXT, shareText)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, "카카오톡 또는 다른 앱으로 공유"))
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "파일 공유 오류: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun shareMultipleImages(jsonArrayStr: String, shareText: String) {
            runOnUiThread {
                try {
                    val arr = JSONArray(jsonArrayStr)
                    val dir = File(cacheDir, "exports").apply { if (!exists()) mkdirs() }
                    val uris = ArrayList<Uri>()
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        val name = obj.optString("fileName", "receipt_${i + 1}.jpg")
                        val bytes = Base64.decode(obj.getString("base64"), Base64.DEFAULT)
                        val outFile = File(dir, name)
                        FileOutputStream(outFile).use { it.write(bytes) }
                        uris.add(
                            FileProvider.getUriForFile(
                                this@MainActivity,
                                "${applicationContext.packageName}.fileprovider",
                                outFile
                            )
                        )
                    }
                    val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = "image/jpeg"
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                        if (shareText.isNotBlank()) putExtra(Intent.EXTRA_TEXT, shareText)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, "영수증 사진 공유"))
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "사진 공유 오류: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun shareText(title: String, text: String) {
            runOnUiThread {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, title)
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                startActivity(Intent.createChooser(intent, "정산 요약 공유"))
            }
        }

        @JavascriptInterface
        fun saveFileToDownloads(base64Data: String, fileName: String, mimeType: String) {
            runOnUiThread {
                try {
                    val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val cv = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                            put(MediaStore.Downloads.MIME_TYPE, mimeType)
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                        val resolver = contentResolver
                        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                        if (uri != null) {
                            resolver.openOutputStream(uri)?.use { it.write(bytes) }
                            cv.clear()
                            cv.put(MediaStore.Downloads.IS_PENDING, 0)
                            resolver.update(uri, cv, null, null)
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                        val outFile = File(dlDir, fileName)
                        FileOutputStream(outFile).use { it.write(bytes) }
                    }
                    Toast.makeText(this@MainActivity, "다운로드 폴더에 저장되었습니다: $fileName", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "저장 오류: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
