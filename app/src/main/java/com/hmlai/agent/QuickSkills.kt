package com.hmlai.agent

import android.content.Context
import android.content.Intent
import android.net.Uri

sealed class SkillOutcome {
    data class Success(val message: String) : SkillOutcome()

    /** [stopHere] = stop now and tell the user (don't hand over to the planner, e.g. a message may already be sent). */
    data class Failure(val reason: String, val stopHere: Boolean = false) : SkillOutcome()
}

class SkillEnv(
    val context: Context,
    val service: HmlAccessibilityService,
    val tools: UiTools,
    val status: (String) -> Unit
) {
    val screenHeight: Int get() = context.resources.displayMetrics.heightPixels

    /** Opens the first installed package from [packages]; returns which one, or null. */
    fun launchPackage(packages: List<String>, freshStart: Boolean): String? {
        val pm = context.packageManager
        for (pkg in packages) {
            val intent = pm.getLaunchIntentForPackage(pkg) ?: continue
            var flags = Intent.FLAG_ACTIVITY_NEW_TASK
            if (freshStart) flags = flags or Intent.FLAG_ACTIVITY_CLEAR_TASK
            intent.addFlags(flags)
            try {
                service.startActivity(intent)
                return pkg
            } catch (_: Exception) {
            }
        }
        return null
    }
}

interface QuickSkill {
    fun run(env: SkillEnv): SkillOutcome
}

/**
 * Built-in, deterministic skills for the most common phone tasks. They read the real screen and
 * act step by step with verification, instead of asking a remote planner to guess each tap.
 * If a skill can't finish, the normal planner takes over from the current screen.
 */
object QuickSkills {

    private const val APPS =
        "(whatsapp|whats app|messenger|facebook messenger|fb messenger|telegram|instagram|insta)"
    private val flags = setOf(RegexOption.IGNORE_CASE)

    private val sendMessageToSaying = Regex(
        """(?:send|write)\s+(?:a\s+)?(?:message|msg|text)\s+to\s+(.+?)\s+(?:in|on|via|using|through)\s+$APPS\s+(?:saying|that says|that|with|:)\s*["“'‘]?(.+?)["”'’]?""",
        flags
    )
    private val sendMessageToSayingApp = Regex(
        """(?:send|write)\s+(?:a\s+)?(?:message|msg|text)\s+to\s+(.+?)\s+(?:saying|that says|:)\s*["“'‘]?(.+?)["”'’]?\s+(?:in|on|via|using|through)\s+$APPS""",
        flags
    )
    private val sendTo = Regex(
        """(?:please\s+)?(?:send|text|message|dm)\s+(?:a\s+)?(?:message\s+|msg\s+|text\s+)?(?:saying\s+|that\s+says\s+)?["“'‘]?(.+?)["”'’]?\s+to\s+(.+?)\s+(?:in|on|via|using|through)\s+$APPS""",
        flags
    )
    private val messageSaying = Regex(
        """(?:message|text|dm|msg)\s+(.+?)\s+(?:in|on|via|using|through)\s+$APPS\s+(?:saying|that|with|:)\s*["“'‘]?(.+?)["”'’]?""",
        flags
    )
    private val messageSayingFirst = Regex(
        """(?:message|text|dm|msg)\s+(.+?)\s+(?:saying|that says|:)\s*["“'‘]?(.+?)["”'’]?\s+(?:in|on|via|using|through)\s+$APPS""",
        flags
    )
    private val tellOn = Regex(
        """tell\s+(\S+)\s+(.+?)\s+(?:in|on|via|using|through)\s+$APPS""",
        flags
    )
    private val playOnYoutube = Regex(
        """(?:please\s+)?(?:play|watch|open)\s+(.+?)\s+(?:on|in|from)\s+youtube""",
        flags
    )
    private val playAnything = Regex("""(?:please\s+)?(?:play|watch)\s+(.+)""", flags)
    private val otherPlatforms = listOf(
        "spotify", "gaana", "wynk", "netflix", "hotstar", "prime video", "amazon", "instagram",
        "facebook", "tiktok", "play store", "playstore", "game", "ludo", "pubg", "free fire"
    )

    // Stage 28 skills
    private val mapsTo = Regex(
        """(?:please\s+)?(?:open\s+)?(?:maps?|google\s+maps?|directions?)\s+(?:to|for|of|near)?\s*(.+)""",
        flags
    )
    private val directionsTo = Regex(
        """(?:please\s+)?(?:get|show|give)\s+(?:me\s+)?directions?\s+(?:to|for)\s+(.+)""",
        flags
    )
    private val callContact = Regex(
        """(?:please\s+)?(?:call|phone|dial|ring)\s+(.+)""",
        flags
    )
    private val downloadApp = Regex(
        """(?:please\s+)?(?:download|install|get)\s+(?:me\s+)?(?:the\s+)?(?:app\s+)?(.+)""",
        flags
    )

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

    private fun clean(s: String): String = s.trim().trim('"', '“', '”', '\'', '‘', '’').trim()

    /** Returns a skill for goals it fully understands, otherwise null (the planner handles it). */
    fun match(goalRaw: String): QuickSkill? {
        val goal = goalRaw.trim()
        if (goal.contains('\n')) return null // follow-ups / corrected goals go to the planner

        // ---- messaging ----
        sendMessageToSaying.matchEntire(goal)?.let { m ->
            val app = appFor(m.groupValues[2]) ?: return null
            return MessageSkill(app, person(m.groupValues[1]), clean(m.groupValues[3]))
        }
        sendMessageToSayingApp.matchEntire(goal)?.let { m ->
            val app = appFor(m.groupValues[3]) ?: return null
            return MessageSkill(app, person(m.groupValues[1]), clean(m.groupValues[2]))
        }
        sendTo.matchEntire(goal)?.let { m ->
            val app = appFor(m.groupValues[3]) ?: return null
            return MessageSkill(app, person(m.groupValues[2]), clean(m.groupValues[1]))
        }
        messageSaying.matchEntire(goal)?.let { m ->
            val app = appFor(m.groupValues[2]) ?: return null
            return MessageSkill(app, person(m.groupValues[1]), clean(m.groupValues[3]))
        }
        messageSayingFirst.matchEntire(goal)?.let { m ->
            val app = appFor(m.groupValues[3]) ?: return null
            return MessageSkill(app, person(m.groupValues[1]), clean(m.groupValues[2]))
        }
        tellOn.matchEntire(goal)?.let { m ->
            val app = appFor(m.groupValues[3]) ?: return null
            return MessageSkill(app, person(m.groupValues[1]), clean(m.groupValues[2]))
        }

        // ---- YouTube ----
        playOnYoutube.matchEntire(goal)?.let { m -> return YouTubeSkill(clean(m.groupValues[1])) }
        playAnything.matchEntire(goal)?.let { m ->
            val lower = goal.lowercase()
            if (lower.contains("chess")) return ChessSkill()
            if (otherPlatforms.none { lower.contains(it) }) return YouTubeSkill(clean(m.groupValues[1]))
        }

        // ---- Stage 28: Maps / Directions ----
        mapsTo.matchEntire(goal)?.let { m -> return MapsSkill(clean(m.groupValues[1])) }
        directionsTo.matchEntire(goal)?.let { m -> return MapsSkill(clean(m.groupValues[1])) }

        // ---- Stage 28/30: Call contact (with optional SIM 1 / SIM 2) ----
        callContact.matchEntire(goal)?.let { m ->
            val rawBody = clean(m.groupValues[1])
            val parsed = SimCallHelper.splitTargetAndSim(rawBody)
            val name = parsed.target
            // Avoid matching "call me later" style phrases
            if (name.length in 2..40 && !name.contains(" me ") && !name.startsWith("me ")) {
                return CallSkill(name, parsed.simSlotIndex, parsed.carrierQuery, parsed.rawSimLabel)
            }
        }

        // ---- Install from the right store ----
        downloadApp.matchEntire(goal)?.let { m ->
            val raw = clean(m.groupValues[1])
            val lower = raw.lowercase()
            if (lower.contains("update") || lower == "hml" || lower.contains("hml agent")) return null
            return InstallAppSkill(raw)
        }

        if (goal.lowercase().contains("chess")) return ChessSkill()

        return null
    }

    private fun person(raw: String): String = clean(raw).removePrefix("my ").removePrefix("My ").trim()
}

data class MsgApp(val label: String, val packages: List<String>)

// =====================================================================================
// YouTube: search -> pick the right video -> open it -> verify the player is showing
// =====================================================================================
class YouTubeSkill(private val query: String) : QuickSkill {

    private val youtube = "com.google.android.youtube"

    private class Candidate(val node: UiNode, val title: String, val channel: String, val ageMinutes: Long)

    override fun run(env: SkillEnv): SkillOutcome {
        val tools = env.tools
        val wantsLatest = Regex("""\b(latest|newest|recent|new)\b""", RegexOption.IGNORE_CASE).containsMatchIn(query)

        env.status("Searching YouTube for \"$query\"")
        // The results page is opened directly through a link, so nothing has to be typed on the
        // keyboard and no Search key has to be found.
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (env.context.packageManager.getLaunchIntentForPackage(youtube) != null) intent.setPackage(youtube)
        try {
            env.service.startActivity(intent)
        } catch (e: Exception) {
            return SkillOutcome.Failure("Couldn't open YouTube")
        }

        tools.waitFor(12_000) { if (tools.activePackage() == youtube) true else null }
            ?: return SkillOutcome.Failure("The YouTube app didn't open")

        env.status("Looking for the video")
        tools.waitFor(15_000, 500) { candidates(tools.snapshot()).takeIf { it.isNotEmpty() } }
            ?: return SkillOutcome.Failure("No video results appeared")
        tools.sleep(1200) // let more results load so \"latest\" can compare them

        val chosen = pick(candidates(tools.snapshot()), wantsLatest)
            ?: return SkillOutcome.Failure("Couldn't pick a video from the results")

        env.status("Opening: ${chosen.title.take(60)}")
        tools.click(chosen.node)
        var playing = tools.waitFor(9_000, 500) { if (isPlayerScreen(tools.snapshot())) true else null }
        if (playing == null) {
            // One retry on a fresh copy of the results.
            val retry = pick(candidates(tools.snapshot()), wantsLatest)
            if (retry != null) {
                tools.click(retry.node)
                playing = tools.waitFor(8_000, 500) { if (isPlayerScreen(tools.snapshot())) true else null }
            }
        }
        return if (playing != null) {
            SkillOutcome.Success("▶️ Playing \"${chosen.title}\" on YouTube.")
        } else {
            SkillOutcome.Failure("The video didn't open")
        }
    }

    private fun candidates(nodes: List<UiNode>): List<Candidate> {
        val out = ArrayList<Candidate>()
        for (node in nodes) {
            val d = node.desc
            if (d.length < 25) continue
            val l = d.lowercase()
            val looksLikeVideo = l.contains("play video") || (l.contains(" views") && l.contains(" ago") && l.contains(" - "))
            if (!looksLikeVideo) continue
            if (l.contains("play short") || l.contains("shorts") || l.contains("sponsored") || l.startsWith("ad ")) continue
            val title = d.substringBefore(" - ").trim()
            val channel = Regex("""go to channel (.+?) - """, RegexOption.IGNORE_CASE).find(d)?.groupValues?.get(1)?.trim().orEmpty()
            out.add(Candidate(node, title, channel, ageMinutes(d)))
        }
        return out.sortedBy { it.node.bounds.top }.distinctBy { it.title }
    }

    private fun ageMinutes(desc: String): Long {
        val m = Regex("""(\d+)\s+(second|minute|hour|day|week|month|year)s?\s+ago""", RegexOption.IGNORE_CASE).find(desc)
            ?: return Long.MAX_VALUE
        val n = m.groupValues[1].toLongOrNull() ?: return Long.MAX_VALUE
        return when (m.groupValues[2].lowercase()) {
            "second" -> 0L
            "minute" -> n
            "hour" -> n * 60
            "day" -> n * 1_440
            "week" -> n * 10_080
            "month" -> n * 43_200
            else -> n * 525_600
        }
    }

    private fun pick(list: List<Candidate>, wantsLatest: Boolean): Candidate? {
        if (list.isEmpty()) return null
        if (!wantsLatest) return list.first()
        // "latest video": prefer videos from the channel that was named, then the newest of those.
        val stop = setOf("latest", "newest", "recent", "new", "video", "videos", "song", "official", "full")
        val entity = UiTools.norm(query).split(" ").filter { it.isNotEmpty() && it !in stop }.joinToString("")
        val matching = if (entity.isEmpty()) emptyList() else list.filter {
            val channel = UiTools.norm(it.channel).replace(" ", "")
            channel.isNotEmpty() && (channel.contains(entity) || (channel.length >= 4 && entity.contains(channel)))
        }
        val pool = if (matching.isNotEmpty()) matching else list
        return pool.take(6).minByOrNull { it.ageMinutes }
    }

    private fun isPlayerScreen(nodes: List<UiNode>): Boolean {
        val markers = setOf(
            "minimize", "pause video", "play video", "enter fullscreen", "enter full screen",
            "video player", "expand mini player", "autoplay is on", "autoplay is off"
        )
        return nodes.any {
            val d = it.desc.lowercase()
            val t = it.text.lowercase()
            d in markers || t == "subscribe" || t == "subscribed" || d == "subscribe"
        }
    }
}

// =====================================================================================
// Messaging: open app -> search the person -> open the chat -> type -> Send -> verify
// =====================================================================================
class MessageSkill(
    private val app: MsgApp,
    private val person: String,
    private val message: String
) : QuickSkill {

    override fun run(env: SkillEnv): SkillOutcome {
        val tools = env.tools
        if (person.isBlank() || message.isBlank()) return SkillOutcome.Failure("I need both a name and a message")

        if (app.label == "Instagram") {
            return runInstagram(env)
        }

        // Fast path for WhatsApp if the contact resolves cleanly to a phone number.
        if (app.label == "WhatsApp") {
            val resolved = ContactResolver.resolve(env.context, person)
            if (resolved is ContactResolution.Found) {
                val intl = toWhatsAppDigits(env.context, resolved.contact.phoneNumber)
                if (intl.length >= 8) {
                    env.status("Opening WhatsApp chat with ${resolved.contact.name}")
                    val uri = Uri.parse("https://api.whatsapp.com/send?phone=$intl")
                    for (pkg in app.packages) {
                        val intent = Intent(Intent.ACTION_VIEW, uri)
                            .setPackage(pkg)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (intent.resolveActivity(env.context.packageManager) != null) {
                            try {
                                env.service.startActivity(intent)
                                val composer = tools.waitFor(8_000, 350) { findComposer(tools.snapshot(), env.screenHeight) }
                                if (composer != null) {
                                    return typeAndSend(env, composer)
                                }
                            } catch (_: Exception) {
                            }
                            break
                        }
                    }
                }
            }
        }

        env.status("Opening ${app.label}")
        env.launchPackage(app.packages, freshStart = true)
            ?: return SkillOutcome.Failure("${app.label} isn't installed")
        tools.waitFor(14_000) { if (tools.activePackage() in app.packages) true else null }
            ?: return SkillOutcome.Failure("${app.label} didn't open")
        tools.sleep(1000)

        // ---- 1) open the search box ----
        env.status("Searching ${app.label} for $person")
        var field: UiNode? = null
        var attempts = 0
        while (field == null && attempts < 3 && !tools.cancelled) {
            attempts++
            val entry = tools.waitFor(9_000) { findSearchEntry(tools.snapshot()) }
            if (entry == null) {
                if (tools.cancelled) break
                env.service.goBack() // probably inside a chat or a sub-screen
                tools.sleep(800)
                continue
            }
            tools.click(entry)
            field = tools.waitFor(5_000) {
                val nodes = tools.snapshot()
                nodes.firstOrNull { it.editable && it.searchable.contains("search") } ?: nodes.firstOrNull { it.editable }
            }
        }
        if (field == null) return SkillOutcome.Failure("Couldn't find the search box in ${app.label}")

        // ---- 2) type the name and pick the matching result ----
        if (!tools.setText(field, person)) return SkillOutcome.Failure("Couldn't type the name into search")
        tools.sleep(1300)
        env.status("Finding $person")
        val fieldBottom = field.bounds.bottom
        val target = UiTools.norm(person)
        val result = tools.waitFor(10_000, 500) { pickResult(tools.snapshot(), fieldBottom, target) }
            ?: return SkillOutcome.Failure("\"$person\" didn't show up in ${app.label}")
        tools.click(result)

        // ---- 3) the chat's message box ----
        env.status("Opening the chat")
        val composer = tools.waitFor(11_000, 400) { findComposer(tools.snapshot(), env.screenHeight) }
            ?: return SkillOutcome.Failure("The chat with \"$person\" didn't open")
        return typeAndSend(env, composer)
    }

    /** Instagram has two paths: (A) DM Inbox search (fast for existing threads)
     *  and (B) Explore/Search -> Accounts -> Profile -> Message (works for public
     *  figures & accounts you haven't messaged yet). */
    private fun runInstagram(env: SkillEnv): SkillOutcome {
        val tools = env.tools
        env.status("Opening Instagram")
        env.launchPackage(app.packages, freshStart = true)
            ?: return SkillOutcome.Failure("Instagram isn't installed")
        tools.waitFor(14_000) { if (tools.activePackage() in app.packages) true else null }
            ?: return SkillOutcome.Failure("Instagram didn't open")
        tools.sleep(1300)

        val screenW = env.context.resources.displayMetrics.widthPixels
        val screenH = env.context.resources.displayMetrics.heightPixels

        // Path A: Try opening DM Inbox first
        val dmEntry = findInstagramDmEntry(tools.snapshot(), screenW, screenH)
        if (dmEntry != null) {
            env.status("Opening Instagram Direct")
            tools.click(dmEntry)
            tools.sleep(1100)
            val dmSearch = tools.waitFor(6_000, 350) { findSearchEntry(tools.snapshot()) }
            if (dmSearch != null) {
                tools.click(dmSearch)
                val edit = tools.waitFor(4_000, 300) {
                    val nodes = tools.snapshot()
                    nodes.firstOrNull { it.editable && it.searchable.contains("search") }
                        ?: nodes.firstOrNull { it.editable }
                }
                if (edit != null && tools.setText(edit, person)) {
                    tools.sleep(1400)
                    val match = tools.waitFor(5_000, 400) {
                        pickResult(tools.snapshot(), edit.bounds.bottom, UiTools.norm(person))
                    }
                    if (match != null) {
                        tools.click(match)
                        val composer = tools.waitFor(8_000, 350) { findComposer(tools.snapshot(), screenH) }
                        if (composer != null) return typeAndSend(env, composer)
                    }
                }
            }
            // Return to feed/main tabs before Path B
            env.service.goBack()
            tools.sleep(600)
            env.service.goBack()
            tools.sleep(600)
        }

        // Path B: Bottom Search tab -> search person -> Accounts -> Profile -> Message
        env.status("Searching Instagram for $person")
        val searchTab = tools.waitFor(6_000, 350) {
            val nodes = tools.snapshot()
            nodes.firstOrNull {
                !it.editable && it.bounds.top > screenH * 0.78 &&
                    (it.searchable.contains("search and explore") || it.searchable == "search")
            } ?: nodes.firstOrNull { !it.editable && it.searchable.contains("search and explore") }
        } ?: return SkillOutcome.Failure("Couldn't find Instagram Search or DM inbox")
        tools.click(searchTab)
        tools.sleep(900)

        val searchEntry = tools.waitFor(6_000, 350) { findSearchEntry(tools.snapshot()) }
            ?: return SkillOutcome.Failure("Couldn't find Instagram's search bar")
        tools.click(searchEntry)
        val searchInput = tools.waitFor(5_000, 300) {
            val nodes = tools.snapshot()
            nodes.firstOrNull { it.editable && it.searchable.contains("search") } ?: nodes.firstOrNull { it.editable }
        } ?: return SkillOutcome.Failure("Instagram search input didn't open")

        if (!tools.setText(searchInput, person)) {
            return SkillOutcome.Failure("Couldn't type \"$person\" into Instagram search")
        }
        tools.sleep(500)
        env.service.performImeAction()
        tools.sleep(1500)

        // Tap "Accounts" tab if Instagram shows result category tabs
        val accountsTab = tools.snapshot().firstOrNull {
            !it.editable && UiTools.norm(it.label) == "accounts"
        }
        if (accountsTab != null) {
            tools.click(accountsTab)
            tools.sleep(1100)
        }

        env.status("Opening $person's profile")
        val profileRow = tools.waitFor(8_000, 450) {
            pickResult(tools.snapshot(), searchInput.bounds.bottom, UiTools.norm(person))
        } ?: return SkillOutcome.Failure("Couldn't find \"$person\" on Instagram")
        tools.click(profileRow)
        tools.sleep(1500)

        // Check if Instagram profile has a "Message" button
        val msgButton = tools.waitFor(7_000, 400) {
            tools.snapshot().firstOrNull {
                !it.editable && (UiTools.norm(it.text) == "message" || UiTools.norm(it.desc) == "message")
            }
        }
        if (msgButton == null) {
            val snapText = tools.snapshot().joinToString(" ") { it.label.lowercase() }
            if (snapText.contains("can t message") || snapText.contains("cannot message") ||
                snapText.contains("unless they follow") || snapText.contains("this account is private")
            ) {
                return SkillOutcome.Failure(
                    "Opened $person's Instagram profile, but Instagram does not allow direct messages to this account.",
                    stopHere = true
                )
            }
            return SkillOutcome.Failure("Couldn't find the Message button on $person's Instagram profile")
        }

        tools.click(msgButton)
        val composer = tools.waitFor(9_000, 400) { findComposer(tools.snapshot(), screenH) }
        if (composer == null) {
            val snapText = tools.snapshot().joinToString(" ") { it.label.lowercase() }
            if (snapText.contains("can't receive") || snapText.contains("cannot receive") ||
                snapText.contains("invite sent") || snapText.contains("not everyone can message")
            ) {
                return SkillOutcome.Failure(
                    "Instagram blocked sending a message to $person (account restricts incoming DMs).",
                    stopHere = true
                )
            }
            return SkillOutcome.Failure("The Instagram DM box with \"$person\" didn't open")
        }
        return typeAndSend(env, composer)
    }

    private fun findInstagramDmEntry(nodes: List<UiNode>, screenW: Int, screenH: Int): UiNode? {
        val dmMarkers = listOf("direct", "messages", "messenger", "unread message", "no unread messages")
        nodes.firstOrNull { node ->
            !node.editable && node.clickable &&
                dmMarkers.any { node.searchable.contains(it) } &&
                !node.searchable.contains("search")
        }?.let { return it }

        // Fallback: top-right clickable icon on Instagram's header bar
        return nodes.filter {
            !it.editable && it.clickable &&
                it.bounds.top in 0..(screenH * 0.16).toInt() &&
                it.bounds.left > screenW * 0.72
        }.maxByOrNull { it.bounds.right }
    }

    private fun typeAndSend(env: SkillEnv, composer: UiNode): SkillOutcome {
        val tools = env.tools
        tools.sleep(450)
        env.status("Typing the message")
        if (!tools.setText(composer, message)) return SkillOutcome.Failure("Couldn't type the message")
        tools.sleep(500)

        env.status("Sending")
        val send = tools.waitFor(5_000, 300) { findSend(tools.snapshot()) }
            ?: return SkillOutcome.Failure("Couldn't find the Send button")
        tools.click(send)
        if (confirmSent(env, composer)) {
            return SkillOutcome.Success("✅ Sent \"$message\" to $person on ${app.label}.")
        }
        val send2 = tools.waitFor(2_000, 300) { findSend(tools.snapshot()) }
        if (send2 != null) {
            tools.click(send2)
            if (confirmSent(env, composer)) {
                return SkillOutcome.Success("✅ Sent \"$message\" to $person on ${app.label}.")
            }
        }
        return SkillOutcome.Failure(
            "I pressed Send in ${app.label} but couldn't confirm it went through. Please check the chat with $person.",
            stopHere = true
        )
    }

    private fun toWhatsAppDigits(context: Context, raw: String): String {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
        val iso = (tm?.simCountryIso?.takeIf { it.isNotBlank() }
            ?: tm?.networkCountryIso?.takeIf { it.isNotBlank() }
            ?: java.util.Locale.getDefault().country.takeIf { it.isNotBlank() }
            ?: "BD").uppercase()
        val e164 = try {
            android.telephony.PhoneNumberUtils.formatNumberToE164(raw, iso)
        } catch (_: Exception) {
            null
        }
        val digits = (e164 ?: raw).filter { it.isDigit() }
        return if (e164 == null && digits.startsWith("01") && digits.length == 11) "880" + digits.substring(1) else digits
    }

    private fun findSearchEntry(nodes: List<UiNode>): UiNode? {
        nodes.firstOrNull { it.editable && it.searchable.contains("search") }?.let { return it }
        val buttons = nodes.filter { !it.editable && it.searchable.contains("search") }
        return buttons.firstOrNull { it.clickable } ?: buttons.firstOrNull()
    }

    /** Best matching search result row: exact name > starts with > contains, topmost first. */
    private fun pickResult(nodes: List<UiNode>, fieldBottom: Int, target: String): UiNode? {
        var best: UiNode? = null
        var bestScore = 0
        for (node in nodes) {
            if (node.editable || node.bounds.top < fieldBottom - 5) continue
            val label = UiTools.norm(node.label)
            if (label.isEmpty() || !label.contains(target)) continue
            if (label.startsWith("search for") || label.startsWith("see all")) continue
            val score = when {
                label == target -> 3
                label.startsWith(target) -> 2
                else -> 1
            }
            if (score > bestScore || (score == bestScore && best != null && node.bounds.top < best.bounds.top)) {
                best = node
                bestScore = score
            }
        }
        return best
    }

    private fun findComposer(nodes: List<UiNode>, screenHeight: Int): UiNode? {
        return nodes.firstOrNull {
            it.editable && !it.searchable.contains("search") &&
                (it.searchable.contains("message") || it.bounds.top > screenHeight * 0.55f)
        }
    }

    private fun findSend(nodes: List<UiNode>): UiNode? {
        val sendWords = setOf("send", "send message")
        val matches = nodes.filter {
            !it.editable && (UiTools.norm(it.desc) in sendWords || UiTools.norm(it.text) in sendWords)
        }
        return matches.firstOrNull { it.clickable } ?: matches.firstOrNull()
    }

    /** Sent = the message box emptied, or the text now appears as a message bubble. */
    private fun confirmSent(env: SkillEnv, composer: UiNode): Boolean {
        val tools = env.tools
        return tools.waitFor(4_000, 400) {
            if (tools.contentOf(composer).isBlank()) {
                true
            } else {
                val wanted = UiTools.norm(message)
                val bubble = tools.snapshot().any { !it.editable && UiTools.norm(it.text) == wanted }
                if (bubble) true else null
            }
        } != null
    }
}

// =====================================================================================
// Stage 28: Maps / Directions skill
// =====================================================================================
class MapsSkill(private val place: String) : QuickSkill {
    override fun run(env: SkillEnv): SkillOutcome {
        env.status("Opening Maps for $place")
        val pkg = env.launchPackage(
            listOf("com.google.android.apps.maps", "com.android.maps", "com.waze"),
            freshStart = true
        ) ?: return SkillOutcome.Failure("Maps isn't installed")
        env.tools.sleep(1800)

        env.status("Searching for $place")
        val tools = env.tools
        // Prefer the search box
        val search = tools.waitFor(8_000, 400) {
            tools.snapshot().firstOrNull {
                it.editable && (it.searchable.contains("search") || it.searchable.contains("here"))
            }
        } ?: return SkillOutcome.Failure("Couldn't find the Maps search box")

        if (!tools.setText(search, place)) return SkillOutcome.Failure("Couldn't type the place name")
        tools.sleep(900)

        // Press search / select first result
        val result = tools.waitFor(6_000, 400) {
            tools.snapshot().firstOrNull {
                !it.editable && it.clickable &&
                    (UiTools.norm(it.label).contains(UiTools.norm(place).take(8)) ||
                     it.searchable.contains("directions") || it.searchable.contains("result"))
            }
        }
        if (result != null) {
            tools.click(result)
            tools.sleep(1200)
        } else {
            // Fallback: try a search/submit looking control
            val submit = tools.snapshot().firstOrNull {
                !it.editable && (it.searchable.contains("search") || it.searchable.contains("go") ||
                        UiTools.norm(it.desc).contains("search"))
            }
            if (submit != null) tools.click(submit)
            tools.sleep(1500)
        }

        // Try to hit Directions if present
        val directions = tools.waitFor(5_000, 400) {
            tools.snapshot().firstOrNull {
                !it.editable && (it.searchable.contains("directions") || it.searchable.contains("go") ||
                        UiTools.norm(it.text) == "directions" || UiTools.norm(it.desc) == "directions")
            }
        }
        if (directions != null) {
            tools.click(directions)
            tools.sleep(800)
        }

        return SkillOutcome.Success("✅ Opened Maps for \"$place\".")
    }
}

// =====================================================================================
// Stage 28/30: Call a contact by name (with optional SIM 1 / SIM 2 / carrier support)
// =====================================================================================
class CallSkill(
    private val name: String,
    private val simSlotIndex: Int? = null,
    private val carrierQuery: String? = null,
    private val rawSimLabel: String? = null
) : QuickSkill {
    override fun run(env: SkillEnv): SkillOutcome {
        env.status(
            if (rawSimLabel != null) "Calling $name via $rawSimLabel" else "Looking up $name"
        )
        // Prefer direct TelecomManager call when CALL_PHONE is granted & contact resolves cleanly.
        val directResult = SimCallHelper.placeCall(
            env.context, name, simSlotIndex, carrierQuery, rawSimLabel
        )
        if (directResult.startsWith("📞")) {
            return SkillOutcome.Success(directResult)
        }
        if (directResult.contains("more than one contact", ignoreCase = true)) {
            return SkillOutcome.Failure(directResult, stopHere = true)
        }

        val tools = env.tools
        val dialerPkgs = listOf(
            "com.google.android.dialer",
            "com.android.dialer",
            "com.samsung.android.dialer",
            "com.google.android.contacts"
        )
        env.launchPackage(dialerPkgs, freshStart = true)
            ?: return SkillOutcome.Failure(directResult)

        tools.sleep(1600)
        env.status("Searching for $name")

        val search = tools.waitFor(7_000, 400) {
            tools.snapshot().firstOrNull {
                it.editable && (it.searchable.contains("search") || it.searchable.contains("name") ||
                        it.searchable.contains("number"))
            }
        } ?: return SkillOutcome.Failure("Couldn't find the search field in the dialer")

        if (!tools.setText(search, name)) return SkillOutcome.Failure("Couldn't type the contact name")
        tools.sleep(1200)

        val contact = tools.waitFor(6_000, 400) {
            val target = UiTools.norm(name)
            tools.snapshot().firstOrNull {
                !it.editable && it.clickable &&
                    UiTools.norm(it.label).contains(target) &&
                    !it.searchable.contains("search")
            }
        } ?: return SkillOutcome.Failure("Couldn't find \"$name\" in contacts")

        if (simSlotIndex != null || !carrierQuery.isNullOrBlank()) {
            SimChooserApprover.arm(simSlotIndex, carrierQuery, rawSimLabel)
        }
        tools.click(contact)
        tools.sleep(900)

        val callBtn = tools.waitFor(5_000, 300) {
            tools.snapshot().firstOrNull {
                !it.editable && (it.searchable.contains("call") || UiTools.norm(it.desc).contains("call") ||
                        UiTools.norm(it.text) == "call")
            }
        }
        if (callBtn != null) {
            tools.click(callBtn)
            val simSuffix = rawSimLabel?.let { " via $it" } ?: ""
            return SkillOutcome.Success("✅ Calling $name$simSuffix now.")
        }
        return SkillOutcome.Success("✅ Opened the contact card for $name. Tap Call if it didn't start automatically.")
    }
}

private data class AppSource(val label: String, val playPackage: String?, val webSearch: String?)

private fun resolveAppSource(raw: String): AppSource {
    var text = raw.trim().trimEnd('.')
    val fromWeb = Regex("(?i)\\s+(?:from|on|via|using)\\s+(taptap|tap tap|website|web|browser)\\s*$").find(text)
    val webStore = fromWeb?.groupValues?.get(1)?.lowercase()?.contains("tap") == true
    if (fromWeb != null) text = text.removeRange(fromWeb.range).trim()
    val key = text.lowercase()
    val play = when {
        key.contains("free fire max") -> "com.dts.freefiremax" to "Free Fire MAX"
        key == "free fire" || key.contains("free fire") -> "com.dts.freefireth" to "Free Fire"
        key.contains("pubg") || key.contains("battlegrounds") -> "com.tencent.ig" to "PUBG Mobile"
        key.contains("whatsapp") -> "com.whatsapp" to "WhatsApp"
        key.contains("telegram") -> "org.telegram.messenger" to "Telegram"
        key.contains("instagram") -> "com.instagram.android" to "Instagram"
        key.contains("spotify") -> "com.spotify.music" to "Spotify"
        key.contains("tiktok") -> "com.zhiliaoapp.musically" to "TikTok"
        key.contains("chrome") -> "com.android.chrome" to "Chrome"
        key.contains("chess") && !webStore -> "com.chess" to "Chess"
        else -> null
    }
    if (webStore) {
        return AppSource(text, null, "https://www.taptap.io/search?q=" + Uri.encode(text))
    }
    if (play != null) return AppSource(play.second, play.first, null)
    return AppSource(text, null, null)
}

private fun packageInstalled(context: Context, pkg: String): Boolean = try {
    context.packageManager.getPackageInfo(pkg, 0)
    true
} catch (_: Exception) {
    false
}

/** Play Store when we know the package. Official website when the user named TapTap. Otherwise search Play. */
class InstallAppSkill(private val rawName: String) : QuickSkill {
    override fun run(env: SkillEnv): SkillOutcome {
        val source = resolveAppSource(rawName)
        if (source.playPackage != null && packageInstalled(env.context, source.playPackage)) {
            env.launchPackage(listOf(source.playPackage), freshStart = false)
            return SkillOutcome.Success("✅ ${source.label} is already installed. I opened it.")
        }
        if (source.webSearch != null) {
            env.status("TapTap is a website, not Play Store")
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(source.webSearch)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                env.service.startActivity(intent)
            } catch (_: Exception) {
                return SkillOutcome.Failure("Couldn't open the TapTap page")
            }
            env.tools.sleep(1800)
            return SkillOutcome.Failure(
                "Opened the official TapTap page for ${source.label}. Continue on this page: tap Download or Install, then confirm Android's install dialog.",
                stopHere = false
            )
        }
        val market = if (source.playPackage != null) {
            "market://details?id=${source.playPackage}"
        } else {
            "market://search?q=${Uri.encode(source.label)}"
        }
        env.status(if (source.playPackage != null) "Play Store · ${source.label}" else "Searching Play Store for ${source.label}")
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(market)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        intent.setPackage("com.android.vending")
        try {
            env.service.startActivity(intent)
        } catch (_: Exception) {
            val browser = Intent(Intent.ACTION_VIEW, Uri.parse(
                if (source.playPackage != null) "https://play.google.com/store/apps/details?id=${source.playPackage}"
                else "https://play.google.com/store/search?q=${Uri.encode(source.label)}&c=apps"
            )).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                env.service.startActivity(browser)
            } catch (e: Exception) {
                return SkillOutcome.Failure("Couldn't open the Play Store")
            }
        }
        val tools = env.tools
        tools.sleep(1600)
        env.status("Tapping Install")
        val install = tools.waitFor(12_000, 500) {
            tools.snapshot().firstOrNull {
                val label = UiTools.norm(it.label)
                !it.editable && (label == "install" || label == "update")
            }
        }
        if (install != null) tools.click(install)
        if (source.playPackage != null) {
            val ready = tools.waitFor(90_000, 1500) {
                if (packageInstalled(env.context, source.playPackage)) true else null
            }
            if (ready == true) {
                return SkillOutcome.Success("✅ Installed ${source.label} from the Play Store.")
            }
            return SkillOutcome.Failure(
                "Play Store is open for ${source.label}. Install was tapped if the button was visible, but the package is not installed yet.",
                stopHere = false
            )
        }
        return SkillOutcome.Failure(
            "Play Store search is open for \"${source.label}\". Pick the official app and tap Install if it is not already installing.",
            stopHere = false
        )
    }
}

/** Opens an installed chess app (or Lichess web if none installed), then hands the live board to the vision planner. */
class ChessSkill : QuickSkill {
    override fun run(env: SkillEnv): SkillOutcome {
        env.status("Opening chess")
        val preferred = mutableListOf("com.chess", "com.lichess.mobile", "com.chess.chess")
        val pm = env.context.packageManager
        val discovered = pm.getInstalledApplications(android.content.pm.PackageManager.GET_META_DATA)
            .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
            .filter {
                val label = pm.getApplicationLabel(it).toString().lowercase()
                val pkg = it.packageName.lowercase()
                label.contains("chess") || label.contains("lichess") ||
                    pkg.contains("chess") || pkg.contains("lichess")
            }
            .map { it.packageName }
        for (pkg in discovered) {
            if (pkg !in preferred) preferred.add(pkg)
        }

        val opened = env.launchPackage(preferred, freshStart = false)
        if (opened == null) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://lichess.org/"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                env.service.startActivity(intent)
            } catch (_: Exception) {
                return SkillOutcome.Failure("Couldn't open a chess board")
            }
        }
        env.tools.sleep(1500)
        return SkillOutcome.Failure(
            "Chess is open on screen. FULL MATCH MODE: read every board position from the screenshot. " +
                "If a menu/home screen is shown, start or resume the match first. On our turn, play the best legal move " +
                "using tap_point (piece square then destination square, or drag with swipe). On the opponent's turn, wait. " +
                "Continue until a win/loss/draw/checkmate result screen shows GAME_OVER. Never stop after one move. Never resign.",
            stopHere = false
        )
    }
}
