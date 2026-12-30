package com.manpreet.tvvoiceremote

import android.os.Environment
import android.util.Base64
import dadb.AdbKeyPair
import dadb.Dadb
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object TvCommandEngine {
    private const val TIZEN = "io.gh.reisxd.tizentube.cobalt"
    private val MODELS = listOf("gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-3.6-flash")

    fun processAudio(host: String, port: Int, apiKey: String, kp: AdbKeyPair, audioFile: File): Pair<String, String> {
        if (apiKey.isBlank()) return "Missing API Key" to "Please save your Gemini API key first"
        return Dadb.create(host, port, kp).use { d ->
            val rawPkgs = d.shell("pm list packages -3").output.lines()
                .filter { !it.contains("ytshortcut", true) && !it.contains("sonyliv", true) && !it.contains("eyesfree", true) }
                .joinToString("\n")
            val usbDirs = d.shell("ls /storage").output.lines()
                .filter { it.isNotBlank() && it != "emulated" && it != "self" }
            val usbFiles = if (usbDirs.isNotEmpty()) {
                d.shell("find /storage/${usbDirs[0]} -maxdepth 3 -type f 2>/dev/null | head -n 60").output
            } else "No USB pendrive mounted"

            val prompt = buildPrompt(rawPkgs, usbDirs.firstOrNull() ?: "", usbFiles)
            val b64 = Base64.encodeToString(audioFile.readBytes(), Base64.NO_WRAP)
            val jsonStr = callGemini(apiKey, prompt, b64)
            executeAction(d, JSONObject(jsonStr), usbDirs.firstOrNull() ?: "")
        }
    }

    private fun buildPrompt(pkgs: String, usbId: String, usbFiles: String): String = """
You control a Xiaomi Mi TV 4A Pro (Android 9) via ADB. Listen to the user's audio command and return ONLY ONE JSON object with a short spoken "reply" (max 6 words) and an action.
Installed TV apps:
$pkgs
Mounted USB ID: $usbId
USB files:
$usbFiles

Known Activities:
- YouTube / TizenTube: $TIZEN/dev.cobalt.app.MainActivity
- VLC: org.videolan.vlc/.StartActivity
- Cx File Explorer: com.cxinventor.file.explorer/com.alphainventor.filemanager.activity.MainActivity
- Hotstar: in.startv.hotstar/com.hotstar.MainActivity
- Cricfy TV: app.cricfy.tv/.activities.SplashActivity
- CleanYourTV: com.gathin.tvhome/.MainActivity
- Open Shelf: io.github.wingedpanther.openshelf/.MainActivity

Rules:
- "YouTube" or "TizenTube" -> ALWAYS use package "$TIZEN".
- "open [app]" -> {"action":"open","component":"pkg/activity","reply":"Opening [app]"}
- "close [app]" -> {"action":"close","package":"pkg","reply":"Closing [app]"}
- "close all apps" -> {"action":"close_all","reply":"Closing all apps"}
- "play [video] on YouTube/TizenTube" -> {"action":"yt_search","query":"search terms","reply":"Searching YouTube"}
- "play [movie] from pendrive in VLC" -> {"action":"vlc_usb","path":"/storage/$usbId/...","reply":"Playing in VLC"}
- "open pendrive / USB files" -> {"action":"open_usb","reply":"Opening pendrive"}
- "install [app]" -> {"action":"install_apk","keyword":"appname","reply":"Installing [app]"}
- "check app updates" -> {"action":"updates","reply":"Checking TV updates"}
- "increase/decrease volume" -> {"action":"vol","dir":"up" or "down","reply":"Volume up/down"}
- "decrease/change brightness" -> {"action":"brightness","reply":"Opening picture settings"}
- "show recent apps" -> {"action":"key","code":187,"reply":"Showing recent apps"}
- "home / back / pause / mute / sleep" -> {"action":"key","code":3 or 4 or 85 or 164 or 223,"reply":"Done"}
- Any other Android TV shell command -> {"action":"shell","cmd":"exact shell command","reply":"Done"}
""".trimIndent()

    private fun callGemini(apiKey: String, prompt: String, audioB64: String): String {
        val body = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("parts", JSONArray()
                    .put(JSONObject().put("text", prompt))
                    .put(JSONObject().put("inline_data", JSONObject()
                        .put("mime_type", "audio/m4a")
                        .put("data", audioB64)))
                )
            }))
            put("generationConfig", JSONObject().put("responseMimeType", "application/json"))
        }.toString()

        var lastErr = "No response"
        for (m in MODELS) {
            try {
                val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent?key=$apiKey")
                    .openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = 15000; readTimeout = 25000; doOutput = true
                }
                conn.outputStream.use { it.write(body.toByteArray()) }
                if (conn.responseCode in 200..299) {
                    val res = JSONObject(conn.inputStream.bufferedReader().readText())
                    return res.getJSONArray("candidates").getJSONObject(0)
                        .getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
                } else {
                    lastErr = "$m HTTP ${conn.responseCode}"
                }
            } catch (e: Exception) { lastErr = "$m: ${e.message}" }
        }
        throw RuntimeException("Gemini failed: $lastErr")
    }

    private fun executeAction(d: Dadb, j: JSONObject, usbId: String): Pair<String, String> {
        val reply = j.optString("reply", "Done")
        when (j.optString("action")) {
            "open" -> d.shell("am start -n ${j.getString("component")}")
            "close" -> {
                d.shell("am force-stop ${j.getString("package")}")
                d.shell("input keyevent 3")
            }
            "close_all" -> {
                d.shell("pm list packages -3").output.lines().forEach { line ->
                    val p = line.removePrefix("package:").trim()
                    if (p.isNotEmpty() && p != "com.gathin.tvhome") d.shell("am force-stop $p")
                }
                d.shell("input keyevent 3")
            }
            "yt_search" -> {
                val q = java.net.URLEncoder.encode(j.getString("query"), "UTF-8")
                d.shell("am start -a android.intent.action.VIEW -p $TIZEN -d \"https://www.youtube.com/results?search_query=$q\"")
            }
            "vlc_usb" -> {
                val p = j.getString("path")
                d.shell("am start -n org.videolan.vlc/.gui.video.VideoPlayerActivity -a android.intent.action.VIEW -d \"file://$p\" -t \"video/*\"")
            }
            "open_usb" -> d.shell("am start -n com.cxinventor.file.explorer/com.alphainventor.filemanager.activity.MainActivity")
            "install_apk" -> {
                val kw = j.getString("keyword").lowercase()
                val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val apk = dl.listFiles()?.firstOrNull { it.name.endsWith(".apk", true) && it.name.lowercase().contains(kw) }
                    ?: return "No APK matching '$kw' in Downloads" to "APK not found in Downloads"
                d.install(apk)
            }
            "updates" -> d.shell("am start -n com.android.vending/.AssetBrowserActivity")
            "vol" -> {
                val code = if (j.optString("dir") == "up") 24 else 25
                d.shell("for i in 1 2 3 4 5; do input keyevent $code; done")
            }
            "brightness" -> d.shell("am start -a android.settings.DISPLAY_SETTINGS")
            "key" -> d.shell("input keyevent ${j.getInt("code")}")
            "shell" -> d.shell(j.getString("cmd"))
        }
        return "Executed (${j.optString("action")}): $reply" to reply
    }
}
