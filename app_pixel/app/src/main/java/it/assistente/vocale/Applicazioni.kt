package it.assistente.vocale

import android.content.Context
import android.content.Intent

/** Trova e apre le app installate, per nome ("WhatsApp", "impostazioni"...). */
object Applicazioni {

    private val NOTI = mapOf(
        "gmail" to "com.google.android.gm",
        "posta" to "com.google.android.gm",
        "email" to "com.google.android.gm",
        "messaggi" to "com.google.android.apps.messaging",
        "sms" to "com.google.android.apps.messaging",
        "telefono" to "com.google.android.dialer",
        "contatti" to "com.google.android.contacts",
        "rubrica" to "com.google.android.contacts",
        "calendario" to "com.google.android.calendar",
        "agenda" to "com.google.android.calendar",
        "impostazioni" to "com.android.settings",
        "fotocamera" to "com.google.android.GoogleCamera",
        "foto" to "com.google.android.apps.photos",
        "orologio" to "com.google.android.deskclock",
        "sveglia" to "com.google.android.deskclock",
        "browser" to "com.android.chrome",
        "mappe" to "com.google.android.apps.maps",
        "whatsapp" to "com.whatsapp",
        "play store" to "com.android.vending",
    )

    /** Pacchetto dell'app che si chiama (più o meno) `nome`, o null. */
    fun trova(context: Context, nome: String): String? {
        val chiave = nome.trim().lowercase()
        val pm = context.packageManager
        NOTI[chiave]?.let { if (pm.getLaunchIntentForPackage(it) != null) return it }
        val avviabili = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        )
        val etichette = avviabili.map {
            it.loadLabel(pm).toString().lowercase() to it.activityInfo.packageName
        }
        etichette.firstOrNull { it.first == chiave }?.let { return it.second }
        etichette.firstOrNull { it.first.startsWith(chiave) || chiave in it.first }?.let { return it.second }
        val migliore = etichette.maxByOrNull { Rubrica.ratio(chiave, it.first) }
        if (migliore != null && Rubrica.ratio(chiave, migliore.first) >= 75) return migliore.second
        val compatto = chiave.replace(" ", "")
        return etichette.map { it.second }.filter { compatto in it.lowercase() }.minByOrNull { it.length }
    }

    fun apri(context: Context, pacchetto: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(pacchetto) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }
}
