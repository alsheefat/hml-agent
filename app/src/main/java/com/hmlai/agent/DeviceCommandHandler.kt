package com.hmlai.agent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Result of trying to parse+run a message as a local device command.
 * handled=true means the message was a device command (whether it
 * succeeded or failed) and should NOT be sent to the AI server.
 * handled=false means it's a normal chat message.
 */
data class CommandResult(
    val handled: Boolean,
    val responseText: String = ""
)

object DeviceCommandHandler {

    private var flashlightOn = false

    fun tryHandle(context: Context, rawText: String): CommandResult {
        val text = rawText.trim().lowercase()

        // --- Flashlight ---
        if (isFlashOnCommand(text)) {
            return CommandResult(true, setFlashlight(context, true))
        }
        if (isFlashOffCommand(text)) {
            return CommandResult(true, setFlashlight(context, false))
        }

        // --- Screenshot ---
        if (isScreenshotCommand(text)) {
            return CommandResult(true, takeScreenshot())
        }

        // --- Volume / Ringer / Media ---
        handleAudioOrMediaCommand(context, text)?.let { return CommandResult(true, it) }

        // --- Settings pages ---
        handleSettingsShortcut(context, text)?.let { return CommandResult(true, it) }

        // --- Phone call (supports SIM 1 / SIM 2 / carrier & direct numbers) ---
        val callReq = SimCallHelper.parseCallRequest(rawText.trim())
        if (callReq != null) {
            return CommandResult(
                true,
                SimCallHelper.placeCall(
                    context,
                    callReq.target,
                    callReq.simSlotIndex,
                    callReq.carrierQuery,
                    callReq.rawSimLabel
                )
            )
        }

        // --- Direct email when an email address is provided ---
        handleDirectEmail(context, rawText.trim())?.let { return CommandResult(true, it) }

        // --- Open a website (checked before generic app-open since
        // "open youtube.com" should open a URL, not search for an app
        // literally named "youtube.com") ---
        val websiteQuery = extractWebsiteTarget(text)
        if (websiteQuery != null) {
            return CommandResult(true, openWebsite(context, websiteQuery))
        }

        // --- Open an app by name ---
        val appToOpen = extractOpenAppTarget(text)
        if (appToOpen != null) {
            return CommandResult(true, openApp(context, appToOpen))
        }

        // --- Play / search on YouTube ---
        val youtubeQuery = extractYoutubeQuery(text)
        if (youtubeQuery != null) {
            return CommandResult(true, openYoutubeSearch(context, youtubeQuery))
        }

        // --- Play music (Spotify if installed, else YouTube Music) ---
        val musicQuery = extractMusicQuery(text)
        if (musicQuery != null) {
            return CommandResult(true, playMusic(context, musicQuery))
        }

        // --- Send a text message ---
        val smsTarget = extractSmsTarget(text)
        if (smsTarget != null) {
            return CommandResult(true, openSms(context, smsTarget.first, smsTarget.second))
        }

        // --- Web search (Google) ---
        val searchQuery = extractGoogleSearchQuery(text)
        if (searchQuery != null) {
            return CommandResult(true, openGoogleSearch(context, searchQuery))
        }

        return CommandResult(false)
    }

    /** Same as tryHandle, but if none of the fast local patterns match,
     * asks the server to understand the intent (handles natural language
     * variation the local regexes can't cover — different phrasings,
     * Bangla words like "দেও"/"koro"/"den" all meaning the same thing).
     * Calls onResult with the outcome; onResult(null) means it's a
     * normal chat message, not a command. */
    fun tryHandleWithAiFallback(
        context: Context,
        rawText: String,
        onResult: (CommandResult?) -> Unit
    ) {
        val localResult = tryHandle(context, rawText)
        if (localResult.handled) {
            onResult(localResult)
            return
        }

        classifyViaServer(rawText) { classification ->
            if (classification == null || !classification.isCommand) {
                onResult(null)
                return@classifyViaServer
            }

            val result = when (classification.type) {
                "call" -> {
                    val fromRaw = SimCallHelper.parseCallRequest(rawText)
                    val parsed = if (fromRaw != null && (fromRaw.simSlotIndex != null || !fromRaw.carrierQuery.isNullOrBlank())) {
                        fromRaw
                    } else {
                        val split = SimCallHelper.splitTargetAndSim(classification.target)
                        if (split.simSlotIndex != null || !split.carrierQuery.isNullOrBlank()) split
                        else ParsedCallRequest(classification.target)
                    }
                    CommandResult(
                        true,
                        SimCallHelper.placeCall(
                            context,
                            parsed.target,
                            parsed.simSlotIndex,
                            parsed.carrierQuery,
                            parsed.rawSimLabel
                        )
                    )
                }
                "sms" -> CommandResult(true, openSms(context, classification.target, classification.messageText))
                "whatsapp" -> CommandResult(true, openWhatsAppChat(context, classification.target, classification.messageText))
                "flashlight_on" -> CommandResult(true, setFlashlight(context, true))
                "flashlight_off" -> CommandResult(true, setFlashlight(context, false))
                "open_app" -> CommandResult(true, openApp(context, classification.target))
                "youtube" -> CommandResult(true, openYoutubeSearch(context, classification.target))
                "music" -> CommandResult(true, playMusic(context, classification.target))
                "website" -> CommandResult(true, openWebsite(context, classification.target))
                "search" -> CommandResult(true, openGoogleSearch(context, classification.target))
                else -> null
            }
            onResult(result)
        }
    }

    private data class CommandClassification(
        val isCommand: Boolean,
        val type: String,
        val target: String,
        val messageText: String
    )

    // One shared client — creating a fresh OkHttpClient for every message leaked a new
    // connection pool + thread pool each time.
    private val classifyClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private fun classifyViaServer(text: String, callback: (CommandClassification?) -> Unit) {
        val mainHandler = Handler(Looper.getMainLooper())
        val client = classifyClient

        val json = JSONObject().put("message", text).toString()
        val body = json.toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder()
            .url("https://hml-agent-server.onrender.com/classify-command")
            .post(body)
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                mainHandler.post { callback(null) }
            }

            override fun onResponse(call: Call, response: okhttp3.Response) {
                val responseBody = response.body?.string()
                mainHandler.post {
                    if (!response.isSuccessful || responseBody == null) {
                        callback(null)
                        return@post
                    }
                    try {
                        val result = JSONObject(responseBody)
                        callback(
                            CommandClassification(
                                isCommand = result.optBoolean("is_command", false),
                                type = result.optString("type", "none"),
                                target = result.optString("target", ""),
                                messageText = result.optString("message_text", "")
                            )
                        )
                    } catch (e: Exception) {
                        callback(null)
                    }
                }
            }
        })
    }

    // ============================================================
    // FLASHLIGHT
    // ============================================================

    private fun isScreenshotCommand(text: String): Boolean {
        val t = text.trim()
        val mentionsScreenshot = t.contains("screenshot") || t.contains("screen shot") ||
            t.contains("screen capture") || t.contains("স্ক্রিনশট")
        if (!mentionsScreenshot) return false
        if (t.split(Regex("\\s+")).size > 6) return false
        // "send/share the screenshot to X" is a bigger task for the autonomous agent.
        val compound = listOf("send", "share", "post", "upload", "email", "whatsapp", "messenger", "telegram", "instagram", " to ")
        return compound.none { t.contains(it) }
    }

    private fun takeScreenshot(): String {
        val service = HmlAccessibilityService.instance
            ?: return "🔒 To take screenshots I need Autonomous Control. Go to Settings > Accessibility > HML Agent, turn it on, then ask again."
        // Small delay so this reply is drawn before the screen is captured.
        Handler(Looper.getMainLooper()).postDelayed({ service.takeSystemScreenshot() }, 900)
        return "📸 Taking a screenshot… it'll be saved in your gallery."
    }

    private fun isFlashOnCommand(text: String): Boolean {
        val patterns = listOf(
            "turn on my flash", "turn on flash", "flash on", "flashlight on",
            "turn on the flashlight", "flash chalu koro", "flash on koro"
        )
        return patterns.any { text.contains(it) }
    }

    private fun isFlashOffCommand(text: String): Boolean {
        val patterns = listOf(
            "turn off my flash", "turn off flash", "flash off", "flashlight off",
            "turn off the flashlight", "flash bondho koro", "flash off koro"
        )
        return patterns.any { text.contains(it) }
    }

    private fun setFlashlight(context: Context, turnOn: Boolean): String {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return "I need Camera permission to control the flashlight. Please grant it in app settings."
        }

        return try {
            val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }

            if (cameraId == null) {
                "This device doesn't seem to have a flashlight."
            } else {
                cameraManager.setTorchMode(cameraId, turnOn)
                flashlightOn = turnOn
                if (turnOn) "🔦 Flashlight turned on." else "🔦 Flashlight turned off."
            }
        } catch (e: Exception) {
            "Couldn't control the flashlight: ${e.message}"
        }
    }

    // ============================================================
    // VOLUME / RINGER / MEDIA / SETTINGS / EMAIL
    // ============================================================

    private fun handleAudioOrMediaCommand(context: Context, text: String): String? {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        return when {
            text in listOf("mute", "mute phone", "silent mode", "turn on silent", "silence phone") -> {
                try {
                    audio.ringerMode = AudioManager.RINGER_MODE_SILENT
                    "🔇 Phone set to silent mode."
                } catch (_: SecurityException) {
                    try {
                        audio.ringerMode = AudioManager.RINGER_MODE_VIBRATE
                        "📳 Silent mode needs Do Not Disturb access, so I switched to vibrate mode."
                    } catch (_: Exception) {
                        "I need Do Not Disturb access in Android Settings to silence the phone."
                    }
                }
            }
            text in listOf("vibrate", "vibrate mode", "turn on vibrate") -> {
                try {
                    audio.ringerMode = AudioManager.RINGER_MODE_VIBRATE
                    "📳 Phone set to vibrate mode."
                } catch (e: Exception) {
                    "Couldn't switch to vibrate: ${e.message}"
                }
            }
            text in listOf("unmute", "normal mode", "ring mode", "sound on") -> {
                try {
                    audio.ringerMode = AudioManager.RINGER_MODE_NORMAL
                    "🔔 Phone ringer restored to normal."
                } catch (e: Exception) {
                    "Couldn't unmute: ${e.message}"
                }
            }
            text.contains("volume up") || text.contains("increase volume") || text.contains("louder") -> {
                val stream = if (text.contains("ring")) AudioManager.STREAM_RING else AudioManager.STREAM_MUSIC
                audio.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                "🔊 Volume turned up."
            }
            text.contains("volume down") || text.contains("decrease volume") || text.contains("quieter") || text.contains("lower volume") -> {
                val stream = if (text.contains("ring")) AudioManager.STREAM_RING else AudioManager.STREAM_MUSIC
                audio.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                "🔉 Volume turned down."
            }
            text in listOf("max volume", "full volume") -> {
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, max, AudioManager.FLAG_SHOW_UI)
                "🔊 Media volume set to maximum."
            }
            text in listOf("pause music", "pause song", "stop music", "pause media") -> {
                dispatchMediaKey(audio, KeyEvent.KEYCODE_MEDIA_PAUSE)
                "⏸️ Paused playback."
            }
            text in listOf("resume music", "resume song", "continue music", "play/pause") -> {
                dispatchMediaKey(audio, KeyEvent.KEYCODE_MEDIA_PLAY)
                "▶️ Resumed playback."
            }
            text in listOf("next song", "next track", "skip song", "skip track") -> {
                dispatchMediaKey(audio, KeyEvent.KEYCODE_MEDIA_NEXT)
                "⏭️ Skipped to next track."
            }
            text in listOf("previous song", "previous track", "prev song") -> {
                dispatchMediaKey(audio, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                "⏮️ Went to previous track."
            }
            else -> null
        }
    }

    private fun dispatchMediaKey(audio: AudioManager, keyCode: Int) {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    private fun handleSettingsShortcut(context: Context, text: String): String? {
        val action = when {
            text.matches(Regex("^(?:open\\s+)?(?:wi-?fi|internet)\\s+settings$")) ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_INTERNET_CONNECTIVITY
                else Settings.ACTION_WIFI_SETTINGS
            text.matches(Regex("^(?:open\\s+)?bluetooth\\s+settings$")) -> Settings.ACTION_BLUETOOTH_SETTINGS
            text.matches(Regex("^(?:open\\s+)?display\\s+settings$")) -> Settings.ACTION_DISPLAY_SETTINGS
            text.matches(Regex("^(?:open\\s+)?sound\\s+settings$")) -> Settings.ACTION_SOUND_SETTINGS
            text.matches(Regex("^(?:open\\s+)?battery\\s+settings$")) -> Intent.ACTION_POWER_USAGE_SUMMARY
            text.matches(Regex("^(?:open\\s+)?location\\s+settings$")) -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            text.matches(Regex("^(?:open\\s+)?accessibility\\s+settings$")) -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            text.matches(Regex("^(?:open\\s+)?overlay\\s+settings$")) -> Settings.ACTION_MANAGE_OVERLAY_PERMISSION
            text.matches(Regex("^(?:open\\s+)?app\\s+settings$")) -> Settings.ACTION_APPLICATION_DETAILS_SETTINGS
            else -> null
        } ?: return null

        return try {
            val intent = Intent(action).apply {
                if (action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS || action == Settings.ACTION_MANAGE_OVERLAY_PERMISSION) {
                    data = Uri.parse("package:${context.packageName}")
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "⚙️ Opening Settings..."
        } catch (e: Exception) {
            "Couldn't open that settings screen: ${e.message}"
        }
    }

    private fun handleDirectEmail(context: Context, raw: String): String? {
        val m = Regex(
            "^(?:send\\s+(?:an\\s+)?)?email\\s+(?:to\\s+)?([A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,})(?:\\s+(?:saying|about|with|:)\\s+(.+))?$",
            RegexOption.IGNORE_CASE
        ).find(raw) ?: return null
        val address = m.groupValues[1].trim()
        val body = m.groupValues[2].trim()
        return try {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$address")).apply {
                if (body.isNotEmpty()) putExtra(Intent.EXTRA_TEXT, body)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "✉️ Opening email composer to $address..."
        } catch (e: Exception) {
            "Couldn't open an email app: ${e.message}"
        }
    }

    // ============================================================
    // OPEN APP BY NAME
    // ============================================================

    private fun extractOpenAppTarget(text: String): String? {
        val patterns = listOf(
            // Stop at "and"/"then" so "open Instagram and send messages to
            // Zawad" extracts just "Instagram", not the entire sentence —
            // this was silently making every compound "open X and do Y"
            // command fail, since the too-long "app name" never matched
            // any installed app's label.
            Regex("^open\\s+(.+?)(?:\\s+and\\s+.+)?$"),
            Regex("^launch\\s+(.+?)(?:\\s+and\\s+.+)?$"),
            Regex("^start\\s+(.+)\\s+app$"),
            Regex("^(.+)\\s+kholo$"),
            Regex("^(.+)\\s+chalu koro$")
        )
        for (pattern in patterns) {
            val match = pattern.find(text)
            if (match != null) {
                val candidate = match.groupValues[1].trim()
                // Avoid swallowing other command types that also start with
                // "open" (e.g. "open a search for X", handled elsewhere).
                if (candidate.isNotEmpty() && !candidate.startsWith("search")
                    && !candidate.startsWith("a search")
                ) {
                    return candidate
                }
            }
        }
        return null
    }

    private fun openApp(context: Context, appName: String): String {
        val packageManager = context.packageManager
        val wanted = appName.trim().lowercase()
        if (wanted.isEmpty()) return "Which app should I open?"

        // Only apps that actually have a launcher icon are candidates — the old code could
        // pick a background/system package first and then fail with "couldn't open it".
        val launchable = packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { packageManager.getLaunchIntentForPackage(it.packageName) != null }
            .map { it to packageManager.getApplicationLabel(it).toString() }

        // Best match wins: exact name ("YouTube") beats a name that merely starts with
        // it ("YouTube Music"), which beats one that just contains it. Previously the first
        // loose match in install order won, so "open youtube" could open YouTube Music/Kids.
        // The reverse check (label inside the spoken name) needs a few characters so a
        // one/two-letter app label can't match almost any sentence.
        val match = launchable.firstOrNull { (_, label) -> label.lowercase() == wanted }
            ?: launchable.firstOrNull { (_, label) -> label.lowercase().startsWith(wanted) }
            ?: launchable.firstOrNull { (_, label) -> label.lowercase().contains(wanted) }
            ?: launchable.firstOrNull { (_, label) -> label.length >= 4 && wanted.contains(label.lowercase()) }

        if (match == null) {
            return "I couldn't find an app called \"$appName\" on this phone."
        }

        val (appInfo, label) = match
        val launchIntent = packageManager.getLaunchIntentForPackage(appInfo.packageName)
            ?: return "Found \"$appName\" but couldn't open it."
        return try {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launchIntent)
            "📱 Opening $label..."
        } catch (e: Exception) {
            "Found \"$label\" but couldn't open it: ${e.message}"
        }
    }

    // ============================================================
    // YOUTUBE
    // ============================================================

    private fun extractYoutubeQuery(text: String): String? {
        val patterns = listOf(
            Regex("^play\\s+(.+)\\s+on youtube$"),
            Regex("^search\\s+(.+)\\s+on youtube$"),
            Regex("^youtube\\s+(.+)$"),
            Regex("^(.+)\\s+youtube e cholao$")
        )
        for (pattern in patterns) {
            val match = pattern.find(text)
            if (match != null) return match.groupValues[1].trim()
        }
        return null
    }

    private fun openYoutubeSearch(context: Context, query: String): String {
        return try {
            val encoded = Uri.encode(query)
            val packageManager = context.packageManager

            // vnd.youtube:search?query=... is not a real registered YouTube
            // deep link (unlike vnd.youtube://VIDEO_ID for a specific video),
            // so it was silently failing to resolve and always falling
            // through to the browser. The reliable way to force the YouTube
            // APP (not a browser) to handle a search is to use the normal
            // youtube.com search URL but explicitly target the app's package
            // — Android then hands it straight to the app via its own App
            // Links registration instead of showing a browser/chooser.
            val youtubeAppIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://www.youtube.com/results?search_query=$encoded")
            )
            youtubeAppIntent.setPackage("com.google.android.youtube")
            youtubeAppIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

            if (youtubeAppIntent.resolveActivity(packageManager) != null) {
                context.startActivity(youtubeAppIntent)
            } else {
                // YouTube app genuinely not installed — fall back to browser.
                val webIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.youtube.com/results?search_query=$encoded")
                )
                webIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(webIntent)
            }
            "▶️ Searching YouTube for \"$query\"..."
        } catch (e: Exception) {
            "Couldn't open YouTube: ${e.message}"
        }
    }

    // ============================================================
    // MUSIC (Spotify if installed, else YouTube Music, else YouTube)
    // ============================================================

    private fun extractMusicQuery(text: String): String? {
        val patterns = listOf(
            Regex("^play\\s+(.+)\\s+song$"),
            Regex("^play music\\s+(.+)$"),
            Regex("^play\\s+(.+)$")
        )
        for (pattern in patterns) {
            val match = pattern.find(text)
            if (match != null) {
                val candidate = match.groupValues[1].trim()
                if (candidate.isNotEmpty() && !candidate.endsWith("on youtube")) {
                    return candidate
                }
            }
        }
        return null
    }

    private fun playMusic(context: Context, query: String): String {
        val packageManager = context.packageManager
        val encoded = Uri.encode(query)

        // Try Spotify first.
        val spotifyIntent = Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:$encoded"))
        if (spotifyIntent.resolveActivity(packageManager) != null) {
            spotifyIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(spotifyIntent)
            return "🎵 Searching Spotify for \"$query\"..."
        }

        // Fall back to YouTube Music if installed.
        val ytMusicIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://music.youtube.com/search?q=$encoded"))
        ytMusicIntent.setPackage("com.google.android.apps.youtube.music")
        if (ytMusicIntent.resolveActivity(packageManager) != null) {
            ytMusicIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(ytMusicIntent)
            return "🎵 Searching YouTube Music for \"$query\"..."
        }

        // Last resort: plain YouTube search.
        return openYoutubeSearch(context, query)
    }

    // ============================================================
    // SEND SMS
    // ============================================================

    private fun extractSmsTarget(text: String): Pair<String, String>? {
        val patterns = listOf(
            Regex("^text\\s+(\\w+)\\s+saying\\s+(.+)$"),
            Regex("^text\\s+(\\w+)\\s+(.+)$"),
            Regex("^message\\s+(\\w+)\\s+saying\\s+(.+)$"),
            Regex("^send\\s+(\\w+)\\s+a message\\s+(.+)$")
        )
        for (pattern in patterns) {
            val match = pattern.find(text)
            if (match != null) {
                return Pair(match.groupValues[1].trim(), match.groupValues[2].trim())
            }
        }
        return null
    }

    /** Context.getSystemService(SmsManager) only exists on Android 12+ (API 31); on
     * Android 8–11 it returns null, which made texting silently fail there. */
    @Suppress("DEPRECATION")
    private fun obtainSmsManager(context: Context): android.telephony.SmsManager {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            context.getSystemService(android.telephony.SmsManager::class.java)
                ?: android.telephony.SmsManager.getDefault()
        } else {
            android.telephony.SmsManager.getDefault()
        }
    }

    private fun openSms(context: Context, contactName: String, message: String): String {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return "I need SMS permission to text \"$contactName\". Please grant it in app settings."
        }

        val phoneNumber = ContactResolver.findPhoneNumberForContact(context, contactName)
            ?: return "I couldn't find a contact named \"$contactName\" to text."

        return try {
            val smsManager = obtainSmsManager(context)
            // divideMessage handles texts longer than a single 160-char SMS.
            val parts = smsManager.divideMessage(message)
            if (parts.size > 1) {
                smsManager.sendMultipartTextMessage(phoneNumber, null, parts, null, null)
            } else {
                smsManager.sendTextMessage(phoneNumber, null, message, null, null)
            }
            "💬 Texted $contactName: \"$message\""
        } catch (e: Exception) {
            "Couldn't send the text: ${e.message}"
        }
    }

    // ============================================================
    // WHATSAPP
    // ============================================================

    /** Opens a WhatsApp chat with the contact, pre-filled with the message.
     * NOTE: unlike SMS, WhatsApp does not expose an API to send fully
     * automatically — the user has to tap WhatsApp's own send button once
     * the chat opens. This is a real WhatsApp/Android limitation, not
     * something this app can bypass. */
    private fun toInternationalDigits(context: Context, raw: String): String {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
        val iso = (tm?.simCountryIso?.takeIf { it.isNotBlank() }
            ?: tm?.networkCountryIso?.takeIf { it.isNotBlank() }
            ?: java.util.Locale.getDefault().country.takeIf { it.isNotBlank() }
            ?: "BD").uppercase()
        val e164 = try {
            android.telephony.PhoneNumberUtils.formatNumberToE164(raw, iso)
        } catch (e: Exception) {
            null
        }
        val digits = (e164 ?: raw).filter { it.isDigit() }
        // Bangladesh fallback if the formatter couldn't help: 01XXXXXXXXX -> 8801XXXXXXXXX
        return if (e164 == null && digits.startsWith("01") && digits.length == 11) "880" + digits.substring(1) else digits
    }

    private fun openWhatsAppChat(context: Context, contactName: String, message: String): String {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return "I need Contacts permission to find \"$contactName\". Please grant it in app settings."
        }

        val phoneNumber = ContactResolver.findPhoneNumberForContact(context, contactName)
            ?: return "I couldn't find a contact named \"$contactName\" to message on WhatsApp."

        // WhatsApp's link needs country-code + digits, no "+", spaces or punctuation. Contacts
        // are often saved in local form (01XXXXXXXXX) — without the country code WhatsApp says
        // "Couldn't look up phone number ... missing a country code", so convert it first.
        val cleanedNumber = toInternationalDigits(context, phoneNumber)

        return try {
            val encodedMessage = Uri.encode(message)
            val packageManager = context.packageManager

            val intent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://api.whatsapp.com/send?phone=$cleanedNumber&text=$encodedMessage")
            )
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

            // Prefer regular WhatsApp, fall back to WhatsApp Business if
            // that's what's installed instead.
            val whatsappIntent = Intent(intent).setPackage("com.whatsapp")
            val businessIntent = Intent(intent).setPackage("com.whatsapp.w4b")

            when {
                whatsappIntent.resolveActivity(packageManager) != null -> {
                    context.startActivity(whatsappIntent)
                    "💬 Opening WhatsApp chat with $contactName, message ready — tap send in WhatsApp to deliver it."
                }
                businessIntent.resolveActivity(packageManager) != null -> {
                    context.startActivity(businessIntent)
                    "💬 Opening WhatsApp Business chat with $contactName, message ready — tap send to deliver it."
                }
                else -> "WhatsApp doesn't seem to be installed on this phone."
            }
        } catch (e: Exception) {
            "Couldn't open WhatsApp: ${e.message}"
        }
    }

    // ============================================================
    // OPEN WEBSITE
    // ============================================================

    private fun extractWebsiteTarget(text: String): String? {
        val patterns = listOf(
            Regex("^open\\s+website\\s+(.+)$"),
            Regex("^go to\\s+(.+\\.\\w{2,})$"),
            Regex("^open\\s+(\\S+\\.\\w{2,})$")
        )
        for (pattern in patterns) {
            val match = pattern.find(text)
            if (match != null) return match.groupValues[1].trim()
        }
        return null
    }

    private fun openWebsite(context: Context, site: String): String {
        return try {
            var url = site
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                url = "https://$url"
            }
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            "🌐 Opening $site..."
        } catch (e: Exception) {
            "Couldn't open that website: ${e.message}"
        }
    }

    // ============================================================
    // GOOGLE SEARCH
    // ============================================================

    private fun extractGoogleSearchQuery(text: String): String? {
        val patterns = listOf(
            Regex("^search\\s+(.+)\\s+on google$"),
            Regex("^google\\s+(.+)$"),
            Regex("^search for\\s+(.+)$")
        )
        for (pattern in patterns) {
            val match = pattern.find(text)
            if (match != null) return match.groupValues[1].trim()
        }
        return null
    }

    private fun openGoogleSearch(context: Context, query: String): String {
        return try {
            val encoded = Uri.encode(query)
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=$encoded"))
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            "🔍 Searching Google for \"$query\"..."
        } catch (e: Exception) {
            "Couldn't search: ${e.message}"
        }
    }
}
