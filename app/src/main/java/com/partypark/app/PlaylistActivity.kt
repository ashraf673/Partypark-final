package com.partypark.app

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView

class PlaylistActivity : AppCompatActivity() {

    private val items = mutableListOf<UserPlaylist>()
    private lateinit var adapter: RowAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_playlists)
        findViewById<TextView>(R.id.playlist_back).setOnClickListener { finish() }
        findViewById<ImageView>(R.id.playlist_add).setOnClickListener { askName() }
        val list = findViewById<RecyclerView>(R.id.playlist_list)
        adapter = RowAdapter(items) { open(it) }
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
    }

    override fun onResume() {
        super.onResume()
        items.clear()
        items.addAll(PlaylistStore.load(this))
        adapter.notifyDataSetChanged()
        findViewById<TextView>(R.id.playlist_empty).visibility =
            if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun askName() {
        val input = EditText(this)
        input.hint = "Playlist name"
        AlertDialog.Builder(this)
            .setTitle("New playlist")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    val created = PlaylistStore.create(this, name)
                    open(created)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun open(playlist: UserPlaylist) {
        startActivity(Intent(this, PlaylistDetailActivity::class.java).putExtra("playlist_id", playlist.id))
    }
}

class PlaylistDetailActivity : AppCompatActivity() {

    private var playlistId: String = ""
    private val videos = mutableListOf<PlaylistVideo>()
    private lateinit var adapter: VideoAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        playlistId = intent.getStringExtra("playlist_id") ?: ""
        setContentView(R.layout.activity_playlists)
        findViewById<TextView>(R.id.playlist_back).setOnClickListener { finish() }
        findViewById<ImageView>(R.id.playlist_add).setOnClickListener { showAdd() }
        val list = findViewById<RecyclerView>(R.id.playlist_list)
        var touchHelper: ItemTouchHelper? = null
        adapter = VideoAdapter(videos) { holder -> touchHelper?.startDrag(holder) }
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        val callback = object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
            override fun onMove(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                adapter.move(viewHolder.bindingAdapterPosition, target.bindingAdapterPosition)
                return true
            }
            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
            override fun isLongPressDragEnabled(): Boolean = false
            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                saveOrder()
            }
        }
        touchHelper = ItemTouchHelper(callback)
        touchHelper.attachToRecyclerView(list)
        val search = findViewById<EditText>(R.id.playlist_search)
        search.visibility = View.VISIBLE
        search.addTextChangedListener(simpleWatcher { reload(it) })
    }

    override fun onResume() {
        super.onResume()
        reload(findViewById<EditText>(R.id.playlist_search).text.toString())
        refreshTitles()
    }

    private fun refreshTitles() {
        val pending = PlaylistStore.load(this).find { it.id == playlistId }?.videos
            ?.filter { VideoTitles.needsLookup(it.title, it.url) }
            ?: return
        pending.forEach { resolveTitle(it.url) }
    }

    private fun resolveTitle(url: String) {
        Thread {
            val title = VideoTitles.lookup(url) ?: return@Thread
            if (isDestroyed) return@Thread
            PlaylistStore.updateTitle(this, playlistId, url, title)
            runOnUiThread {
                if (!isDestroyed) reload(findViewById<EditText>(R.id.playlist_search).text.toString())
            }
        }.start()
    }

    
    private fun saveOrder() {
        val lists = PlaylistStore.load(this)
        val idx = lists.indexOfFirst { it.id == playlistId }
        if (idx < 0) return
        lists[idx] = lists[idx].copy(videos = videos.toMutableList())
        PlaylistStore.save(this, lists)
    }

    private fun reload(query: String) {
        val playlist = PlaylistStore.load(this).find { it.id == playlistId }
        findViewById<TextView>(R.id.playlist_title).text = playlist?.name ?: "Playlist"
        videos.clear()
        val all = playlist?.videos ?: emptyList()
        val q = query.trim().lowercase()
        videos.addAll(if (q.isEmpty()) all else all.filter {
            it.title.lowercase().contains(q) || it.url.lowercase().contains(q)
        })
        adapter.notifyDataSetChanged()
        findViewById<TextView>(R.id.playlist_empty).text =
            if (all.isEmpty()) "No videos yet. Tap + to add." else "No matches"
        findViewById<TextView>(R.id.playlist_empty).visibility =
            if (videos.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showAdd() {
        val wrap = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }
        val input = EditText(this)
        input.hint = "Paste a video link"
        val search = EditText(this)
        search.hint = "Search videos in this playlist"
        wrap.addView(search)
        wrap.addView(input)
        val dialog = AlertDialog.Builder(this)
            .setTitle("Add video")
            .setView(wrap)
            .setPositiveButton("Add link", null)
            .setNegativeButton("YouTube") { _, _ -> openYoutube() }
            .setNeutralButton("Close", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val url = input.text.toString().trim()
                if (url.isNotEmpty()) {
                    PlaylistStore.addVideo(this, playlistId, url, "Loading title…")
                    reload(search.text.toString())
                    input.setText("")
                    resolveTitle(url)
                }
                val q = search.text.toString()
                if (q.isNotEmpty()) reload(q)
            }
        }
        search.addTextChangedListener(simpleWatcher { reload(it) })
        dialog.show()
    }

    private fun openYoutube() {
        startActivity(
            Intent(this, YoutubePickActivity::class.java)
                .putExtra(YoutubePickActivity.EXTRA_MODE, YoutubePickActivity.MODE_PLAYLIST)
                .putExtra(YoutubePickActivity.EXTRA_PLAYLIST_ID, playlistId)
        )
    }
}

private class RowAdapter(
    private val items: List<UserPlaylist>,
    private val onClick: (UserPlaylist) -> Unit
) : RecyclerView.Adapter<RowAdapter.Holder>() {
    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.playlist_name)
        val count: TextView = view.findViewById(R.id.playlist_count)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_playlist, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.name.text = item.name
        holder.count.text = "${item.videos.size} videos"
        holder.itemView.setOnClickListener { onClick(item) }
    }

    override fun getItemCount(): Int = items.size
}

private class VideoAdapter(
    private val items: MutableList<PlaylistVideo>,
    private val onStartDrag: (RecyclerView.ViewHolder) -> Unit
) : RecyclerView.Adapter<VideoAdapter.Holder>() {
    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.video_title)
        val url: TextView = view.findViewById(R.id.video_url)
        val handle: TextView = view.findViewById(R.id.drag_handle)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_playlist_video, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.name.text = item.title
        holder.url.text = item.url
        holder.handle.setOnTouchListener { _, event ->
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                onStartDrag(holder)
            }
            false
        }
    }

    fun move(from: Int, to: Int) {
        if (from == to || from !in items.indices || to !in items.indices) return
        val item = items.removeAt(from)
        items.add(to, item)
        notifyItemMoved(from, to)
    }

    override fun getItemCount(): Int = items.size
}

private fun simpleWatcher(onText: (String) -> Unit) = object : android.text.TextWatcher {
    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
        onText(s?.toString().orEmpty())
    }
    override fun afterTextChanged(s: android.text.Editable?) {}
}
