package io.github.fodzal.equipetv

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class Video(
    val id: String,
    val title: String,
    val thumb: String?,
    val live: Boolean,
    val duration: Int = 0,
    val created: Long = 0,
)

class StreamException(message: String) : IOException(message)

/**
 * Accès aux directs et replays de L'Équipe.
 * - Replays et directs publics : API Dailymotion.
 * - Directs du moment (Live 1-8, événements) : annoncés par l'API éditoriale de
 *   L'Équipe (platform=android, comme l'app mobile, méthode du plugin Kodi
 *   Catch-up-TV-and-More). Deux cas :
 *   - flux easybroadcast donnés par le feed (chaînes Live 1-8) : CDN ouvert, sans jeton ;
 *   - directs Dailymotion privés (« k… ») : lus via le contexte d'incorporation
 *     lequipe.fr (en-têtes embedder/Referer). Ce n'est pas un contournement de DRM,
 *     mais bien de la restriction au site.
 *   Les contenus payants (abonnement, DRM) sont exclus.
 */
object Dailymotion {
    const val OWNER = "lachainelequipe"
    /** Le direct de la chaîne L'Équipe (canal 21). */
    const val MAIN_LIVE_ID = "x2lefik"

    private const val API = "https://api.dailymotion.com"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 11; AFTKA) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    private const val UA_BROWSER =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"

    /**
     * API éditoriale de L'Équipe, interrogée avec platform=android comme l'app mobile :
     * liste les directs en cours, avec leur ID et, pour les chaînes Live, leurs
     * configurations de flux (easybroadcast…).
     */
    private const val DWH_HOME =
        "https://dwh.lequipe.fr/api/home/classic?path=/&platform=android&version=1.22&site=lequipe.play"
    private const val TAG = "EquipeTV"

    private const val PROVIDER_EASYBROADCAST = "easybroadcast"
    private const val PLATFORM_ANDROIDTV = "androidtv"
    private const val PLATFORM_ANDROID = "android"

    /**
     * Directs annoncés par le dernier feed lu : id -> URL HLS easybroadcast, ou chaîne
     * vide pour un direct Dailymotion. Remplacé à chaque lecture du feed.
     */
    private val feedStreams = ConcurrentHashMap<String, String>()

    /** Valeur texte d'un champ JSON, null si absent, null JSON ou vide (optString rend "null"). */
    private fun JSONObject.str(name: String): String? =
        if (isNull(name)) null else optString(name).ifEmpty { null }

    /**
     * Choisit, parmi les configurations de flux du feed, une URL easybroadcast HLS
     * sans DRM (androidtv de préférence, sinon android, sinon la première).
     */
    private fun pickLiveStreamUrl(v: JSONObject): String? {
        val confs = v.optJSONArray("stream_configurations") ?: return null
        var fallback: String? = null
        for (i in 0 until confs.length()) {
            val c = confs.optJSONObject(i) ?: continue
            if (c.str("stream_provider") != PROVIDER_EASYBROADCAST) continue
            if (c.str("drm_licence_url") != null) continue
            val url = c.str("stream_url") ?: continue
            if (!url.contains(".m3u8")) continue
            val platforms = c.optJSONArray("filters")?.let { f ->
                (0 until f.length()).mapNotNull { f.optJSONObject(it)?.str("name") }
            }.orEmpty()
            if (PLATFORM_ANDROIDTV in platforms) return url
            if (PLATFORM_ANDROID in platforms || platforms.isEmpty()) fallback = fallback ?: url
        }
        return fallback
    }

    /** true si la playlist HLS répond (le CDN easybroadcast peut être refermé à tout moment). */
    private fun isPlaylistReachable(url: String): Boolean = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 10_000
        c.setRequestProperty("User-Agent", UA)
        try {
            c.responseCode in 200..299 &&
                c.inputStream.bufferedReader().use { it.readLine() }?.trim() == "#EXTM3U"
        } finally {
            c.disconnect()
        }
    } catch (e: Exception) {
        Log.i(TAG, "Playlist injoignable $url : ${e.message}")
        false
    }

    private fun get(url: String, headers: Map<String, String> = emptyMap()): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept-Language", "fr-FR,fr")
        for ((k, v) in headers) c.setRequestProperty(k, v)
        try {
            val stream = if (c.responseCode in 200..299) c.inputStream else c.errorStream ?: c.inputStream
            return stream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    /** En-têtes du lecteur Dailymotion incorporé sur lequipe.fr (contenus privés). */
    private fun embedHeaders(id: String): Map<String, String> = mapOf(
        "User-Agent" to UA_BROWSER,
        "Referer" to "https://www.dailymotion.com/",
        "Accept" to "*/*",
        "x-cache-internal" to "true",
        "x-cache-max-age" to "-1",
        "embedder" to "https://www.lequipe.fr/tv/videos/live/$id",
    )

    private fun parseList(json: String, live: Boolean): Pair<List<Video>, Boolean> {
        val o = JSONObject(json)
        val arr = o.optJSONArray("list") ?: return emptyList<Video>() to false
        val out = ArrayList<Video>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.getJSONObject(i)
            out += Video(
                id = v.getString("id"),
                title = v.optString("title"),
                thumb = v.optString("thumbnail_480_url").ifEmpty { null },
                live = live,
                duration = v.optInt("duration"),
                created = v.optLong("created_time"),
            )
        }
        return out to o.optBoolean("has_more")
    }

    /** true si le contenu est lisible depuis l'app (directement ou via le contexte lequipe.fr). */
    fun isPlayable(id: String, embedFirst: Boolean = false): Boolean = try {
        metadata(id, embedFirst)
        true
    } catch (e: Exception) {
        Log.i(TAG, "$id non lisible : ${e.message}")
        false
    }

    /** true si l'entrée du feed est gratuite (access.level 0, sans droit fournisseur). */
    private fun isFree(v: JSONObject): Boolean {
        val a = v.optJSONObject("access") ?: return true
        return a.optInt("level", 0) == 0 && a.optString("provider_entitlement").isEmpty()
    }

    /**
     * Lit le feed officiel (platform=android) et met à jour [feedStreams], sans rien
     * vérifier. Rend les directs gratuits annoncés, dans l'ordre du feed.
     * Lève une IOException si le feed est injoignable (à distinguer d'une liste vide).
     */
    private fun parseFeed(): List<Video> {
        val candidates = ArrayList<Video>()
        val streams = HashMap<String, String>()
        try {
            val o = JSONObject(get(DWH_HOME))
            val widgets = o.optJSONObject("content")?.optJSONObject("feed")?.optJSONArray("items")
                ?: JSONArray()
            for (w in 0 until widgets.length()) {
                val entries = widgets.optJSONObject(w)?.optJSONArray("items") ?: continue
                for (i in 0 until entries.length()) {
                    val e = entries.optJSONObject(i) ?: continue
                    val v = e.optJSONObject("video") ?: continue
                    val id = v.str("id") ?: continue
                    if (!v.optBoolean("is_live")) continue
                    if (!isFree(v)) continue // Eurosport, Ligue 1, abonnés L'Équipe Live…
                    if (id in streams) continue
                    // URL easybroadcast si le feed en donne une ; sinon direct Dailymotion
                    // (vérifié plus tard : un autre fournisseur avec DRM y échouera).
                    streams[id] = pickLiveStreamUrl(v).orEmpty()
                    val c = e.optJSONObject("content")
                    val title = c?.str("title") ?: "Direct L'Équipe"
                    val thumb = c?.optJSONObject("image")?.str("url")
                        ?.replace("{width}", "534")?.replace("{height}", "300")?.replace("{quality}", "75")
                    candidates += Video(id, title, thumb, live = true)
                }
            }
        } catch (e: Exception) {
            throw IOException("Feed L'Équipe indisponible", e)
        }
        // On oublie les directs terminés, on garde les URLs à jour.
        feedStreams.keys.retainAll(streams.keys)
        feedStreams.putAll(streams)
        return candidates
    }

    /**
     * Directs L'Équipe annoncés par le feed officiel : La Chaîne L'Équipe, chaînes
     * Live 1-8 et événements, quand ils sont à l'antenne. Chaque direct est vérifié
     * lisible avant d'être proposé (playlist easybroadcast, ou métadonnée Dailymotion).
     * Lève une IOException si le feed est injoignable (à distinguer d'une liste vide).
     */
    fun feedLives(): List<Video> {
        val candidates = parseFeed()
        val urls = candidates.associate { it.id to feedStreams[it.id].orEmpty() }
        return filterParallel(candidates) { v ->
            val url = urls[v.id].orEmpty()
            if (url.isNotEmpty()) isPlaylistReachable(url) else isPlayable(v.id, embedFirst = true)
        }
    }

    /** Garde les vidéos lisibles, en testant en parallèle (ordre conservé). */
    private fun filterPlayable(videos: List<Video>, embedFirst: Boolean): List<Video> =
        filterParallel(videos) { isPlayable(it.id, embedFirst) }

    /** Garde les vidéos qui passent [check], testées en parallèle (ordre conservé). */
    private fun filterParallel(videos: List<Video>, check: (Video) -> Boolean): List<Video> {
        if (videos.isEmpty()) return videos
        val pool = Executors.newFixedThreadPool(minOf(4, videos.size))
        try {
            val futures = videos.map { v -> pool.submit<Boolean> { check(v) } }
            return videos.filterIndexed { i, _ ->
                try {
                    futures[i].get(30, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    false
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    /** Résout la métadonnée Dailymotion, avec le contexte lequipe.fr si nécessaire. */
    private fun metadata(id: String, embedFirst: Boolean = false): JSONObject {
        val errors = ArrayList<String>()
        // Directs du feed : privés, le contexte lequipe.fr est presque toujours nécessaire.
        for (variant in if (embedFirst) listOf(1, 0) else listOf(0, 1)) {
            val url = if (variant == 0) {
                "https://www.dailymotion.com/player/metadata/video/$id"
            } else {
                "https://www.dailymotion.com/player/metadata/video/$id" +
                    "?embedder=" + URLEncoder.encode(
                        "https://www.lequipe.fr/tv/videos/live/$id", "UTF-8",
                    )
            }
            try {
                val o = JSONObject(get(url, if (variant == 0) emptyMap() else embedHeaders(id)))
                val err = o.optJSONObject("error")
                if (err != null) {
                    errors += err.optString("raw_message").ifEmpty { err.optString("title") }
                    continue
                }
                if (o.optJSONObject("qualities") != null) return o
                errors += "Aucun flux disponible"
            } catch (e: Exception) {
                errors += e.message ?: "erreur réseau"
            }
        }
        throw StreamException(errors.firstOrNull() ?: "Contenu indisponible")
    }

    /** La chaîne L'Équipe, à l'antenne en continu. */
    val mainLive = Video(MAIN_LIVE_ID, "La chaîne L'Équipe", null, live = true)

    /**
     * Directs actuellement à l'antenne, chaîne principale en premier.
     * Lève une IOException si le feed L'Équipe est injoignable.
     */
    fun lives(extraIds: List<String>): List<Video> {
        val found = LinkedHashMap<String, Video>()
        found[MAIN_LIVE_ID] = mainLive
        // Directs du feed officiel (événements, chaînes Live 1-8), déjà validés lisibles.
        for (v in feedLives()) if (v.id !in found) found[v.id] = v
        // Identifiants ajoutés à la main : à l'antenne et lisibles seulement.
        val extras = ArrayList<Video>()
        for (id in extraIds) {
            if (id in found || extras.any { it.id == id }) continue
            try {
                val v = JSONObject(get("$API/video/$id?fields=id,title,thumbnail_480_url,onair"))
                if (v.optBoolean("onair")) {
                    extras += Video(id, v.optString("title"), v.optString("thumbnail_480_url").ifEmpty { null }, true)
                }
            } catch (e: Exception) {
                Log.i(TAG, "Direct $id indisponible : ${e.message}")
            }
        }
        for (v in filterPlayable(extras, embedFirst = false)) found[v.id] = v
        return found.values.toList()
    }

    /** Replays récents de la chaîne, page par page. */
    fun replays(page: Int): Pair<List<Video>, Boolean> = parseList(
        get("$API/user/$OWNER/videos?fields=id,title,thumbnail_480_url,duration,created_time&sort=recent&limit=40&page=$page"),
        live = false,
    )

    /**
     * Résout l'URL HLS (signée, valable un temps limité) d'une vidéo ou d'un direct.
     * Les chaînes Live (easybroadcast) sont servies par le CDN sans jeton ni compte.
     */
    fun resolve(id: String, live: Boolean): String {
        if (live && id != MAIN_LIVE_ID && !feedStreams.containsKey(id)) {
            // Direct inconnu du dernier feed (processus recréé, ou direct ajouté à la main) :
            // on relit le feed, sans les vérifications, pour savoir d'où il est servi.
            runCatching { parseFeed() }.onFailure { Log.i(TAG, "Feed illisible : ${it.message}") }
        }
        feedStreams[id]?.ifEmpty { null }?.let { return it }
        return resolveStream(id)
    }

    /** Résout l'URL HLS (signée, valable un temps limité) d'une vidéo ou d'un direct Dailymotion. */
    fun resolveStream(id: String): String {
        // Les directs privés (identifiants « k… ») ne sont lisibles qu'avec le contexte lequipe.fr.
        val o = metadata(id, embedFirst = id.startsWith("k"))
        val auto = o.optJSONObject("qualities")?.optJSONArray("auto")
            ?: throw StreamException("Aucun flux disponible")
        for (i in 0 until auto.length()) {
            val q = auto.getJSONObject(i)
            if (q.optString("type") == "application/x-mpegURL") return q.getString("url")
        }
        throw StreamException("Aucun flux HLS disponible")
    }
}
