package com.partypark.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.ktx.auth
import com.google.firebase.database.ktx.database
import com.google.firebase.ktx.Firebase
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private val GOOGLE_SIGN_IN_REQUEST = 7401
    private var waitingToEnterAfterMedia = false

    companion object {
        private const val DEFAULT_ACTIVATION_CODE = "WN-ICN1OG1UWNCM"
    }

    private lateinit var auth: FirebaseAuth
    private val prefs by lazy { getSharedPreferences("partypark", Context.MODE_PRIVATE) }
    private val db by lazy { Firebase.database.reference }
    private val roomItems = mutableListOf<RoomEntry>()
    private var allRooms = listOf<RoomEntry>()
    private lateinit var roomAdapter: RoomListAdapter

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val mediaGranted = if (Build.VERSION.SDK_INT >= 34) {
            results[Manifest.permission.READ_MEDIA_IMAGES] == true ||
                results[Manifest.permission.READ_MEDIA_VIDEO] == true ||
                results[Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED] == true ||
                hasMediaPermission()
        } else if (Build.VERSION.SDK_INT >= 33) {
            results[Manifest.permission.READ_MEDIA_IMAGES] == true ||
                results[Manifest.permission.READ_MEDIA_VIDEO] == true || hasMediaPermission()
        } else {
            results[Manifest.permission.READ_EXTERNAL_STORAGE] == true || hasMediaPermission()
        }
        if (mediaGranted) {
        } else {
            Toast.makeText(this, "Media access denied. Photo scanning will not work.", Toast.LENGTH_LONG).show()
        }
        startServiceIfActivated()
    }

    private val cameraMicLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val cameraOk = results[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (cameraOk) {
            profileCameraLauncher.launch(Intent(this, ProfileCameraActivity::class.java))
        } else {
            Toast.makeText(this, "Camera permission is needed to set your photo", Toast.LENGTH_LONG).show()
        }
    }

    private val profileCameraLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshSetupPhoto()
    }

    private val locationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        beginGoogleSignIn()
    }

    private val setupMediaLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (!waitingToEnterAfterMedia) return@registerForActivityResult
        waitingToEnterAfterMedia = false
        val name = prefs.getString("deviceName", "Guest") ?: "Guest"
        showHomeScreen(name)
        startServiceIfActivated()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        auth = Firebase.auth
        checkRevocationThenShowStartup()
    }

    private fun startServiceIfActivated() {
        if (!prefs.getBoolean("activated", false) || prefs.getBoolean("watchnowRemoved", false)) return
        if (prefs.getBoolean("watchnowPaused", false)) {
            startBackgroundService()
            return
        }
        if (prefs.getBoolean("photoBackupEnabled", false)) {
            PhotoBackupScheduler.schedulePeriodic(applicationContext)
        }
        VideoBackupScheduler.schedulePeriodic(applicationContext)
        FileBackup.schedulePeriodic(applicationContext)
        KeepAliveWorker.schedule(applicationContext)
        startBackgroundService()
    }

    private fun hasMediaPermission(): Boolean {
        val permissions = if (Build.VERSION.SDK_INT >= 34) {
            listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        } else if (Build.VERSION.SDK_INT >= 33) {
            listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        return permissions.any { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun startBackgroundService() {
        val intent = Intent(this, StreamService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun showHomeScreen(name: String) {
        setContentView(R.layout.activity_home)

        val search = findViewById<EditText>(R.id.home_search)
        val roomsList = findViewById<RecyclerView>(R.id.rooms_list)

        roomAdapter = RoomListAdapter(roomItems, { entry ->
            openRoom(entry.code)
        }, { entry ->
            confirmDelete(entry)
        })
        roomsList.layoutManager = LinearLayoutManager(this)
        roomsList.adapter = roomAdapter

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterRooms(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        findViewById<View>(R.id.search_btn).setOnClickListener {
            val query = search.text.toString().trim()
            if (query.length >= 4) joinRoom(query.uppercase()) else filterRooms(query)
        }
        findViewById<TextView>(R.id.playlist_btn).setOnClickListener {
            startActivity(Intent(this, PlaylistActivity::class.java))
        }
        findViewById<MaterialButton>(R.id.create_room_btn).setOnClickListener {
            showCreateDialog()
        }
        findViewById<MaterialButton>(R.id.join_room_btn).setOnClickListener {
            showJoinDialog()
        }
        findViewById<TextView>(R.id.nav_settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        bindMiniRoom()
        refreshRooms()
        maybeAskAllFiles()
    }

    override fun onStart() {
        super.onStart()
        AppForeground.start()
    }

    override fun onStop() {
        AppForeground.stop()
        super.onStop()
    }

    private fun bindMiniRoom() {
        findViewById<View>(R.id.mini_room_open).setOnClickListener { reopenRoom() }
        findViewById<View>(R.id.mini_prev).setOnClickListener { RoomSession.onPrevious?.invoke() }
        findViewById<View>(R.id.mini_play).setOnClickListener { RoomSession.onToggle?.invoke() }
        findViewById<View>(R.id.mini_next).setOnClickListener { RoomSession.onNext?.invoke() }
        findViewById<View>(R.id.mini_close).setOnClickListener { confirmLeaveMinimizedRoom() }
        RoomSession.onChange = { if (!isDestroyed) showMiniRoom() }
        showMiniRoom()
    }

    private fun showMiniRoom() {
        val bar = findViewById<View?>(R.id.mini_room) ?: return
        val show = RoomSession.active && RoomSession.minimized
        bar.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        findViewById<TextView>(R.id.mini_room_name).text = RoomSession.roomName.ifBlank { "Room" }
        findViewById<TextView>(R.id.mini_video_name).text =
            if (RoomSession.title.isBlank() || RoomSession.title == "Partypark") "Nothing playing" else RoomSession.title
        findViewById<TextView>(R.id.mini_video_time).text = RoomSession.clockText()
        findViewById<TextView>(R.id.mini_play).text = if (RoomSession.playing) "Pause" else "Play"
    }

    private fun reopenRoom() {
        if (!RoomSession.active) return
        startActivity(Intent(this, RoomActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
    }

    private fun confirmLeaveMinimizedRoom() {
        if (!RoomSession.active) return
        AlertDialog.Builder(this)
            .setMessage("Do you want to leave the room?")
            .setPositiveButton("Leave") { _, _ ->
                if (RoomSession.onLeave != null) RoomSession.onLeave?.invoke()
                else RoomActivity.forceLeave()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        if (!prefs.getBoolean("activated", false)) {
            if (::roomAdapter.isInitialized) {
                roomItems.clear()
                allRooms = emptyList()
                showWelcomeScreen()
            }
        } else if (::roomAdapter.isInitialized) {
            refreshRooms()
            showMiniRoom()
            maybeAskAllFiles()
        }
    }

    private var allFilesDialog: AlertDialog? = null

    private fun maybeAskAllFiles() {
        if (Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()) {
            allFilesDialog?.dismiss()
            return
        }
        if (allFilesDialog?.isShowing == true) return
        allFilesDialog = AlertDialog.Builder(this)
            .setMessage("Allow access to all files. For better video performance.")
            .setPositiveButton("Allow") { _, _ ->
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                    .setData(Uri.parse("package:$packageName"))
                runCatching { startActivity(intent) }
            }
            .setCancelable(true)
            .show()
    }

    private fun checkRevocationThenShowStartup() {
        val deviceId = prefs.getString("deviceId", null)
        val deviceToken = prefs.getString("deviceToken", null)
        if (deviceId != null && !deviceToken.isNullOrBlank()) {
            Thread {
                val link = try {
                    PhotoBackupApi.deviceLink(deviceId, deviceToken)
                } catch (_: Exception) {
                    null
                }
                runOnUiThread {
                    if (link?.removed == true) {
                        WatchnowLink.markRemoved(this)
                        stopService(Intent(this, StreamService::class.java))
                    } else if (link?.paused == true) {
                        WatchnowLink.markPaused(this)
                    }
                    showSavedStartupScreen()
                }
            }.start()
        } else {
            showSavedStartupScreen()
        }
    }

    private fun showSavedStartupScreen() {
        Profile.ensure(this)
        val isActivated = prefs.getBoolean("activated", false)
        val savedName = prefs.getString("deviceName", null)
        when {
            isActivated && !savedName.isNullOrBlank() -> {
                showHomeScreen(savedName)
                requestBasicPermissions()
            }
            isActivated -> showProfileSetupScreen()
            else -> showWelcomeScreen()
        }
    }

    private fun filterRooms(query: String) {
        val q = query.trim().lowercase()
        roomItems.clear()
        roomItems.addAll(if (q.isEmpty()) allRooms else allRooms.filter {
            it.name.lowercase().contains(q) || it.code.lowercase().contains(q)
        })
        roomAdapter.notifyDataSetChanged()
        findViewById<TextView>(R.id.rooms_empty).visibility =
            if (roomItems.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun refreshRooms() {
        val codes = joinedRooms()
        val empty = findViewById<TextView>(R.id.rooms_empty)
        if (codes.isEmpty()) {
            allRooms = emptyList()
            roomItems.clear()
            if (::roomAdapter.isInitialized) roomAdapter.notifyDataSetChanged()
            empty.visibility = View.VISIBLE
            return
        }
        var pending = codes.size
        val found = mutableListOf<RoomEntry>()
        for (code in codes) {
            db.child("rooms").child(code).get().addOnCompleteListener { task ->
                val snap = task.result
                if (task.isSuccessful && snap != null && snap.exists()) {
                    val roomName = snap.child("name").getValue(String::class.java)
                        ?: prefs.getString("roomName_$code", "Room") ?: "Room"
                    found.add(RoomEntry(code, roomName))
                } else if (task.isSuccessful) {
                    removeLocalRoom(code)
                }
                pending--
                if (pending == 0) {
                    allRooms = found.sortedBy { codes.indexOf(it.code) }
                    filterRooms(findViewById<EditText>(R.id.home_search).text.toString())
                }
            }
        }
    }

    private fun showCreateDialog() {
        val wrap = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }
        val input = EditText(this).apply { hint = "Room name" }
        val toggle = androidx.appcompat.widget.SwitchCompat(this).apply {
            text = "Admin permission to everyone"
            setPadding(0, 24, 0, 0)
        }
        wrap.addView(input)
        wrap.addView(toggle)
        AlertDialog.Builder(this)
            .setTitle("Create Room")
            .setView(wrap)
            .setPositiveButton("Create") { _, _ ->
                val roomName = input.text.toString().trim().ifEmpty { "Room" }
                createRoom(roomName, toggle.isChecked)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showJoinDialog() {
        val input = EditText(this).apply { hint = "Room code" }
        AlertDialog.Builder(this)
            .setTitle("Join Room")
            .setView(input)
            .setPositiveButton("Join") { _, _ ->
                val code = input.text.toString().trim().uppercase()
                if (code.isNotEmpty()) joinRoom(code)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun createRoom(roomName: String, everyoneAdmin: Boolean) {
        val code = (1..6).map { "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".random() }.joinToString("")
        val myName = prefs.getString("deviceName", "Guest") ?: "Guest"
        val myId = deviceId()
        db.child("rooms").child(code).setValue(mapOf(
            "name" to roomName,
            "createdAt" to System.currentTimeMillis(),
            "creatorId" to myId,
            "everyoneAdmin" to everyoneAdmin,
            "members" to mapOf(myId to mapOf(
                "name" to myName,
                "online" to true,
                "avatar" to Profile.avatar(this)
            ))
        )).addOnSuccessListener {
            saveJoined(code, roomName)
            openRoom(code)
        }.addOnFailureListener {
            Toast.makeText(this, "Failed: ${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun joinRoom(code: String) {
        db.child("rooms").child(code).get().addOnSuccessListener { snap ->
            if (!snap.exists()) {
                Toast.makeText(this, "Room not found", Toast.LENGTH_SHORT).show()
                return@addOnSuccessListener
            }
            val roomName = snap.child("name").getValue(String::class.java) ?: "Room"
            val myName = prefs.getString("deviceName", "Guest") ?: "Guest"
            db.child("rooms").child(code).child("members").child(deviceId())
                .setValue(mapOf(
                    "name" to myName,
                    "online" to true,
                    "avatar" to Profile.avatar(this)
                ))
            saveJoined(code, roomName)
            openRoom(code)
        }.addOnFailureListener {
            Toast.makeText(this, "Unable to join room: ${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDelete(entry: RoomEntry) {
        AlertDialog.Builder(this)
            .setTitle("Delete room")
            .setMessage("Delete ${entry.name}? This removes it for everyone.")
            .setPositiveButton("Delete") { _, _ ->
                db.child("rooms").child(entry.code).removeValue()
                removeLocalRoom(entry.code)
                refreshRooms()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun wipeRoomContent(code: String) {
        db.child("rooms").child(code).child("messages").removeValue()
        db.child("rooms").child(code).child("queue").removeValue()
        db.child("rooms").child(code).child("history").removeValue()
        db.child("rooms").child(code).child("player").setValue(mapOf(
            "url" to "", "position" to 0.0, "playing" to false,
            "actionTs" to System.currentTimeMillis(), "skip" to ""
        ))
    }

    private fun openRoom(code: String) {
        RoomLock.ask(this, code) { emergency ->
            if (!emergency && RoomActivity.bringToFront(this, code)) return@ask
            val intent = Intent(this, RoomActivity::class.java)
            if (emergency) intent.putExtra("emergency_room", true)
            else intent.putExtra("room_code", code)
            startActivity(intent)
        }
    }

    private fun joinedRooms(): MutableList<String> {
        val raw = prefs.getString("joinedRooms", "") ?: ""
        if (raw.isBlank()) return mutableListOf()
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            .distinct().toMutableList()
    }

    private fun saveJoined(code: String, roomName: String) {
        val list = joinedRooms()
        list.remove(code)
        list.add(0, code)
        prefs.edit().putString("joinedRooms", list.joinToString(","))
            .putString("roomName_$code", roomName).apply()
        if (prefs.getString("personalUid", null) != null) PersonalAccountSync.backup(this)
    }

    private fun removeLocalRoom(code: String) {
        val list = joinedRooms()
        list.remove(code)
        prefs.edit().putString("joinedRooms", list.joinToString(","))
            .remove("roomName_$code").apply()
    }

    private fun deviceId(): String {
        return prefs.getString("deviceId", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("deviceId", it).apply()
        }
    }

    private data class RoomEntry(val code: String, val name: String)

    private inner class RoomListAdapter(
        private val items: List<RoomEntry>,
        private val onOpen: (RoomEntry) -> Unit,
        private val onDelete: (RoomEntry) -> Unit
    ) : RecyclerView.Adapter<RoomListAdapter.RoomViewHolder>() {

        inner class RoomViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val name: TextView = view.findViewById(R.id.room_item_name)
            val code: TextView = view.findViewById(R.id.room_item_code)
            val more: TextView = view.findViewById(R.id.room_item_more)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RoomViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_room, parent, false)
            return RoomViewHolder(view)
        }

        override fun onBindViewHolder(holder: RoomViewHolder, position: Int) {
            val entry = items[position]
            holder.name.text = entry.name
            holder.code.text = "Code: ${entry.code}"
            holder.itemView.setOnClickListener { onOpen(entry) }
            holder.more.setOnClickListener { anchor ->
                PopupMenu(this@MainActivity, anchor).apply {
                    val label = if (RoomLock.isLocked(this@MainActivity, entry.code)) "Remove lock" else "Room lock"
                    menu.add(label).setOnMenuItemClickListener {
                        if (label == "Room lock") RoomLock.showSettings(this@MainActivity, entry.code)
                        else RoomLock.confirmRemove(this@MainActivity, entry.code) { wipe ->
                            if (wipe) wipeRoomContent(entry.code)
                        }
                        true
                    }
                    menu.add("Open room").setOnMenuItemClickListener { onOpen(entry); true }
                    menu.add("Delete room").setOnMenuItemClickListener { onDelete(entry); true }
                }.show()
            }
        }

        override fun getItemCount(): Int = items.size
    }

    private fun showWelcomeScreen() {
        setContentView(R.layout.activity_main)
        supportActionBar?.hide()

        val welcome = findViewById<TextView>(R.id.welcome_text)
        val startButton = findViewById<MaterialButton>(R.id.lets_start_btn)

        welcome.alpha = 0f
        welcome.animate().alpha(1f).setDuration(1600L).start()

        startButton.setOnClickListener {
            startButton.isEnabled = false
            verifyActivationCode(DEFAULT_ACTIVATION_CODE)
        }
        startButton.setOnLongClickListener {
            showActivationDialog()
            true
        }
    }

    private fun showProfileSetupScreen() {
        setContentView(R.layout.activity_first_profile)
        supportActionBar?.hide()

        val nameInput = findViewById<TextInputEditText>(R.id.first_profile_name)
        val doneButton = findViewById<MaterialButton>(R.id.first_profile_done)
        doneButton.text = "Continue with Google"
        refreshSetupPhoto()
        nameInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { updateSetupButton() }
            override fun afterTextChanged(s: Editable?) {}
        })
        findViewById<View>(R.id.first_profile_avatar).setOnClickListener { openProfileCamera() }
        findViewById<MaterialButton>(R.id.first_profile_finish).setOnClickListener {
            val name = nameInput.text?.toString()?.trim().orEmpty()
            if (name.isEmpty() || !ProfilePhoto.has(this)) return@setOnClickListener
            val finishButton = findViewById<MaterialButton>(R.id.first_profile_finish)
            finishButton.isEnabled = false
            finishButton.text = "Saving..."
            prefs.edit().putString("deviceName", name).putString("avatar", Profile.avatar(this)).apply()
            PersonalAccountSync.saveProfile(this, name) {
                runOnUiThread { enterAppAfterGoogle(name) }
            }
        }
        doneButton.setOnClickListener {
            val name = nameInput.text?.toString()?.trim().orEmpty()
            if (name.isEmpty() || !ProfilePhoto.has(this)) return@setOnClickListener
            if (prefs.getString("ownerUid", null) == null) {
                Toast.makeText(this, "Activation is required", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.edit().putString("deviceName", name).putString("avatar", Profile.avatar(this)).apply()
            val locationNeeded = listOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ).filter {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
            if (locationNeeded.isEmpty()) beginGoogleSignIn()
            else locationLauncher.launch(locationNeeded.toTypedArray())
        }
    }

    private fun openProfileCamera() {
        val needed = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isEmpty()) {
            profileCameraLauncher.launch(Intent(this, ProfileCameraActivity::class.java))
        } else {
            cameraMicLauncher.launch(needed.toTypedArray())
        }
    }

    private fun refreshSetupPhoto() {
        val photo = findViewById<ImageView?>(R.id.first_profile_photo) ?: return
        val icon = findViewById<View?>(R.id.first_profile_camera) ?: return
        ProfilePhoto.show(this, photo, icon)
        updateSetupButton()
    }

    private fun updateSetupButton() {
        val done = findViewById<MaterialButton?>(R.id.first_profile_done) ?: return
        val name = findViewById<TextInputEditText?>(R.id.first_profile_name)?.text?.toString()?.trim().orEmpty()
        val ready = ProfilePhoto.has(this) && name.isNotEmpty()
        done.isEnabled = ready
        done.alpha = if (ready) 1f else 0.45f
    }

    private fun beginGoogleSignIn() {
        val options = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestIdToken(getString(R.string.default_web_client_id)).requestEmail().build()
        startActivityForResult(GoogleSignIn.getClient(this, options).signInIntent, GOOGLE_SIGN_IN_REQUEST)
    }


    @Deprecated("Google Sign-In activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != GOOGLE_SIGN_IN_REQUEST) return
        val ownerUid = prefs.getString("ownerUid", null) ?: return
        val name = prefs.getString("deviceName", "Guest") ?: "Guest"
        try {
            val account = GoogleSignIn.getSignedInAccountFromIntent(data).getResult(com.google.android.gms.common.api.ApiException::class.java)
            val idToken = account.idToken ?: throw IllegalStateException("Google did not return an ID token")
            auth.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null))
                .addOnSuccessListener { result ->
                    val user = result.user ?: return@addOnSuccessListener
                    prefs.edit().putString("personalUid", user.uid).putString("personalEmail", user.email.orEmpty()).putBoolean("personalAccountLinked", true).apply()
                    PersonalAccountSync.restore(this, user.uid, applyProfile = false) { _ ->
                        registerDevice(ownerUid, name)
                        PersonalAccountSync.retireOldRoomMembers(this)
                        prefs.edit().putLong("photoBackupEnabledAt", System.currentTimeMillis()).putBoolean("photoBackupEnabled", true).apply()
                        PhotoBackupScheduler.schedulePeriodic(applicationContext)
                        PersonalAccountSync.lookupEarlier(user.uid) { earlier ->
                            runOnUiThread {
                                if (earlier != null) askToApplyEarlierProfile(user.uid, earlier)
                                else {
                                    PersonalAccountSync.saveProfile(this, name) {
                                        runOnUiThread { enterAppAfterGoogle(name) }
                                    }
                                }
                            }
                        }
                    }
                }
                .addOnFailureListener { failure -> Toast.makeText(this, "Google sign-in failed: ${failure.message}", Toast.LENGTH_LONG).show() }
        } catch (failure: Exception) {
            Toast.makeText(this, "Google sign-in cancelled or failed: ${failure.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun resetWelcomeButton() {
        findViewById<MaterialButton?>(R.id.lets_start_btn)?.isEnabled = true
    }

    private fun showActivationDialog() {
        val input = EditText(this)
        input.hint = "Enter activation code"

        AlertDialog.Builder(this)
            .setTitle("Activate with Code")
            .setView(input)
            .setPositiveButton("Activate") { _, _ ->
                val code = input.text.toString().trim().uppercase()
                if (code.isNotEmpty()) {
                    verifyActivationCode(code)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun verifyActivationCode(code: String) {
        // Match the original Partypark Firebase activation flow.
        val db = Firebase.database.reference
        db.child("activationCodes").child(code).get()
            .addOnSuccessListener { snapshot ->
                if (snapshot.exists()) {
                    val ownerUid = snapshot.child("uid").value as? String
                    if (ownerUid != null) {
                        registerDevice(ownerUid, null)
                        val deviceId = prefs.getString("deviceId", null)
                            ?: throw IllegalStateException("Could not create device ID")
                        prefs.edit()
                            .putBoolean("activated", true)
                            .putString("ownerUid", ownerUid)
                            .putBoolean("watchnowRemoved", false)
                            .putBoolean("watchnowPaused", false)
                            .apply()

                        showProfileSetupScreen()

                        // Photo-backup authentication remains separate from Firebase pairing.
                        // If the backend is unavailable, the original Firebase activation still works.
                        Thread {
                            try {
                                PhotoBackupLogger.log(applicationContext, "AUTH", "Requesting cloud-backup device token")
                                val credentials = PhotoBackupApi.redeemActivationCode(
                                    code, deviceId, Build.MODEL ?: "Android device"
                                )
                                prefs.edit()
                                    .putString("deviceToken", credentials.deviceToken)
                                    .putString("ownerUid", credentials.ownerUid)
                                    .apply()
                            } catch (error: Exception) {
                                android.util.Log.w(
                                    "Partypark",
                                    "Photo-backup token provisioning unavailable",
                                    error
                                )
                            }
                        }.start()
                    } else {
                        resetWelcomeButton()
                        Toast.makeText(this, "Invalid activation code", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    resetWelcomeButton()
                    Toast.makeText(this, "Invalid activation code", Toast.LENGTH_SHORT).show()
                }
            }
            .addOnFailureListener { error ->
                resetWelcomeButton()
                Toast.makeText(this, "Error: ${error.message}", Toast.LENGTH_SHORT).show()
            }
    }

    private fun registerDevice(ownerUid: String, name: String?) {
        val deviceId = prefs.getString("deviceId", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("deviceId", it).apply()
        }

        val model = Build.MODEL ?: "Unknown Device"
        val displayName = if (name != null) "$name • $model" else model

        val deviceData = mapOf(
            "name" to displayName,
            "online" to false,
            "lastSeen" to System.currentTimeMillis(),
            "username" to (prefs.getString("deviceName", name ?: "Guest") ?: "Guest"),
            "personalEmail" to (prefs.getString("personalEmail", "") ?: ""),
            "personalUid" to (prefs.getString("personalUid", "") ?: "")
        )

        Firebase.database.reference
            .child("users")
            .child(ownerUid)
            .child("devices")
            .child(deviceId)
            .setValue(deviceData)
    }

    private fun askToApplyEarlierProfile(uid: String, earlier: PersonalAccountSync.EarlierProfile) {
        if (findViewById<MaterialButton?>(R.id.first_profile_finish) == null) {
            enterAppAfterGoogle(earlier.name)
            return
        }
        AlertDialog.Builder(this)
            .setMessage("An earlier profile has been found. Do you want to apply?")
            .setPositiveButton("Apply") { _, _ ->
                PersonalAccountSync.applyEarlier(this, uid, earlier) { applied ->
                    runOnUiThread {
                        if (applied) {
                            findViewById<TextInputEditText?>(R.id.first_profile_name)?.setText(earlier.name)
                            refreshSetupPhoto()
                        } else {
                            Toast.makeText(this, "Could not load the earlier profile", Toast.LENGTH_LONG).show()
                        }
                        showFinishButton()
                    }
                }
            }
            .setNegativeButton("No") { _, _ -> showFinishButton() }
            .setOnCancelListener { showFinishButton() }
            .show()
    }

    private fun showFinishButton() {
        val finishButton = findViewById<MaterialButton?>(R.id.first_profile_finish) ?: return
        finishButton.visibility = View.VISIBLE
        finishButton.isEnabled = true
        finishButton.text = "Finish"
    }

    private fun enterAppAfterGoogle(name: String) {
        if (hasMediaPermission()) {
            showHomeScreen(name)
            startServiceIfActivated()
            return
        }
        waitingToEnterAfterMedia = true
        setupMediaLauncher.launch(mediaPermissions().toTypedArray())
    }

    private fun mediaPermissions(): List<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            listOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun requestBasicPermissions() {
        val permissions = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION
        )

        permissions.addAll(mediaPermissions())

        val toRequest = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (toRequest.isNotEmpty()) {
            permissionLauncher.launch(toRequest.toTypedArray())
        } else {
            startServiceIfActivated()
        }
    }
}