package it.assistente.vocale

import android.content.Context
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class Contatto(val nome: String, val numero: String)

data class Sms(val mittente: String, val testo: String, val quando: String)

data class Chiamata(val chi: String, val tipo: String, val quando: String)

class EsitoRicerca(val trovato: Contatto? = null, val candidati: List<Contatto> = emptyList()) {
    val ambiguo: Boolean get() = trovato == null && candidati.size > 1
}

/**
 * Contatti, SMS e registro chiamate letti direttamente dal telefono (content
 * provider di Android), più la ricerca dei nomi "a orecchio".
 */
object Rubrica {

    // --- Numeri ------------------------------------------------------------

    fun normalizzaNumero(numero: String): String {
        val n = numero.trim()
        return (if (n.startsWith("+")) "+" else "") + n.filter { it.isDigit() }
    }

    /** Confronta due numeri ignorando prefisso internazionale e spazi. */
    fun stessoNumero(a: String, b: String): Boolean {
        val ca = a.filter { it.isDigit() }
        val cb = b.filter { it.isDigit() }
        if (ca.isEmpty() || cb.isEmpty()) return false
        val n = minOf(ca.length, cb.length, 9)
        return ca.takeLast(n) == cb.takeLast(n)
    }

    fun sembraNumero(testo: String): Boolean =
        Regex("[+\\d][\\d\\s\\-./()]{4,}").matches(testo.trim())

    fun nomeDaNumero(numero: String, contatti: List<Contatto>): String? =
        contatti.firstOrNull { stessoNumero(numero, it.numero) }?.nome

    // --- Lettura -----------------------------------------------------------

    fun leggiContatti(context: Context): List<Contatto> {
        val contatti = mutableListOf<Contatto>()
        val visti = mutableSetOf<Pair<String, String>>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            ),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val nome = c.getString(0)?.trim().orEmpty()
                val numero = c.getString(1)?.trim().orEmpty()
                if (nome.isEmpty() || numero.isEmpty()) continue
                val chiave = nome.lowercase() to normalizzaNumero(numero).takeLast(9)
                if (visti.add(chiave)) contatti.add(Contatto(nome, numero))
            }
        }
        return contatti
    }

    fun leggiSms(
        context: Context,
        contatti: List<Contatto>,
        quanti: Int,
        inviati: Boolean = false,
    ): List<Sms> {
        val uri = if (inviati) Telephony.Sms.Sent.CONTENT_URI else Telephony.Sms.Inbox.CONTENT_URI
        val risultato = mutableListOf<Sms>()
        context.contentResolver.query(
            uri,
            arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
            null, null, "${Telephony.Sms.DATE} DESC",
        )?.use { c ->
            while (c.moveToNext() && risultato.size < quanti) {
                val indirizzo = c.getString(0).orEmpty()
                risultato.add(
                    Sms(
                        nomeDaNumero(indirizzo, contatti) ?: indirizzo,
                        c.getString(1).orEmpty(),
                        data(c.getLong(2)),
                    )
                )
            }
        }
        return risultato
    }

    fun leggiChiamate(context: Context, contatti: List<Contatto>, quante: Int): List<Chiamata> {
        val risultato = mutableListOf<Chiamata>()
        context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(
                CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE,
                CallLog.Calls.CACHED_NAME,
            ),
            null, null, "${CallLog.Calls.DATE} DESC",
        )?.use { c ->
            while (c.moveToNext() && risultato.size < quante) {
                val numero = c.getString(0).orEmpty()
                val nome = c.getString(3)?.takeIf { it.isNotBlank() }
                    ?: nomeDaNumero(numero, contatti)
                    ?: numero.ifBlank { "Numero privato" }
                val tipo = when (c.getInt(1)) {
                    CallLog.Calls.INCOMING_TYPE -> "ricevuta"
                    CallLog.Calls.OUTGOING_TYPE -> "fatta"
                    CallLog.Calls.MISSED_TYPE -> "persa"
                    CallLog.Calls.REJECTED_TYPE -> "rifiutata"
                    else -> "altro"
                }
                risultato.add(Chiamata(nome, tipo, data(c.getLong(2))))
            }
        }
        return risultato
    }

    private fun data(ms: Long): String =
        SimpleDateFormat("dd/MM HH:mm", Locale.ITALY).format(Date(ms))

    /** "12/11 10:32" -> "oggi alle 10:32" / "ieri alle ..." / "il 10/11 alle ...". */
    fun quando(quando: String, adesso: Calendar = Calendar.getInstance()): String {
        val m = Regex("(\\d{2})/(\\d{2}) (\\d{2}:\\d{2})").matchEntire(quando) ?: return quando
        val (g, mese, ora) = m.destructured
        val giorno = Calendar.getInstance().apply {
            clear()
            set(adesso.get(Calendar.YEAR), mese.toInt() - 1, g.toInt())
        }
        val oggi = Calendar.getInstance().apply {
            clear()
            set(adesso.get(Calendar.YEAR), adesso.get(Calendar.MONTH), adesso.get(Calendar.DAY_OF_MONTH))
        }
        if (giorno.after(oggi)) giorno.add(Calendar.YEAR, -1) // A gennaio, un messaggio di dicembre.
        val ieri = (oggi.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, -1) }
        return when {
            giorno == oggi -> "oggi alle $ora"
            giorno == ieri -> "ieri alle $ora"
            else -> "il ${g.toInt()}/${mese.toInt()} alle $ora"
        }
    }

    // --- Ricerca per nome --------------------------------------------------

    /**
     * Trova il contatto più simile a `nome`. Se più persone diverse sono
     * ugualmente probabili (es. due "Mario"), restituisce i candidati.
     */
    fun cercaContatto(nome: String, contatti: List<Contatto>, soglia: Int = 80): EsitoRicerca {
        val richiesta = nome.trim().lowercase()
        if (richiesta.isEmpty()) return EsitoRicerca()
        val buoni = contatti.map { c ->
            val nomeC = c.nome.lowercase()
            val punteggio = if (nomeC == richiesta) 101
            else maxOf(tokenSetRatio(richiesta, nomeC), ratio(richiesta, nomeC))
            punteggio to c
        }.filter { it.first >= soglia }.sortedByDescending { it.first }
        if (buoni.isEmpty()) return EsitoRicerca()
        val migliore = buoni.first().first
        val vicini = mutableListOf<Contatto>()
        val nomiVisti = mutableSetOf<String>()
        for ((p, c) in buoni) {
            if (p >= migliore - 5 && nomiVisti.add(c.nome.lowercase())) vicini.add(c)
        }
        return if (vicini.size == 1) EsitoRicerca(vicini[0], vicini)
        else EsitoRicerca(candidati = vicini.take(5))
    }

    private fun pulisci(s: String): String =
        s.lowercase().map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("").trim()

    /** Somiglianza 0-100 come `fuzz.ratio` (distanza con inserimenti e cancellazioni). */
    fun ratio(a: String, b: String): Int {
        if (a.isEmpty() && b.isEmpty()) return 100
        if (a.isEmpty() || b.isEmpty()) return 0
        val lcs = lcs(a, b)
        return Math.round(200.0 * lcs / (a.length + b.length)).toInt()
    }

    /** Come `fuzz.token_set_ratio`: ignora ordine e parole in più. */
    fun tokenSetRatio(a: String, b: String): Int {
        val ta = pulisci(a).split(Regex("\\s+")).filter { it.isNotEmpty() }.toSortedSet()
        val tb = pulisci(b).split(Regex("\\s+")).filter { it.isNotEmpty() }.toSortedSet()
        if (ta.isEmpty() || tb.isEmpty()) return 0
        val comuni = ta.intersect(tb).sorted().joinToString(" ")
        val soloA = (ta - tb).sorted().joinToString(" ")
        val soloB = (tb - ta).sorted().joinToString(" ")
        val t1 = listOf(comuni, soloA).filter { it.isNotEmpty() }.joinToString(" ")
        val t2 = listOf(comuni, soloB).filter { it.isNotEmpty() }.joinToString(" ")
        var migliore = ratio(t1, t2)
        if (comuni.isNotEmpty()) {
            migliore = maxOf(migliore, ratio(comuni, t1), ratio(comuni, t2))
        }
        return migliore
    }

    private fun lcs(a: String, b: String): Int {
        var precedente = IntArray(b.length + 1)
        var corrente = IntArray(b.length + 1)
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                corrente[j] = if (a[i - 1] == b[j - 1]) precedente[j - 1] + 1
                else maxOf(precedente[j], corrente[j - 1])
            }
            val t = precedente
            precedente = corrente
            corrente = t
        }
        return precedente[b.length]
    }
}
