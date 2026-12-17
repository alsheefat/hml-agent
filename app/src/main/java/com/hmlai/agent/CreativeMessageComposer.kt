package com.hmlai.agent

import android.content.Context
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class CreativeMessageIntent(
    val app: MsgApp,
    val recipient: String,
    val occasionOrPrompt: String,
    val originalGoal: String
)

/**
 * Turns high-level social requests without literal message text (for example,
 * "wish Donald Trump His birthday in Instagram" or "congratulate Rafiq on WhatsApp")
 * into a polished, ready-to-send message using the chat AI (with an offline fallback)
 * before QuickSkills or the vision runner opens the target app.
 */
object CreativeMessageComposer {

    private const val CHAT_URL = "https://hml-agent-server.onrender.com/chat"
    private const val APPS =
        "(whatsapp|whats app|messenger|facebook messenger|fb messenger|telegram|instagram|insta)"
    private val flags = setOf(RegexOption.IGNORE_CASE)

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    // "wish Donald Trump His birthday in Instagram" / "congratulate Sarah on her new job on WhatsApp"
    private val wishPattern = Regex(
        """^(?:please\s+)?(?:wish|greet|congratulate)\s+(.+?)\s+(?:(?:on|for|about)\s+(?:(?:his|her|their|a|an)\s+)?|(?:his|her|their|(?:a\s+)?happy|a\s+merry|a\s+good)\s+)(.+?)\s+(?:in|on|via|using|through)\s+$APPS(?:\s+(?:dm|dms|chat|message|inbox))?\.?$""",
        flags
    )

    // Fallback when no preposition/pronoun separates name and occasion: "wish Abbu Eid Mubarak via Messenger"
    private val wishDirectOccasionPattern = Regex(
        """^(?:please\s+)?(?:wish|greet|congratulate)\s+(.+?)\s+((?:eid(?:\s+mubarak)?|birthday|bday|anniversary|new\s+year|christmas|ramadan|good\s+morning|good\s+night|good\s+luck|best\s+of\s+luck|congrats|congratulations).*?)\s+(?:in|on|via|using|through)\s+$APPS(?:\s+(?:dm|dms|chat|message|inbox))?\.?$""",
        flags
    )

    // "wish Donald Trump in Instagram for his birthday"
    private val wishAppFirstPattern = Regex(
        """^(?:please\s+)?(?:wish|greet|congratulate)\s+(.+?)\s+(?:in|on|via|using|through)\s+$APPS(?:\s+(?:dm|dms|chat))?\s+(?:for|on|about|his|her|their)?\s*(.+?)\.?$""",
        flags
    )

    // "send a beautiful birthday wish to Donald Trump on Instagram" / "write a nice good night note to Maya in Messenger"
    private val composeSendPattern = Regex(
        """^(?:please\s+)?(?:send|write|dm|drop|leave)\s+(?:a\s+|an\s+)?((?:beautiful|nice|sweet|warm|cute|lovely|heartfelt|funny|cool|short|special|birthday|anniversary|eid|good\s+morning|good\s+night|thank\s+you|congratulations?|apology|sorry|get\s+well)[^"]*?)\s+(?:wish|message|msg|text|note|greeting|dm)?\s*to\s+(.+?)\s+(?:in|on|via|using|through)\s+$APPS(?:\s+(?:dm|dms|chat|inbox))?\.?$""",
        flags
    )

    // "dm Donald Trump in Instagram to wish him happy birthday"
    private val dmAboutPattern = Regex(
        """^(?:please\s+)?(?:dm|message|text|msg)\s+(.+?)\s+(?:in|on|via|using|through)\s+$APPS(?:\s+(?:dm|dms))?\s+(?:to\s+wish\s+(?:him|her|them)\s+|about\s+|for\s+|wishing\s+(?:him|her|them)\s+)(.+?)\.?$""",
        flags
    )

    fun extract(goalRaw: String): CreativeMessageIntent? {
        val goal = goalRaw.trim()
        if (goal.isEmpty() || goal.contains('\n')) return null

        wishPattern.matchEntire(goal)?.let { m ->
            val app = appFor(m.groupValues[3]) ?: return null
            val person = cleanPerson(m.groupValues[1])
            val occasion = m.groupValues[2].trim()
            if (person.isNotEmpty() && occasion.isNotEmpty()) {
                return CreativeMessageIntent(app, person, occasion, goal)
            }
        }

        wishDirectOccasionPattern.matchEntire(goal)?.let { m ->
            val app = appFor(m.groupValues[3]) ?: return null
            val person = cleanPerson(m.groupValues[1])
            val occasion = m.groupValues[2].trim()
            if (person.isNotEmpty() && occasion.isNotEmpty()) {
                return CreativeMessageIntent(app, person, occasion, goal)
            }
        }

        wishAppFirstPattern.matchEntire(goal)?.let { m ->
            val app = appFor(m.groupValues[2]) ?: return null
            val person = cleanPerson(m.groupValues[1])
            val occasion = m.groupValues[3].trim()
            if (person.isNotEmpty() && occasion.isNotEmpty()) {
                return CreativeMessageIntent(app, person, occasion, goal)
            }
        }

        composeSendPattern.matchEntire(goal)?.let { m ->
            val app = appFor(m.groupValues[3]) ?: return null
            val styleAndTopic = m.groupValues[1].trim()
            val person = cleanPerson(m.groupValues[2])
            if (person.isNotEmpty() && styleAndTopic.isNotEmpty()) {
                return CreativeMessageIntent(app, person, styleAndTopic, goal)
            }
        }

        dmAboutPattern.matchEntire(goal)?.let { m ->
            val app = appFor(m.groupValues[2]) ?: return null
            val person = cleanPerson(m.groupValues[1])
            val occasion = m.groupValues[3].trim()
            if (person.isNotEmpty() && occasion.isNotEmpty()) {
                return CreativeMessageIntent(app, person, occasion, goal)
            }
        }

        return null
    }

    fun composeMessage(
        context: Context,
        intent: CreativeMessageIntent,
        callback: (String) -> Unit
    ) {
        val prompt = buildString {
            append("Write ONLY the ready-to-send direct message text for this user request: \"")
            append(intent.originalGoal)
            append("\". Recipient: ")
            append(intent.recipient)
            append(". Topic/occasion: ")
            append(intent.occasionOrPrompt)
            append(". Keep it warm, genuine, natural, 1-3 short sentences with 1-2 fitting emojis. ")
            append("Output ONLY the message itself — no surrounding quotes, no labels, no explanation.")
        }

        val profile = JSONObject().apply {
            put("name_en", UserProfileStore.getNameEn(context))
            put("name_bn", UserProfileStore.getNameBn(context))
            put("notes", UserProfileStore.getNotes(context))
        }

        val payload = JSONObject().apply {
            put("message", prompt)
            put("reaction_required", false)
            put("attachments", JSONArray())
            put("images", JSONArray())
            put("attachment_names", JSONArray())
            put("history", JSONArray())
            put("profile", profile)
        }.toString()

        val request = Request.Builder()
            .url(CHAT_URL)
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                callback(fallbackMessage(intent))
            }

            override fun onResponse(call: Call, response: okhttp3.Response) {
                val body = response.body?.string()
                if (!response.isSuccessful || body.isNullOrBlank()) {
                    callback(fallbackMessage(intent))
                    return
                }
                val answer = try {
                    JSONObject(body).optString("answer", "")
                } catch (_: Exception) {
                    ""
                }
                val cleaned = cleanGeneratedMessage(answer)
                callback(if (cleaned.length >= 4) cleaned else fallbackMessage(intent))
            }
        })
    }

    private fun cleanGeneratedMessage(raw: String): String {
        var s = raw.trim()
        // Strip common AI preambles if the server included one despite instructions.
        s = s.replace(Regex("^(?:here(?:'s| is)\\s+(?:a\\s+)?(?:message|wish|text|dm)[^:]*:\\s*)", RegexOption.IGNORE_CASE), "")
        s = s.trim().trim('"', '“', '”', '\'', '‘', '’').trim()
        return s.take(450)
    }

    fun fallbackMessage(intent: CreativeMessageIntent): String {
        val o = intent.occasionOrPrompt.lowercase()
        val firstName = intent.recipient.split(" ").firstOrNull()?.takeIf { it.isNotBlank() } ?: intent.recipient
        return when {
            "birthday" in o || "bday" in o ->
                "Happy Birthday, $firstName! Wishing you a wonderful year ahead filled with good health, joy, and continued success! 🎂🎉"
            "anniversary" in o ->
                "Happy Anniversary, $firstName! Wishing you many more years of happiness together! 🎉💐"
            "eid" in o ->
                "Eid Mubarak, $firstName! May this blessed day bring peace, joy, and prosperity to you and your family! 🌙✨"
            "good morning" in o ->
                "Good morning, $firstName! Hope you have an amazing and productive day ahead! ☀️"
            "good night" in o ->
                "Good night, $firstName! Wishing you peaceful rest and sweet dreams! 🌙"
            "congrat" in o || "job" in o || "promo" in o || "win" in o || "exam" in o ->
                "Huge congratulations, $firstName! Wishing you even greater success ahead! 🎉👏"
            "thank" in o ->
                "Thank you so much, $firstName! Truly appreciate everything you did! 🙏"
            "sorry" in o || "apolog" in o ->
                "Hey $firstName, I'm really sorry about earlier. Hope we can sort everything out smoothly! 🙏"
            else ->
                "Hey $firstName, sending you warm wishes on ${intent.occasionOrPrompt}! Hope everything is going great! ✨"
        }
    }

    private fun cleanPerson(raw: String): String =
        raw.trim().trim('"', '“', '”', '\'', '‘', '’')
            .removePrefix("my ").removePrefix("My ")
            .trim()

    private fun appFor(token: String): MsgApp? {
        val t = token.lowercase().trim()
        return when {
            t.contains("whats") -> MsgApp("WhatsApp", listOf("com.whatsapp", "com.whatsapp.w4b"))
            t.contains("messenger") -> MsgApp("Messenger", listOf("com.facebook.orca"))
            t.contains("telegram") -> MsgApp("Telegram", listOf("org.telegram.messenger", "org.telegram.messenger.web"))
            t.contains("insta") -> MsgApp("Instagram", listOf("com.instagram.android"))
            else -> null
        }
    }
}
