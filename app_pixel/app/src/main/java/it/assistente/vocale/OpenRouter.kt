package it.assistente.vocale

import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class ErroreOpenRouter(messaggio: String) : IOException(messaggio)

/**
 * Chiamate al modello su OpenRouter (API compatibile con OpenAI), direttamente
 * dal telefono: niente Mac, niente server.
 */
class OpenRouter(
    private val chiave: String,
    val modello: String,
    private val ragionamento: String = "low",
    private val tentativi: Int = 3,
    private val timeoutMs: Int = 60_000,
) {

    /** Restituisce il messaggio di risposta (oggetto "message" stile OpenAI). */
    fun chat(
        messaggi: JSONArray,
        strumenti: JSONArray? = null,
        maxToken: Int = 4000,
    ): JSONObject {
        if (chiave.isBlank()) throw ErroreOpenRouter("manca la chiave OpenRouter")
        val corpo = JSONObject().apply {
            put("model", modello)
            put("messages", messaggi)
            put("temperature", 0.0)
            put("max_tokens", maxToken)
            // Meno ragionamento = risposta più rapida. Ignorato dagli altri modelli.
            put("reasoning", JSONObject().put("effort", ragionamento))
            if (strumenti != null && strumenti.length() > 0) put("tools", strumenti)
        }
        var attesa = 1_500L
        var ultimoErrore = ""
        repeat(tentativi.coerceAtLeast(1)) {
            try {
                val (codice, testo) = invia(corpo)
                val dati = try {
                    JSONObject(testo)
                } catch (e: Exception) {
                    JSONObject().put("error", testo.take(300))
                }
                val scelte = dati.optJSONArray("choices")
                if (codice == 200 && scelte != null && scelte.length() > 0) {
                    return scelte.getJSONObject(0).getJSONObject("message")
                }
                ultimoErrore = dati.opt("error")?.toString() ?: "HTTP $codice"
                if (codice == 401 || codice == 402 || codice == 403) {
                    throw ErroreOpenRouter(ultimoErrore)
                }
                val minuscolo = ultimoErrore.lowercase()
                if (codice == 400 && corpo.has("reasoning") &&
                    ("reasoning" in minuscolo || "effort" in minuscolo || "thinking" in minuscolo)
                ) {
                    // Il modello non accetta questo livello di ragionamento.
                    corpo.remove("reasoning")
                    return@repeat
                }
            } catch (e: ErroreOpenRouter) {
                throw e
            } catch (e: IOException) {
                ultimoErrore = e.toString()
            }
            Log.w(TAG, "OpenRouter: $ultimoErrore. Riprovo tra ${attesa}ms")
            Thread.sleep(attesa)
            attesa *= 2
        }
        throw ErroreOpenRouter(ultimoErrore)
    }

    private fun invia(corpo: JSONObject): Pair<Int, String> {
        val connessione = URL(URL_CHAT).openConnection() as HttpURLConnection
        try {
            connessione.requestMethod = "POST"
            connessione.doOutput = true
            connessione.connectTimeout = 10_000
            connessione.readTimeout = timeoutMs
            connessione.setRequestProperty("Authorization", "Bearer $chiave")
            connessione.setRequestProperty("Content-Type", "application/json")
            connessione.setRequestProperty("X-Title", "Assistente vocale")
            val byte = corpo.toString().toByteArray(Charsets.UTF_8)
            connessione.setFixedLengthStreamingMode(byte.size)
            connessione.outputStream.use { it.write(byte) }
            val codice = connessione.responseCode
            val flusso = if (codice in 200..299) connessione.inputStream else connessione.errorStream
            val testo = flusso?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return codice to testo
        } finally {
            connessione.disconnect()
        }
    }

    companion object {
        private const val TAG = "Assistente"
        private const val URL_CHAT = "https://openrouter.ai/api/v1/chat/completions"

        fun testo(testo: String): JSONObject =
            JSONObject().put("type", "text").put("text", testo)

        fun audio(wav: ByteArray): JSONObject =
            JSONObject().put("type", "input_audio").put(
                "input_audio",
                JSONObject()
                    .put("data", Base64.encodeToString(wav, Base64.NO_WRAP))
                    .put("format", "wav"),
            )

        fun immagine(jpeg: ByteArray): JSONObject =
            JSONObject().put("type", "image_url").put(
                "image_url",
                JSONObject().put(
                    "url", "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP)
                ),
            )

        fun messaggio(ruolo: String, contenuto: Any): JSONObject =
            JSONObject().put("role", ruolo).put("content", contenuto)
    }
}
