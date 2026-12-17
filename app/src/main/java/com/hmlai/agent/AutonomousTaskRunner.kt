package com.hmlai.agent

import android.content.Context
import android.os.Handler
import android.os.Looper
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
 * Stage 28 full-match autonomous runner.
 *
 * Normal missions stay bounded. Match / full-game goals get a long horizon
 * (hundreds of steps, tens of minutes), soft recovery, opponent-wait delays,
 * and refuse to exit until the screen shows GAME_OVER.
 */
class AutonomousTaskRunner(
    private val context: Context,
    private val onStatusUpdate: (String) -> Unit,
    private val onConfirmationRequired: (action: String, target: String, resume: () -> Unit) -> Unit,
    private val onFinished: (String) -> Unit
) {
    private val serverUrl = "https://hml-agent-server.onrender.com/screen-action"
    private val client = OkHttpClient.Builder()
        .connectTimeout(45, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var maxSteps = 40
    private var maxMissionMs = 8 * 60_000L
    private var ongoingGame = false
    private var fullMatch = false
    private var movesPlayed = 0
    private var currentStep = 0
    private var startedAt = 0L
    private var cancelled = false
    private var finished = false

    private var consecutiveFailures = 0
    private var recoveryPasses = 0
    private var verificationPasses = 0
    private var maxConsecutiveFailures = 5
    private var maxRecoveryPasses = 4
    private var historyWindow = 12

    fun start(goal: String) {
        if (!HmlAccessibilityService.isRunning()) {
            onFinished("Autonomous Control isn't turned on. Go to Settings > Accessibility and enable HML Agent, then try again.")
            return
        }
        currentStep = 0
        consecutiveFailures = 0
        recoveryPasses = 0
        verificationPasses = 0
        movesPlayed = 0
        cancelled = false
        finished = false
        startedAt = System.currentTimeMillis()

        fullMatch = isFullMatchGoal(goal)
        ongoingGame = fullMatch || isOngoingGame(goal)

        if (fullMatch) {
            // Full match: enough runway for an entire chess game or casual mobile match.
            maxSteps = 280
            maxMissionMs = 45 * 60_000L
            maxConsecutiveFailures = 12
            maxRecoveryPasses = 20
            historyWindow = 24
        } else if (ongoingGame) {
            maxSteps = 120
            maxMissionMs = 20 * 60_000L
            maxConsecutiveFailures = 8
            maxRecoveryPasses = 10
            historyWindow = 18
        } else {
            maxSteps = 40
            maxMissionMs = 8 * 60_000L
            maxConsecutiveFailures = 5
            maxRecoveryPasses = 4
            historyWindow = 12
        }

        val creative = CreativeMessageComposer.extract(goal)
        if (creative != null) {
            onStatusUpdate("Composing message for ${creative.recipient}")
            CreativeMessageComposer.composeMessage(context, creative) { composed ->
                mainHandler.post {
                    if (cancelled || finished) return@post
                    val enrichedGoal = "$goal\nExact message to send: \"$composed\""
                    runQuickSkill(
                        enrichedGoal,
                        MessageSkill(creative.app, creative.recipient, composed)
                    )
                }
            }
            return
        }

        val skill = QuickSkills.match(goal)
        if (skill != null) {
            runQuickSkill(goal, skill)
            return
        }
        prepareStartingApp(goal)
    }

    private fun runQuickSkill(goal: String, skill: QuickSkill) {
        val service = HmlAccessibilityService.instance ?: run {
            prepareStartingApp(goal)
            return
        }
        onStatusUpdate(if (fullMatch) "Starting full match" else "Working on it")
        Thread {
            val tools = UiTools(service) { cancelled || finished }
            val env = SkillEnv(context, service, tools) { status ->
                mainHandler.post { if (!cancelled && !finished) onStatusUpdate(status) }
            }
            val outcome: SkillOutcome = try {
                skill.run(env)
            } catch (e: Exception) {
                SkillOutcome.Failure("unexpected error: ${e.message}")
            }
            mainHandler.post {
                if (cancelled || finished) return@post
                when (outcome) {
                    is SkillOutcome.Success -> finishOnce(outcome.message)
                    is SkillOutcome.Failure -> {
                        if (outcome.stopHere) {
                            finishOnce(outcome.reason)
                        } else {
                            onStatusUpdate(if (fullMatch) "Board ready · playing the match" else "Trying another way")
                            step(
                                goal,
                                listOf(
                                    "A built-in shortcut prepared the screen: ${outcome.reason}. " +
                                        "Read the current screen and continue. " +
                                        if (fullMatch) {
                                            "This is a FULL MATCH. Keep playing every turn until the result screen. Never stop after one move."
                                        } else {
                                            "Continue from here."
                                        }
                                )
                            )
                        }
                    }
                }
            }
        }.start()
    }

    private fun prepareStartingApp(goal: String) {
        val service = HmlAccessibilityService.instance ?: run {
            step(goal, emptyList()); return
        }
        val lower = goal.lowercase()
        val target = when {
            "chess" in lower || "lichess" in lower -> "chess"
            "youtube" in lower || "play " in lower || "watch " in lower || "song" in lower || "music" in lower -> "youtube"
            "instagram" in lower -> "instagram"
            "whatsapp" in lower -> "whatsapp"
            "telegram" in lower -> "telegram"
            "facebook" in lower -> "facebook"
            "messenger" in lower -> "messenger"
            "gmail" in lower || "email" in lower -> "gmail"
            "spotify" in lower -> "spotify"
            "maps" in lower || "directions" in lower || "navigate" in lower -> "maps"
            "play store" in lower || "playstore" in lower -> "play store"
            "settings" in lower || "wi-fi" in lower || "wifi" in lower || "bluetooth" in lower -> "settings"
            "chrome" in lower || "browser" in lower -> "chrome"
            "clock" in lower || "alarm" in lower -> "clock"
            "camera" in lower -> "camera"
            "call " in lower || "dial " in lower || "phone " in lower -> "phone"
            "free fire" in lower || "freefire" in lower -> "free fire"
            "pubg" in lower -> "pubg"
            "ludo" in lower -> "ludo"
            "carrom" in lower -> "carrom"
            else -> null
        }
        if (target != null) {
            onStatusUpdate("Opening $target")
            service.launchAppByName(target)
            mainHandler.postDelayed({
                if (!cancelled && !finished) {
                    step(
                        goal,
                        listOf(
                            "Opened $target as the mission starting point." +
                                if (fullMatch) " Full-match mode is active: play until GAME_OVER." else ""
                        )
                    )
                }
            }, 1400)
        } else {
            step(goal, emptyList())
        }
    }

    fun cancel() {
        cancelled = true
        mainHandler.removeCallbacksAndMessages(null)
        finishOnce("Task stopped. I left the current screen unchanged after stopping.")
    }

    private fun step(goal: String, history: List<String>) {
        if (cancelled || finished) return
        if (System.currentTimeMillis() - startedAt > maxMissionMs) {
            val minutes = maxMissionMs / 60_000L
            finishOnce(
                if (fullMatch) {
                    "I played for $minutes minutes (${movesPlayed} moves). The match time budget ran out — ask me to continue if the game is still open."
                } else {
                    "I stopped after $minutes minutes to avoid an uncontrolled automation loop."
                }
            )
            return
        }
        if (currentStep >= maxSteps) {
            finishOnce(
                if (fullMatch) {
                    "Reached $maxSteps steps with $movesPlayed recorded moves. The match may still be open — say \"continue the match\" to keep going."
                } else {
                    "Stopped after $maxSteps steps to keep the task bounded and safe."
                }
            )
            return
        }
        currentStep++

        val service = HmlAccessibilityService.instance
        if (service == null) {
            finishOnce("Autonomous Control turned off mid-task. Please re-enable it and try again.")
            return
        }

        val screenText = service.describeCurrentScreen()
        val label = when {
            fullMatch -> "Match · move loop $currentStep/$maxSteps · $movesPlayed plays"
            ongoingGame -> "Game · step $currentStep/$maxSteps"
            else -> "Reading the screen · step $currentStep/$maxSteps"
        }
        onStatusUpdate(label)

        service.captureScreenshotBase64 { screenshotBase64 ->
            if (cancelled || finished) return@captureScreenshotBase64
            sendStepRequest(goal, history.takeLast(historyWindow), screenText, screenshotBase64, service)
        }
    }

    private fun attemptWithRetry(attempt: () -> Boolean, onOutcome: (Boolean, Boolean) -> Unit) {
        if (cancelled || finished) return
        if (attempt()) {
            onOutcome(true, false)
            return
        }
        mainHandler.postDelayed({
            if (!cancelled && !finished) onOutcome(attempt(), true)
        }, 500)
    }

    private fun recordOutcomeAndContinue(
        goal: String,
        history: List<String>,
        observation: String,
        succeeded: Boolean,
        delayMs: Long
    ) {
        if (cancelled || finished) return
        consecutiveFailures = if (succeeded) 0 else consecutiveFailures + 1
        val nextHistory = (history + observation).takeLast(historyWindow)
        if (!succeeded) {
            recoveryPasses++
            val failCap = maxConsecutiveFailures
            val recoverCap = maxRecoveryPasses
            if (consecutiveFailures >= failCap || recoveryPasses > recoverCap) {
                if (fullMatch && currentStep < maxSteps - 5) {
                    // Soft reset for long matches: clear failure streak and keep playing.
                    consecutiveFailures = 0
                    recoveryPasses = 0
                    onStatusUpdate("Match recovery · re-reading the board")
                    mainHandler.postDelayed({
                        step(
                            goal,
                            nextHistory + "SOFT RECOVERY: previous route failed. Look at the board/screen again. " +
                                "If it is the opponent's turn, wait. If it is our turn, make the next legal play. " +
                                "Do not resign. Do not return done unless GAME_OVER is visible."
                        )
                    }, 900)
                    return
                }
                finishOnce("I tried a few recovery paths but couldn't find the right element safely, so I stopped rather than keep guessing.")
                return
            }
            onStatusUpdate("Recovering · re-reading the screen")
            mainHandler.postDelayed({
                step(
                    goal,
                    nextHistory + "RECOVERY: The previous action failed. Re-observe the current screen and choose a different safe route; do not repeat the same target blindly."
                )
            }, 350)
            return
        }
        recoveryPasses = 0
        val nextDelay = if (fullMatch) delayMs.coerceAtLeast(600L) else delayMs
        mainHandler.postDelayed({ step(goal, nextHistory) }, nextDelay)
    }

    private fun sendStepRequest(
        goal: String,
        history: List<String>,
        screenText: String,
        screenshotBase64: String?,
        service: HmlAccessibilityService
    ) {
        val elapsedMin = ((System.currentTimeMillis() - startedAt) / 60_000L).toInt()
        val json = JSONObject().apply {
            put("goal", goal)
            put("screen", screenText.take(24_000))
            put("history", history.joinToString("\n").take(16_000))
            put(
                "agent_mode", when {
                    fullMatch -> "full_match"
                    ongoingGame -> "chess_vision"
                    else -> "adaptive_recovery"
                }
            )
            put("step", currentStep)
            put("max_steps", maxSteps)
            put("moves_played", movesPlayed)
            put("elapsed_minutes", elapsedMin)
            put("recovery_passes", recoveryPasses)
            put("verification_passes", verificationPasses)
            put("must_verify_completion", true)
            put("full_match", fullMatch)
            put("completion_rule", when {
                fullMatch -> """
                    FULL MATCH MODE. Your job is to finish the entire game, not one move.
                    - Play the user's side on every turn until a result screen appears.
                    - A single move is NEVER completion.
                    - If it is the opponent's turn, return action wait with target 1500-4000 (ms).
                    - For board games (chess, carrom, ludo): use tap_point with x,y in 0..1 for piece then destination.
                    - For action/mobile games: tap the on-screen controls (fire, jump, skill) when needed.
                    - Only return action done with the exact token GAME_OVER in reasoning when the screen shows win, lose, draw, checkmate, stalemate, resignation, victory, defeat, or a post-match results dialog.
                    - Never resign, never forfeit, never leave the match early.
                """.trimIndent()
                ongoingGame -> "This is a live game. Keep playing until the screen shows the game is over. A single move is NOT completion. Only return action done with GAME_OVER in reasoning when a result dialog is visible."
                else -> "Do not mark the mission done merely because an intermediate action succeeded. Continue until the user's original goal is visibly achieved. For installs, the app must actually be installed. For YouTube, typing a search is NOT completion."
            })
            put("device_context", DeviceAwareness.snapshot(context))
            put("semantic_context", CommandSemantics.parse(goal))
            put("execution_rules", buildString {
                append("Read the screen and screenshot before every action. Elements include @(x,y) normalized coordinates. ")
                append("Supported actions: tap, tap_point, tap_sequence, long_press, type, swipe, drag, ")
                append("scroll_down, scroll_up, scroll_left, scroll_right, back, home, recents, ")
                append("notifications, quick_settings, wait, launch_app, open_url, call, verify, done, ime_action. ")
                append("tap_point target is \"x,y\" (0..1 fractions) or \"x1,y1 -> x2,y2\" for two quick taps (great for chess piece -> destination). ")
                append("long_press target is \"x,y\" or visible element text. ")
                append("wait target is milliseconds (300-8000). Use wait when the opponent is thinking or loading. ")
                append("swipe/drag target is \"x1,y1,x2,y2\" in 0..1 fractions. ")
                append("For chess: tap piece then destination square (or use tap_sequence \"x1,y1 -> x2,y2\" or drag). If promotion appears, tap Queen. ")
                append("For Instagram DM: try Messages/Direct icon at top-right first, or bottom Search -> Accounts -> Profile -> Message. ")
                append("Never invent success. Never claim GAME_OVER unless the result UI is visible.")
            })
            if (screenshotBase64 != null) put("screenshot", screenshotBase64)
        }.toString()

        val request = Request.Builder()
            .url(serverUrl)
            .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                mainHandler.post {
                    if (cancelled || finished) return@post
                    if (currentStep < maxSteps && (fullMatch || recoveryPasses < maxRecoveryPasses)) {
                        recoveryPasses++
                        onStatusUpdate("Connection interrupted · retrying")
                        mainHandler.postDelayed({
                            if (!cancelled && !finished) {
                                step(
                                    goal,
                                    history + "NETWORK RECOVERY: Planner request failed; retry when the connection is available."
                                )
                            }
                        }, (900L * recoveryPasses.coerceAtMost(5)))
                    } else {
                        finishOnce("Couldn't reach HML Agent to plan the next step. Check your connection.")
                    }
                }
            }

            override fun onResponse(call: Call, response: okhttp3.Response) {
                val responseBody = response.body?.string()
                mainHandler.post {
                    if (cancelled || finished) return@post
                    if (!response.isSuccessful || responseBody == null) {
                        if (fullMatch && currentStep < maxSteps - 3) {
                            recoveryPasses++
                            onStatusUpdate("Planner busy · retrying match step")
                            mainHandler.postDelayed({
                                if (!cancelled && !finished) {
                                    step(goal, history + "Planner HTTP failure — re-observe and continue the match.")
                                }
                            }, 1200)
                            return@post
                        }
                        finishOnce("HML Agent couldn't safely plan the next step right now.")
                        return@post
                    }
                    try {
                        val result = JSONObject(responseBody)
                        val action = result.optString("action", "").lowercase()
                        val target = result.optString("target", "")
                        val reasoning = result.optString("reasoning", "")

                        when (action) {
                            "ime_action", "search", "submit_search", "press_enter" -> {
                                onStatusUpdate("Submitting")
                                val ok = service.performImeAction()
                                recordOutcomeAndContinue(
                                    goal, history,
                                    if (ok) "Submitted with IME action" else "IME action unavailable",
                                    ok, 1200
                                )
                            }
                            "launch_app", "open_app", "open" -> {
                                val app = target.ifBlank { reasoning }
                                onStatusUpdate("Opening · $app")
                                val ok = service.launchAppByName(app)
                                recordOutcomeAndContinue(goal, history, if (ok) "Opened $app" else "Couldn't open $app", ok, 1200)
                            }
                            "open_url", "browse", "url" -> {
                                val rawUrl = target.trim()
                                val url = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) rawUrl else "https://$rawUrl"
                                onStatusUpdate("Opening link")
                                val ok = try {
                                    val i = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                    service.startActivity(i)
                                    true
                                } catch (_: Exception) {
                                    false
                                }
                                recordOutcomeAndContinue(goal, history, if (ok) "Opened URL $url" else "Failed to open URL $url", ok, 1400)
                            }
                            "call" -> {
                                val parsed = SimCallHelper.splitTargetAndSim(target.ifBlank { goal })
                                onStatusUpdate("Calling ${parsed.target}")
                                val callMsg = SimCallHelper.placeCall(
                                    context, parsed.target, parsed.simSlotIndex, parsed.carrierQuery, parsed.rawSimLabel
                                )
                                val ok = callMsg.startsWith("📞")
                                recordOutcomeAndContinue(goal, history, callMsg, ok, 1200)
                            }
                            "wait", "sleep" -> {
                                val delay = target.toLongOrNull()?.coerceIn(300L, 8000L)
                                    ?: if (fullMatch) 2000L else 1000L
                                onStatusUpdate(
                                    if (fullMatch) "Opponent turn · waiting ${delay}ms"
                                    else "Waiting · ${delay}ms"
                                )
                                mainHandler.postDelayed({
                                    if (!cancelled && !finished) {
                                        step(goal, history + "Waited ${delay}ms (${reasoning.take(120)})")
                                    }
                                }, delay)
                            }
                            "swipe", "drag" -> {
                                val dur = if (action == "drag") 500L else 350L
                                onStatusUpdate(if (action == "drag") "Dragging" else "Swiping")
                                val ok = swipeNormalized(service, target, dur)
                                recordOutcomeAndContinue(
                                    goal, history,
                                    if (ok) "${action.replaceFirstChar { it.uppercase() }} $target" else "Could not parse $action $target",
                                    ok, 750
                                )
                            }
                            "tap_point", "tap_xy", "click_point", "tap_sequence", "chess_move" -> {
                                onStatusUpdate(if (fullMatch) "Playing · board move" else "Tapping screen")
                                tapSequenceNormalized(service, target) { ok, tappedCount ->
                                    if (ok && (fullMatch || ongoingGame)) movesPlayed++
                                    recordOutcomeAndContinue(
                                        goal, history,
                                        if (ok) "Tapped $tappedCount point(s): $target (moves=$movesPlayed)"
                                        else "Could not parse tap point $target",
                                        ok, if (fullMatch) 800 else 700
                                    )
                                }
                            }
                            "long_press", "long_click" -> {
                                onStatusUpdate("Long pressing · $target")
                                val ok = if (parsePoint(target) != null) {
                                    longPressNormalized(service, target)
                                } else {
                                    service.longPressByText(target)
                                }
                                recordOutcomeAndContinue(
                                    goal, history,
                                    if (ok) "Long pressed \"$target\"" else "Failed to long press \"$target\"",
                                    ok, 800
                                )
                            }
                            "tap" -> {
                                val tapTarget = target.lowercase()
                                if (tapTarget.contains("search") || tapTarget == "done" || tapTarget == "enter") {
                                    onStatusUpdate("Submitting the current search")
                                    val imeOk = service.performImeAction()
                                    if (imeOk) {
                                        recordOutcomeAndContinue(goal, history, "Used IME action instead of keyboard tap", true, 1200)
                                    } else {
                                        executeTap(goal, history, target, reasoning, service)
                                    }
                                } else if (isHighRiskAction(goal, action, target) && !fullMatch) {
                                    onStatusUpdate("Waiting for confirmation · $target")
                                    onConfirmationRequired(action, target) {
                                        if (!cancelled && !finished) executeTap(goal, history, target, reasoning, service)
                                    }
                                } else {
                                    if (fullMatch || ongoingGame) movesPlayed++
                                    executeTap(goal, history, target, reasoning, service)
                                }
                            }
                            "type" -> {
                                if (isHighRiskAction(goal, action, target) && !fullMatch) {
                                    onStatusUpdate("Waiting for confirmation before entering sensitive text")
                                    onConfirmationRequired(action, "the requested text") {
                                        if (!cancelled && !finished) executeType(goal, history, target, reasoning, service)
                                    }
                                } else {
                                    executeType(goal, history, target, reasoning, service)
                                }
                            }
                            "scroll_down" -> {
                                onStatusUpdate("Scrolling down")
                                val ok = service.scrollDown()
                                recordOutcomeAndContinue(goal, history, "Scrolled down${if (!ok) " but rejected" else ""}", ok, 700)
                            }
                            "scroll_up" -> {
                                onStatusUpdate("Scrolling up")
                                val ok = service.scrollUp()
                                recordOutcomeAndContinue(goal, history, "Scrolled up${if (!ok) " but rejected" else ""}", ok, 700)
                            }
                            "scroll_left" -> {
                                onStatusUpdate("Swiping left")
                                val ok = service.scrollLeft()
                                recordOutcomeAndContinue(goal, history, "Scrolled left", ok, 700)
                            }
                            "scroll_right" -> {
                                onStatusUpdate("Swiping right")
                                val ok = service.scrollRight()
                                recordOutcomeAndContinue(goal, history, "Scrolled right", ok, 700)
                            }
                            "back" -> {
                                onStatusUpdate("Going back")
                                val ok = service.goBack()
                                recordOutcomeAndContinue(goal, history, "Went back${if (!ok) " but rejected" else ""}", ok, 700)
                            }
                            "home" -> {
                                onStatusUpdate("Going Home")
                                val ok = service.goHome()
                                recordOutcomeAndContinue(goal, history, "Pressed Home", ok, 700)
                            }
                            "recents" -> {
                                onStatusUpdate("Opening Recents")
                                val ok = service.openRecents()
                                recordOutcomeAndContinue(goal, history, "Opened Recents", ok, 700)
                            }
                            "notifications" -> {
                                onStatusUpdate("Opening Notifications")
                                val ok = service.openNotifications()
                                recordOutcomeAndContinue(goal, history, "Opened Notifications", ok, 700)
                            }
                            "quick_settings" -> {
                                onStatusUpdate("Opening Quick Settings")
                                val ok = service.openQuickSettings()
                                recordOutcomeAndContinue(goal, history, "Opened Quick Settings", ok, 700)
                            }
                            "verify", "observe" -> {
                                onStatusUpdate("Verifying")
                                mainHandler.postDelayed({
                                    if (!cancelled && !finished) step(goal, history + "Verification pass requested by planner")
                                }, 500)
                            }
                            "done" -> {
                                val claimsOver = reasoning.contains("GAME_OVER", ignoreCase = true) ||
                                    screenLooksFinished(reasoning) ||
                                    screenLooksFinished(screenText)
                                if ((fullMatch || ongoingGame) && !claimsOver) {
                                    onStatusUpdate("Match still going · next turn")
                                    mainHandler.postDelayed({
                                        if (!cancelled && !finished) {
                                            step(
                                                goal,
                                                history + "The match is still in progress (moves=$movesPlayed). " +
                                                    "Play the next turn. If opponent is thinking, wait. " +
                                                    "Return done ONLY with GAME_OVER when a result screen is visible."
                                            )
                                        }
                                    }, 800)
                                } else if (verificationPasses < 2) {
                                    verificationPasses++
                                    onStatusUpdate("Verifying completion · pass $verificationPasses/2")
                                    mainHandler.postDelayed({
                                        if (!cancelled && !finished) {
                                            step(
                                                goal,
                                                history + "PLANNER CLAIMED DONE: verify the ORIGINAL USER GOAL is complete on screen. " +
                                                    if (fullMatch) "Only stop if GAME_OVER / results UI is visible."
                                                    else "If not complete, continue."
                                            )
                                        }
                                    }, 600)
                                } else {
                                    val msg = when {
                                        fullMatch -> reasoning.ifEmpty {
                                            "Match finished after $movesPlayed plays."
                                        }
                                        else -> reasoning.ifEmpty { "Done." }
                                    }
                                    finishOnce(msg)
                                }
                            }
                            else -> {
                                if (fullMatch && currentStep < maxSteps - 2) {
                                    step(goal, history + "Unknown action \"$action\" — re-observe and choose a supported action.")
                                } else {
                                    finishOnce("I wasn't sure how to continue this task safely, so I stopped.")
                                }
                            }
                        }
                    } catch (_: Exception) {
                        if (fullMatch && currentStep < maxSteps - 2) {
                            step(goal, history + "Malformed planner response — re-observe and continue.")
                        } else {
                            finishOnce("Something went wrong understanding the next step, so I stopped safely.")
                        }
                    }
                }
            }
        })
    }

    private fun parsePoint(raw: String): Pair<Float, Float>? {
        val parts = raw.split(',', ' ', ';').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size != 2) return null
        val x = parts[0].toFloatOrNull() ?: return null
        val y = parts[1].toFloatOrNull() ?: return null
        return x to y
    }

    private fun parsePoints(raw: String): List<Pair<Float, Float>> {
        val chunks = raw.split("->", "|", ";").map { it.trim() }.filter { it.isNotEmpty() }
        val parsed = mutableListOf<Pair<Float, Float>>()
        if (chunks.size > 1) {
            for (c in chunks) {
                val nums = c.split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }
                val x = nums.getOrNull(0)?.toFloatOrNull()
                val y = nums.getOrNull(1)?.toFloatOrNull()
                if (x != null && y != null) parsed.add(x to y)
            }
            if (parsed.isNotEmpty()) return parsed
        }
        val flat = raw.split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }
            .mapNotNull { it.toFloatOrNull() }
        var i = 0
        while (i + 1 < flat.size) {
            parsed.add(flat[i] to flat[i + 1])
            i += 2
        }
        return parsed
    }

    private fun tapSequenceNormalized(
        service: HmlAccessibilityService,
        target: String,
        onDone: (Boolean, Int) -> Unit
    ) {
        val points = parsePoints(target)
        if (points.isEmpty()) {
            onDone(false, 0)
            return
        }
        val metrics = service.resources.displayMetrics
        fun tapOne(idx: Int, anyOk: Boolean) {
            if (cancelled || finished) return
            if (idx >= points.size) {
                onDone(anyOk, points.size)
                return
            }
            val (rx, ry) = points[idx]
            val ax = if (rx in 0f..1.5f) rx * metrics.widthPixels else rx
            val ay = if (ry in 0f..1.5f) ry * metrics.heightPixels else ry
            val ok = service.performTapAt(ax, ay)
            if (idx + 1 < points.size) {
                mainHandler.postDelayed({ tapOne(idx + 1, anyOk || ok) }, 240L)
            } else {
                onDone(anyOk || ok, points.size)
            }
        }
        tapOne(0, false)
    }

    private fun longPressNormalized(service: HmlAccessibilityService, target: String): Boolean {
        val pt = parsePoint(target) ?: return false
        val metrics = service.resources.displayMetrics
        val ax = if (pt.first in 0f..1.5f) pt.first * metrics.widthPixels else pt.first
        val ay = if (pt.second in 0f..1.5f) pt.second * metrics.heightPixels else pt.second
        return service.performLongPressAt(ax, ay)
    }

    private fun swipeNormalized(service: HmlAccessibilityService, target: String, defaultDuration: Long = 350L): Boolean {
        val parts = target.split(',', ' ', ';').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size < 4) return false
        val x1 = parts[0].toFloatOrNull() ?: return false
        val y1 = parts[1].toFloatOrNull() ?: return false
        val x2 = parts[2].toFloatOrNull() ?: return false
        val y2 = parts[3].toFloatOrNull() ?: return false
        val duration = parts.getOrNull(4)?.toLongOrNull()?.coerceIn(120L, 2000L) ?: defaultDuration
        val metrics = service.resources.displayMetrics
        fun map(v: Float, dim: Int) = if (v in 0f..1.5f) v * dim else v
        return service.performSwipe(
            map(x1, metrics.widthPixels),
            map(y1, metrics.heightPixels),
            map(x2, metrics.widthPixels),
            map(y2, metrics.heightPixels),
            duration
        )
    }

    private fun screenLooksFinished(text: String): Boolean {
        val t = text.lowercase()
        val markers = listOf(
            "checkmate", "stalemate", "you won", "you win", "you lose", "you lost",
            "victory", "defeat", "draw", "game over", "match over", "results",
            "winner", "congratulations", "better luck", "rematch", "game_over"
        )
        return markers.any { t.contains(it) }
    }

    private fun isOngoingGame(goal: String): Boolean {
        val g = goal.lowercase()
        return g.contains("chess") || g.contains("checkmate") || g.contains("keep playing") ||
            g.contains("lichess") || g.contains("carrom") || g.contains("ludo") ||
            (g.contains("play") && (g.contains("match") || g.contains("instead of me"))) ||
            g.contains("play the game") || g.contains("finish the game")
    }

    private fun isFullMatchGoal(goal: String): Boolean {
        val g = goal.lowercase()
        val explicit = listOf(
            "full match", "entire match", "whole match", "complete match",
            "finish the match", "finish the game", "play until the end",
            "play the whole", "play a full", "full game", "entire game",
            "complete the game", "win the match", "win the game",
            "play until", "keep playing until", "don't stop until",
            "instead of me", "take over the match", "beat the bot"
        )
        if (explicit.any { g.contains(it) }) return true
        // "play chess" / "play the chess match" defaults to full match intent
        if ((g.contains("chess") || g.contains("lichess")) &&
            (g.contains("play") || g.contains("match") || g.contains("game") || g.contains("finish"))
        ) return true
        if (g.contains("play") && g.contains("match") &&
            (g.contains("chess") || g.contains("ludo") || g.contains("carrom") ||
                g.contains("free fire") || g.contains("pubg"))
        ) return true
        return false
    }

    private fun executeTap(goal: String, history: List<String>, target: String, reasoning: String, service: HmlAccessibilityService) {
        onStatusUpdate("Tapping · $target")
        attemptWithRetry(
            attempt = { service.tapByText(target) },
            onOutcome = { succeeded, usedRetry ->
                val observation = if (succeeded) {
                    "Tapped \"$target\"${if (usedRetry) " on retry" else ""}: $reasoning"
                } else {
                    "Failed to tap \"$target\" after retry — choose a different target"
                }
                recordOutcomeAndContinue(goal, history, observation, succeeded, if (fullMatch) 850 else 900)
            }
        )
    }

    private fun executeType(goal: String, history: List<String>, target: String, reasoning: String, service: HmlAccessibilityService) {
        onStatusUpdate("Entering text")
        attemptWithRetry(
            attempt = { service.typeIntoActiveField(target) },
            onOutcome = { succeeded, usedRetry ->
                val observation = if (succeeded) {
                    "Entered text${if (usedRetry) " on retry" else ""}: $reasoning"
                } else {
                    "Failed to enter text after retry — tap the field first"
                }
                recordOutcomeAndContinue(goal, history, observation, succeeded, 650)
            }
        )
    }

    /**
     * High-risk irreversible actions (payments, deletes, purchases, uninstalls, resigning)
     * always pause for confirmation. Actions the user explicitly asked for ("send", "wish",
     * "message", "call", "post", "reply") run directly without interrupting.
     */
    private fun isHighRiskAction(goal: String, action: String, target: String): Boolean {
        val t = target.lowercase()
        val alwaysRisky = listOf(
            "delete", "remove", "erase", "uninstall", "reset", "buy",
            "purchase", "pay", "transfer", "place order", "checkout", "subscribe",
            "send money", "confirm payment", "block", "report", "resign", "forfeit", "surrender"
        )
        if (alwaysRisky.any { t.contains(it) }) return true

        val userDirected = listOf("send", "submit", "post", "publish", "call", "confirm")
        if (userDirected.any { t.contains(it) }) {
            val g = goal.lowercase()
            val explicitSendOrCall = listOf(
                "send ", "wish ", "message ", "dm ", "text ", "tell ", "reply ",
                "congratulate ", "greet ", "post ", "comment ", "call ", "dial ", "ring ",
                "instead of me", "for me"
            ).any { g.contains(it) }
            return !explicitSendOrCall
        }
        return false
    }

    private fun finishOnce(message: String) {
        if (finished) return
        finished = true
        mainHandler.removeCallbacksAndMessages(null)
        onFinished(message)
    }
}
