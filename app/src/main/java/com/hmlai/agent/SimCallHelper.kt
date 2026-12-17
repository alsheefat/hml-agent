package com.hmlai.agent

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat

data class ParsedCallRequest(
    val target: String,
    val simSlotIndex: Int? = null,
    val carrierQuery: String? = null,
    val rawSimLabel: String? = null
)

/**
 * Resolves dual-SIM preferences ("via SIM 1", "using SIM 2", "via Grameenphone")
 * and places calls with EXTRA_PHONE_ACCOUNT_HANDLE, plus an 8-second accessibility
 * fallback for OEM dialers that still display a SIM-chooser dialog.
 */
object SimCallHelper {

    private val carrierAliases = mapOf(
        "gp" to "grameenphone",
        "grameen" to "grameenphone",
        "bl" to "banglalink",
        "robi" to "robi",
        "airtel" to "airtel",
        "teletalk" to "teletalk"
    )

    fun parseCallRequest(raw: String): ParsedCallRequest? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        // Banglish / Bangla-style: "Mummy ke sim 1 diye call koro" / "Abbu ke call koro"
        val banglish = Regex(
            "^(.+?)\\s+(?:ke|k)\\s+(?:(.+?)\\s+(?:diye|diya|te|theke)\\s+)?call\\s+(?:koro|dao|de|den)$",
            RegexOption.IGNORE_CASE
        ).find(trimmed)
        if (banglish != null) {
            val who = banglish.groupValues[1].trim()
            val sim = banglish.groupValues[2].trim().takeIf { it.isNotEmpty() }
            return buildParsed(who, sim)
        }

        // Standard English: "call Mummy via SIM 1", "phone Abbu by sim 2", "dial 017... using Robi"
        val english = Regex(
            "^(?:please\\s+)?(?:call|phone|dial|ring)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        ).find(trimmed) ?: return null

        val body = english.groupValues[1].trim()
        return splitTargetAndSim(body)
    }

    /** Extracts contact/number + SIM preference from the body after "call ". */
    fun splitTargetAndSim(body: String): ParsedCallRequest {
        val withConnector = Regex(
            "^(.+?)\\s+(?:via|using|by|from|on|with|through)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        ).find(body.trim())
        if (withConnector != null) {
            val target = withConnector.groupValues[1].trim()
            val simPart = withConnector.groupValues[2].trim()
            if (isLikelySimSpec(simPart)) {
                return buildParsed(target, simPart)
            }
        }

        // Trailing bare "SIM 1" / "SIM 2" (e.g., "call Mummy sim 1")
        val trailingBare = Regex(
            "^(.+?)\\s+((?:sim\\s*[12]|1st\\s+sim|2nd\\s+sim|first\\s+sim|second\\s+sim|slot\\s*[12]))$",
            RegexOption.IGNORE_CASE
        ).find(body.trim())
        if (trailingBare != null) {
            return buildParsed(trailingBare.groupValues[1].trim(), trailingBare.groupValues[2].trim())
        }

        return ParsedCallRequest(target = body.trim())
    }

    private fun isLikelySimSpec(text: String): Boolean {
        val t = text.lowercase().trim()
        if (Regex("\\b(sim\\s*[12]|1st\\s+sim|2nd\\s+sim|first\\s+sim|second\\s+sim|slot\\s*[12])\\b").containsMatchIn(t)) {
            return true
        }
        return carrierAliases.keys.any { t == it || t.contains(it) } ||
            carrierAliases.values.any { t.contains(it) }
    }

    private fun buildParsed(target: String, simRaw: String?): ParsedCallRequest {
        val cleanTarget = target.trim().trim('"', '“', '”', '\'')
        val simText = simRaw?.trim()?.trimEnd('.', '!') ?: return ParsedCallRequest(cleanTarget)
        val lower = simText.lowercase()
        val slot = when {
            Regex("\\b(sim\\s*1|1st\\s+sim|first\\s+sim|slot\\s*1)\\b").containsMatchIn(lower) -> 0
            Regex("\\b(sim\\s*2|2nd\\s+sim|second\\s+sim|slot\\s*2)\\b").containsMatchIn(lower) -> 1
            else -> null
        }
        val carrier = if (slot == null) {
            val cleaned = lower.replace(Regex("\\bsim\\b"), "").trim()
            carrierAliases[cleaned] ?: cleaned.ifEmpty { null }
        } else null
        val label = when (slot) {
            0 -> "SIM 1"
            1 -> "SIM 2"
            else -> simText
        }
        return ParsedCallRequest(cleanTarget, slot, carrier, label)
    }

    fun looksLikePhoneNumber(text: String): Boolean {
        val cleaned = text.trim()
        if (cleaned.any { it.isLetter() }) return false
        val digits = cleaned.count { it.isDigit() }
        return digits >= 3
    }

    fun placeCall(
        context: Context,
        rawTarget: String,
        simSlotIndex: Int? = null,
        carrierQuery: String? = null,
        rawSimLabel: String? = null
    ): String {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return "I need Phone Call permission to call \"$rawTarget\". Please grant it in app settings."
        }

        val (displayName, phoneNumber) = if (looksLikePhoneNumber(rawTarget)) {
            rawTarget.trim() to rawTarget.trim()
        } else {
            when (val resolution = ContactResolver.resolve(context, rawTarget)) {
                is ContactResolution.PermissionDenied ->
                    return "I need Contacts permission to find \"$rawTarget\". Please grant it in app settings."
                is ContactResolution.NotFound ->
                    return "I couldn't find a contact named \"$rawTarget\" on this phone."
                is ContactResolution.Ambiguous -> {
                    val names = resolution.matches.joinToString(", ") { it.name }
                    return "I found more than one contact matching \"$rawTarget\": $names. " +
                        "Try the exact saved name instead so I know which one you mean."
                }
                is ContactResolution.Found -> resolution.contact.name to resolution.contact.phoneNumber
            }
        }

        val simRequested = simSlotIndex != null || !carrierQuery.isNullOrBlank()
        val chosen = if (simRequested) findPhoneAccount(context, simSlotIndex, carrierQuery) else null

        if (simRequested) {
            SimChooserApprover.arm(simSlotIndex, carrierQuery, rawSimLabel)
        }

        return try {
            val telecomManager = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val uri = Uri.fromParts("tel", phoneNumber, null)
            val extras = Bundle()
            if (chosen != null) {
                extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, chosen.first)
            }
            @Suppress("MissingPermission")
            telecomManager.placeCall(uri, extras)

            val simNote = when {
                chosen != null -> " via ${chosen.second}"
                !rawSimLabel.isNullOrBlank() -> " ($rawSimLabel requested)"
                else -> ""
            }
            "📞 Calling $displayName ($phoneNumber)$simNote..."
        } catch (e: Exception) {
            SimChooserApprover.disarm()
            "Couldn't place the call: ${e.message}"
        }
    }

    /** Returns matching (PhoneAccountHandle, readableLabel) for the requested SIM slot or carrier. */
    fun findPhoneAccount(
        context: Context,
        simSlotIndex: Int?,
        carrierQuery: String?
    ): Pair<PhoneAccountHandle, String>? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }

        return try {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            @Suppress("MissingPermission")
            val allHandles = telecom.callCapablePhoneAccounts
            if (allHandles.isEmpty()) return null
            val simHandles = allHandles.filter { handle ->
                telecom.getPhoneAccount(handle)?.hasCapabilities(
                    android.telecom.PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION
                ) == true
            }
            val handles = if (simHandles.isNotEmpty()) simHandles else allHandles

            val subMgr = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            @Suppress("MissingPermission")
            val subs: List<SubscriptionInfo> = subMgr?.activeSubscriptionInfoList
                ?.sortedBy { it.simSlotIndex }
                ?: emptyList()

            if (simSlotIndex != null) {
                val sub = subs.firstOrNull { it.simSlotIndex == simSlotIndex } ?: subs.getOrNull(simSlotIndex)
                if (sub != null) {
                    val matchedHandle = matchHandleToSubscription(telecom, handles, sub)
                    if (matchedHandle != null) {
                        val label = "SIM ${simSlotIndex + 1} (${sub.displayName ?: sub.carrierName ?: ""})".replace(" ()", "")
                        return matchedHandle to label
                    }
                }
                // Fallback: callCapablePhoneAccounts is normally ordered by SIM slot.
                val slotHandle = handles.getOrNull(simSlotIndex)
                if (slotHandle != null) {
                    val accLabel = telecom.getPhoneAccount(slotHandle)?.label?.toString()?.takeIf { it.isNotBlank() }
                    val label = if (accLabel != null) "SIM ${simSlotIndex + 1} ($accLabel)" else "SIM ${simSlotIndex + 1}"
                    return slotHandle to label
                }
            }

            if (!carrierQuery.isNullOrBlank()) {
                val q = carrierQuery.lowercase()
                val sub = subs.firstOrNull {
                    val d = it.displayName?.toString()?.lowercase().orEmpty()
                    val c = it.carrierName?.toString()?.lowercase().orEmpty()
                    d.contains(q) || c.contains(q)
                }
                if (sub != null) {
                    val h = matchHandleToSubscription(telecom, handles, sub)
                    if (h != null) {
                        val label = sub.displayName?.toString() ?: sub.carrierName?.toString() ?: carrierQuery
                        return h to label
                    }
                }
                for (h in handles) {
                    val label = telecom.getPhoneAccount(h)?.label?.toString().orEmpty()
                    if (label.lowercase().contains(q)) return h to label
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun matchHandleToSubscription(
        telecom: TelecomManager,
        handles: List<PhoneAccountHandle>,
        sub: SubscriptionInfo
    ): PhoneAccountHandle? {
        val subIdStr = sub.subscriptionId.toString()
        @Suppress("DEPRECATION")
        val iccId = sub.iccId.orEmpty()
        val display = sub.displayName?.toString()?.lowercase().orEmpty()
        val carrier = sub.carrierName?.toString()?.lowercase().orEmpty()

        return handles.firstOrNull { handle ->
            val id = handle.id
            id == subIdStr ||
                (iccId.isNotEmpty() && id.contains(iccId, ignoreCase = true)) ||
                id.contains(subIdStr)
        } ?: handles.firstOrNull { handle ->
            val accLabel = telecom.getPhoneAccount(handle)?.label?.toString()?.lowercase().orEmpty()
            accLabel.isNotEmpty() && (
                (display.isNotEmpty() && accLabel.contains(display)) ||
                    (carrier.isNotEmpty() && accLabel.contains(carrier))
                )
        } ?: handles.getOrNull(sub.simSlotIndex)
    }

    fun describeAvailableSims(context: Context): List<String> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        return try {
            val subMgr = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
                ?: return emptyList()
            @Suppress("MissingPermission")
            val subs = subMgr.activeSubscriptionInfoList ?: return emptyList()
            subs.sortedBy { it.simSlotIndex }.map { info ->
                val slot = info.simSlotIndex + 1
                val name = info.displayName?.toString()?.takeIf { it.isNotBlank() }
                    ?: info.carrierName?.toString()?.takeIf { it.isNotBlank() }
                    ?: "Active"
                "SIM $slot: $name"
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}

/**
 * Short-lived guard used when a dual-SIM OEM dialer pops up a SIM chooser dialog
 * despite EXTRA_PHONE_ACCOUNT_HANDLE. HmlAccessibilityService taps the matching SIM.
 */
object SimChooserApprover {
    @Volatile private var armedUntilMs: Long = 0L
    @Volatile var targetSlotIndex: Int? = null
        private set
    @Volatile var targetCarrier: String? = null
        private set
    @Volatile var targetLabel: String? = null
        private set

    fun arm(slotIndex: Int?, carrier: String?, label: String?) {
        targetSlotIndex = slotIndex
        targetCarrier = carrier
        targetLabel = label
        armedUntilMs = SystemClock.uptimeMillis() + 8_000L
    }

    fun disarm() {
        armedUntilMs = 0L
        targetSlotIndex = null
        targetCarrier = null
        targetLabel = null
    }

    fun isArmed(): Boolean = SystemClock.uptimeMillis() < armedUntilMs
}
