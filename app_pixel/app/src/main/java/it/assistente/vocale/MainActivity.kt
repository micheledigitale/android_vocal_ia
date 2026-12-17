package it.assistente.vocale

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Una sola schermata: un pulsante enorme. Tutto avviene sul telefono:
 * l'audio va direttamente a OpenRouter, gli strumenti usano le API di Android.
 *
 * Senza TalkBack: tieni premuto mentre parli, al rilascio parte il comando.
 * Con TalkBack: tocca due volte per iniziare, tocca due volte per finire.
 * Mentre l'assistente lavora il pulsante diventa rosso: toccalo (con TalkBack
 * doppio tocco) per fermarlo se va in loop o sbaglia.
 */
class MainActivity : Activity(), TextToSpeech.OnInitListener {

    private enum class Stato { PRONTO, ASCOLTO, LAVORO }

    private val registratore = Registratore()
    private lateinit var impostazioni: Impostazioni
    private lateinit var cervello: Cervello
    // Più thread: dopo uno Stop si può dare un nuovo comando subito.
    private val esecutore = Executors.newCachedThreadPool()
    // Cresce a ogni comando e a ogni Stop: le risposte di un comando fermato
    // arrivano tardi e vanno ignorate.
    @Volatile private var generazione = 0
    @Volatile private var ultimaVoce = 0L
    private val principale = Handler(Looper.getMainLooper())
    private var voce: TextToSpeech? = null
    private var vocePronta = false
    private var toni: ToneGenerator? = null
    private var stato = Stato.PRONTO

    private lateinit var pulsante: TextView
    private lateinit var risposta: TextView
    private lateinit var accessibilita: AccessibilityManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        accessibilita = getSystemService(AccessibilityManager::class.java)
        impostazioni = Impostazioni(this)
        cervello = Cervello(
            applicationContext, impostazioni,
            annuncia = { frase -> annuncia(frase) },
            togliAssistente = { togliAssistente() },
        )
        voce = TextToSpeech(this, this)
        toni = try {
            ToneGenerator(AudioManager.STREAM_MUSIC, 80)
        } catch (e: RuntimeException) {
            null
        }
        setContentView(costruisciInterfaccia())
        aggiorna(Stato.PRONTO)
        chiediPermessi()
    }

    override fun onResume() {
        super.onResume()
        if (impostazioni.chiave.isBlank()) {
            risposta.text = getString(R.string.manca_chiave)
        } else if (ServizioAccessibilita.istanza == null && risposta.text.isNullOrBlank()) {
            risposta.text = getString(R.string.servizio_spento)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        voce?.shutdown()
        toni?.release()
        esecutore.shutdownNow()
    }

    /**
     * Indietro non chiude l'app ma la manda dietro: così l'assistente può
     * guardare lo schermo sotto mentre finisce il lavoro.
     */
    @Deprecated("Gestione classica del tasto Indietro")
    override fun onBackPressed() {
        moveTaskToBack(true)
    }

    override fun onInit(esito: Int) {
        if (esito == TextToSpeech.SUCCESS) {
            voce?.language = Locale.ITALIAN
            vocePronta = true
        }
    }

    // --- Interfaccia ------------------------------------------------------

    @SuppressLint("ClickableViewAccessibility")
    private fun costruisciInterfaccia(): View {
        val margine = dp(16)
        pulsante = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 36f)
            setTextColor(Color.BLACK)
            setPadding(margine, margine, margine, margine)
            isClickable = true
            isFocusable = true
            setOnTouchListener { v, evento -> tocco(v, evento) }
            setOnClickListener { clicConTalkBack() }
        }
        risposta = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(Color.WHITE)
            setPadding(margine, margine, margine, margine)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val impostazioniPulsante = TextView(this).apply {
            text = getString(R.string.impostazioni)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(Color.rgb(180, 180, 180))
            setPadding(margine, margine / 2, margine, margine / 2)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setOnClickListener {
                startActivity(Intent(this@MainActivity, ImpostazioniActivity::class.java))
            }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(margine, margine * 2, margine, margine)
            addView(
                pulsante,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                    .apply { bottomMargin = margine },
            )
            addView(
                risposta,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                impostazioniPulsante,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }

    private fun aggiorna(nuovo: Stato) {
        stato = nuovo
        val talkBack = accessibilita.isTouchExplorationEnabled
        val (testo, colore) = when (nuovo) {
            Stato.PRONTO -> getString(
                if (talkBack) R.string.pulsante_pronto_talkback else R.string.pulsante_pronto
            ) to Color.rgb(255, 214, 0)
            Stato.ASCOLTO -> getString(
                if (talkBack) R.string.pulsante_ascolto_talkback else R.string.pulsante_ascolto
            ) to Color.rgb(255, 82, 82)
            Stato.LAVORO -> getString(
                if (talkBack) R.string.pulsante_lavoro_talkback else R.string.pulsante_lavoro
            ) to Color.rgb(211, 47, 47)
        }
        pulsante.text = testo
        pulsante.contentDescription = testo
        pulsante.setBackgroundColor(colore)
    }

    private fun dp(valore: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, valore.toFloat(), resources.displayMetrics
        ).toInt()

    // --- Gesti ------------------------------------------------------------

    private fun tocco(v: View, evento: MotionEvent): Boolean {
        // Con TalkBack attivo i tocchi passano dal clic (doppio tocco).
        if (accessibilita.isTouchExplorationEnabled) return false
        if (stato == Stato.LAVORO) {
            // Mentre lavora, il pulsante è lo Stop.
            if (evento.actionMasked == MotionEvent.ACTION_UP) {
                v.performClick()
                ferma(v)
            }
            return true
        }
        when (evento.actionMasked) {
            MotionEvent.ACTION_DOWN -> iniziaAscolto(v)
            MotionEvent.ACTION_UP -> {
                v.performClick()
                fineAscolto(v)
            }
            MotionEvent.ACTION_CANCEL -> fineAscolto(v)
        }
        return true
    }

    private fun clicConTalkBack() {
        if (!accessibilita.isTouchExplorationEnabled) return
        when (stato) {
            Stato.PRONTO -> iniziaAscolto(pulsante)
            Stato.ASCOLTO -> fineAscolto(pulsante)
            Stato.LAVORO -> ferma(pulsante)
        }
    }

    private fun iniziaAscolto(v: View) {
        if (stato != Stato.PRONTO) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            parla(getString(R.string.permesso_microfono))
            chiediPermessi()
            return
        }
        voce?.stop()
        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        toni?.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
        // Aspetta la fine del bip, altrimenti finisce nella registrazione.
        principale.postDelayed({ if (stato == Stato.ASCOLTO) registratore.avvia() }, 150)
        aggiorna(Stato.ASCOLTO)
    }

    private fun fineAscolto(v: View) {
        if (stato != Stato.ASCOLTO) return
        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        toni?.startTone(ToneGenerator.TONE_PROP_ACK, 120)
        aggiorna(Stato.LAVORO)
        val mia = ++generazione
        esecutore.execute {
            val wav = registratore.ferma()
            val frase = if (registratore.durataSecondi(wav) < 0.4) {
                getString(R.string.audio_troppo_corto)
            } else {
                avviaPromemoria(mia)
                cervello.rispondi(wav = wav)
            }
            principale.post {
                // Comando fermato con lo Stop: "Fermato" è già stato detto.
                if (generazione != mia) return@post
                risposta.text = frase
                aggiorna(Stato.PRONTO)
                parla(frase, accoda = true)
            }
        }
    }

    /** Pulsante Stop: dice subito "Fermato" e torna pronto. */
    private fun ferma(v: View) {
        if (stato != Stato.LAVORO) return
        generazione++
        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        toni?.startTone(ToneGenerator.TONE_PROP_NACK, 200)
        voce?.stop()
        cervello.ferma()
        val frase = getString(R.string.fermato)
        risposta.text = frase
        aggiorna(Stato.PRONTO)
        parla(frase)
    }

    /** Avvisi dal cervello mentre lavora ("Apro la rubrica"). */
    private fun annuncia(frase: String) {
        val mia = generazione
        ultimaVoce = System.currentTimeMillis()
        principale.post {
            if (stato == Stato.LAVORO && generazione == mia) parla(frase, accoda = true)
        }
    }

    /**
     * Dice "Ok" se la risposta tarda e, se resta zitto a lungo, "Sto ancora
     * lavorando".
     */
    private fun avviaPromemoria(mia: Int) {
        ultimaVoce = 0L
        val inizio = System.currentTimeMillis()
        principale.postDelayed(object : Runnable {
            override fun run() {
                if (stato != Stato.LAVORO || generazione != mia) return
                val adesso = System.currentTimeMillis()
                when {
                    ultimaVoce == 0L && adesso - inizio >= 1_200 -> {
                        ultimaVoce = adesso
                        parla(getString(R.string.ok), accoda = true)
                    }
                    ultimaVoce != 0L && adesso - ultimaVoce > 15_000 -> {
                        ultimaVoce = adesso
                        parla(getString(R.string.ancora_al_lavoro), accoda = true)
                    }
                }
                principale.postDelayed(this, 600)
            }
        }, 1_200)
    }

    /**
     * Prima di guardare lo schermo: manda dietro l'app col pulsante, così si
     * vede la Home o l'app che era aperta sotto.
     */
    private fun togliAssistente() {
        val fatto = CountDownLatch(1)
        principale.post {
            moveTaskToBack(true)
            fatto.countDown()
        }
        fatto.await(2, TimeUnit.SECONDS)
        Thread.sleep(700)
    }

    // --- Voce e permessi --------------------------------------------------

    private fun parla(frase: String, accoda: Boolean = false) {
        if (vocePronta) {
            val modo = if (accoda) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH
            voce?.speak(frase, modo, null, "risposta")
        } else {
            pulsante.announceForAccessibility(frase)
        }
    }

    private fun chiediPermessi() {
        val mancanti = PERMESSI.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (mancanti.isNotEmpty()) requestPermissions(mancanti.toTypedArray(), 1)
    }

    companion object {
        val PERMESSI = listOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_SMS,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.WRITE_CONTACTS,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.WRITE_CALENDAR,
        )
    }
}
