package it.assistente.vocale

import android.app.Notification
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService

data class Notifica(val app: String, val titolo: String, val testo: String)

/**
 * Accesso alle notifiche (Impostazioni > Notifiche > Accesso alle notifiche).
 * Non fa nulla da solo: l'assistente legge le notifiche solo quando glielo chiedi.
 */
class AscoltaNotifiche : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        istanza = this
    }

    override fun onListenerDisconnected() {
        if (istanza === this) istanza = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (istanza === this) istanza = null
        super.onDestroy()
    }

    fun notifiche(): List<Notifica> {
        val pm = packageManager
        return (activeNotifications ?: emptyArray())
            .sortedByDescending { it.postTime }
            .filter { sbn ->
                val n = sbn.notification
                sbn.packageName != packageName &&
                    n.flags and Notification.FLAG_GROUP_SUMMARY == 0 &&
                    n.flags and Notification.FLAG_FOREGROUND_SERVICE == 0
            }
            .mapNotNull { sbn ->
                val extra = sbn.notification.extras
                val titolo = extra.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
                val testo = (extra.getCharSequence(Notification.EXTRA_BIG_TEXT)
                    ?: extra.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
                if (titolo.isBlank() && testo.isBlank()) return@mapNotNull null
                val app = try {
                    pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString()
                } catch (e: PackageManager.NameNotFoundException) {
                    sbn.packageName
                }
                Notifica(app, titolo, testo)
            }
    }

    companion object {
        @Volatile
        var istanza: AscoltaNotifiche? = null
            private set
    }
}
