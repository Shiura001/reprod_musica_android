package com.dylan.mimusica

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private var future: ListenableFuture<MediaController>? = null
    private var player: MediaController? = null
    private var pending: Uri? = null
    private val titles = mutableListOf<String>()
    private lateinit var adapter: ArrayAdapter<String>
    private lateinit var now: TextView
    private lateinit var playButton: Button
    private lateinit var shuffleButton: Button
    private lateinit var seek: SeekBar
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("musica", MODE_PRIVATE) }

    private val ticker = object : Runnable {
        override fun run() {
            player?.let {
                seek.max = it.duration.coerceAtLeast(0).toInt()
                seek.progress = it.currentPosition.toInt()
            }
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
    }

    private fun button(text: String, parent: LinearLayout, action: () -> Unit) =
        Button(this).also {
            it.text = text
            it.setTextColor(Color.WHITE)
            it.isAllCaps = false
            it.setOnClickListener { action() }
            parent.addView(it, LinearLayout.LayoutParams(0, -2, 1f))
        }

    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(24, 24, 24, 24)
        }
        val top = row()
        button("Añadir carpeta", top) {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 1)
        }
        button("Vaciar lista", top) {
            prefs.edit().remove("carpetas").apply()
            player?.clearMediaItems()
            titles.clear()
            adapter.notifyDataSetChanged()
        }
        root.addView(top)

        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, titles)
        val list = ListView(this)
        list.adapter = adapter
        list.setOnItemClickListener { _, _: View, i, _ ->
            player?.run { seekTo(i, 0); prepare(); play() }
        }
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))

        now = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxLines = 2
        }
        root.addView(now)

        seek = SeekBar(this)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) player?.seekTo(p.toLong())
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        root.addView(seek)

        val controls = row()
        shuffleButton = button("Aleatorio: no", controls) {
            player?.let { it.shuffleModeEnabled = !it.shuffleModeEnabled }
        }
        button("⏮", controls) { player?.seekToPrevious() }
        playButton = button("▶", controls) {
            player?.let { if (it.isPlaying) it.pause() else { it.prepare(); it.play() } }
        }
        button("⏭", controls) { player?.seekToNext() }
        root.addView(controls)
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlayerService::class.java))
        val f = MediaController.Builder(this, token).buildAsync()
        future = f
        f.addListener({
            if (f.isCancelled) return@addListener
            val p = f.get()
            player = p
            p.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) = refresh()
            })
            if (p.mediaItemCount == 0) {
                folders().forEach { load(Uri.parse(it)) }
            } else {
                titles.clear()
                for (i in 0 until p.mediaItemCount) {
                    titles.add(p.getMediaItemAt(i).mediaMetadata.title.toString())
                }
                adapter.notifyDataSetChanged()
                pending?.let { load(it) }
            }
            pending = null
            refresh()
            handler.post(ticker)
        }, mainExecutor)
    }

    override fun onStop() {
        handler.removeCallbacks(ticker)
        future?.let { MediaController.releaseFuture(it) }
        player = null
        super.onStop()
    }

    private fun refresh() {
        val p = player ?: return
        now.text = p.currentMediaItem?.mediaMetadata?.title ?: "Sin canciones"
        playButton.text = if (p.isPlaying) "⏸" else "▶"
        shuffleButton.text = if (p.shuffleModeEnabled) "Aleatorio: sí" else "Aleatorio: no"
    }

    private fun folders(): Set<String> = prefs.getStringSet("carpetas", emptySet())!!

    @Deprecated("Suficiente para una app simple")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (requestCode != 1 || resultCode != RESULT_OK) return
        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (uri.toString() in folders()) return
        prefs.edit().putStringSet("carpetas", folders() + uri.toString()).apply()
        // Normalmente llega antes de reconectar: se carga al conectar
        if (player != null) load(uri) else pending = uri
    }

    private fun load(tree: Uri) {
        thread {
            val songs = mutableListOf<Pair<String, Uri>>()
            try {
                scan(tree, DocumentsContract.getTreeDocumentId(tree), songs)
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "No se pudo leer una carpeta", Toast.LENGTH_LONG).show()
                }
            }
            songs.sortBy { it.first.lowercase() }
            val items = songs.map { (name, uri) ->
                MediaItem.Builder()
                    .setMediaId(uri.toString())
                    .setUri(uri)
                    .setMediaMetadata(MediaMetadata.Builder().setTitle(name).build())
                    .build()
            }
            runOnUiThread {
                val p = player ?: return@runOnUiThread
                p.addMediaItems(items)
                p.prepare()
                titles.addAll(songs.map { it.first })
                adapter.notifyDataSetChanged()
            }
        }
    }

    /** Recorre la carpeta y sus subcarpetas buscando audio. */
    private fun scan(tree: Uri, folderId: String, out: MutableList<Pair<String, Uri>>) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folderId)
        val columns = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE
        )
        contentResolver.query(children, columns, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val name = c.getString(1)
                val mime = c.getString(2)
                if (mime == Document.MIME_TYPE_DIR) scan(tree, id, out)
                else if (mime.startsWith("audio/")) {
                    out.add(name.substringBeforeLast('.') to
                        DocumentsContract.buildDocumentUriUsingTree(tree, id))
                }
            }
        }
    }
}
