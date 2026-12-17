package it.assistente.vocale

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Un elemento visibile sullo schermo, come lo vede il servizio. */
class Elemento(
    val nodo: AccessibilityNodeInfo,
    val testo: String,
    val descrizione: String,
    val id: String,
    val classe: String,
    val pacchetto: String,
    val bordi: Rect,
    val cliccabile: Boolean,
    val modificabile: Boolean,
    val scorrevole: Boolean,
    val spuntabile: Boolean,
    val spuntato: Boolean,
    val attivo: Boolean,
) {
    /** Testo, descrizione e id insieme, per cercare un pulsante per nome. */
    val etichetta: String
        get() = listOf(descrizione, id, testo).filter { it.isNotEmpty() }.joinToString(" ").lowercase()
}

/**
 * Servizio di accessibilità (come TalkBack): vede i pulsanti e i campi sullo
 * schermo, tocca, scorre, scrive (accenti compresi) e fa screenshot. Lo usano
 * gli strumenti e l'agente che lavora sullo schermo, tutto dentro il telefono.
 *
 * Resta anche il vecchio comando `am broadcast -a it.assistente.vocale.ACCESSIBILITA`
 * per il Mac (protetto dal permesso DUMP, che ha solo la shell adb).
 */
class ServizioAccessibilita : AccessibilityService() {

    private var registrato = false

    private val ricevitore = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val risposta = try {
                comandoMac(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Comando non riuscito", e)
                null
            }
            if (risposta == null) {
                resultCode = 2
                return
            }
            resultCode = 1
            resultData = Base64.encodeToString(
                risposta.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP
            )
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        istanza = this
        val filtro = IntentFilter(AZIONE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(ricevitore, filtro, Manifest.permission.DUMP, null, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(ricevitore, filtro, Manifest.permission.DUMP, null)
        }
        registrato = true
    }

    override fun onDestroy() {
        if (istanza === this) istanza = null
        if (registrato) {
            unregisterReceiver(ricevitore)
            registrato = false
        }
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    // --- Lettura dello schermo ---------------------------------------------

    private fun radice(): AccessibilityNodeInfo? =
        rootInActiveWindow
            ?: windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.root

    /** Pacchetto dell'app in primo piano. */
    fun appInPrimoPiano(): String = radice()?.packageName?.toString().orEmpty()

    /** Tutti gli elementi visibili (anche quelli senza testo). */
    fun elementi(): List<Elemento> {
        val lista = mutableListOf<Elemento>()
        radice()?.let { visita(it, lista, 0) }
        return lista
    }

    private fun visita(nodo: AccessibilityNodeInfo, lista: MutableList<Elemento>, profondita: Int) {
        if (profondita > 80 || lista.size >= 2000) return
        if (nodo.isVisibleToUser) lista.add(elemento(nodo))
        for (i in 0 until nodo.childCount) {
            val figlio = nodo.getChild(i) ?: continue
            visita(figlio, lista, profondita + 1)
        }
    }

    private fun elemento(nodo: AccessibilityNodeInfo): Elemento {
        val bordi = Rect().also { nodo.getBoundsInScreen(it) }
        val suggerimento = nodo.isShowingHintText
        return Elemento(
            nodo = nodo,
            testo = if (suggerimento) "" else nodo.text?.toString().orEmpty(),
            descrizione = nodo.contentDescription?.toString()
                ?: (if (suggerimento) nodo.hintText?.toString() else null).orEmpty(),
            id = nodo.viewIdResourceName?.substringAfter(":id/").orEmpty(),
            classe = nodo.className?.toString()?.substringAfterLast('.').orEmpty(),
            pacchetto = nodo.packageName?.toString().orEmpty(),
            bordi = bordi,
            cliccabile = nodo.isClickable || nodo.isLongClickable,
            modificabile = nodo.isEditable,
            scorrevole = nodo.isScrollable,
            spuntabile = nodo.isCheckable,
            spuntato = nodo.isChecked,
            attivo = nodo.isEnabled,
        )
    }

    /** Screenshot in JPEG, rimpicciolito (larghezza massima `larghezza`). */
    fun screenshot(larghezza: Int = 720): ByteArray? {
        if (Build.VERSION.SDK_INT < 30) return null
        var risultato: ByteArray? = null
        val fatto = CountDownLatch(1)
        takeScreenshot(
            Display.DEFAULT_DISPLAY, mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    try {
                        val buffer = screenshot.hardwareBuffer
                        val hw = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                        buffer.close()
                        if (hw != null) {
                            val copia = hw.copy(Bitmap.Config.ARGB_8888, false)
                            hw.recycle()
                            val scala = minOf(1f, larghezza.toFloat() / copia.width)
                            val piccola = Bitmap.createScaledBitmap(
                                copia, (copia.width * scala).toInt(), (copia.height * scala).toInt(), true
                            )
                            val uscita = ByteArrayOutputStream()
                            piccola.compress(Bitmap.CompressFormat.JPEG, 75, uscita)
                            risultato = uscita.toByteArray()
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Screenshot non riuscito", e)
                    } finally {
                        fatto.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    Log.w(TAG, "Screenshot non riuscito: $errorCode")
                    fatto.countDown()
                }
            },
        )
        fatto.await(5, TimeUnit.SECONDS)
        return risultato
    }

    // --- Azioni ------------------------------------------------------------

    /** Tocca un elemento: prima con l'azione di accessibilità, poi col dito. */
    fun clicca(e: Elemento, lungo: Boolean = false): Boolean {
        val azione = if (lungo) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        var nodo: AccessibilityNodeInfo? = e.nodo
        var salti = 0
        while (nodo != null && salti < 5) {
            val adatto = if (lungo) nodo.isLongClickable else nodo.isClickable
            if (adatto && nodo.performAction(azione)) return true
            nodo = nodo.parent
            salti++
        }
        return tocca(e.bordi.exactCenterX(), e.bordi.exactCenterY(), if (lungo) 800 else 60)
    }

    /** Tocco "col dito" in un punto dello schermo. */
    fun tocca(x: Float, y: Float, durataMs: Long = 60): Boolean {
        val percorso = Path().apply { moveTo(x, y) }
        return gesto(GestureDescription.StrokeDescription(percorso, 0, durataMs))
    }

    /** Scorre il contenuto: "giu" mostra quello che c'è sotto. */
    fun scorri(direzione: String, e: Elemento? = null): Boolean {
        val avanti = direzione == "giu" || direzione == "destra"
        val contenitore = e?.nodo?.let { primoScorrevole(it) }
            ?: radice()?.let { cercaScorrevole(it) }
        if (contenitore != null) {
            val azione = if (avanti) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            if (contenitore.performAction(azione)) return true
        }
        val schermo = resources.displayMetrics
        val area = e?.bordi ?: Rect(0, 0, schermo.widthPixels, schermo.heightPixels)
        val cx = area.exactCenterX()
        val cy = area.exactCenterY()
        val dx = area.width() * 0.3f
        val dy = area.height() * 0.3f
        // Il dito va al contrario del contenuto.
        val (x1, y1, x2, y2) = when (direzione) {
            "giu" -> listOf(cx, cy + dy, cx, cy - dy)
            "su" -> listOf(cx, cy - dy, cx, cy + dy)
            "destra" -> listOf(cx + dx, cy, cx - dx, cy)
            else -> listOf(cx - dx, cy, cx + dx, cy)
        }
        val percorso = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        return gesto(GestureDescription.StrokeDescription(percorso, 0, 400))
    }

    private fun primoScorrevole(nodo: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var n: AccessibilityNodeInfo? = nodo
        while (n != null) {
            if (n.isScrollable) return n
            n = n.parent
        }
        return null
    }

    private fun cercaScorrevole(nodo: AccessibilityNodeInfo, profondita: Int = 0): AccessibilityNodeInfo? {
        if (profondita > 40) return null
        if (nodo.isScrollable && nodo.isVisibleToUser) return nodo
        for (i in 0 until nodo.childCount) {
            val trovato = nodo.getChild(i)?.let { cercaScorrevole(it, profondita + 1) }
            if (trovato != null) return trovato
        }
        return null
    }

    private fun gesto(tratto: GestureDescription.StrokeDescription): Boolean {
        val fatto = CountDownLatch(1)
        var ok = false
        val inviato = dispatchGesture(
            GestureDescription.Builder().addStroke(tratto).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    ok = true
                    fatto.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    fatto.countDown()
                }
            },
            null,
        )
        if (!inviato) return false
        fatto.await(3, TimeUnit.SECONDS)
        return ok
    }

    /** Scrive in un campo (o in quello attivo), sostituendo o aggiungendo. */
    fun scrivi(testo: String, campo: Elemento? = null, sostituisci: Boolean = true): Boolean {
        val nodo = campo?.nodo?.takeIf { it.isEditable }
            ?: radice()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
            ?: radice()?.let { primoCampo(it) }
            ?: return false
        nodo.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val attuale = if (nodo.isShowingHintText) "" else nodo.text?.toString().orEmpty()
        val nuovo = if (sostituisci) testo else attuale + testo
        val argomenti = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, nuovo)
        }
        return nodo.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, argomenti)
    }

    /** Tasto Invio della tastiera sul campo attivo (es. "cerca"). */
    fun invio(): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val nodo = radice()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return nodo.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }

    fun indietro(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun home(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    private fun primoCampo(nodo: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (nodo.isEditable && nodo.isVisibleToUser) return nodo
        for (i in 0 until nodo.childCount) {
            val trovato = nodo.getChild(i)?.let { primoCampo(it) }
            if (trovato != null) return trovato
        }
        return null
    }

    // --- Vecchia interfaccia per il Mac (adb) --------------------------------

    private fun comandoMac(intent: Intent): JSONObject? =
        when (intent.getStringExtra("comando")) {
            "ping" -> JSONObject()
            "albero" -> {
                val nodi = JSONArray()
                for (e in elementi()) {
                    nodi.put(JSONObject().apply {
                        if (e.testo.isNotEmpty()) put("t", e.testo)
                        if (e.descrizione.isNotEmpty()) put("d", e.descrizione)
                        e.nodo.viewIdResourceName?.let { put("id", it) }
                        e.nodo.className?.let { put("c", it.toString()) }
                        put("p", e.pacchetto)
                        put("b", JSONArray(listOf(e.bordi.left, e.bordi.top, e.bordi.right, e.bordi.bottom)))
                        if (e.nodo.isClickable) put("k", 1)
                        if (e.nodo.isLongClickable) put("lk", 1)
                        if (e.modificabile) put("e", 1)
                        if (e.nodo.isFocused) put("f", 1)
                        if (e.nodo.isFocusable) put("fo", 1)
                        if (e.scorrevole) put("s", 1)
                        if (e.spuntabile) put("ch", 1)
                        if (e.spuntato) put("ck", 1)
                        if (e.nodo.isSelected) put("se", 1)
                        if (!e.attivo) put("en", 0)
                    })
                }
                JSONObject().put("nodi", nodi)
            }
            "scrivi" -> JSONObject().put(
                "ok",
                scrivi(
                    decodifica(intent.getStringExtra("testo")),
                    sostituisci = decodifica(intent.getStringExtra("modo")) != "aggiungi",
                ),
            )
            else -> null
        }

    private fun decodifica(base64: String?): String =
        if (base64 == null) "" else String(Base64.decode(base64, Base64.DEFAULT), Charsets.UTF_8)

    companion object {
        private const val TAG = "Assistente"
        const val AZIONE = "it.assistente.vocale.ACCESSIBILITA"

        /** Il servizio acceso, oppure null se non è attivo nelle Impostazioni. */
        @Volatile
        var istanza: ServizioAccessibilita? = null
            private set
    }
}
