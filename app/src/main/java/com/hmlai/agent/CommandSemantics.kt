package com.hmlai.agent

import org.json.JSONObject

/** Local semantic layer used as extra context for the remote planner.
 * Separates entities from modifiers (contact/SIM/carrier, person/platform/occasion,
 * content/platform) so phrases such as "Call Mummy via SIM 1" or "wish Donald Trump
 * His birthday in Instagram" are parsed cleanly. */
object CommandSemantics {
    fun parse(raw: String): JSONObject {
        val text = raw.trim().replace(
            Regex("\\s+(?:at|for)\\s+\\d{1,2}(?::\\d{2})?\\s*(?:am|pm)?(?:\\s+tomorrow)?\\s*$", RegexOption.IGNORE_CASE),
            ""
        ).trim()
        val lower = text.lowercase()
        val out = JSONObject()

        SimCallHelper.parseCallRequest(text)?.let { callReq ->
            out.put("action", "call")
            out.put("contact", callReq.target)
            if (callReq.simSlotIndex != null) out.put("sim_slot", callReq.simSlotIndex + 1)
            if (!callReq.carrierQuery.isNullOrBlank()) out.put("carrier", callReq.carrierQuery)
            if (!callReq.rawSimLabel.isNullOrBlank()) out.put("sim_label", callReq.rawSimLabel)
            return out
        }

        CreativeMessageComposer.extract(text)?.let { creative ->
            out.put("action", "creative_message")
            out.put("person", creative.recipient)
            out.put("platform", creative.app.label)
            out.put("occasion", creative.occasionOrPrompt)
            out.put("preserve_message_text", true)
            return out
        }

        Regex("^\\s*(?:message|text|dm)\\s+(.+?)(?:\\s+(?:on|via|using|in)\\s+([A-Za-z][A-Za-z0-9 ._-]*))?\\s*$", RegexOption.IGNORE_CASE)
            .find(text)?.let {
                out.put("action", "message")
                out.put("person", it.groupValues[1].trim())
                if (it.groupValues[2].isNotBlank()) out.put("platform", it.groupValues[2].trim())
            }

        Regex("^\\s*(?:play|watch)\\s+(.+?)(?:\\s+on\\s+([A-Za-z][A-Za-z0-9 ._-]*))?\\s*$", RegexOption.IGNORE_CASE)
            .find(text)?.let {
                out.put("action", "play")
                out.put("content", it.groupValues[1].trim())
                if (it.groupValues[2].isNotBlank()) out.put("platform", it.groupValues[2].trim())
            }

        if (lower.contains("send") || lower.contains("message") || lower.contains("wish")) {
            out.put("preserve_message_text", true)
        }
        return out
    }
}
