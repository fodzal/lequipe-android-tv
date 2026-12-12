package io.github.fodzal.equipetv

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TimeBar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Lecteur plein écran.
 * - Gauche/droite (ou ◀◀ / ▶▶) : déplacement sur la barre, par pas de plus en plus grands
 *   tant qu'on insiste (10 s → 30 s → 1 min → 2 min → 5 min → 10 min) ; validé après 1 s
 *   sans appui ou avec OK.
 * - Direct : heure réelle de l'image affichée, retard sur le direct, touche ≡ (menu) pour
 *   revenir au direct, haut/bas ou CH+/CH- pour changer de chaîne.
 * - Reprise : après une coupure (URL expirée, retour à l'accueil), la lecture reprend au
 *   même endroit (même heure réelle pour un direct).
 * - Coupures : nouvel essai après 2 s, 5 s puis 10 s. Sur un direct, on vérifie d'abord
 *   s'il est toujours à l'antenne : s'il est terminé, un panneau propose la chaîne
 *   L'Équipe (automatiquement au bout de 10 s), le direct suivant ou l'accueil.
 * - La liste de zapping est rechargée toutes les 2 min : les directs terminés en sortent,
 *   les nouveaux y entrent (et sont annoncés).
 */
@OptIn(UnstableApi::class)
class PlayerActivity : Activity() {

    companion object {
        const val EXTRA_ID = "id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_LIVE = "live"
        const val EXTRA_LIVE_IDS = "live_ids"
        const val EXTRA_LIVE_TITLES = "live_titles"
        private const val TAG = "EquipeTV"

        /** Délais entre les nouveaux essais après une coupure ; au-delà, on abandonne. */
        private val RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L)

        /** Lecture sans incident pendant ce temps : le compteur d'essais repart à zéro. */
        private const val STABLE_PLAYBACK_MS = 30_000L

        /** Bascule automatique sur la chaîne L'Équipe après la fin d'un direct. */
        private const val AUTO_SWITCH_S = 10

        /** En deçà de ce retard, on considère qu'on est au direct. */
        private const val LIVE_EDGE_MS = 45_000L

        /** Marge gardée après le début de la fenêtre de rattrapage (sinon elle glisse sous nos pieds). */
        private const val WINDOW_START_MARGIN_MS = 30_000L

        /** Appuis espacés de moins de ce délai : on continue d'accélérer. */
        private const val STREAK_TIMEOUT_MS = 1_200L
    }

    private val io = Executors.newSingleThreadExecutor()
    /** Vérifications de la liste des directs (lentes) : à part, pour ne pas retarder un zap. */
    private val livesIo = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var playerView: PlayerView
    private lateinit var overlay: TextView
    private lateinit var clock: TextView
    private lateinit var error: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var endedPanel: View
    private lateinit var endedSubtitle: TextView
    private lateinit var endedMain: Button
    private lateinit var endedNext: Button
    private var timeBar: DefaultTimeBar? = null
    private var player: ExoPlayer? = null
    private val window = Timeline.Window()
    private val hhmm = SimpleDateFormat("HH:mm", Locale.FRANCE)

    private lateinit var ids: Array<String>
    private lateinit var titles: Array<String>
    private var index = 0
    private var live = false
    private var retries = 0
    private var resolving = 0 // jeton pour ignorer les résolutions périmées
    private var extraIds: List<String> = emptyList()

    // Coupures et fin de direct.
    private var troubleHandled = false // une coupure à la fois, jusqu'au prochain play()
    private var pollingLives = false
    private var endedShown = false
    private var endedNextIndex = -1
    private var countdown = 0

    // Reprise : heure réelle visée (direct) ou position (replay).
    private var resumeWallClock: Long? = null
    private var resumeVodMs: Long? = null

    // Déplacement progressif.
    private var streakDir = 0
    private var streakCount = 0
    private var lastSeekKeyAt = 0L
    private var lastStepMs = 0L
    private var scrubPosition: Long? = null

    private val hideOverlay = Runnable { overlay.visibility = View.GONE }
    private val tick = object : Runnable {
        override fun run() {
            updateClock()
            main.postDelayed(this, 500)
        }
    }
    private val resetRetries = Runnable { retries = 0 }
    private val retryPlay = Runnable { play(index, showTitle = false) }
    private val livesTick = object : Runnable {
        override fun run() {
            pollLives()
            main.postDelayed(this, Lives.REFRESH_MS)
        }
    }
    private val countdownTick = object : Runnable {
        override fun run() {
            countdown--
            if (countdown <= 0) {
                switchAfterEnd(ids.indexOf(Dailymotion.MAIN_LIVE_ID).coerceAtLeast(0))
            } else {
                endedMain.text = getString(R.string.ended_main_countdown, countdown)
                main.postDelayed(this, 1000)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        playerView = findViewById(R.id.player)
        overlay = findViewById(R.id.overlay)
        clock = findViewById(R.id.clock)
        error = findViewById(R.id.error)
        spinner = findViewById(R.id.spinner)
        endedPanel = findViewById(R.id.ended)
        endedSubtitle = findViewById(R.id.ended_subtitle)
        endedMain = findViewById(R.id.ended_main)
        endedNext = findViewById(R.id.ended_next)
        endedMain.setOnClickListener { switchAfterEnd(ids.indexOf(Dailymotion.MAIN_LIVE_ID).coerceAtLeast(0)) }
        endedNext.setOnClickListener { if (endedNextIndex >= 0) switchAfterEnd(endedNextIndex) }
        findViewById<Button>(R.id.ended_home).setOnClickListener { finish() }
        extraIds = Lives.extraIds(this)

        val id = intent.getStringExtra(EXTRA_ID)!!
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        live = intent.getBooleanExtra(EXTRA_LIVE, false)
        ids = intent.getStringArrayExtra(EXTRA_LIVE_IDS) ?: arrayOf(id)
        titles = intent.getStringArrayExtra(EXTRA_LIVE_TITLES) ?: arrayOf(title)
        index = ids.indexOf(id).coerceAtLeast(0)
        if (ids.isEmpty() || ids[index] != id) {
            ids = arrayOf(id); titles = arrayOf(title); index = 0
        }

        timeBar = playerView.findViewById(androidx.media3.ui.R.id.exo_progress)
        timeBar?.addListener(object : TimeBar.OnScrubListener {
            override fun onScrubStart(timeBar: TimeBar, position: Long) {
                scrubPosition = position; updateClock()
            }

            override fun onScrubMove(timeBar: TimeBar, position: Long) {
                scrubPosition = position; updateClock()
            }

            override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) {
                scrubPosition = null; updateClock()
            }
        })
        if (live) {
            // Sur un direct, « 1:12:30 / 4:00:00 » ne veut rien dire : l'heure réelle est affichée à la place.
            playerView.findViewById<View>(androidx.media3.ui.R.id.exo_time)?.visibility = View.GONE
        }
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { updateClock() })
    }

    override fun onStart() {
        super.onStart()
        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
        val p = ExoPlayer.Builder(this)
            .setMediaSourceFactory(HlsMediaSource.Factory(http))
            .setSeekBackIncrementMs(30_000)
            .setSeekForwardIncrementMs(30_000)
            .build()
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                spinner.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                when (state) {
                    Player.STATE_READY -> {
                        error.visibility = View.GONE
                        main.removeCallbacks(resetRetries)
                        main.postDelayed(resetRetries, STABLE_PLAYBACK_MS)
                    }
                    // Un direct n'a pas de fin : s'il s'arrête, c'est qu'il est terminé.
                    Player.STATE_ENDED -> if (live) onStreamTrouble("lecture arrivée au bout", streamEnded = true)
                }
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                val w = currentWindow(p, timeline)
                if (live && w != null && !w.isLive) {
                    // Playlist close (#EXT-X-ENDLIST) : le direct est fini et devenu une vidéo,
                    // que le lecteur relirait depuis le début.
                    onStreamTrouble("playlist close", streamEnded = true)
                    return
                }
                applyLiveResume(p, timeline)
            }

            override fun onPlayerError(e: PlaybackException) {
                if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    // Resté trop longtemps en pause : on repart du plus ancien moment disponible.
                    resumeWallClock = 0L
                    p.seekToDefaultPosition()
                    p.prepare()
                    return
                }
                Log.w(TAG, "Erreur de lecture ${e.errorCodeName}", e)
                onStreamTrouble(e.errorCodeName, streamEnded = false)
            }
        })
        playerView.player = p
        player = p
        // Revenu sur l'app pendant le panneau de fin : on laisse choisir, sans relancer.
        if (!endedShown) play(index, showTitle = true)
        main.post(tick)
        if (live) main.postDelayed(livesTick, Lives.REFRESH_MS)
    }

    override fun onStop() {
        savePosition()
        main.removeCallbacks(tick)
        main.removeCallbacks(livesTick)
        main.removeCallbacks(retryPlay)
        main.removeCallbacks(resetRetries)
        stopCountdown()
        resolving++
        player?.release()
        player = null
        playerView.player = null
        super.onStop()
    }

    override fun onDestroy() {
        io.shutdownNow()
        livesIo.shutdownNow()
        super.onDestroy()
    }

    // ---------- Lecture ----------

    private fun play(i: Int, showTitle: Boolean) {
        index = i
        val token = ++resolving
        val id = ids[i]
        troubleHandled = false
        main.removeCallbacks(retryPlay)
        error.visibility = View.GONE
        spinner.visibility = View.VISIBLE
        if (showTitle) showOverlay(titles[i])
        io.execute {
            val result = runCatching { Dailymotion.resolve(id, live) }
            main.post {
                if (token != resolving) return@post
                val p = player ?: return@post
                result.onSuccess { url ->
                    val item = MediaItem.Builder()
                        .setUri(url)
                        .setMimeType(MimeTypes.APPLICATION_M3U8)
                        .build()
                    val vodStart = resumeVodMs
                    resumeVodMs = null
                    if (vodStart != null && !live) p.setMediaItem(item, vodStart) else p.setMediaItem(item)
                    p.prepare()
                    p.playWhenReady = true
                }.onFailure {
                    Log.w(TAG, "Flux introuvable pour $id : ${it.message}")
                    // Direct : peut-être terminé, on vérifie. Replay : refus explicite, inutile d'insister.
                    if (live) onStreamTrouble(it.message ?: "flux introuvable", streamEnded = false)
                    else showError(it.message ?: getString(R.string.network_error))
                }
            }
        }
    }

    private fun zap(delta: Int) {
        if (ids.size < 2) return
        retries = 0
        resumeWallClock = null
        resumeVodMs = null
        play((index + delta + ids.size) % ids.size, showTitle = true)
    }

    // ---------- Coupures et fin de direct ----------

    /**
     * La lecture s'est interrompue. [streamEnded] : le flux lui-même dit qu'il est fini
     * (fin de lecture, playlist close) ; sinon c'est une erreur, réseau ou flux disparu.
     * Sur un direct, on vérifie s'il est encore à l'antenne avant de réessayer.
     */
    private fun onStreamTrouble(reason: String, streamEnded: Boolean) {
        val p = player ?: return
        if (troubleHandled || endedShown) return
        troubleHandled = true
        main.removeCallbacks(resetRetries)
        val id = ids[index]
        Log.i(TAG, "Lecture interrompue ($id, essai ${retries + 1}) : $reason")
        savePosition()
        if (streamEnded) p.stop() // sinon une playlist close serait relue depuis le début

        if (!live) {
            scheduleRetry()
            return
        }
        spinner.visibility = View.VISIBLE
        val token = ++resolving
        val extra = extraIds
        livesIo.execute {
            // Relit aussi le feed : l'URL easybroadcast d'une chaîne Live y est remise à jour
            // avant le prochain essai (c'est ExoPlayer, pas resolve(), qui voit un CDN refuser).
            val fresh = Lives.fetch(extra)
            main.post {
                if (token != resolving || player == null) return@post
                // La chaîne L'Équipe émet en continu : chez elle, ce n'est qu'une coupure.
                val isMain = id == Dailymotion.MAIN_LIVE_ID
                val gone = fresh != null && fresh.none { it.id == id }
                if (!isMain && (streamEnded || gone)) {
                    showEnded(fresh ?: ids.indices.map { Video(ids[it], titles[it], null, true) })
                } else {
                    if (fresh != null) updateLiveList(fresh)
                    scheduleRetry()
                }
            }
        }
    }

    /** Nouvel essai après un délai croissant, ou abandon après le dernier. */
    private fun scheduleRetry() {
        if (retries >= RETRY_DELAYS_MS.size) {
            showError(getString(R.string.play_failed))
            return
        }
        val delay = RETRY_DELAYS_MS[retries++]
        spinner.visibility = View.VISIBLE
        showOverlay(getString(R.string.retrying))
        main.removeCallbacks(retryPlay)
        main.postDelayed(retryPlay, delay)
    }

    /** Relance demandée avec OK après un abandon. */
    private fun retryNow() {
        retries = 0
        play(index, showTitle = false)
    }

    /** Recharge la liste de zapping en arrière-plan (toutes les 2 min). */
    private fun pollLives() {
        if (!live || pollingLives) return
        pollingLives = true
        val extra = extraIds
        livesIo.execute {
            val fresh = Lives.fetch(extra)
            main.post {
                pollingLives = false
                if (fresh != null && player != null && !endedShown) updateLiveList(fresh)
            }
        }
    }

    /**
     * Remplace la liste de zapping. La chaîne en cours y reste tant qu'elle joue (le feed
     * peut la perdre un instant) ; les nouveaux directs sont annoncés.
     */
    private fun updateLiveList(fresh: List<Video>) {
        val currentId = ids[index]
        val list = fresh.toMutableList()
        if (list.none { it.id == currentId }) {
            list.add(index.coerceAtMost(list.size), Video(currentId, titles[index], null, true))
        }
        val added = list.filter { it.id !in ids }
        ids = list.map { it.id }.toTypedArray()
        titles = list.map { it.title }.toTypedArray()
        index = ids.indexOf(currentId)
        when {
            added.size == 1 -> showOverlay(getString(R.string.new_live, added[0].title))
            added.size > 1 -> showOverlay(getString(R.string.new_lives, added.size))
        }
    }

    /** Le direct regardé est terminé : on propose la suite. */
    private fun showEnded(fresh: List<Video>) {
        val endedId = ids[index]
        val endedTitle = titles[index]
        val endedPos = index
        val list = fresh.filter { it.id != endedId }.ifEmpty { listOf(Dailymotion.mainLive) }
        ids = list.map { it.id }.toTypedArray()
        titles = list.map { it.title }.toTypedArray()
        index = ids.indexOf(Dailymotion.MAIN_LIVE_ID).coerceAtLeast(0)

        // Direct suivant : celui qui suivait dans la liste, hors chaîne principale (bouton à part).
        endedNextIndex = ids.indices
            .map { (endedPos + it) % ids.size }
            .firstOrNull { ids[it] != Dailymotion.MAIN_LIVE_ID } ?: -1

        endedShown = true
        main.removeCallbacks(retryPlay)
        resolving++
        player?.stop()
        player?.clearMediaItems()
        spinner.visibility = View.GONE
        error.visibility = View.GONE
        overlay.visibility = View.GONE
        playerView.hideController()
        playerView.useController = false

        endedSubtitle.text = endedTitle
        endedNext.visibility = if (endedNextIndex >= 0) View.VISIBLE else View.GONE
        if (endedNextIndex >= 0) endedNext.text = getString(R.string.ended_next, titles[endedNextIndex])
        endedPanel.visibility = View.VISIBLE
        endedMain.requestFocus()
        countdown = AUTO_SWITCH_S
        endedMain.text = getString(R.string.ended_main_countdown, countdown)
        main.removeCallbacks(countdownTick)
        main.postDelayed(countdownTick, 1000)
    }

    /** Arrête la bascule automatique (l'utilisateur choisit lui-même). */
    private fun stopCountdown() {
        main.removeCallbacks(countdownTick)
        if (endedShown) endedMain.text = getString(R.string.ended_main)
    }

    private fun switchAfterEnd(i: Int) {
        stopCountdown()
        endedShown = false
        endedPanel.visibility = View.GONE
        playerView.useController = true
        retries = 0
        resumeWallClock = null
        resumeVodMs = null
        play(i, showTitle = true)
    }

    /** Fenêtre courante, ou null si le flux n'est pas encore chargé. */
    private fun currentWindow(p: Player, timeline: Timeline = p.currentTimeline): Timeline.Window? {
        if (timeline.isEmpty || p.currentMediaItemIndex >= timeline.windowCount) return null
        timeline.getWindow(p.currentMediaItemIndex, window)
        return if (window.isPlaceholder || window.durationMs == C.TIME_UNSET) null else window
    }

    /** Heure réelle d'une position dans la fenêtre du direct. */
    private fun wallClockAt(w: Timeline.Window, positionMs: Long): Long =
        if (w.windowStartTimeMs != C.TIME_UNSET) w.windowStartTimeMs + positionMs
        else System.currentTimeMillis() - (w.durationMs - positionMs)

    /** Mémorise où l'on en est, pour reprendre au même endroit après une coupure. */
    private fun savePosition() {
        val p = player ?: return
        val w = currentWindow(p) ?: return // pas encore chargé : on garde la reprise précédente
        if (live || w.isLive) {
            val behind = w.durationMs - p.currentPosition
            resumeWallClock = if (behind < LIVE_EDGE_MS) null else wallClockAt(w, p.currentPosition)
        } else {
            resumeVodMs = p.currentPosition
        }
    }

    /** Une fois la fenêtre du direct connue, va à l'heure réelle mémorisée. */
    private fun applyLiveResume(p: Player, timeline: Timeline) {
        val target = resumeWallClock ?: return
        val w = currentWindow(p, timeline) ?: return
        resumeWallClock = null
        val pos = if (w.windowStartTimeMs != C.TIME_UNSET) target - w.windowStartTimeMs
        else w.durationMs - (System.currentTimeMillis() - target)
        val min = WINDOW_START_MARGIN_MS.coerceAtMost(w.durationMs)
        p.seekTo(pos.coerceIn(min, w.durationMs))
        if (pos < min) {
            showOverlay("Début du rattrapage · ${hhmm.format(Date(wallClockAt(w, min)))}")
        } else {
            showOverlay("Reprise à ${hhmm.format(Date(target))}")
        }
    }

    private fun goLive() {
        val p = player ?: return
        resumeWallClock = null
        p.seekToDefaultPosition()
        p.playWhenReady = true
        showOverlay("Retour au direct")
    }

    // ---------- Déplacement progressif ----------

    /** Pas du prochain déplacement : grandit tant qu'on insiste dans la même direction. */
    private fun nextStep(dir: Int): Long {
        val now = SystemClock.uptimeMillis()
        if (dir != streakDir || now - lastSeekKeyAt > STREAK_TIMEOUT_MS) {
            streakDir = dir
            streakCount = 0
        }
        lastSeekKeyAt = now
        streakCount++
        lastStepMs = when {
            streakCount <= 2 -> 10_000L
            streakCount <= 4 -> 30_000L
            streakCount <= 8 -> 60_000L
            streakCount <= 14 -> 120_000L
            streakCount <= 24 -> 300_000L
            else -> 600_000L
        }
        return lastStepMs
    }

    /** Gauche/droite et ◀◀/▶▶ : déplacement progressif sur la barre. true si l'évènement est consommé. */
    private fun handleSeekKey(event: KeyEvent): Boolean {
        val bar = timeBar ?: return false
        val dir = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> -1
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> 1
            else -> return false
        }
        val isMediaKey = event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND ||
            event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
        val hidden = !playerView.isControllerFullyVisible
        // Barre visible mais focus sur un bouton : gauche/droite servent à naviguer.
        if (!isMediaKey && !hidden && !bar.hasFocus()) return false
        if (event.action != KeyEvent.ACTION_DOWN) return true

        if (hidden || isMediaKey) {
            playerView.showController() // met aussi à jour l'état de la barre
            if (!bar.isEnabled) return true // contenu non navigable
            bar.setKeyTimeIncrement(nextStep(dir))
            bar.requestFocus()
            bar.onKeyDown(if (dir < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT, event)
            updateClock()
            return true
        }
        bar.setKeyTimeIncrement(nextStep(dir))
        return false // la barre a le focus : elle traite la touche avec le nouveau pas
    }

    // ---------- Affichage ----------

    private fun formatDuration(ms: Long): String {
        val min = ms / 60_000
        return when {
            min >= 60 -> "${min / 60} h ${"%02d".format(min % 60)}"
            min >= 1 -> "$min min"
            else -> "${ms / 1000} s"
        }
    }

    /** Heure réelle de l'image, retard sur le direct et pas en cours (directs uniquement). */
    private fun updateClock() {
        val p = player
        val w = p?.let { currentWindow(it) }
        val visible = playerView.isControllerFullyVisible || scrubPosition != null
        if (!live || p == null || w == null || !visible) {
            clock.visibility = View.GONE
            return
        }
        val pos = scrubPosition ?: p.currentPosition
        val behind = (w.durationMs - pos).coerceAtLeast(0)
        val sb = StringBuilder()
        if (behind < LIVE_EDGE_MS) {
            sb.append("● EN DIRECT  ·  ").append(hhmm.format(Date(System.currentTimeMillis())))
        } else {
            sb.append(hhmm.format(Date(wallClockAt(w, pos))))
                .append("  ·  −").append(formatDuration(behind))
                .append("  ·  ≡ direct")
        }
        if (SystemClock.uptimeMillis() - lastSeekKeyAt < STREAK_TIMEOUT_MS) {
            sb.append("  ·  pas ").append(formatDuration(lastStepMs))
        }
        clock.text = sb
        clock.visibility = View.VISIBLE
    }

    private fun showOverlay(text: String) {
        overlay.text = if (live && ids.size > 1) "${index + 1}/${ids.size}  ·  $text" else text
        overlay.visibility = View.VISIBLE
        main.removeCallbacks(hideOverlay)
        main.postDelayed(hideOverlay, 4000)
    }

    private fun showError(msg: String) {
        spinner.visibility = View.GONE
        error.text = "$msg\n${getString(R.string.retry_hint)}"
        error.visibility = View.VISIBLE
    }

    private fun isOkKey(code: Int) = code == KeyEvent.KEYCODE_DPAD_CENTER ||
        code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (endedShown) {
            // Panneau de fin : touches normales pour les boutons ; toucher la télécommande
            // annule la bascule automatique.
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode != KeyEvent.KEYCODE_BACK) stopCountdown()
            return super.dispatchKeyEvent(event)
        }
        if (error.visibility == View.VISIBLE && isOkKey(event.keyCode)) {
            if (event.action == KeyEvent.ACTION_DOWN) retryNow()
            return true
        }
        if (handleSeekKey(event)) return true
        if (live && event.action == KeyEvent.ACTION_DOWN) {
            val controllerHidden = !playerView.isControllerFullyVisible
            when (event.keyCode) {
                KeyEvent.KEYCODE_MENU -> { goLive(); return true }
                KeyEvent.KEYCODE_CHANNEL_UP -> { zap(-1); return true }
                KeyEvent.KEYCODE_CHANNEL_DOWN -> { zap(1); return true }
                KeyEvent.KEYCODE_DPAD_UP -> if (controllerHidden && ids.size > 1) { zap(-1); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> if (controllerHidden && ids.size > 1) { zap(1); return true }
            }
        }
        if (live && event.keyCode == KeyEvent.KEYCODE_MENU) return true
        return super.dispatchKeyEvent(event)
    }
}
