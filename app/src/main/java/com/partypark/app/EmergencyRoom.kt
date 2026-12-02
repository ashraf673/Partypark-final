package com.partypark.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

object EmergencyRoom {
    private fun prefs(context: Context) =
        context.getSharedPreferences("partypark", Context.MODE_PRIVATE)

    fun isReady(context: Context): Boolean = prefs(context).getBoolean("em_ready", false)

    fun markReady(context: Context) {
        code(context)
        prefs(context).edit().putBoolean("em_ready", true).apply()
    }

    fun code(context: Context): String {
        val saved = prefs(context).getString("em_code", "").orEmpty()
        if (saved.length == 6) return saved
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val made = buildString { repeat(6) { append(alphabet[Random.nextInt(alphabet.length)]) } }
        prefs(context).edit().putString("em_code", made).apply()
        return made
    }

    fun name(context: Context): String = prefs(context).getString("em_name", "Room") ?: "Room"

    fun saveName(context: Context, value: String) {
        prefs(context).edit().putString("em_name", value).apply()
    }

    fun members(context: Context): Int = prefs(context).getInt("em_members", 1).coerceAtLeast(0)

    fun saveMembers(context: Context, count: Int) {
        prefs(context).edit().putInt("em_members", count.coerceAtLeast(0)).apply()
    }

    fun url(context: Context): String = prefs(context).getString("em_url", "") ?: ""

    fun position(context: Context): Double =
        prefs(context).getString("em_position", "0")?.toDoubleOrNull() ?: 0.0

    fun savePlayback(context: Context, videoUrl: String?, seconds: Double) {
        prefs(context).edit()
            .putString("em_url", videoUrl ?: "")
            .putString("em_position", seconds.coerceAtLeast(0.0).toString())
            .apply()
    }

    fun messages(context: Context): List<ChatMessage> {
        val raw = prefs(context).getString("em_messages", "[]") ?: "[]"
        val array = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
        val list = mutableListOf<ChatMessage>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val reactions = mutableMapOf<String, Pair<String, String>>()
            val rawReactions = item.optJSONArray("reactions") ?: JSONArray()
            for (r in 0 until rawReactions.length()) {
                val one = rawReactions.optJSONObject(r) ?: continue
                val id = one.optString("id")
                if (id.isNotBlank()) reactions[id] = one.optString("emoji") to one.optString("name")
            }
            list.add(
                ChatMessage(
                    key = item.optString("key"),
                    name = item.optString("name"),
                    senderId = item.optString("senderId"),
                    text = item.optString("text"),
                    ts = item.optLong("ts"),
                    kind = item.optString("kind", "chat"),
                    replyName = item.optString("replyName").ifBlank { null },
                    replyText = item.optString("replyText").ifBlank { null },
                    reactions = reactions,
                    avatar = item.optString("avatar")
                )
            )
        }
        return list
    }

    fun saveMessages(context: Context, items: List<ChatMessage>) {
        val array = JSONArray()
        items.forEach { msg ->
            val reactions = JSONArray()
            msg.reactions.forEach { (id, pair) ->
                reactions.put(JSONObject().put("id", id).put("emoji", pair.first).put("name", pair.second))
            }
            array.put(
                JSONObject()
                    .put("key", msg.key)
                    .put("name", msg.name)
                    .put("senderId", msg.senderId)
                    .put("text", msg.text)
                    .put("ts", msg.ts)
                    .put("kind", msg.kind)
                    .put("replyName", msg.replyName ?: "")
                    .put("replyText", msg.replyText ?: "")
                    .put("avatar", msg.avatar)
                    .put("reactions", reactions)
            )
        }
        prefs(context).edit().putString("em_messages", array.toString()).apply()
    }
}
