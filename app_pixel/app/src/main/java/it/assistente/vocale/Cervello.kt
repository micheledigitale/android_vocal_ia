package it.assistente.vocale

import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Il cervello dell'assistente, tutto sul telefono: manda l'audio al modello,
 * esegue gli strumenti che sceglie e restituisce la frase da leggere.
 */
class Cervello(
    private val context: Context,
    private val impostazioni: Impostazioni,
    /** Frasi brevi da dire mentre lavora ("Apro la rubrica"). */
    private val annuncia: (String) -> Unit,
    /** Manda dietro l'app col pulsante, per guardare lo schermo sotto. */
    togliAssistente: () -> Unit,
) {
    private val fermo = AtomicBoolean(false)
    private val turni = mutableListOf<List<JSONObject>>()
    private var ultimoComando = 0L

    private fun smistatore() =
        OpenRouter(impostazioni.chiave, impostazioni.modello, impostazioni.ragionamento)

    private fun esperto() = OpenRouter(impostazioni.chiave, impostazioni.modelloSchermo, "low")

    private val strumenti = Strumenti(
        context,
        agente = { obiettivo ->
            AgenteSchermo(context, esperto(), impostazioni.maxPassiSchermo) { fermo.get() }.esegui(obiettivo)
        },
        descrittore = { domanda -> descriviSchermo(domanda) },
        annuncia = annuncia,
        togliAssistente = togliAssistente,
    )

    /** Pulsante Stop: dopo l'azione in corso non ne parte nessun'altra. */
    fun ferma() {
        Log.i(TAG, "Stop richiesto dall'utente.")
        fermo.set(true)
    }

    @Synchronized
    fun rispondi(wav: ByteArray? = null, testo: String? = null): String {
        fermo.set(false)
        val inizio = SystemClock.elapsedRealtime()
        val tempi = linkedMapOf<String, Long>()
        val frase = try {
            elabora(wav, testo, tempi)
        } catch (e: Exception) {
            Log.e(TAG, "Errore", e)
            "Si è verificato un errore. Riprova."
        }
        tempi["totale"] = SystemClock.elapsedRealtime() - inizio
        Log.i(TAG, "Tempi: " + tempi.entries.joinToString(", ") { "${it.key} ${it.value / 1000.0}s" })
        return frase
    }

    private fun <T> misura(tempi: MutableMap<String, Long>, nome: String, azione: () -> T): T {
        val inizio = SystemClock.elapsedRealtime()
        try {
            return azione()
        } finally {
            tempi[nome] = (tempi[nome] ?: 0L) + SystemClock.elapsedRealtime() - inizio
        }
    }

    private fun elabora(wav: ByteArray?, testo: String?, tempi: MutableMap<String, Long>): String {
        if (impostazioni.chiave.isBlank()) {
            return "Manca la chiave di OpenRouter. Inseriscila nelle impostazioni dell'app."
        }
        val adesso = System.currentTimeMillis()
        if (adesso - ultimoComando > DURATA_MEMORIA_MS) turni.clear()
        ultimoComando = adesso

        val (contenuto, ricordo) = if (wav != null) {
            JSONArray().put(OpenRouter.testo("Comando vocale dell'utente:")).put(OpenRouter.audio(wav)) to
                OpenRouter.messaggio("user", "(comando vocale)")
        } else {
            (testo ?: "") to OpenRouter.messaggio("user", testo ?: "")
        }
        val messaggi = JSONArray().put(sistema())
        turni.flatten().forEach { messaggi.put(it) }
        messaggi.put(OpenRouter.messaggio("user", contenuto))
        val nuovi = mutableListOf(ricordo)
        val client = smistatore()

        fun ricorda(finale: String): String {
            nuovi.add(OpenRouter.messaggio("assistant", finale))
            turni.add(nuovi)
            while (turni.size > 4) turni.removeAt(0)
            return finale
        }

        fun fermato(): Boolean {
            if (!fermo.get()) return false
            turni.clear() // Non riprendere il lavoro interrotto al comando dopo.
            return true
        }

        for (giro in 1..MAX_GIRI) {
            if (fermato()) return FERMATO
            val risposta = try {
                misura(tempi, "modello $giro") { client.chat(messaggi, Strumenti.DEFINIZIONI) }
            } catch (e: ErroreOpenRouter) {
                Log.e(TAG, "OpenRouter non risponde", e)
                val m = e.message.orEmpty().lowercase()
                return if ("401" in m || "auth" in m || "key" in m) {
                    "La chiave di OpenRouter non è valida. Controllala nelle impostazioni dell'app."
                } else {
                    "Non riesco a contattare il servizio. Controlla la connessione e riprova."
                }
            }
            val chiamate = risposta.optJSONArray("tool_calls")
            if (chiamate == null || chiamate.length() == 0) {
                val finale = risposta.optString("content").trim().ifEmpty { "Fatto." }
                return ricorda(finale)
            }
            val messaggioAssistente = JSONObject()
                .put("role", "assistant")
                .put("content", risposta.optString("content"))
                .put("tool_calls", chiamate)
            messaggi.put(messaggioAssistente)
            nuovi.add(messaggioAssistente)
            val esiti = mutableListOf<Esito>()
            for (i in 0 until chiamate.length()) {
                if (fermato()) return FERMATO
                val chiamata = chiamate.getJSONObject(i)
                val funzione = chiamata.optJSONObject("function") ?: JSONObject()
                val nome = funzione.optString("name")
                val argomenti = try {
                    JSONObject(funzione.optString("arguments").ifBlank { "{}" })
                } catch (e: Exception) {
                    JSONObject()
                }
                Log.i(TAG, "Strumento $nome $argomenti")
                val esito = misura(tempi, nome) { strumenti.esegui(nome, argomenti) }
                Log.i(TAG, " -> ${esito.testo}")
                esiti.add(esito)
                val rispostaStrumento = JSONObject()
                    .put("role", "tool")
                    .put("tool_call_id", chiamata.optString("id", nome))
                    .put("name", nome)
                    .put("content", esito.testo)
                messaggi.put(rispostaStrumento)
                nuovi.add(rispostaStrumento)
            }
            if (fermato()) return FERMATO
            // Azioni dirette riuscite: la frase è già pronta, niente seconda
            // chiamata al modello (si risparmiano 1-3 secondi).
            if (esiti.all { it.parlato != null }) {
                return ricorda(esiti.joinToString(" ") { it.parlato!! })
            }
        }
        turni.clear()
        return "Non sono riuscito a finire. Prova a dirlo in un altro modo."
    }

    private fun sistema(): JSONObject {
        val adesso = Date()
        val istruzioni = ISTRUZIONI
            .replace("{ora}", SimpleDateFormat("HH:mm", Locale.ITALY).format(adesso))
            .replace("{giorno}", SimpleDateFormat("EEEE", Locale.ITALY).format(adesso))
            .replace("{data}", SimpleDateFormat("yyyy-MM-dd", Locale.ITALY).format(adesso))
        return OpenRouter.messaggio("system", istruzioni)
    }

    /** Descrive lo schermo a voce: screenshot e testi visibili al modello esperto. */
    private fun descriviSchermo(domanda: String): String {
        val servizio = ServizioAccessibilita.istanza ?: return AgenteSchermo.SERVIZIO_SPENTO
        Thread.sleep(800)
        val testi = servizio.elementi()
            .mapNotNull { e -> e.testo.ifBlank { e.descrizione }.takeIf { it.isNotBlank() } }
            .take(80)
        val richiesta = "Descrivi in italiano, in massimo tre frasi, cosa mostra questo schermo di" +
            " telefono a una persona non vedente: app aperta, contenuto principale e azioni possibili. " +
            (if (domanda.isNotBlank()) "Domanda dell'utente: $domanda. " else "") +
            "Testi sullo schermo: " + testi.joinToString(" | ")
        val contenuto = JSONArray().put(OpenRouter.testo(richiesta))
        servizio.screenshot()?.let { contenuto.put(OpenRouter.immagine(it)) }
        return try {
            esperto().chat(JSONArray().put(OpenRouter.messaggio("user", contenuto)), maxToken = 800)
                .optString("content").ifBlank { "Non riesco a descrivere lo schermo." }
        } catch (e: ErroreOpenRouter) {
            "ERRORE: il modello non risponde."
        }
    }

    companion object {
        private const val TAG = "Assistente"
        const val FERMATO = "Fermato."
        private const val DURATA_MEMORIA_MS = 180_000L
        private const val MAX_GIRI = 8

        private val ISTRUZIONI = """
Sei un assistente vocale in italiano che comanda il telefono Android dell'utente. L'utente può essere una persona non vedente o con una disabilità grave: non vede lo schermo e non può toccarlo.

Regole:
- Agisci subito con gli strumenti. Non chiedere mai conferma prima di inviare messaggi, chiamare o cambiare impostazioni.
- Chiedi chiarimenti solo se uno strumento risponde AMBIGUO o NON TROVATO, o se manca un'informazione indispensabile (es. il testo del messaggio).
- Scrivi il testo dei messaggi esattamente come lo detta l'utente, con punteggiatura corretta.
- La risposta finale viene letta ad alta voce: una o due frasi brevi, naturali, senza elenchi, simboli, emoji o markdown. Dì sempre l'esito reale dell'azione così come lo riporta lo strumento; non inventare mai.
- Se uno strumento risponde ERRORE per un permesso mancante, dillo all'utente in parole semplici.
- SMS e notifiche: se l'utente dice "leggi" (o chiede cosa dicono) usa modalita "leggi": il testo verrà letto parola per parola. Usa "riassumi" solo se chiede un riassunto; allora riassumi tu: chi, cosa, quando.
- Per Gmail, WhatsApp e ciò che non ha uno strumento diretto usa usa_schermo con un obiettivo completo e preciso.
- Se l'audio non si capisce, chiedi di ripetere.

Ora sono le {ora} di {giorno} {data}.
""".trim()
    }
}
