package io.github.fodzal.equipetv

import android.content.Context
import android.util.Log

/**
 * Liste des directs, qui démarrent et s'arrêtent au fil de la journée : l'accueil et le
 * lecteur la rechargent régulièrement.
 */
object Lives {
    private const val TAG = "EquipeTV"

    /** Période de rafraîchissement de la liste des directs (accueil et lecteur). */
    const val REFRESH_MS = 120_000L

    /** Identifiants ajoutés à la main dans channels.xml. */
    fun extraIds(context: Context): List<String> =
        context.resources.getStringArray(R.array.extra_live_ids).map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * Directs actuellement à l'antenne, ou null si le feed L'Équipe est injoignable :
     * dans ce cas on ne sait pas quels directs sont terminés, il ne faut rien en conclure.
     * Appel réseau bloquant : hors du thread principal.
     */
    fun fetch(extraIds: List<String>): List<Video>? = try {
        Dailymotion.lives(extraIds)
    } catch (e: Exception) {
        Log.w(TAG, "Liste des directs indisponible : ${e.message}")
        null
    }
}
