package it.assistente.vocale

import android.app.Activity
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Impostazioni: chiave OpenRouter, modelli e scorciatoie per dare i permessi
 * speciali (accessibilità, notifiche, Non disturbare, luminosità).
 */
class ImpostazioniActivity : Activity() {

    private lateinit var impostazioni: Impostazioni
    private lateinit var stato: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        impostazioni = Impostazioni(this)
        setTitle(R.string.impostazioni)
        val margine = dp(16)
        val colonna = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(margine, margine, margine, margine)
        }

        fun etichetta(testo: String) = TextView(this).apply {
            text = testo
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, margine, 0, dp(4))
        }.also { colonna.addView(it) }

        fun campo(valore: String, segreto: Boolean = false) = EditText(this).apply {
            setText(valore)
            setSingleLine()
            inputType = if (segreto) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
        }.also { colonna.addView(it) }

        fun pulsante(testo: String, azione: () -> Unit) = Button(this).apply {
            text = testo
            isAllCaps = false
            setOnClickListener { azione() }
        }.also { colonna.addView(it) }

        etichetta("Chiave OpenRouter (resta solo su questo telefono)")
        val chiave = campo(impostazioni.chiave, segreto = true)
        etichetta("Modello che ascolta e decide")
        val modello = campo(impostazioni.modello)
        etichetta("Modello che guarda lo schermo")
        val modelloSchermo = campo(impostazioni.modelloSchermo)
        pulsante("Salva") {
            impostazioni.chiave = chiave.text.toString()
            impostazioni.modello = modello.text.toString()
            impostazioni.modelloSchermo = modelloSchermo.text.toString()
            Toast.makeText(this, "Salvato", Toast.LENGTH_SHORT).show()
            aggiornaStato()
        }

        etichetta("Permessi")
        stato = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Color.LTGRAY)
        }.also { colonna.addView(it) }
        pulsante("Accessibilità: attiva \"Assistente\"") {
            apri(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        pulsante("Accesso alle notifiche") {
            apri(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        pulsante("Accesso a Non disturbare") {
            apri(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        }
        pulsante("Modifica impostazioni di sistema (luminosità)") {
            apri(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")))
        }
        pulsante("Altri permessi dell'app") {
            apri(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        val versione = TextView(this).apply {
            val info = packageManager.getPackageInfo(packageName, 0)
            text = "Versione ${info.versionName} (${info.longVersionCode})"
            setPadding(0, margine, 0, 0)
        }
        colonna.addView(versione)
        setContentView(ScrollView(this).apply { addView(colonna) })
    }

    override fun onResume() {
        super.onResume()
        aggiornaStato()
    }

    private fun aggiornaStato() {
        val si = "sì"
        val no = "NO"
        val normali = MainActivity.PERMESSI.count {
            checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
        val notifiche = getSystemService(NotificationManager::class.java)
        stato.text = listOf(
            "Chiave OpenRouter: ${if (impostazioni.chiave.isNotBlank()) si else no}",
            "Accessibilità (schermo, Wi-Fi, Bluetooth): ${if (ServizioAccessibilita.istanza != null) si else no}",
            "Notifiche: ${if (AscoltaNotifiche.istanza != null) si else no}",
            "Non disturbare: ${if (notifiche.isNotificationPolicyAccessGranted) si else no}",
            "Luminosità: ${if (Settings.System.canWrite(this)) si else no}",
            "Microfono, telefono, SMS, contatti, calendario: $normali su ${MainActivity.PERMESSI.size}",
        ).joinToString("\n")
    }

    private fun apri(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun dp(valore: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, valore.toFloat(), resources.displayMetrics
        ).toInt()
}
