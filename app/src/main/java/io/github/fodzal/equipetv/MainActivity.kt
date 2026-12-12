package io.github.fodzal.equipetv

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

private const val COLUMNS = 4

sealed class Row {
    data class Header(val text: String) : Row()
    data class Item(val video: Video) : Row()
    data class Message(val text: String) : Row()
}

class MainActivity : Activity() {

    private val io = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private val adapter = RowAdapter(::open, ::loadMoreIfNeeded)
    private lateinit var status: TextView
    private lateinit var grid: RecyclerView

    private var lives: List<Video> = emptyList()
    private val replays = ArrayList<Video>()
    private var replayPage = 1
    private var hasMore = true
    private var loading = false
    private var loadedOnce = false
    private var refreshingLives = false

    /** Les directs démarrent et s'arrêtent dans la journée : rechargés tant que l'accueil est affiché. */
    private val livesTick = object : Runnable {
        override fun run() {
            refreshLives()
            main.postDelayed(this, Lives.REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)

        grid = findViewById(R.id.grid)
        val lm = GridLayoutManager(this, COLUMNS)
        lm.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) =
                if (adapter.rows[position] is Row.Item) 1 else COLUMNS
        }
        grid.layoutManager = lm
        grid.adapter = adapter
        grid.itemAnimator = null

        refresh()
    }

    override fun onResume() {
        super.onResume()
        // Au retour sur l'accueil (le premier chargement est fait par refresh()), puis
        // toutes les 2 minutes tant qu'il reste affiché.
        if (loadedOnce) refreshLives()
        main.postDelayed(livesTick, Lives.REFRESH_MS)
    }

    override fun onPause() {
        main.removeCallbacks(livesTick)
        super.onPause()
    }

    private fun refresh() {
        status.text = getString(R.string.loading)
        status.visibility = View.VISIBLE
        loading = true
        val extra = Lives.extraIds(this)
        io.execute {
            // Feed injoignable : on propose au moins la chaîne principale.
            val l = Lives.fetch(extra) ?: listOf(Dailymotion.mainLive)
            val r = try {
                Dailymotion.replays(1)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                loading = false
                loadedOnce = true
                lives = l
                replays.clear()
                if (r != null) {
                    replays += r.first
                    hasMore = r.second
                    replayPage = 1
                    status.visibility = View.GONE
                } else {
                    hasMore = false
                    status.text = getString(R.string.network_error)
                }
                render()
                grid.post { grid.findViewHolderForAdapterPosition(1)?.itemView?.requestFocus() }
            }
        }
    }

    private fun refreshLives() {
        if (refreshingLives) return
        refreshingLives = true
        val extra = Lives.extraIds(this)
        io.execute {
            val l = Lives.fetch(extra)
            runOnUiThread {
                refreshingLives = false
                // Feed injoignable : on garde la liste affichée plutôt que de vider les directs.
                if (l != null && l != lives) {
                    lives = l
                    render()
                }
            }
        }
    }

    private fun loadMoreIfNeeded(position: Int) {
        if (loading || !hasMore || position < adapter.rows.size - COLUMNS * 2) return
        loading = true
        val next = replayPage + 1
        io.execute {
            val r = try {
                Dailymotion.replays(next)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                loading = false
                if (r != null) {
                    replayPage = next
                    replays += r.first
                    hasMore = r.second
                    render()
                }
            }
        }
    }

    private fun render() {
        val focused = grid.focusedChild?.let { grid.getChildAdapterPosition(it) } ?: RecyclerView.NO_POSITION
        val rows = ArrayList<Row>()
        rows += Row.Header(getString(R.string.section_live))
        lives.forEach { rows += Row.Item(it) }
        rows += Row.Header(getString(R.string.section_replays))
        if (replays.isEmpty()) rows += Row.Message(getString(R.string.no_replays))
        replays.forEach { rows += Row.Item(it) }
        adapter.submit(rows)
        // La vignette sélectionnée a pu disparaître (direct terminé) : on sélectionne sa voisine.
        if (focused != RecyclerView.NO_POSITION) grid.post { if (!grid.hasFocus()) focusNear(focused) }
    }

    /** Sélectionne la vignette à cette position, ou la plus proche avant elle. */
    private fun focusNear(position: Int) {
        val rows = adapter.rows
        var p = position.coerceAtMost(rows.size - 1)
        while (p >= 0 && rows[p] !is Row.Item) p--
        if (p < 0) p = rows.indexOfFirst { it is Row.Item }
        if (p < 0) return
        val holder = grid.findViewHolderForAdapterPosition(p)
        if (holder != null) {
            holder.itemView.requestFocus()
        } else {
            grid.scrollToPosition(p)
            grid.post { grid.findViewHolderForAdapterPosition(p)?.itemView?.requestFocus() }
        }
    }

    private fun open(video: Video) {
        val i = Intent(this, PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_ID, video.id)
            .putExtra(PlayerActivity.EXTRA_TITLE, video.title)
            .putExtra(PlayerActivity.EXTRA_LIVE, video.live)
        if (video.live) {
            i.putExtra(PlayerActivity.EXTRA_LIVE_IDS, lives.map { it.id }.toTypedArray())
            i.putExtra(PlayerActivity.EXTRA_LIVE_TITLES, lives.map { it.title }.toTypedArray())
        }
        startActivity(i)
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        io.shutdownNow()
        super.onDestroy()
    }
}

class RowAdapter(
    private val onClick: (Video) -> Unit,
    private val onBind: (Int) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    var rows: List<Row> = emptyList()
        private set

    /**
     * Remplace les lignes en ne mettant à jour que ce qui a changé : les vignettes
     * restantes gardent leur vue, donc la sélection à la télécommande ne saute pas.
     */
    fun submit(newRows: List<Row>) {
        val old = rows
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = old.size
            override fun getNewListSize() = newRows.size
            override fun areItemsTheSame(o: Int, n: Int) = key(old[o]) == key(newRows[n])
            override fun areContentsTheSame(o: Int, n: Int) = old[o] == newRows[n]
        })
        rows = newRows
        diff.dispatchUpdatesTo(this)
    }

    private fun key(row: Row): String = when (row) {
        is Row.Header -> "header:${row.text}"
        is Row.Message -> "message:${row.text}"
        is Row.Item -> (if (row.video.live) "live:" else "replay:") + row.video.id
    }

    override fun getItemCount() = rows.size

    override fun getItemViewType(position: Int) = when (rows[position]) {
        is Row.Header -> 0
        is Row.Item -> 1
        is Row.Message -> 2
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inf = LayoutInflater.from(parent.context)
        return when (viewType) {
            1 -> CardHolder(inf.inflate(R.layout.item_card, parent, false))
            else -> object : RecyclerView.ViewHolder(inf.inflate(R.layout.item_header, parent, false)) {}
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        onBind(position)
        when (val row = rows[position]) {
            is Row.Header -> (holder.itemView as TextView).text = row.text
            is Row.Message -> (holder.itemView as TextView).apply {
                text = row.text
                alpha = 0.6f
            }
            is Row.Item -> (holder as CardHolder).bind(row.video, onClick)
        }
    }

    class CardHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val image: ImageView = view.findViewById(R.id.thumb)
        private val title: TextView = view.findViewById(R.id.title)
        private val badge: TextView = view.findViewById(R.id.badge)
        private val dateFmt = SimpleDateFormat("d MMM · HH'h'mm", Locale.FRANCE)

        init {
            view.setOnFocusChangeListener { v, has ->
                v.animate().scaleX(if (has) 1.06f else 1f).scaleY(if (has) 1.06f else 1f).setDuration(120).start()
                v.elevation = if (has) 12f else 0f
            }
        }

        fun bind(video: Video, onClick: (Video) -> Unit) {
            title.text = video.title
            if (video.live) {
                badge.text = itemView.context.getString(R.string.badge_live)
                badge.setBackgroundResource(R.drawable.badge_live)
            } else {
                val parts = ArrayList<String>()
                if (video.created > 0) parts += dateFmt.format(Date(video.created * 1000))
                if (video.duration > 0) parts += formatDuration(video.duration)
                badge.text = parts.joinToString(" · ")
                badge.setBackgroundResource(R.drawable.badge_dark)
            }
            ImageLoader.load(image, video.thumb ?: "https://www.dailymotion.com/thumbnail/video/${video.id}")
            itemView.setOnClickListener { onClick(video) }
        }

        private fun formatDuration(s: Int): String {
            val h = s / 3600
            val m = (s % 3600) / 60
            return if (h > 0) "${h}h${"%02d".format(m)}" else "$m min"
        }
    }
}
