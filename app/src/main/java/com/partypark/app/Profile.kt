package com.partypark.app

import android.content.Context
import com.google.firebase.database.ktx.database
import com.google.firebase.ktx.Firebase

object Profile {
    fun avatar(context: Context): String {
        if (ProfilePhoto.has(context)) return ""
        return context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
            .getString("avatar", "") ?: ""
    }

    fun ensure(context: Context): String = avatar(context)

    fun name(context: Context): String {
        return context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
            .getString("deviceName", "Guest") ?: "Guest"
    }

    fun pushToJoinedRooms(context: Context) {
        val prefs = context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val id = prefs.getString("deviceId", null) ?: return
        val raw = prefs.getString("joinedRooms", "") ?: ""
        if (raw.isBlank()) return
        val name = name(context)
        val avatar = avatar(context)
        val photo = ProfilePhoto.tinyBase64(context) ?: ""
        val accountUid = prefs.getString("personalUid", "") ?: ""
        val accountEmail = prefs.getString("personalEmail", "") ?: ""
        val db = Firebase.database.reference
        for (code in raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }) {
            db.child("rooms").child(code).child("members").child(id).updateChildren(
                mapOf(
                    "name" to name,
                    "avatar" to avatar,
                    "photo" to photo,
                    "accountUid" to accountUid,
                    "accountEmail" to accountEmail
                )
            )
        }
    }
}
