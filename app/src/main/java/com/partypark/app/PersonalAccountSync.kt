package com.partypark.app

import android.content.Context
import com.google.firebase.database.ktx.database
import com.google.firebase.ktx.Firebase
import com.google.firebase.storage.ktx.storage

/** Personal data is scoped by the Google/Firebase UID, never by Watchnow ownerUid. */
object PersonalAccountSync {
    data class EarlierProfile(val name: String, val photoUrl: String)

    fun backup(context: Context, onComplete: () -> Unit = {}) {
        val prefs = context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val uid = prefs.getString("personalUid", null) ?: run { onComplete(); return }
        val roomNames = prefs.all.filterKeys { it.startsWith("roomName_") }.mapValues { it.value?.toString().orEmpty() }
        val payload = mapOf(
            "schemaVersion" to 1, "updatedAt" to System.currentTimeMillis(),
            "profile" to mapOf(
                "name" to (prefs.getString("deviceName", "Guest") ?: "Guest"),
                "avatar" to Profile.avatar(context),
                "photoUrl" to (prefs.getString("profilePhotoUrl", "") ?: ""),
                "email" to (prefs.getString("personalEmail", "") ?: "")
            ),
            "playlistsJson" to (prefs.getString("playlists_json", "[]") ?: "[]"),
            "joinedRooms" to (prefs.getString("joinedRooms", "") ?: ""), "roomNames" to roomNames,
            "deviceId" to (prefs.getString("deviceId", "") ?: "")
        )
        Firebase.database.reference.child("personalAccounts").child(uid).child("backup").setValue(payload).addOnCompleteListener { onComplete() }
    }

    fun restore(context: Context, uid: String, applyProfile: Boolean = true, onComplete: (Boolean) -> Unit = {}) {
        Firebase.database.reference.child("personalAccounts").child(uid).child("backup").get().addOnCompleteListener { task ->
            if (!task.isSuccessful || task.result == null || !task.result.exists()) { onComplete(false); return@addOnCompleteListener }
            val snapshot = task.result
            val prefs = context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
            val editor = prefs.edit()
            snapshot.child("playlistsJson").getValue(String::class.java)?.let { editor.putString("playlists_json", it) }
            snapshot.child("joinedRooms").getValue(String::class.java)?.let { editor.putString("joinedRooms", it) }
            if (applyProfile) {
                snapshot.child("profile").child("name").getValue(String::class.java)?.let { editor.putString("deviceName", it) }
                if (!ProfilePhoto.has(context)) {
                    snapshot.child("profile").child("avatar").getValue(String::class.java)?.let { editor.putString("avatar", it) }
                }
            }
            for (room in snapshot.child("roomNames").children) {
                val key = room.key ?: continue
                room.getValue(String::class.java)?.let { editor.putString(key, it) }
            }
            editor.apply()
            onComplete(true)
        }
    }

    /** One Google account is one person. A reinstall must not leave the old profile in the room. */
    fun retireOldRoomMembers(context: Context) {
        val prefs = context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val ownerUid = prefs.getString("ownerUid", null) ?: return
        val email = prefs.getString("personalEmail", "")?.trim().orEmpty()
        val personalUid = prefs.getString("personalUid", "")?.trim().orEmpty()
        val currentId = prefs.getString("deviceId", null) ?: return
        val rooms = (prefs.getString("joinedRooms", "") ?: "")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (rooms.isEmpty() || (email.isEmpty() && personalUid.isEmpty())) return
        val db = Firebase.database.reference
        db.child("users").child(ownerUid).child("devices").get().addOnSuccessListener { snap ->
            val oldIds = mutableSetOf<String>()
            for (child in snap.children) {
                val id = child.key ?: continue
                if (id == currentId) continue
                val deviceEmail = child.child("personalEmail").getValue(String::class.java)?.trim().orEmpty()
                val deviceUid = child.child("personalUid").getValue(String::class.java)?.trim().orEmpty()
                val sameEmail = email.isNotEmpty() && deviceEmail.equals(email, ignoreCase = true)
                val sameAccount = personalUid.isNotEmpty() && deviceUid == personalUid
                if (sameEmail || sameAccount) oldIds.add(id)
            }
            if (oldIds.isEmpty()) return@addOnSuccessListener
            for (code in rooms) {
                val room = db.child("rooms").child(code)
                room.child("creatorId").get().addOnSuccessListener { creator ->
                    val creatorId = creator.getValue(String::class.java)
                    if (creatorId != null && oldIds.contains(creatorId)) room.child("creatorId").setValue(currentId)
                }
                for (old in oldIds) {
                    room.child("admins").child(old).get().addOnSuccessListener { admin ->
                        if (admin.getValue(Boolean::class.java) == true) {
                            room.child("admins").child(currentId).setValue(true)
                        }
                        room.child("admins").child(old).removeValue()
                    }
                    room.child("members").child(old).removeValue()
                    room.child("typing").child(old).removeValue()
                }
            }
        }
    }

    fun lookupEarlier(uid: String, onResult: (EarlierProfile?) -> Unit) {
        Firebase.database.reference.child("personalAccounts").child(uid).child("backup").child("profile").get()
            .addOnCompleteListener { task ->
                if (!task.isSuccessful || task.result == null || !task.result.exists()) {
                    onResult(null)
                    return@addOnCompleteListener
                }
                val name = task.result.child("name").getValue(String::class.java)?.trim().orEmpty()
                val photoUrl = task.result.child("photoUrl").getValue(String::class.java)?.trim().orEmpty()
                if (name.isEmpty() || photoUrl.isEmpty()) onResult(null)
                else onResult(EarlierProfile(name, photoUrl))
            }
    }

    fun applyEarlier(context: Context, uid: String, profile: EarlierProfile, onDone: (Boolean) -> Unit) {
        Firebase.storage.reference.child("personalProfiles").child(uid).child("profile.jpg")
            .getBytes(3L * 1024L * 1024L)
            .addOnSuccessListener { bytes ->
                val saved = ProfilePhoto.saveFromBytes(context, bytes)
                if (saved) {
                    context.getSharedPreferences("partypark", Context.MODE_PRIVATE).edit()
                        .putString("deviceName", profile.name)
                        .putString("profilePhotoUrl", profile.photoUrl)
                        .putString("avatar", "")
                        .apply()
                }
                onDone(saved)
            }
            .addOnFailureListener { onDone(false) }
    }

    fun saveProfile(context: Context, name: String, onComplete: (Boolean) -> Unit = {}) {
        val prefs = context.getSharedPreferences("partypark", Context.MODE_PRIVATE)
        val uid = prefs.getString("personalUid", null)
        val photo = ProfilePhoto.bytes(context)
        if (uid.isNullOrBlank() || photo == null) {
            prefs.edit().putString("deviceName", name).apply()
            backup(context) { onComplete(false) }
            return
        }
        val ref = Firebase.storage.reference.child("personalProfiles").child(uid).child("profile.jpg")
        ref.putBytes(photo)
            .continueWithTask { task ->
                if (!task.isSuccessful) throw task.exception ?: IllegalStateException("Profile photo upload failed")
                ref.downloadUrl
            }
            .addOnSuccessListener { uri ->
                prefs.edit()
                    .putString("deviceName", name)
                    .putString("profilePhotoUrl", uri.toString())
                    .putString("avatar", "")
                    .apply()
                backup(context) { onComplete(true) }
            }
            .addOnFailureListener {
                prefs.edit().putString("deviceName", name).apply()
                backup(context) { onComplete(false) }
            }
    }
}
