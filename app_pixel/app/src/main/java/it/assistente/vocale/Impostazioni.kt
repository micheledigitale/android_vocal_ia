package it.assistente.vocale

import android.content.Context

/**
 * Impostazioni salvate sul telefono. La chiave OpenRouter si inserisce una
 * volta sola dalla schermata Impostazioni: non è mai dentro l'APK.
 */
class Impostazioni(context: Context) {

    private val preferenze =
        context.applicationContext.getSharedPreferences("assistente", Context.MODE_PRIVATE)

    var chiave: String
        get() = preferenze.getString("chiave", "").orEmpty().trim()
        set(valore) = preferenze.edit().putString("chiave", valore.trim()).apply()

    /** Smistatore: ascolta l'audio e sceglie lo strumento. Veloce. */
    var modello: String
        get() = preferenze.getString("modello", null)?.takeIf { it.isNotBlank() } ?: MODELLO
        set(valore) = preferenze.edit().putString("modello", valore.trim()).apply()

    /** Esperto: guarda lo schermo (deve accettare immagini). */
    var modelloSchermo: String
        get() = preferenze.getString("modello_schermo", null)?.takeIf { it.isNotBlank() }
            ?: MODELLO_SCHERMO
        set(valore) = preferenze.edit().putString("modello_schermo", valore.trim()).apply()

    /** Ragionamento dello smistatore: none, minimal, low, medium, high. */
    var ragionamento: String
        get() = preferenze.getString("ragionamento", null)?.takeIf { it.isNotBlank() }
            ?: RAGIONAMENTO
        set(valore) = preferenze.edit().putString("ragionamento", valore.trim()).apply()

    var maxPassiSchermo: Int
        get() = preferenze.getInt("max_passi", 15)
        set(valore) = preferenze.edit().putInt("max_passi", valore.coerceIn(1, 40)).apply()

    companion object {
        const val MODELLO = "google/gemini-3.5-flash-lite"
        const val MODELLO_SCHERMO = "google/gemini-3.5-flash"
        const val RAGIONAMENTO = "minimal"
    }
}
