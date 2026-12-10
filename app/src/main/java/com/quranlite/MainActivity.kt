package com.quranlite

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity(), PlayerService.Listener {

    private var svc: PlayerService? = null
    private val handler = Handler(Looper.getMainLooper())
    private var userSeeking = false

    private lateinit var tvName: TextView
    private lateinit var tvPos: TextView
    private lateinit var tvRemain: TextView
    private lateinit var tvRepeat: TextView
    private lateinit var seek: SeekBar
    private lateinit var btnPlay: ImageButton
    private lateinit var list: ListView
    private lateinit var chips: LinearLayout
    private lateinit var adapter: FileAdapter

    private val repeatValues = intArrayOf(1, 2, 3, 5, 10, 0, -1)   // 0 = مستمر، -1 = يدوي

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName, b: IBinder) {
            svc = (b as PlayerService.LocalBinder).service.also { it.listener = this@MainActivity }
            onStateChanged()
        }
        override fun onServiceDisconnected(n: ComponentName) { svc = null }
    }

    private val ticker = object : Runnable {
        override fun run() { updateProgress(); handler.postDelayed(this, 500) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        volumeControlStream = AudioManager.STREAM_MUSIC

        tvName = findViewById(R.id.tvName)
        tvPos = findViewById(R.id.tvPos)
        tvRemain = findViewById(R.id.tvRemain)
        tvRepeat = findViewById(R.id.tvRepeat)
        seek = findViewById(R.id.seek)
        btnPlay = findViewById(R.id.btnPlay)
        list = findViewById(R.id.list)
        chips = findViewById(R.id.chips)

        adapter = FileAdapter()
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ -> svc?.playAt(pos) }

        btnPlay.setOnClickListener { svc?.let { if (it.isPlaying) it.pause() else it.play() } }
        findViewById<View>(R.id.btnNext).setOnClickListener { svc?.next() }
        findViewById<View>(R.id.btnPrev).setOnClickListener { svc?.previous() }
        findViewById<View>(R.id.btnPick).setOnClickListener { choosePickMode() }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) showTimes(p, s.max)
            }
            override fun onStartTrackingTouch(s: SeekBar) { userSeeking = true }
            override fun onStopTrackingTouch(s: SeekBar) { userSeeking = false; svc?.seekTo(s.progress) }
        })

        for (i in 0 until chips.childCount) {
            chips.getChildAt(i).setOnClickListener {
                val v = repeatValues[i]
                if (v == -1) askCustomRepeat() else svc?.setRepeat(v)
            }
        }

        bindService(Intent(this, PlayerService::class.java), conn, BIND_AUTO_CREATE)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    override fun onStart() { super.onStart(); handler.post(ticker) }
    override fun onStop() { handler.removeCallbacks(ticker); svc?.savePosition(); super.onStop() }
    override fun onDestroy() { svc?.listener = null; unbindService(conn); super.onDestroy() }

    // ---------------- اختيار الملفات (SAF) ----------------
    private fun choosePickMode() {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(R.string.pick_files)
            .setItems(arrayOf(getString(R.string.pick_folder), getString(R.string.pick_some))) { _, w ->
                if (w == 0) startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_TREE)
                else startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("audio/*")
                    .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), REQ_FILES)
            }.show()
    }

    @Deprecated("framework Activity API")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (res != RESULT_OK || data == null) return
        val flag = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val items = ArrayList<Pair<Uri, String>>()
        if (req == REQ_TREE) {
            val tree = data.data ?: return
            runCatching { contentResolver.takePersistableUriPermission(tree, flag) }
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree,
                DocumentsContract.getTreeDocumentId(tree))
            contentResolver.query(children, arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    if (mime.startsWith("audio/") || name.substringAfterLast('.', "").lowercase() in AUDIO_EXT)
                        items += DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)) to name
                }
            }
        } else {
            val picked = ArrayList<Uri>()
            data.clipData?.let { cd -> for (i in 0 until cd.itemCount) picked += cd.getItemAt(i).uri }
                ?: data.data?.let { picked += it }
            for (u in picked) {
                runCatching { contentResolver.takePersistableUriPermission(u, flag) }
                items += u to displayName(u)
            }
        }
        if (items.isEmpty()) { Toast.makeText(this, R.string.no_audio, Toast.LENGTH_SHORT).show(); return }
        items.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.second })
        svc?.setPlaylist(items.map { it.first }, items.map { it.second })
    }

    private fun displayName(u: Uri): String =
        contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: (u.lastPathSegment ?: "?")

    // ---------------- التكرار اليدوي ----------------
    private fun askCustomRepeat() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = getString(R.string.repeat_hint)
        }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(R.string.repeat_custom_title)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val n = input.text.toString().toIntOrNull()
                if (n != null && n in 1..9999) svc?.setRepeat(n)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---------------- تحديث الواجهة ----------------
    override fun onStateChanged() {
        val s = svc ?: return
        tvName.text = s.currentName.ifEmpty { getString(R.string.no_file) }
        btnPlay.setImageResource(if (s.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        btnPlay.contentDescription = getString(if (s.isPlaying) R.string.pause else R.string.play)
        tvRepeat.text = s.repeatText()

        val sel = repeatValues.indexOf(s.repeatTotal).let { if (it < 0) repeatValues.size - 1 else it }
        for (i in 0 until chips.childCount) {
            val chip = chips.getChildAt(i) as TextView
            chip.isSelected = i == sel
            if (i == repeatValues.size - 1)
                chip.text = if (i == sel) "${getString(R.string.custom)} (${s.repeatTotal})" else getString(R.string.custom)
        }
        adapter.refresh(s.names, s.index)
        updateProgress()
    }

    private fun updateProgress() {
        val s = svc ?: return
        if (userSeeking) return
        val d = s.duration
        seek.max = if (d > 0) d else 1
        seek.progress = s.position
        showTimes(s.position, d)
    }

    private fun showTimes(pos: Int, dur: Int) {
        tvPos.text = "${fmt(pos)} / ${fmt(dur)}"
        tvRemain.text = "-${fmt((dur - pos).coerceAtLeast(0))}"
    }

    private fun fmt(ms: Int): String {
        val t = ms / 1000; val h = t / 3600; val m = t % 3600 / 60; val sec = t % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%02d:%02d".format(m, sec)
    }

    private inner class FileAdapter : ArrayAdapter<String>(this, R.layout.item_file) {
        private var current = -1
        fun refresh(names: List<String>, cur: Int) {
            current = cur
            if (count != names.size || (0 until count).any { getItem(it) != names[it] }) {
                clear(); addAll(names)
            } else notifyDataSetChanged()
        }
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = super.getView(position, convertView, parent) as TextView
            v.setTextColor(if (position == current) getColor(R.color.green) else Color.WHITE)
            return v
        }
    }

    companion object {
        private const val REQ_TREE = 10
        private const val REQ_FILES = 11
        private val AUDIO_EXT = setOf("mp3", "m4a", "aac", "ogg", "oga", "opus", "wav", "flac", "amr", "3gp", "mid", "midi", "mka")
    }
}
