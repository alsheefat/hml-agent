package com.hmlai.agent

import android.accounts.Account
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.android.gms.auth.api.signin.GoogleSignIn
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Backs up conversations + memories to the user's private Google Drive appData folder
 * so history survives uninstall when they sign in with the same Google account.
 */
object ConversationCloud {
    private const val SCOPE = "oauth2:https://www.googleapis.com/auth/drive.appdata"
    private const val FILE_NAME = "hml-history-v1.json"
    private const val PREFS = "hml_cloud_sync"
    private const val KEY_TOMBSTONES = "tombstones"
    private const val KEY_FILE_ID = "drive_file_id"

    @Volatile
    var suppress: Boolean = false

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val pushLock = Any()
    @Volatile
    private var pushScheduled = false

    fun schedulePush(context: Context) {
        if (suppress) return
        val app = context.applicationContext
        synchronized(pushLock) {
            if (pushScheduled) return
            pushScheduled = true
        }
        Thread {
            try {
                Thread.sleep(1200)
            } catch (_: InterruptedException) {
            }
            synchronized(pushLock) { pushScheduled = false }
            try {
                pushNow(app, consent = null)
            } catch (_: Exception) {
            }
        }.start()
    }

    fun tombstone(context: Context, id: String) {
        val all = tombstones(context).toMutableMap()
        all[id] = System.currentTimeMillis()
        writeTombstones(context, all)
    }

    fun restore(context: Context, onConsent: ((Intent) -> Unit)?, onRestored: (Int) -> Unit) {
        val app = context.applicationContext
        Thread {
            val added = try {
                pullMerge(app, onConsent)
            } catch (_: Exception) {
                0
            }
            onRestored(added)
        }.start()
    }

    private fun googleAccount(context: Context): Account? {
        return try {
            GoogleSignIn.getLastSignedInAccount(context)?.account
        } catch (_: Exception) {
            null
        }
    }

    private fun accessToken(context: Context, account: Account, onConsent: ((Intent) -> Unit)?): String? {
        return try {
            GoogleAuthUtil.getToken(context, account, SCOPE)
        } catch (e: UserRecoverableAuthException) {
            val intent = e.intent
            if (onConsent != null && intent != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post { onConsent(intent) }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun pullMerge(context: Context, onConsent: ((Intent) -> Unit)?): Int {
        val account = googleAccount(context) ?: return 0
        val token = accessToken(context, account, onConsent) ?: return 0

        val fileId = findFileId(token) ?: return 0
        prefs(context).edit().putString(KEY_FILE_ID, fileId).apply()
        val remote = download(token, fileId) ?: return 0

        val remoteDeleted = mutableMapOf<String, Long>()
        remote.optJSONArray("deleted")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isNotBlank()) remoteDeleted[id] = o.optLong("at", 0L)
            }
        }
        val deleted = HashMap(tombstones(context))
        for ((id, at) in remoteDeleted) {
            val prev = deleted[id] ?: 0L
            if (at > prev) deleted[id] = at
        }
        writeTombstones(context, deleted)

        val localBefore = ConversationStore.loadAll(context).associateBy { it.id }
        var added = 0
        val remoteConvs = remote.optJSONArray("conversations") ?: JSONArray()
        suppress = true
        try {
            for (i in 0 until remoteConvs.length()) {
                val obj = remoteConvs.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                if (id.isBlank()) continue
                val remoteUpdated = obj.optLong("updatedAt", 0L)
                val killedAt = deleted[id] ?: 0L
                if (killedAt > remoteUpdated) continue
                val local = localBefore[id]
                if (local == null) {
                    if (ConversationStore.importJson(context, obj)) added++
                } else if (remoteUpdated > local.updatedAt) {
                    ConversationStore.importJson(context, obj)
                }
            }
            for ((id, local) in localBefore) {
                val killedAt = deleted[id] ?: 0L
                if (killedAt > local.updatedAt) {
                    ConversationStore.delete(context, id, userInitiated = false)
                }
            }
            val memories = mutableListOf<String>()
            remote.optJSONArray("memories")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i).trim()
                    if (v.isNotEmpty()) memories.add(v)
                }
            }
            MemoryStore.merge(context, memories)
        } finally {
            suppress = false
        }
        if (localBefore.isNotEmpty()) schedulePush(context)
        return added
    }

    private fun pushNow(context: Context, consent: ((Intent) -> Unit)?) {
        val account = googleAccount(context) ?: return
        val token = accessToken(context, account, consent) ?: return

        val payload = JSONObject().apply {
            put("version", 1)
            put("account", account.name ?: "")
            put("savedAt", System.currentTimeMillis())
            put("conversations", JSONArray().also { arr ->
                ConversationStore.loadAll(context).forEach { arr.put(ConversationStore.toJson(it)) }
            })
            put("memories", JSONArray(MemoryStore.all(context)))
            put("deleted", JSONArray().also { arr ->
                tombstones(context).forEach { (id, at) ->
                    arr.put(JSONObject().apply {
                        put("id", id)
                        put("at", at)
                    })
                }
            })
        }.toString()

        val existing = prefs(context).getString(KEY_FILE_ID, null) ?: findFileId(token)
        val body = payload.toRequestBody("application/json".toMediaType())
        if (existing != null) {
            prefs(context).edit().putString(KEY_FILE_ID, existing).apply()
            val req = Request.Builder()
                .url("https://www.googleapis.com/upload/drive/v3/files/$existing?uploadType=media")
                .method("PATCH", body)
                .header("Authorization", "Bearer $token")
                .build()
            client.newCall(req).execute().close()
        } else {
            val boundary = "hml${System.currentTimeMillis()}"
            val meta = JSONObject().apply {
                put("name", FILE_NAME)
                put("parents", JSONArray().put("appDataFolder"))
            }.toString()
            val multipart = buildString {
                append("--$boundary\r\n")
                append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
                append(meta).append("\r\n")
                append("--$boundary\r\n")
                append("Content-Type: application/json\r\n\r\n")
                append(payload).append("\r\n")
                append("--$boundary--")
            }
            val req = Request.Builder()
                .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart")
                .post(multipart.toRequestBody("multipart/related; boundary=$boundary".toMediaType()))
                .header("Authorization", "Bearer $token")
                .build()
            client.newCall(req).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    try {
                        val id = JSONObject(text).optString("id")
                        if (id.isNotBlank()) prefs(context).edit().putString(KEY_FILE_ID, id).apply()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun findFileId(token: String): String? {
        val url = "https://www.googleapis.com/drive/v3/files?spaces=appDataFolder" +
            "&fields=files(id,name)&q=" + java.net.URLEncoder.encode("name='$FILE_NAME'", "UTF-8")
        val req = Request.Builder().url(url).header("Authorization", "Bearer $token").build()
        client.newCall(req).execute().use { response ->
            if (!response.isSuccessful) return null
            val files = try {
                JSONObject(response.body?.string().orEmpty()).optJSONArray("files")
            } catch (_: Exception) {
                null
            } ?: return null
            if (files.length() == 0) return null
            return files.getJSONObject(0).optString("id").ifBlank { null }
        }
    }

    private fun download(token: String, fileId: String): JSONObject? {
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$fileId?alt=media")
            .header("Authorization", "Bearer $token")
            .build()
        client.newCall(req).execute().use { response ->
            if (!response.isSuccessful) return null
            return try {
                JSONObject(response.body?.string().orEmpty())
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun tombstones(context: Context): Map<String, Long> {
        val raw = prefs(context).getString(KEY_TOMBSTONES, null) ?: return emptyMap()
        return try {
            val arr = JSONArray(raw)
            buildMap {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    if (id.isNotBlank()) put(id, o.optLong("at", 0L))
                }
            }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun writeTombstones(context: Context, values: Map<String, Long>) {
        val arr = JSONArray()
        values.entries.sortedByDescending { it.value }.take(400).forEach { (id, at) ->
            arr.put(JSONObject().apply {
                put("id", id)
                put("at", at)
            })
        }
        prefs(context).edit().putString(KEY_TOMBSTONES, arr.toString()).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
