package fr.dagneaud.telecommande

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * L'interface est la page web de la télécommande (assets/index.html, copiée depuis docs/).
 * Au lieu d'appeler le serveur de la maison, la page passe par le pont « TelecommandeNative »
 * et c'est le téléphone qui parle directement au Player.
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var remote: AtvRemote
    private lateinit var discovery: Discovery
    private val pool = Executors.newCachedThreadPool()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#111318")
        window.navigationBarColor = Color.parseColor("#111318")
        remote = AtvRemote(this)
        discovery = Discovery(this)
        web = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#111318"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            addJavascriptInterface(Bridge(), "TelecommandeNative")
            loadUrl("file:///android_asset/index.html")
        }
        setContentView(web)
    }

    override fun onStart() {
        super.onStart()
        remote.resume()
    }

    override fun onStop() {
        remote.pause()
        super.onStop()
    }

    inner class Bridge {
        /** Même chemins que l'API du serveur web ; la réponse revient par window.__nativeReply. */
        @JavascriptInterface
        fun request(id: String, path: String, body: String) {
            pool.execute {
                val (ok, json) = try {
                    true to handle(path, if (body.isEmpty()) JSONObject() else JSONObject(body))
                } catch (e: Exception) {
                    false to JSONObject.quote(e.message ?: "Erreur")
                }
                runOnUiThread {
                    web.evaluateJavascript("window.__nativeReply(${JSONObject.quote(id)}, $ok, $json)", null)
                }
            }
        }
    }

    private fun handle(path: String, body: JSONObject): String = when (path) {
        "/api/status" -> remote.status().put("version", version()).toString()
        "/api/discover" -> discovery.find().toString()
        "/api/host" -> {
            val host = body.optString("host").trim()
            require(host.isNotEmpty()) { "Adresse manquante" }
            remote.setHost(host)
            remote.status().toString()
        }
        "/api/pair/start" -> { remote.pairStart(); remote.status().toString() }
        "/api/pair/finish" -> { remote.pairFinish(body.optString("code")); remote.status().toString() }
        "/api/key" -> {
            val code = KEYS[body.optString("key")] ?: throw IllegalArgumentException("Touche inconnue")
            remote.sendKey(code)
            """{"ok": true}"""
        }
        "/api/text" -> {
            remote.sendText(body.optString("text"))
            """{"ok": true}"""
        }
        "/api/update" -> checkUpdate().toString()
        "/api/update/download" -> {
            // Le navigateur télécharge l'APK ; Android demande ensuite de confirmer l'installation.
            runOnUiThread { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(APK_URL))) }
            """{"ok": true}"""
        }
        "/api/app" -> {
            val link = APPS[body.optString("app")] ?: throw IllegalArgumentException("Application inconnue")
            remote.launchApp(link)
            """{"ok": true}"""
        }
        else -> throw IllegalArgumentException("Commande inconnue")
    }

    /** Demande à GitHub le numéro de la dernière version publiée (aucun autre service contacté). */
    private fun checkUpdate(): JSONObject {
        val conn = URL(LATEST_URL).openConnection() as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        val latest = try {
            JSONObject(conn.inputStream.bufferedReader().readText()).optString("tag_name").removePrefix("v")
        } finally {
            conn.disconnect()
        }
        return JSONObject()
            .put("current", version())
            .put("latest", latest)
            .put("available", isNewer(latest, version()))
    }

    private fun isNewer(latest: String, current: String): Boolean {
        val a = latest.split(".").map { it.toIntOrNull() ?: 0 }
        val b = current.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun version(): String =
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"

    companion object {
        private const val LATEST_URL = "https://api.github.com/repos/mdagneaud/freebox-telecommande/releases/latest"
        private const val APK_URL =
            "https://github.com/mdagneaud/freebox-telecommande/releases/latest/download/telecommande-freebox.apk"

        // Codes Android KEYCODE_* des touches de la page.
        private val KEYS = mapOf(
            "POWER" to 26, "HOME" to 3, "BACK" to 4, "MENU" to 82, "SETTINGS" to 176, "INFO" to 165,
            "GUIDE" to 172, "TV" to 170, "ENTER" to 66, "DEL" to 67,
            "DPAD_UP" to 19, "DPAD_DOWN" to 20, "DPAD_LEFT" to 21, "DPAD_RIGHT" to 22, "DPAD_CENTER" to 23,
            "VOLUME_UP" to 24, "VOLUME_DOWN" to 25, "VOLUME_MUTE" to 164,
            "CHANNEL_UP" to 166, "CHANNEL_DOWN" to 167, "LAST_CHANNEL" to 229,
            "MEDIA_PLAY_PAUSE" to 85, "MEDIA_STOP" to 86, "MEDIA_REWIND" to 89, "MEDIA_FAST_FORWARD" to 90,
            "MEDIA_PREVIOUS" to 88, "MEDIA_NEXT" to 87, "MEDIA_RECORD" to 130,
            "PROG_RED" to 183, "PROG_GREEN" to 184, "PROG_YELLOW" to 185, "PROG_BLUE" to 186,
        ) + (0..9).associate { it.toString() to 7 + it }

        private val APPS = mapOf(
            "youtube" to "https://www.youtube.com",
            "netflix" to "https://www.netflix.com/title",
            "prime" to "https://app.primevideo.com",
            "disney" to "https://www.disneyplus.com",
        )
    }
}
