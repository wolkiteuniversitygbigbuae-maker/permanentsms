package com.wku.outreach

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val executor = Executors.newSingleThreadExecutor()
    private val stopFlag = AtomicBoolean(false)

    private var pendingJson: String? = null
    private var pendingSimId: Int = -1
    private var pendingDelayMs: Long = 1800L

    companion object {
        private const val REQ_SMS_PERMS = 1001
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        setContentView(webView)

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = true
        @Suppress("DEPRECATION")
        settings.allowUniversalAccessFromFileURLs = true

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("sms:") || url.startsWith("tel:") ||
                    url.startsWith("https://t.me/") || url.startsWith("tg:")) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    } catch (_: Exception) {}
                    return true
                }
                return false
            }
        }

        webView.addJavascriptInterface(SmsBridge(), "AndroidSMS")
        webView.loadUrl("file:///android_asset/index.html")
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    private fun hasSmsPermissions(): Boolean {
        val smsOk = ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
        return smsOk
    }

    private fun requestSmsPermissions() {
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE),
            REQ_SMS_PERMS
        )
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_SMS_PERMS) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            val json = pendingJson
            pendingJson = null
            if (granted && json != null) {
                runPersonalizedBatch(json, pendingSimId, pendingDelayMs)
            } else {
                notifyJs("window.onNativeSmsDone && window.onNativeSmsDone(0, 0, true);")
            }
        }
    }

    private fun getSmsManagerForSim(subId: Int): SmsManager {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val base = applicationContext.getSystemService(SmsManager::class.java)
            if (subId > 0) base.createForSubscriptionId(subId) else base
        } else {
            @Suppress("DEPRECATION")
            if (subId > 0) SmsManager.getSmsManagerForSubscriptionId(subId) else SmsManager.getDefault()
        }
    }

    private fun runPersonalizedBatch(jsonQueue: String, simId: Int, delayMs: Long) {
        stopFlag.set(false)
        executor.execute {
            var sent = 0
            var failed = 0
            var stopped = false
            try {
                val arr = JSONArray(jsonQueue)
                val total = arr.length()
                val smsMgr = getSmsManagerForSim(simId)

                for (i in 0 until total) {
                    if (stopFlag.get()) {
                        stopped = true
                        break
                    }
                    val item = arr.getJSONObject(i)
                    val phone = item.optString("phone", "").trim()
                    val name = item.optString("name", "").trim()
                    val message = item.optString("message", "").trim()

                    var ok = false
                    var errText = ""
                    try {
                        val parts = smsMgr.divideMessage(message)
                        if (parts.size > 1) {
                            smsMgr.sendMultipartTextMessage(phone, null, parts, null, null)
                        } else {
                            smsMgr.sendTextMessage(phone, null, message, null, null)
                        }
                        ok = true
                        sent++
                    } catch (e: Exception) {
                        failed++
                        errText = e.message ?: "Error"
                    }

                    val jsCall = "window.onNativeSmsProgress && window.onNativeSmsProgress(" +
                        "${i + 1}, $total, ${JSONObject.quote(name)}, ${JSONObject.quote(phone)}, $ok, ${JSONObject.quote(errText)});"
                    notifyJs(jsCall)

                    if (i < total - 1 && !stopFlag.get()) {
                        Thread.sleep(delayMs.coerceIn(800L, 6000L))
                    }
                }
            } catch (_: Exception) {
                stopped = true
            }
            notifyJs("window.onNativeSmsDone && window.onNativeSmsDone($sent, $failed, $stopped);")
        }
    }

    private fun notifyJs(script: String) {
        runOnUiThread {
            webView.evaluateJavascript(script, null)
        }
    }

    inner class SmsBridge {
        @JavascriptInterface
        fun getSimCards(): String {
            val out = JSONArray()
            try {
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.READ_PHONE_STATE)
                    == PackageManager.PERMISSION_GRANTED) {
                    val sm = getSystemService(SubscriptionManager::class.java)
                    val list = sm?.activeSubscriptionInfoList ?: emptyList()
                    for (info in list) {
                        val o = JSONObject()
                        o.put("subId", info.subscriptionId)
                        o.put("slot", info.simSlotIndex + 1)
                        o.put("carrier", info.carrierName?.toString() ?: "SIM ${info.simSlotIndex + 1}")
                        out.put(o)
                    }
                }
            } catch (_: Exception) {}
            return out.toString()
        }

        @JavascriptInterface
        fun sendPersonalizedBatch(jsonQueue: String, simId: Int, delayMs: Long) {
            runOnUiThread {
                if (!hasSmsPermissions()) {
                    pendingJson = jsonQueue
                    pendingSimId = simId
                    pendingDelayMs = delayMs
                    requestSmsPermissions()
                } else {
                    runPersonalizedBatch(jsonQueue, simId, delayMs)
                }
            }
        }

        @JavascriptInterface
        fun stopBatch() {
            stopFlag.set(true)
        }
    }
}
