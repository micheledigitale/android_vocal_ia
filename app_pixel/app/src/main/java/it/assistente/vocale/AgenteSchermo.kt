package it.assistente.vocale

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Agente che usa le app come farebbe una persona: guarda lo screenshot e
 * l'elenco degli elementi sullo schermo, sceglie un'azione, la esegue col
 * servizio di accessibilità e ricomincia. Una chiamata al modello per passo.
 * È la versione "da telefono" dell'agente M3A di AndroidWorld.
 */
class AgenteSchermo(
    private val context: Context,
    private val client: OpenRouter,
    private val maxPassi: Int,
    private val fermato: () -> Boolean,
) {

    fun esegui(obiettivo: String): String {
        val servizio = ServizioAccessibilita.istanza ?: return SERVIZIO_SPENTO
        val storia = mutableListOf<String>()
        var risposta = ""
        for (passo in 1..maxPassi) {
            if (fermato()) return "FERMATO dall'utente dopo ${passo - 1} passi."
            Thread.sleep(if (passo == 1) 800 else 1_200)
            val elementi = utili(servizio.elementi())
            val immagine = servizio.screenshot()
            val testo = buildString {
                append("Obiettivo: ").append(obiettivo).append("\n\n")
                append("Azioni già fatte:\n")
                if (storia.isEmpty()) append("(nessuna)\n") else storia.forEachIndexed { i, s ->
                    append(i + 1).append(". ").append(s).append('\n')
                }
                if (risposta.isNotEmpty()) append("\nRisposta già trovata: ").append(risposta).append('\n')
                append("\nApp in primo piano: ").append(servizio.appInPrimoPiano()).append('\n')
                append("Elementi sullo schermo (indice: descrizione):\n")
                append(descrivi(elementi))
                if (immagine == null) append("\n(Screenshot non disponibile.)")
            }
            val contenuto = JSONArray().put(OpenRouter.testo(testo))
            if (immagine != null) contenuto.put(OpenRouter.immagine(immagine))
            val messaggi = JSONArray()
                .put(OpenRouter.messaggio("system", ISTRUZIONI))
                .put(OpenRouter.messaggio("user", contenuto))
            if (fermato()) return "FERMATO dall'utente dopo ${passo - 1} passi."
            val uscita = try {
                client.chat(messaggi, maxToken = 1500).optString("content")
            } catch (e: ErroreOpenRouter) {
                return "ERRORE: il modello non risponde ($e)."
            }
            val azione = estraiAzione(uscita)
            if (azione == null) {
                storia.add("risposta non valida del modello, riprova con un JSON corretto")
                continue
            }
            val tipo = azione.optString("azione")
            val motivo = azione.optString("motivo").take(150)
            Log.i(TAG, "Passo $passo: $azione")
            when (tipo) {
                "fatto" -> return if (risposta.isNotEmpty()) "OK ($passo passi). Risposta trovata: $risposta"
                else "OK: compito completato in $passo passi."
                "impossibile" -> return "NON RIUSCITO: $motivo"
                "rispondi" -> {
                    risposta = azione.optString("testo")
                    storia.add("rispondi: $risposta")
                    continue
                }
            }
            if (fermato()) return "FERMATO dall'utente dopo ${passo - 1} passi."
            val esito = esegui(servizio, azione, elementi)
            storia.add("$tipo ${azione.optInt("indice", -1).takeIf { it >= 0 }?.let { "#$it " } ?: ""}" +
                (azione.optString("testo").takeIf { it.isNotEmpty() }?.let { "\"$it\" " } ?: "") +
                (azione.optString("direzione").takeIf { it.isNotEmpty() }?.let { "$it " } ?: "") +
                "-> $esito. ($motivo)")
        }
        return if (risposta.isNotEmpty()) "INCOMPLETO dopo $maxPassi passi. Trovato: $risposta"
        else "NON RIUSCITO: non completato in $maxPassi passi."
    }

    private fun esegui(servizio: ServizioAccessibilita, azione: JSONObject, elementi: List<Elemento>): String {
        val e = elementi.getOrNull(azione.optInt("indice", -1))
        return when (azione.optString("azione")) {
            "tocca" -> if (e == null) "indice non valido" else esito(servizio.clicca(e))
            "tocca_lungo" -> if (e == null) "indice non valido" else esito(servizio.clicca(e, lungo = true))
            "scrivi" -> {
                if (e != null && !e.modificabile) servizio.clicca(e)
                esito(servizio.scrivi(azione.optString("testo"), e?.takeIf { it.modificabile }))
            }
            "invio" -> esito(servizio.invio())
            "scorri" -> esito(servizio.scorri(azione.optString("direzione", "giu"), e))
            "indietro" -> esito(servizio.indietro())
            "home" -> esito(servizio.home())
            "apri_app" -> {
                val pacchetto = Applicazioni.trova(context, azione.optString("nome"))
                if (pacchetto == null) "app non trovata" else esito(Applicazioni.apri(servizio, pacchetto))
            }
            "attendi" -> {
                Thread.sleep(2_000)
                "ok"
            }
            else -> "azione sconosciuta"
        }
    }

    private fun esito(ok: Boolean) = if (ok) "ok" else "non riuscito"

    companion object {
        private const val TAG = "Assistente"
        const val SERVIZIO_SPENTO =
            "ERRORE: il servizio di accessibilità dell'Assistente è spento. Va attivato in" +
                " Impostazioni, Accessibilità, Assistente."

        private val ISTRUZIONI = """
Sei un agente che usa un telefono Android al posto di una persona non vedente.
A ogni passo ricevi l'obiettivo, le azioni già fatte, lo screenshot e l'elenco
numerato degli elementi sullo schermo. Scegli UNA sola azione.

Rispondi così: una riga "Ragionamento: ..." breve, poi una riga "Azione: " seguita
da un oggetto JSON tra queste possibilità:
{"azione":"tocca","indice":N,"motivo":"..."}
{"azione":"tocca_lungo","indice":N,"motivo":"..."}
{"azione":"scrivi","indice":N,"testo":"...","motivo":"..."}   (sostituisce il testo del campo N)
{"azione":"invio","motivo":"..."}   (tasto Invio/Cerca della tastiera)
{"azione":"scorri","direzione":"giu|su|destra|sinistra","indice":N,"motivo":"..."}  (indice facoltativo)
{"azione":"indietro","motivo":"..."}
{"azione":"home","motivo":"..."}
{"azione":"apri_app","nome":"WhatsApp","motivo":"..."}
{"azione":"attendi","motivo":"..."}
{"azione":"rispondi","testo":"...","motivo":"..."}  (l'informazione chiesta dall'utente, prima di "fatto")
{"azione":"fatto","motivo":"..."}
{"azione":"impossibile","motivo":"..."}

Regole:
- Per aprire un'app usa apri_app, è più veloce che cercarla.
- Per scrivere usa scrivi sul campo giusto: accenti e simboli funzionano.
- Se l'obiettivo è una domanda, prima "rispondi" con l'informazione, poi "fatto".
- Controlla dallo schermo che l'azione precedente abbia funzionato; se no, prova un'altra strada.
- Non chiedere conferme all'utente e non fare nulla che non sia nell'obiettivo.
- Quando l'obiettivo è raggiunto, rispondi "fatto".
""".trim()

        /** Elementi da mostrare al modello: quelli con testo o con cui si può interagire. */
        fun utili(tutti: List<Elemento>): List<Elemento> =
            tutti.filter {
                it.bordi.width() > 0 && it.bordi.height() > 0 &&
                    (it.testo.isNotBlank() || it.descrizione.isNotBlank() || it.cliccabile ||
                        it.modificabile || it.scorrevole || it.spuntabile)
            }.take(150)

        fun descrivi(elementi: List<Elemento>): String = buildString {
            elementi.forEachIndexed { i, e ->
                append(i).append(": ").append(e.classe.ifEmpty { "View" })
                if (e.testo.isNotBlank()) append(" testo=\"").append(e.testo.take(120)).append('"')
                if (e.descrizione.isNotBlank()) append(" descr=\"").append(e.descrizione.take(120)).append('"')
                if (e.id.isNotBlank()) append(" id=").append(e.id)
                val proprieta = listOfNotNull(
                    "cliccabile".takeIf { e.cliccabile },
                    "campo".takeIf { e.modificabile },
                    "scorrevole".takeIf { e.scorrevole },
                    (if (e.spuntato) "attivo" else "spento").takeIf { e.spuntabile },
                    "disabilitato".takeIf { !e.attivo },
                )
                if (proprieta.isNotEmpty()) append(" [").append(proprieta.joinToString(",")).append(']')
                append(" @").append(e.bordi.centerX()).append(',').append(e.bordi.centerY())
                append('\n')
            }
        }

        /** L'ultimo oggetto JSON con "azione" nel testo del modello. */
        fun estraiAzione(testo: String): JSONObject? {
            var fine = testo.lastIndexOf('}')
            while (fine >= 0) {
                var profondita = 0
                var i = fine
                while (i >= 0) {
                    when (testo[i]) {
                        '}' -> profondita++
                        '{' -> {
                            profondita--
                            if (profondita == 0) break
                        }
                    }
                    i--
                }
                if (i < 0) return null
                try {
                    val oggetto = JSONObject(testo.substring(i, fine + 1))
                    if (oggetto.has("azione")) return oggetto
                } catch (e: Exception) {
                    // Non era JSON: prova il precedente.
                }
                fine = testo.lastIndexOf('}', i - 1)
            }
            return null
        }
    }
}
