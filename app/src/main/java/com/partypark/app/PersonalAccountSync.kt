package com.partypark.app

import android.content.Context
import com.google.firebase.database.ktx.database
import com.google.firebase.ktx.Firebase

/** Personal data is scoped by the Google/Firebase UID, never by Watchnow ownerUid. */
object PersonalAccountSync {
    fun backup(context: Context, onComplete: () -> Unit = {}) {
        val prefs = context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val uid = prefs.getString("personalUid", null) ?: run { onComplete(); return }
        val roomNames = prefs.all.filterKeys { it.startsWith("roomName_") }.mapValues { it.value?.toString().orEmpty() }
        val payload = mapOf(
            "schemaVersion" to 1, "updatedAt" to System.currentTimeMillis(),
            "profile" to mapOf("name" to (prefs.getString("deviceName", "Guest") ?: "Guest"), "avatar" to Profile.avatar(context), "email" to (prefs.getString("personalEmail", "") ?: "")),
            "playlistsJson" to (prefs.getString("playlists_json", "[]") ?: "[]"),
            "joinedRooms" to (prefs.getString("joinedRooms", "") ?: ""), "roomNames" to roomNames
        )
        Firebase.database.reference.child("personalAccounts").child(uid).child("backup").setValue(payload).addOnCompleteListener { onComplete() }
    }

    fun restore(context: Context, uid: String, onComplete: (Boolean) -> Unit = {}) {
        Firebase.database.reference.child("personalAccounts").child(uid).child("backup").get().addOnCompleteListener { task ->
            if (!task.isSuccessful || task.result == null || !task.result.exists()) { onComplete(false); return@addOnCompleteListener }
            val snapshot = task.result
            val prefs = context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
            val editor = prefs.edit()
            snapshot.child("playlistsJson").getValue(String::class.java)?.let { editor.putString("playlists_json", it) }
            snapshot.child("joinedRooms").getValue(String::class.java)?.let { editor.putString("joinedRooms", it) }
            snapshot.child("profile").child("name").getValue(String::class.java)?.let { editor.putString("deviceName", it) }
            if (!ProfilePhoto.has(context)) {
                snapshot.child("profile").child("avatar").getValue(String::class.java)?.let { editor.putString("avatar", it) }
            }
            for (room in snapshot.child("roomNames").children) {
                val key = room.key ?: continue
                room.getValue(String::class.java)?.let { editor.putString(key, it) }
            }
            editor.apply()
            onComplete(true)
        }
    }
}
