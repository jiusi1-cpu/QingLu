package com.literec

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentCallbacks2
import android.content.Intent
import android.graphics.Paint
import android.provider.OpenableColumns
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.Future

class LibraryActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var list: ListView
    private lateinit var empty: TextView
    private lateinit var normalBar: LinearLayout
    private lateinit var selBar: LinearLayout
    private lateinit var selCount: TextView
    private lateinit var sortBtn: Button
    private lateinit var trimBtn: Button

    private var items: List<Rec> = emptyList()
    private val selected = LinkedHashSet<String>()
    private val adapter = Adapter()
    private val bg = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val durations = DurationJobs { main.post(it) }
    private val thumbs = Thumbs()
    private var visible = false
    private var loadGeneration = 0
    private var pendingLoad: Future<*>? = null
    private var recording = false
    private val recordingChanged = Runnable {
        val next = RecState.s != RecState.S.IDLE
        if (next && !recording) trimPreviews()
        recording = next
    }
    private val sortNames = intArrayOf(R.string.library_sort_date, R.string.library_sort_size, R.string.library_sort_length)
    private val RC_BROWSE = 61

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.init(this)
        prefs = Prefs(this)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        Ui.applyInsets(root, Ui.dp(this, 8))

        fun flat(t: String) = Ui.flat(this, t)

        // Normal bar
        normalBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val back = flat(getString(R.string.action_back))
        val title = Ui.text(this, getString(R.string.monitor_library), 22f, bold = true)
        sortBtn = flat("")
        normalBar.addView(back)
        normalBar.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        normalBar.addView(sortBtn)

        // Selection bar
        selBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE }
        val close = flat(getString(R.string.monitor_cancel))
        selCount = Ui.text(this, "", 17f, bold = true)
        val all = flat(getString(R.string.action_all))
        trimBtn = flat(getString(R.string.action_trim))
        val share = flat(getString(R.string.action_share))
        val del = flat(getString(R.string.action_delete)).apply { setTextColor(Ui.ACCENT) }
        selBar.addView(close)
        selBar.addView(selCount, LinearLayout.LayoutParams(0, -2, 1f))
        selBar.addView(all); selBar.addView(trimBtn); selBar.addView(share); selBar.addView(del)

        val bars = FrameLayout(this)
        bars.addView(normalBar); bars.addView(selBar)
        root.addView(bars, LinearLayout.LayoutParams(-1, -2))

        list = ListView(this).apply {
            divider = null
            adapter = this@LibraryActivity.adapter
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            setRecyclerListener(::clearThumbnail)
        }
        empty = Ui.text(this, getString(R.string.library_empty), 18f, secondary = true).apply { gravity = Gravity.CENTER; visibility = View.GONE }
        val frame = FrameLayout(this)
        frame.addView(list, FrameLayout.LayoutParams(-1, -1))
        frame.addView(empty, FrameLayout.LayoutParams(-1, -1))
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        Ui.handleBack(this, ::requestBack)

        back.setOnClickListener { finish() }
        sortBtn.setOnClickListener {
            prefs.sortKey = (prefs.sortKey + 1) % sortNames.size
            items = sorted(items)
            adapter.notifyDataSetChanged()
            updateBars()
        }
        close.setOnClickListener { selected.clear(); updateBars(); adapter.notifyDataSetChanged() }
        all.setOnClickListener { items.forEach { selected.add(it.uri.toString()) }; updateBars(); adapter.notifyDataSetChanged() }
        trimBtn.setOnClickListener {
            val r = picked().firstOrNull() ?: return@setOnClickListener
            selected.clear(); updateBars(); adapter.notifyDataSetChanged()
            startActivity(EditorActivity.intent(this, r.uri, r.video, r.name))
        }
        share.setOnClickListener { Library.share(this, picked().map { it.uri to it.video }) }
        del.setOnClickListener { confirmDelete() }

        list.setOnItemClickListener { _, _, pos, _ ->
            val r = items[pos]
            if (selected.isNotEmpty()) toggle(r)
            else startActivity(PlayerActivity.intent(this, r.uri, r.video, r.name))
        }
        list.setOnItemLongClickListener { _, _, pos, _ -> toggle(items[pos]); true }
        updateBars()
    }

    override fun onStart() {
        super.onStart()
        visible = true
        recording = RecState.s != RecState.S.IDLE
        RecState.listeners.add(recordingChanged)
        thumbs.resume()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != RC_BROWSE || resultCode != RESULT_OK) return
        val u = data?.data ?: return
        val mime = contentResolver.getType(u) ?: ""
        if (!mime.startsWith("video/") && !mime.startsWith("audio/")) { Ui.toast(this, getString(R.string.library_invalid_recording)); return }
        var name = u.lastPathSegment ?: getString(R.string.library_untitled)
        try {
            contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0) ?: name
            }
        } catch (_: Exception) { }
        startActivity(PlayerActivity.intent(this, u, mime.startsWith("video/"), name))
    }

    // Ui.handleBack registers the platform gesture callback on API 33 and higher.
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = requestBack()

    private fun requestBack() {
        if (selected.isEmpty()) finish()
        else {
            selected.clear()
            updateBars()
            adapter.notifyDataSetChanged()
        }
    }

    private fun sorted(l: List<Rec>): List<Rec> = when (prefs.sortKey) {
        1 -> l.sortedByDescending { it.size }
        2 -> l.sortedByDescending { it.dur }
        else -> l.sortedByDescending { it.date }
    }

    private fun reload() {
        if (!visible) return
        durations.cancelPending()
        pendingLoad?.cancel(true)
        val request = ++loadGeneration
        pendingLoad = bg.submit {
            val l = sorted(Library.load(applicationContext, prefs))
            runOnUiThread {
                if (!visible || request != loadGeneration || isDestroyed) return@runOnUiThread
                pendingLoad = null
                items = l
                val keys = l.map { it.uri.toString() }.toSet()
                selected.retainAll(keys)
                empty.visibility = if (l.isEmpty()) View.VISIBLE else View.GONE
                adapter.notifyDataSetChanged()
                updateBars()
            }
        }
    }

    override fun onStop() {
        visible = false
        loadGeneration++
        pendingLoad?.cancel(true)
        pendingLoad = null
        durations.cancelPending()
        RecState.listeners.remove(recordingChanged)
        thumbs.pause()
        for (i in 0 until list.childCount) {
            clearThumbnail(list.getChildAt(i))
        }
        super.onStop()
    }

    override fun onDestroy() {
        durations.close()
        thumbs.close()
        bg.shutdownNow()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) trimPreviews()
    }

    private fun trimPreviews() {
        thumbs.trim()
        durations.cancelPending()
    }

    private fun clearThumbnail(view: View) {
        val image = (view.tag as? Holder)?.thumb ?: return
        image.tag = null
        image.setImageDrawable(null)
    }

    private fun picked(): List<Rec> = items.filter { selected.contains(it.uri.toString()) }

    private fun toggle(r: Rec) {
        val k = r.uri.toString()
        if (!selected.remove(k)) selected.add(k)
        updateBars()
        adapter.notifyDataSetChanged()
    }

    private fun updateBars() {
        val sel = selected.isNotEmpty()
        normalBar.visibility = if (sel) View.GONE else View.VISIBLE
        selBar.visibility = if (sel) View.VISIBLE else View.GONE
        selCount.text = getString(R.string.library_selected, selected.size)
        trimBtn.visibility = if (selected.size == 1) View.VISIBLE else View.GONE
        sortBtn.setText(sortNames[prefs.sortKey])
    }

    private fun confirmDelete() {
        val n = selected.size
        val question = if (n == 1) getString(R.string.library_delete_one)
            else getString(R.string.library_delete_selected, n)
        AlertDialog.Builder(this).setTitle(question)
            .setMessage(getString(R.string.library_delete_confirm))
            .setPositiveButton(getString(R.string.action_delete)) { _, _ ->
                val targets = picked()
                bg.execute {
                    val failed = targets.count { !Library.delete(this, it.uri) }
                    runOnUiThread {
                        selected.clear()
                        if (failed > 0) Ui.toast(this, getString(R.string.library_delete_partial, failed))
                        reload()
                    }
                }
            }
            .setNegativeButton(getString(R.string.monitor_cancel), null).show()
    }

    // ------------------------------------------------------------------ rows

    private inner class Holder {
        val ctx = this@LibraryActivity
        var rec: Rec? = null
        val thumb = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = Ui.round(ctx, 0x33888888, 10f)
            clipToOutline = true
        }
        val title = Ui.text(ctx, "", 17f, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
        val info = Ui.text(ctx, "", 14f, secondary = true)
        val path = Ui.text(ctx, "", 14f).apply {
            setTextColor(Ui.ACCENT)
            paintFlags = paintFlags or Paint.UNDERLINE_TEXT_FLAG
            maxLines = 1
            isFocusable = false
            setOnClickListener { rec?.let { r -> Folders.open(ctx, r.folder, r.path, r.abs, RC_BROWSE) } }
            setPadding(0, Ui.dp(ctx, 4), 0, Ui.dp(ctx, 4))
        }
        val check = CheckBox(ctx).apply { isClickable = false; isFocusable = false; visibility = View.GONE }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ui.dp(ctx, 8), Ui.dp(ctx, 8), Ui.dp(ctx, 8), Ui.dp(ctx, 8))
            addView(thumb, LinearLayout.LayoutParams(Ui.sz(ctx, 84), Ui.sz(ctx, 60)))
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(Ui.dp(ctx, 12), 0, Ui.dp(ctx, 8), 0)
                addView(title); addView(info); addView(path)
            }
            addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            addView(check)
        }

        fun bind(r: Rec, sel: Boolean, anySelected: Boolean) {
            rec = r
            title.text = r.name
            val d = if (r.dur > 0) Ui.fmtTime(r.dur) else "--:--"
            val date = DateFormat.getDateTimeInstance(
                DateFormat.MEDIUM, DateFormat.SHORT, resources.configuration.locales[0]
            ).format(Date(r.date))
            info.text = getString(R.string.library_file_details, d, Ui.fmtSize(ctx, r.size), date)
            path.text = r.path
            check.visibility = if (anySelected) View.VISIBLE else View.GONE
            check.isChecked = sel
            if (r.video) {
                thumb.setPadding(0, 0, 0, 0)
                thumbs.load(ctx, r.uri, thumb)
            } else {
                thumb.tag = null
                thumb.setPadding(Ui.dp(ctx, 16), Ui.dp(ctx, 12), Ui.dp(ctx, 16), Ui.dp(ctx, 12))
                thumb.setImageResource(R.drawable.ic_audio)
            }
            if (r.dur < 0 && visible) {
                val app = ctx.applicationContext
                durations.submit(r.uri.toString(), { Library.readDuration(app, r.uri) }) { duration ->
                    r.dur = duration
                    adapter.notifyDataSetChanged()
                }
            }
        }
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val holder: Holder
            val view: View
            if (convertView == null) {
                holder = Holder(); view = holder.root; view.tag = holder
            } else {
                view = convertView; holder = convertView.tag as Holder
            }
            val r = items[position]
            holder.bind(r, selected.contains(r.uri.toString()), selected.isNotEmpty())
            return view
        }
    }
}
