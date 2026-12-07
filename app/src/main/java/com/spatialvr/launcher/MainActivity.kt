package com.spatialvr.launcher

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebViewClient
import android.view.View
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class MainActivity : AppCompatActivity(), SensorEventListener {

    companion object {
        // HD-разрешение 3D-браузера для чёткого Google и YouTube
        private const val BROWSER_W = 1280
        private const val BROWSER_H = 720
    }

    private lateinit var webView: WebView
    private lateinit var browserWebView: WebView
    private lateinit var envSetupManager: EnvSetupManager
    private lateinit var appCatalog: AppCatalogManager
    private lateinit var apkPatcher: ApkPatcherManager
    private lateinit var gameStore: GameStoreManager
    private lateinit var gameWebView: WebView
    private var xrBridgeJsCache: String = ""
    private lateinit var handTracker: SpatialHandTracker
    private lateinit var phoneSensorManager: SensorManager

    private var headSensor: Sensor? = null
    private var gamepadGyroManager: SensorManager? = null
    private var gamepadGyro: Sensor? = null

    private val rawRotMat = FloatArray(16)
    private val remappedMat = FloatArray(16)
    private val glCamMat = FloatArray(9)

    private var padGyroX = 0f
    private var padGyroY = 0f
    private var padGyroZ = 0f
    private var lastSensorPushMs = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var browserCaptureBitmap: Bitmap? = null
    private var browserCaptureCanvas: Canvas? = null
    @Volatile private var isBrowserStreaming = false
    @Volatile private var isEncodingFrame = false

    @Volatile private var isRemapListening = false
    private var pendingSetupAfterPermission = false

    private val browserCaptureRunnable = object : Runnable {
        override fun run() {
            if (!isBrowserStreaming) return
            captureBrowserFrame()
            mainHandler.postDelayed(this, 90L)
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (pendingSetupAfterPermission) {
            pendingSetupAfterPermission = false
            runEnvironmentSetup(cameraGranted = granted)
        }
    }

    private val webZipPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            lifecycleScope.launch {
                val res = gameStore.importLocalWebZip(uri) { pct, stage ->
                    val s = stage.replace("'", "")
                    runOnUiThread { webView.evaluateJavascript("window.onStoreProgress && window.onStoreProgress($pct, '$s');", null) }
                }
                runOnUiThread {
                    if (res.isSuccess) {
                        val listJson = gameStore.getInstalledStoreGamesJson()
                        webView.evaluateJavascript("window.onStoreInstalledList && window.onStoreInstalledList($listJson);", null)
                        webView.evaluateJavascript("window.onStoreDone && window.onStoreDone(true);", null)
                    } else {
                        val err = (res.exceptionOrNull()?.message ?: "Ошибка импорта").replace("'", "")
                        webView.evaluateJavascript("window.onStoreError && window.onStoreError('$err');", null)
                    }
                }
            }
        }
    }

    private val apkPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            lifecycleScope.launch {
                try {
                    val info = apkPatcher.inspectApkUri(uri)
                    runOnUiThread {
                        webView.evaluateJavascript("window.onApkInspected && window.onApkInspected($info);", null)
                    }
                } catch (e: Exception) {
                    val err = (e.message ?: "Ошибка чтения APK").replace("'", "")
                    runOnUiThread {
                        webView.evaluateJavascript("window.onPatchError && window.onPatchError('$err');", null)
                    }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT

        envSetupManager = EnvSetupManager(this)
        appCatalog = AppCatalogManager(this)
        apkPatcher = ApkPatcherManager(this)
        gameStore = GameStoreManager(this)
        xrBridgeJsCache = try { assets.open("www/spatial_xr_bridge.js").bufferedReader().use { it.readText() } } catch (_: Exception) { "" }
        phoneSensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        headSensor = phoneSensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: phoneSensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

        val root = FrameLayout(this)

        // 1) Скрытый HD-браузер (десктоп/планшетный вид 1280x720)
        browserWebView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(BROWSER_W, BROWSER_H)
            isFocusable = false
            isFocusableInTouchMode = false
            translationX = -4000f
            setInitialScale(100)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            // Планшетный/десктопный User-Agent, чтобы YouTube и Google не растягивались на пол-экрана
            settings.userAgentString =
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    val safeUrl = (url ?: "").replace("'", "")
                    webView.post {
                        webView.evaluateJavascript("window.on3DBrowserUrl && window.on3DBrowserUrl('$safeUrl');", null)
                    }
                    // Проверяем, есть ли на открытом сайте WebXR / Unity WebGL / A-Frame VR-контент
                    view?.evaluateJavascript(
                        "(function(){return !!(document.querySelector('a-scene')||document.querySelector('canvas#unity-canvas')||window.createUnityInstance||document.body.innerText.match(/Enter VR|WebXR|VR Mode/i));})();"
                    ) { res ->
                        val isVrSite = (res == "true")
                        webView.post {
                            webView.evaluateJavascript("window.on3DBrowserVrDetected && window.on3DBrowserVrDetected($isVrSite);", null)
                        }
                    }
                }
            }
            webChromeClient = WebChromeClient()
        }
        browserCaptureBitmap = Bitmap.createBitmap(BROWSER_W, BROWSER_H, Bitmap.Config.ARGB_8888)
        browserCaptureCanvas = Canvas(browserCaptureBitmap!!)
        root.addView(browserWebView)

        // 2) Основной слой WebGL 3D-комнаты и лаунчера
        webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            addJavascriptInterface(NativeBridge(), "NativeBridge")
        }
        root.addView(webView)

        // 3) Выделенный полноэкранный WebView для запуска WebGL / Unity WebGL (.unityweb) игр из Магазина
        gameWebView = WebView(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val uri = request?.url ?: return null
                    return gameStore.interceptGameRequest(uri) ?: super.shouldInterceptRequest(view, request)
                }
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    if (xrBridgeJsCache.isNotEmpty()) view?.evaluateJavascript(xrBridgeJsCache, null)
                }
                override fun onPageFinished(view: WebView?, url: String?) {
                    if (xrBridgeJsCache.isNotEmpty()) view?.evaluateJavascript(xrBridgeJsCache, null)
                }
            }
            webChromeClient = WebChromeClient()
            addJavascriptInterface(object {
                @JavascriptInterface
                fun closeGame() {
                    runOnUiThread {
                        gameWebView.loadUrl("about:blank")
                        gameWebView.visibility = View.GONE
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                        applyFullscreen(false)
                    }
                }
            }, "SpatialGameBridge")
        }
        root.addView(gameWebView)
        setContentView(root)

        handTracker = SpatialHandTracker(this, this) { handsJson ->
            runOnUiThread {
                if (gameWebView.visibility == View.VISIBLE) {
                    gameWebView.evaluateJavascript("window.onSpatialGameHands && window.onSpatialGameHands($handsJson);", null)
                } else {
                    webView.evaluateJavascript("window.onNativeHands && window.onNativeHands($handsJson);", null)
                }
            }
        }

        attachGamepadGyroIfAvailable()
        browserWebView.loadUrl("https://www.google.com")
        webView.loadUrl("file:///android_asset/www/index.html")
    }

    private fun captureBrowserFrame() {
        if (isEncodingFrame) return
        val bmp = browserCaptureBitmap ?: return
        val canvas = browserCaptureCanvas ?: return
        try {
            canvas.save()
            canvas.translate(-browserWebView.scrollX.toFloat(), -browserWebView.scrollY.toFloat())
            browserWebView.draw(canvas)
            canvas.restore()

            val copy = bmp.copy(Bitmap.Config.ARGB_8888, false)
            isEncodingFrame = true
            lifecycleScope.launch(Dispatchers.Default) {
                try {
                    val baos = ByteArrayOutputStream()
                    // Высокое качество 82% для чёткого текста и видео
                    copy.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                    copy.recycle()
                    val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                    withContext(Dispatchers.Main) {
                        if (isBrowserStreaming) {
                            webView.evaluateJavascript(
                                "window.on3DBrowserFrame && window.on3DBrowserFrame('data:image/jpeg;base64,$b64');",
                                null
                            )
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    isEncodingFrame = false
                }
            }
        } catch (_: Exception) {
            isEncodingFrame = false
        }
    }

    private fun applyFullscreen(enabled: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(window, !enabled)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (enabled) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun attachGamepadGyroIfAvailable() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        for (id in InputDevice.getDeviceIds()) {
            val dev = InputDevice.getDevice(id) ?: continue
            val isGamepad = (dev.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (dev.sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
            if (!isGamepad) continue

            val sm = dev.sensorManager
            val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            if (gyro != null) {
                gamepadGyroManager?.unregisterListener(this)
                gamepadGyroManager = sm
                gamepadGyro = gyro
                sm.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME)
                break
            }
        }
    }

    override fun onResume() {
        super.onResume()
        headSensor?.let {
            phoneSensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
        }
        attachGamepadGyroIfAvailable()
    }

    override fun onPause() {
        super.onPause()
        isBrowserStreaming = false
        mainHandler.removeCallbacks(browserCaptureRunnable)
        phoneSensorManager.unregisterListener(this)
        gamepadGyroManager?.unregisterListener(this)
        handTracker.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        isBrowserStreaming = false
        mainHandler.removeCallbacks(browserCaptureRunnable)
        handTracker.release()
        browserCaptureBitmap?.recycle()
    }

    @Suppress("DEPRECATION")
    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rawRotMat, event.values)
                val rot = windowManager.defaultDisplay.rotation
                when (rot) {
                    Surface.ROTATION_90 -> SensorManager.remapCoordinateSystem(
                        rawRotMat, SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X, remappedMat
                    )
                    Surface.ROTATION_270 -> SensorManager.remapCoordinateSystem(
                        rawRotMat, SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X, remappedMat
                    )
                    else -> System.arraycopy(rawRotMat, 0, remappedMat, 0, 16)
                }
                glCamMat[0] = remappedMat[0];  glCamMat[1] = remappedMat[1];  glCamMat[2] = remappedMat[2]
                glCamMat[3] = remappedMat[8];  glCamMat[4] = remappedMat[9];  glCamMat[5] = remappedMat[10]
                glCamMat[6] = -remappedMat[4]; glCamMat[7] = -remappedMat[5]; glCamMat[8] = -remappedMat[6]
            }
            Sensor.TYPE_GYROSCOPE -> {
                padGyroX = event.values[0]
                padGyroY = event.values[1]
                padGyroZ = event.values[2]
            }
        }

        val now = System.currentTimeMillis()
        if (now - lastSensorPushMs >= 16L) {
            lastSensorPushMs = now
            val matArr = "[${glCamMat[0]},${glCamMat[1]},${glCamMat[2]},${glCamMat[3]},${glCamMat[4]},${glCamMat[5]},${glCamMat[6]},${glCamMat[7]},${glCamMat[8]}]"
            webView.post {
                if (gameWebView.visibility == View.VISIBLE) {
                    gameWebView.evaluateJavascript("window.onSpatialGameHead && window.onSpatialGameHead($matArr);", null)
                } else {
                    webView.evaluateJavascript("window.onNativeHeadMatrix && window.onNativeHeadMatrix($matArr,$padGyroX,$padGyroY,$padGyroZ);", null)
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val isFromPad = (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK

        if (isFromPad && event.action == KeyEvent.ACTION_DOWN) {
            val codeName = KeyEvent.keyCodeToString(event.keyCode)
                .removePrefix("KEYCODE_BUTTON_")
                .removePrefix("KEYCODE_")

            if (isRemapListening) {
                isRemapListening = false
                val js = "window.onNativeKeyCaptured && window.onNativeKeyCaptured(${event.keyCode}, '$codeName');"
                webView.post { webView.evaluateJavascript(js, null) }
                return true
            } else {
                webView.post {
                    if (gameWebView.visibility == View.VISIBLE) {
                        gameWebView.evaluateJavascript("window.onSpatialGameButton && window.onSpatialGameButton('$codeName', true);", null)
                    } else {
                        webView.evaluateJavascript("window.onNativeGamepadButton && window.onNativeGamepadButton(${event.keyCode}, '$codeName', true);", null)
                    }
                }
            }
        } else if (isFromPad && event.action == KeyEvent.ACTION_UP) {
            val codeName = KeyEvent.keyCodeToString(event.keyCode)
                .removePrefix("KEYCODE_BUTTON_")
                .removePrefix("KEYCODE_")
            webView.post {
                if (gameWebView.visibility == View.VISIBLE) {
                    gameWebView.evaluateJavascript("window.onSpatialGameButton && window.onSpatialGameButton('$codeName', false);", null)
                } else {
                    webView.evaluateJavascript("window.onNativeGamepadButton && window.onNativeGamepadButton(${event.keyCode}, '$codeName', false);", null)
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val isJoystick = (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        if (isJoystick) {
            val l2 = event.getAxisValue(MotionEvent.AXIS_LTRIGGER)
            val r2 = event.getAxisValue(MotionEvent.AXIS_RTRIGGER)
            if (isRemapListening) {
                if (l2 > 0.6f) {
                    isRemapListening = false
                    webView.post { webView.evaluateJavascript("window.onNativeKeyCaptured && window.onNativeKeyCaptured(104, 'L2');", null) }
                    return true
                }
                if (r2 > 0.6f) {
                    isRemapListening = false
                    webView.post { webView.evaluateJavascript("window.onNativeKeyCaptured && window.onNativeKeyCaptured(105, 'R2');", null) }
                    return true
                }
            } else {
                val lx = event.getAxisValue(MotionEvent.AXIS_X)
                val ly = event.getAxisValue(MotionEvent.AXIS_Y)
                val rx = event.getAxisValue(MotionEvent.AXIS_Z)
                val ry = event.getAxisValue(MotionEvent.AXIS_RZ)
                webView.post {
                    if (gameWebView.visibility == View.VISIBLE) {
                        gameWebView.evaluateJavascript("window.onSpatialGameAxes && window.onSpatialGameAxes($lx,$ly,$rx,$ry);", null)
                    } else {
                        webView.evaluateJavascript("window.onNativeAxes && window.onNativeAxes($lx,$ly,$rx,$ry,$l2,$r2);", null)
                    }
                }
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    private fun runEnvironmentSetup(cameraGranted: Boolean) {
        lifecycleScope.launch {
            val res = envSetupManager.prepareEnvironment { percent, stage ->
                runOnUiThread {
                    val safeStage = stage.replace("'", "")
                    webView.evaluateJavascript("window.onEnvProgress && window.onEnvProgress($percent, '$safeStage');", null)
                }
            }
            if (res.isSuccess) {
                val modelFile = res.getOrThrow()
                if (cameraGranted) {
                    handTracker.initialize(modelFile)
                    handTracker.start()
                }
            }
            runOnUiThread {
                webView.evaluateJavascript("window.onEnvReady && window.onEnvReady($cameraGranted);", null)
            }
        }
    }

    inner class NativeBridge {
        @JavascriptInterface
        fun isMonadoInstalled(): Boolean = appCatalog.isMonadoInstalled()

        @JavascriptInterface
        fun setVrOrientation(isVr: Boolean) {
            runOnUiThread {
                requestedOrientation = if (isVr) {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                applyFullscreen(isVr)
            }
        }

        @JavascriptInterface
        fun set3DBrowserStreaming(active: Boolean) {
            runOnUiThread {
                isBrowserStreaming = active
                mainHandler.removeCallbacks(browserCaptureRunnable)
                if (active) mainHandler.post(browserCaptureRunnable)
            }
        }

        @JavascriptInterface
        fun browserNavigate(input: String) {
            runOnUiThread {
                val trimmed = input.trim()
                val url = when {
                    trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
                    trimmed.contains(".") && !trimmed.contains(" ") -> "https://$trimmed"
                    else -> "https://www.google.com/search?q=" + android.net.Uri.encode(trimmed)
                }
                browserWebView.loadUrl(url)
            }
        }

        @JavascriptInterface
        fun browserBack() { runOnUiThread { if (browserWebView.canGoBack()) browserWebView.goBack() } }

        @JavascriptInterface
        fun browserReload() { runOnUiThread { browserWebView.reload() } }

        @JavascriptInterface
        fun browserScroll(dy: Int) { runOnUiThread { browserWebView.scrollBy(0, dy) } }

        @JavascriptInterface
        fun browserTap(u: Float, v: Float) {
            runOnUiThread {
                val x = (u * BROWSER_W).coerceIn(1f, BROWSER_W - 1f)
                val y = (v * BROWSER_H).coerceIn(1f, BROWSER_H - 1f)
                val now = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
                val up = MotionEvent.obtain(now, now + 45L, MotionEvent.ACTION_UP, x, y, 0)
                browserWebView.dispatchTouchEvent(down)
                browserWebView.dispatchTouchEvent(up)
                down.recycle(); up.recycle()
            }
        }

        @JavascriptInterface
        fun browserTypeChar(ch: String) {
            runOnUiThread {
                val esc = ch.replace("\\", "\\\\").replace("'", "\\'")
                val js = "(function(){var el=document.activeElement;if(el&&(el.tagName==='INPUT'||el.tagName==='TEXTAREA')){if('$esc'==='BACKSPACE')el.value=el.value.slice(0,-1);else if('$esc'==='ENTER'){if(el.form)el.form.submit();}else el.value+='$esc';el.dispatchEvent(new Event('input',{bubbles:true}));}})();"
                browserWebView.evaluateJavascript(js, null)
            }
        }

        @JavascriptInterface
        fun startEnvironmentSetup() {
            runOnUiThread {
                val hasCam = ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED

                if (!hasCam) {
                    pendingSetupAfterPermission = true
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                } else {
                    runEnvironmentSetup(cameraGranted = true)
                }
            }
        }

        @JavascriptInterface
        fun stopHandTracking() { runOnUiThread { handTracker.stop() } }

        @JavascriptInterface
        fun setRemapListening(active: Boolean) { isRemapListening = active }

        @JavascriptInterface
        fun requestInstalledApps() {
            lifecycleScope.launch {
                val json = withContext(Dispatchers.IO) { appCatalog.getInstalledAppsJson() }
                runOnUiThread {
                    webView.evaluateJavascript("window.onInstalledApps && window.onInstalledApps($json);", null)
                }
            }
        }

        @JavascriptInterface
        fun launchPackage(pkg: String): Boolean = appCatalog.launchApp(pkg)

        @JavascriptInterface
        fun pickApkFile() {
            runOnUiThread { apkPickerLauncher.launch(arrayOf("application/vnd.android.package-archive", "*/*")) }
        }

        @JavascriptInterface
        fun startApkPatch() {
            lifecycleScope.launch {
                val res = apkPatcher.patchLastApk { pct, stage ->
                    val safe = stage.replace("'", "")
                    runOnUiThread {
                        webView.evaluateJavascript("window.onPatchProgress && window.onPatchProgress($pct, '$safe');", null)
                    }
                }
                runOnUiThread {
                    if (res.isSuccess) {
                        webView.evaluateJavascript("window.onPatchDone && window.onPatchDone(true);", null)
                    } else {
                        val err = (res.exceptionOrNull()?.message ?: "Ошибка патчинга").replace("'", "")
                        webView.evaluateJavascript("window.onPatchError && window.onPatchError('$err');", null)
                    }
                }
            }
        }

        @JavascriptInterface
        fun installPatchedApk(): Boolean = apkPatcher.installPatchedApk()

        @JavascriptInterface
        fun getStoreRepo(): String = gameStore.getStoreRepo()

        @JavascriptInterface
        fun setStoreRepo(repo: String) { gameStore.setStoreRepo(repo) }

        @JavascriptInterface
        fun fetchStoreCatalog() {
            lifecycleScope.launch {
                try {
                    val json = gameStore.fetchCatalogJson()
                    runOnUiThread { webView.evaluateJavascript("window.onStoreCatalog && window.onStoreCatalog($json);", null) }
                } catch (e: Exception) {
                    val err = (e.message ?: "Ошибка загрузки магазина").replace("'", "")
                    runOnUiThread { webView.evaluateJavascript("window.onStoreCatalogError && window.onStoreCatalogError('$err');", null) }
                }
            }
        }

        @JavascriptInterface
        fun requestInstalledStoreGames() {
            val json = gameStore.getInstalledStoreGamesJson()
            runOnUiThread { webView.evaluateJavascript("window.onStoreInstalledList && window.onStoreInstalledList($json);", null) }
        }

        @JavascriptInterface
        fun downloadStoreGame(gameJson: String) {
            lifecycleScope.launch {
                val res = gameStore.downloadAndInstallGame(gameJson) { pct, stage ->
                    val s = stage.replace("'", "")
                    runOnUiThread { webView.evaluateJavascript("window.onStoreProgress && window.onStoreProgress($pct, '$s');", null) }
                }
                runOnUiThread {
                    if (res.isSuccess) {
                        val listJson = gameStore.getInstalledStoreGamesJson()
                        webView.evaluateJavascript("window.onStoreInstalledList && window.onStoreInstalledList($listJson);", null)
                        webView.evaluateJavascript("window.onStoreDone && window.onStoreDone(true);", null)
                    } else {
                        val err = (res.exceptionOrNull()?.message ?: "Ошибка скачивания").replace("'", "")
                        webView.evaluateJavascript("window.onStoreError && window.onStoreError('$err');", null)
                    }
                }
            }
        }

        @JavascriptInterface
        fun importLocalWebZip() {
            runOnUiThread { webZipPickerLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }
        }

        @JavascriptInterface
        fun deleteStoreGame(id: String) {
            gameStore.deleteStoreGame(id)
            val json = gameStore.getInstalledStoreGamesJson()
            runOnUiThread { webView.evaluateJavascript("window.onStoreInstalledList && window.onStoreInstalledList($json);", null) }
        }

        @JavascriptInterface
        fun launchStoreGame(url: String) {
            runOnUiThread {
                isBrowserStreaming = false
                mainHandler.removeCallbacks(browserCaptureRunnable)
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                applyFullscreen(true)
                if (envSetupManager.isReady()) {
                    handTracker.initialize(envSetupManager.getModelFile())
                    handTracker.start()
                }
                gameWebView.visibility = View.VISIBLE
                gameWebView.loadUrl(url)
            }
        }

        @JavascriptInterface
        fun getBatteryLevel(): Int {
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
        }

        @JavascriptInterface
        fun getConnectedGamepads(): String {
            val arr = JSONArray()
            for (id in InputDevice.getDeviceIds()) {
                val dev = InputDevice.getDevice(id) ?: continue
                val isPad = (dev.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                    (dev.sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                if (isPad) {
                    val hasGyro = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        dev.sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
                    arr.put(JSONObject().apply {
                        put("id", id); put("name", dev.name); put("hasGyro", hasGyro)
                    })
                }
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun saveProfile(key: String, json: String) {
            getSharedPreferences("spatial_profiles", Context.MODE_PRIVATE).edit().putString(key, json).apply()
        }

        @JavascriptInterface
        fun loadProfile(key: String): String {
            return getSharedPreferences("spatial_profiles", Context.MODE_PRIVATE).getString(key, "") ?: ""
        }
    }
}
