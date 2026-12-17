package it.assistente.vocale

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Risultato di uno strumento. `testo` va al modello; se c'è `parlato` la frase
 * è già pronta da leggere e, se tutti gli strumenti del giro ne hanno una,
 * il cervello salta la seconda chiamata al modello.
 */
class Esito(val testo: String, val parlato: String? = null) {
    companion object {
        fun ok(frase: String) = Esito("OK: $frase", frase)
    }
}

/**
 * Gli strumenti che il modello può usare. Ognuno usa direttamente le API di
 * Android; quando non c'è un'API, `usa_schermo` passa il compito all'agente
 * che tocca lo schermo come una persona.
 */
class Strumenti(
    context: Context,
    private val agente: (String) -> String,
    private val descrittore: (String) -> String,
    private val annuncia: (String) -> Unit,
    /** Toglie di mezzo l'app col pulsante per guardare il telefono sotto. */
    private val togliAssistente: () -> Unit,
) {
    private val app = context.applicationContext
    private var contattiInCache: List<Contatto>? = null

    /** Per aprire altre app anche quando l'Assistente è dietro serve il servizio. */
    private val avviatore: Context get() = ServizioAccessibilita.istanza ?: app

    private fun permesso(nome: String) =
        app.checkSelfPermission(nome) == PackageManager.PERMISSION_GRANTED

    private fun avvia(intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        avviatore.startActivity(intent)
    }

    fun contatti(ricarica: Boolean = false): List<Contatto> {
        if (!permesso(Manifest.permission.READ_CONTACTS)) return emptyList()
        if (contattiInCache == null || ricarica) contattiInCache = Rubrica.leggiContatti(app)
        return contattiInCache.orEmpty()
    }

    /** (numero, nome) oppure (null, messaggio per il modello). */
    private fun risolvi(destinatario: String): Pair<String?, String> {
        if (Rubrica.sembraNumero(destinatario)) {
            val numero = Rubrica.normalizzaNumero(destinatario)
            return numero to (Rubrica.nomeDaNumero(numero, contatti()) ?: destinatario)
        }
        if (!permesso(Manifest.permission.READ_CONTACTS)) {
            return null to mancaPermesso("Contatti")
        }
        var esito = Rubrica.cercaContatto(destinatario, contatti())
        if (esito.trovato == null && esito.candidati.isEmpty()) {
            esito = Rubrica.cercaContatto(destinatario, contatti(ricarica = true))
        }
        esito.trovato?.let { return Rubrica.normalizzaNumero(it.numero) to it.nome }
        if (esito.ambiguo) {
            val nomi = esito.candidati.joinToString(", ") { it.nome }
            return null to "AMBIGUO: in rubrica ci sono più persone simili a \"$destinatario\": $nomi." +
                " Chiedi all'utente quale intende."
        }
        return null to "NON TROVATO: nessun contatto chiamato \"$destinatario\"."
    }

    private fun mancaPermesso(nome: String) =
        "ERRORE: manca il permesso $nome. Va dato all'app Assistente nelle Impostazioni del telefono."

    // --- Esecuzione ---------------------------------------------------------

    fun esegui(nome: String, a: JSONObject): Esito = try {
        when (nome) {
            "chiama" -> chiama(a.optString("destinatario"))
            "chiudi_chiamata" -> chiudiChiamata()
            "invia_sms" -> inviaSms(a.optString("destinatario"), a.optString("testo"))
            "leggi_sms" -> leggiSms(
                a.optInt("quanti", 5), a.optString("da"), a.optBoolean("inviati"),
                a.optString("modalita", "leggi"),
            )
            "chiamate_recenti" -> chiamateRecenti(a.optInt("quante", 5), a.optBoolean("solo_perse"))
            "cerca_contatto" -> cercaContatto(a.optString("nome"))
            "crea_contatto" -> creaContatto(a.optString("nome"), a.optString("numero"))
            "leggi_notifiche" -> leggiNotifiche(a.optString("modalita", "leggi"))
            "wifi" -> wifi(a.optBoolean("acceso"))
            "bluetooth" -> bluetooth(a.optBoolean("acceso"))
            "volume" -> volume(
                a.optString("azione"),
                if (a.has("percentuale")) a.optInt("percentuale") else null,
                a.optString("tipo", "media"),
            )
            "luminosita" -> luminosita(a.optInt("percentuale", 50))
            "torcia" -> torcia(a.optBoolean("accesa", true))
            "non_disturbare" -> nonDisturbare(a.optBoolean("attivo"))
            "apri_app" -> apriApp(a.optString("nome"))
            "leggi_agenda" -> leggiAgenda(a.optString("da"), a.optInt("giorni", 1))
            "crea_evento" -> creaEvento(
                a.optString("titolo"), a.optString("inizio"), a.optString("fine"), a.optString("luogo"),
            )
            "descrivi_schermo" -> {
                annuncia("Guardo lo schermo.")
                togliAssistente()
                Esito(descrittore(a.optString("domanda")))
            }
            "usa_schermo" -> {
                annuncia("Ci penso io, ci vorrà un po'.")
                togliAssistente()
                Esito(agente(a.optString("obiettivo")))
            }
            else -> Esito("ERRORE: strumento sconosciuto $nome.")
        }
    } catch (e: SecurityException) {
        Log.w(TAG, "Permesso mancante per $nome", e)
        Esito("ERRORE: permesso mancante per $nome (${e.message}).")
    } catch (e: Exception) {
        Log.e(TAG, "Strumento $nome fallito", e)
        Esito("ERRORE durante $nome: $e")
    }

    // --- Telefono -----------------------------------------------------------

    private fun chiama(destinatario: String): Esito {
        val (numero, nome) = risolvi(destinatario)
        if (numero == null) return Esito(nome)
        if (!permesso(Manifest.permission.CALL_PHONE)) return Esito(mancaPermesso("Telefono"))
        avvia(Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(numero))))
        return Esito("OK: sto chiamando $nome ($numero).", "Sto chiamando $nome.")
    }

    @SuppressLint("MissingPermission")
    private fun chiudiChiamata(): Esito {
        if (!permesso(Manifest.permission.ANSWER_PHONE_CALLS)) return Esito(mancaPermesso("Telefono"))
        val telecom = app.getSystemService(TelecomManager::class.java)
        @Suppress("DEPRECATION")
        val chiusa = telecom.endCall()
        return if (chiusa) Esito.ok("chiamata chiusa.") else Esito.ok("non c'è nessuna chiamata in corso.")
    }

    // --- SMS ----------------------------------------------------------------

    private fun inviaSms(destinatario: String, testo: String): Esito {
        if (testo.isBlank()) return Esito("ERRORE: manca il testo del messaggio.")
        val (numero, nome) = risolvi(destinatario)
        if (numero == null) return Esito(nome)
        if (!permesso(Manifest.permission.SEND_SMS)) return Esito(mancaPermesso("SMS"))
        annuncia("Scrivo a $nome.")
        val sms: SmsManager = if (Build.VERSION.SDK_INT >= 31) {
            app.getSystemService(SmsManager::class.java)
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        }
        val parti = sms.divideMessage(testo.trim())
        val azione = "it.assistente.vocale.SMS_INVIATO." + System.nanoTime()
        val attese = CountDownLatch(parti.size)
        val errori = AtomicInteger(0)
        val ricevitore = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (resultCode != Activity.RESULT_OK) errori.incrementAndGet()
                attese.countDown()
            }
        }
        val filtro = IntentFilter(azione)
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(ricevitore, filtro, Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.registerReceiver(ricevitore, filtro)
        }
        try {
            val conferme = ArrayList(parti.indices.map { i ->
                PendingIntent.getBroadcast(
                    app, i, Intent(azione).setPackage(app.packageName),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
                )
            })
            sms.sendMultipartTextMessage(numero, null, parti, conferme, null)
            val finito = attese.await(20, TimeUnit.SECONDS)
            return when {
                !finito -> Esito("PROBABILE: SMS a $nome partito, ma la rete non ha ancora confermato.")
                errori.get() > 0 -> Esito("ERRORE: l'SMS a $nome non è partito (rete o credito).")
                else -> Esito.ok("SMS inviato a $nome.")
            }
        } finally {
            app.unregisterReceiver(ricevitore)
        }
    }

    private fun leggiSms(quanti: Int, da: String, inviati: Boolean, modalita: String): Esito {
        if (!permesso(Manifest.permission.READ_SMS)) return Esito(mancaPermesso("SMS"))
        val quantiOk = quanti.coerceIn(1, 30)
        var messaggi = Rubrica.leggiSms(app, contatti(), if (da.isNotBlank()) 200 else quantiOk, inviati)
        if (da.isNotBlank()) {
            messaggi = messaggi.filter {
                Rubrica.cercaContatto(da, listOf(Contatto(it.mittente, ""))).trovato != null ||
                    Rubrica.stessoNumero(da, it.mittente)
            }.take(quantiOk)
        }
        if (messaggi.isEmpty()) return Esito.ok("Non ho trovato messaggi${if (da.isNotBlank()) " da $da" else ""}.")
        val dati = JSONArray(messaggi.map {
            JSONObject().put("mittente", it.mittente).put("testo", it.testo).put("quando", it.quando)
        }).toString()
        if (modalita == "riassumi") return Esito(dati)
        val frasi = messaggi.joinToString(" ") {
            "${if (inviati) "A" else "Da"} ${it.mittente}, ${Rubrica.quando(it.quando)}: ${punto(it.testo)}"
        }
        return Esito(dati, "${quantiFrase(messaggi.size, "messaggio", "messaggi")}. $frasi")
    }

    private fun chiamateRecenti(quante: Int, soloPerse: Boolean): Esito {
        if (!permesso(Manifest.permission.READ_CALL_LOG)) return Esito(mancaPermesso("Registro chiamate"))
        val n = quante.coerceIn(1, 30)
        var chiamate = Rubrica.leggiChiamate(app, contatti(), if (soloPerse) 100 else n)
        if (soloPerse) chiamate = chiamate.filter { it.tipo == "persa" }.take(n)
        if (chiamate.isEmpty()) {
            return Esito.ok(if (soloPerse) "Non hai chiamate perse." else "Non ci sono chiamate recenti.")
        }
        val dati = JSONArray(chiamate.map {
            JSONObject().put("chi", it.chi).put("tipo", it.tipo).put("quando", it.quando)
        }).toString()
        return Esito(dati, chiamate.joinToString(" ") { "${it.chi}, ${it.tipo}, ${Rubrica.quando(it.quando)}." })
    }

    // --- Contatti -----------------------------------------------------------

    private fun cercaContatto(nome: String): Esito {
        if (!permesso(Manifest.permission.READ_CONTACTS)) return Esito(mancaPermesso("Contatti"))
        val esito = Rubrica.cercaContatto(nome, contatti(ricarica = true))
        if (esito.candidati.isEmpty()) return Esito("NON TROVATO: nessun contatto simile a \"$nome\".")
        return Esito(JSONArray(esito.candidati.map {
            JSONObject().put("nome", it.nome).put("numero", it.numero)
        }).toString())
    }

    private fun creaContatto(nome: String, numero: String): Esito {
        if (!permesso(Manifest.permission.WRITE_CONTACTS)) return Esito(mancaPermesso("Contatti"))
        if (nome.isBlank() || numero.isBlank()) return Esito("ERRORE: servono nome e numero.")
        val (tipoAccount, nomeAccount) = accountContatti()
        val operazioni = arrayListOf(
            ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, tipoAccount)
                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, nomeAccount)
                .build(),
            ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(
                    ContactsContract.Data.MIMETYPE,
                    ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE,
                )
                .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, nome.trim())
                .build(),
            ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(
                    ContactsContract.Data.MIMETYPE,
                    ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE,
                )
                .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, numero.trim())
                .withValue(
                    ContactsContract.CommonDataKinds.Phone.TYPE,
                    ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE,
                )
                .build(),
        )
        app.contentResolver.applyBatch(ContactsContract.AUTHORITY, operazioni)
        // Rilettura: il contatto c'è davvero?
        val salvato = contatti(ricarica = true).any { Rubrica.stessoNumero(numero, it.numero) }
        return if (salvato) Esito.ok("Ho salvato $nome in rubrica.")
        else Esito("NON CONFERMATO: non trovo ancora $nome in rubrica.")
    }

    /** Lo stesso account Google dei contatti esistenti (se no, solo sul telefono). */
    private fun accountContatti(): Pair<String?, String?> {
        app.contentResolver.query(
            ContactsContract.RawContacts.CONTENT_URI,
            arrayOf(ContactsContract.RawContacts.ACCOUNT_TYPE, ContactsContract.RawContacts.ACCOUNT_NAME),
            "${ContactsContract.RawContacts.ACCOUNT_TYPE} = ?", arrayOf("com.google"), null,
        )?.use { c -> if (c.moveToFirst()) return c.getString(0) to c.getString(1) }
        return null to null
    }

    // --- Notifiche ----------------------------------------------------------

    private fun leggiNotifiche(modalita: String): Esito {
        val ascolto = AscoltaNotifiche.istanza
            ?: return Esito(
                "ERRORE: l'Assistente non ha l'accesso alle notifiche. Va dato in Impostazioni," +
                    " Notifiche, Accesso alle notifiche."
            )
        val notifiche = ascolto.notifiche().take(15)
        if (notifiche.isEmpty()) return Esito.ok("Non hai notifiche.")
        val dati = JSONArray(notifiche.map {
            JSONObject().put("app", it.app).put("titolo", it.titolo).put("testo", it.testo)
        }).toString()
        if (modalita == "riassumi") return Esito(dati)
        val frasi = notifiche.joinToString(" ") { n ->
            val chi = listOf(n.app, n.titolo).filter { it.isNotBlank() }.joinToString(", ")
            if (n.testo.isNotBlank()) "$chi: ${punto(n.testo)}" else punto(chi)
        }
        return Esito(dati, "${quantiFrase(notifiche.size, "notifica", "notifiche")}. $frasi")
    }

    // --- Impostazioni -------------------------------------------------------

    /**
     * Le app normali non possono più accendere Wi-Fi e Bluetooth da sole: si
     * apre il pannello e il servizio di accessibilità tocca l'interruttore.
     */
    private fun wifi(acceso: Boolean): Esito {
        val wifi = app.getSystemService(WifiManager::class.java)
        if (wifi.isWifiEnabled == acceso) return Esito.ok("Il Wi-Fi è già ${if (acceso) "acceso" else "spento"}.")
        avvia(Intent(Settings.Panel.ACTION_WIFI))
        val riuscito = premiInterruttore(Regex("wi.?fi", RegexOption.IGNORE_CASE), acceso) {
            wifi.isWifiEnabled == acceso
        }
        ServizioAccessibilita.istanza?.indietro()
        return if (riuscito) Esito.ok("Wi-Fi ${if (acceso) "acceso" else "spento"}.")
        else Esito("NON RIUSCITO: non sono riuscito a ${if (acceso) "accendere" else "spegnere"} il Wi-Fi." +
            if (ServizioAccessibilita.istanza == null) " $SERVIZIO" else "")
    }

    private fun bluetooth(acceso: Boolean): Esito {
        val adattatore = app.getSystemService(BluetoothManager::class.java)?.adapter
            ?: return Esito("ERRORE: questo telefono non ha il Bluetooth.")
        val stato = { try { adattatore.isEnabled } catch (e: SecurityException) { !acceso } }
        if (stato() == acceso) return Esito.ok("Il Bluetooth è già ${if (acceso) "acceso" else "spento"}.")
        avvia(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        val riuscito = premiInterruttore(Regex("bluetooth", RegexOption.IGNORE_CASE), acceso) {
            stato() == acceso
        }
        ServizioAccessibilita.istanza?.indietro()
        return if (riuscito) Esito.ok("Bluetooth ${if (acceso) "acceso" else "spento"}.")
        else Esito("NON RIUSCITO: non sono riuscito a ${if (acceso) "accendere" else "spegnere"} il Bluetooth." +
            if (ServizioAccessibilita.istanza == null) " $SERVIZIO" else "")
    }

    /** Aspetta che si apra la schermata e tocca l'interruttore giusto. */
    private fun premiInterruttore(nome: Regex, acceso: Boolean, fatto: () -> Boolean): Boolean {
        val servizio = ServizioAccessibilita.istanza ?: return false
        repeat(10) {
            Thread.sleep(500)
            val interruttori = servizio.elementi().filter { it.spuntabile && it.attivo }
            val scelto = interruttori.firstOrNull { nome.containsMatchIn(it.etichetta) }
                ?: interruttori.firstOrNull()
            if (scelto != null) {
                if (scelto.spuntato != acceso) servizio.clicca(scelto)
                repeat(8) {
                    Thread.sleep(500)
                    if (fatto()) return true
                }
                return fatto()
            }
        }
        return fatto()
    }

    private fun volume(azione: String, percentuale: Int?, tipo: String): Esito {
        val audio = app.getSystemService(AudioManager::class.java)
        val stream = when (tipo) {
            "chiamata" -> AudioManager.STREAM_VOICE_CALL
            "suoneria" -> AudioManager.STREAM_RING
            "sveglia" -> AudioManager.STREAM_ALARM
            else -> AudioManager.STREAM_MUSIC
        }
        when (azione) {
            "alza", "abbassa" -> {
                val direzione = if (azione == "alza") AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                repeat(2) { audio.adjustStreamVolume(stream, direzione, AudioManager.FLAG_SHOW_UI) }
                return Esito.ok("Volume ${if (azione == "alza") "alzato" else "abbassato"}.")
            }
        }
        val valore = if (azione == "muto") 0 else percentuale ?: return Esito("ERRORE: serve la percentuale.")
        val massimo = audio.getStreamMaxVolume(stream)
        val livello = Math.round(valore.coerceIn(0, 100) * massimo / 100f)
        audio.setStreamVolume(stream, livello, AudioManager.FLAG_SHOW_UI)
        return Esito.ok("Volume $tipo al $valore per cento.")
    }

    private fun luminosita(percentuale: Int): Esito {
        if (!Settings.System.canWrite(app)) {
            return Esito(
                "ERRORE: l'Assistente non ha il permesso Modifica impostazioni di sistema. Va dato" +
                    " nelle Impostazioni, app Assistente."
            )
        }
        val valore = Math.round(percentuale.coerceIn(0, 100) * 255 / 100f).coerceAtLeast(1)
        Settings.System.putInt(
            app.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
        )
        Settings.System.putInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS, valore)
        return Esito.ok("Luminosità al $percentuale per cento.")
    }

    private fun torcia(accesa: Boolean): Esito {
        val camere = app.getSystemService(CameraManager::class.java)
        val id = camere.cameraIdList.firstOrNull {
            camere.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return Esito("ERRORE: questo telefono non ha la torcia.")
        camere.setTorchMode(id, accesa)
        return Esito.ok("Torcia ${if (accesa) "accesa" else "spenta"}.")
    }

    private fun nonDisturbare(attivo: Boolean): Esito {
        val notifiche = app.getSystemService(NotificationManager::class.java)
        if (!notifiche.isNotificationPolicyAccessGranted) {
            return Esito(
                "ERRORE: l'Assistente non ha l'accesso a Non disturbare. Va dato nelle Impostazioni," +
                    " Notifiche, Non disturbare."
            )
        }
        notifiche.setInterruptionFilter(
            if (attivo) NotificationManager.INTERRUPTION_FILTER_PRIORITY
            else NotificationManager.INTERRUPTION_FILTER_ALL
        )
        return Esito.ok("Non disturbare ${if (attivo) "attivo" else "disattivato"}.")
    }

    private fun apriApp(nome: String): Esito {
        val pacchetto = Applicazioni.trova(app, nome)
            ?: return Esito("NON TROVATA: non trovo un'app chiamata \"$nome\".")
        return if (Applicazioni.apri(avviatore, pacchetto)) Esito.ok("Ho aperto $nome.")
        else Esito("ERRORE: non riesco ad aprire $nome.")
    }

    // --- Calendario ---------------------------------------------------------

    private fun leggiAgenda(da: String, giorni: Int): Esito {
        if (!permesso(Manifest.permission.READ_CALENDAR)) return Esito(mancaPermesso("Calendario"))
        val inizio = leggiData(da) ?: return Esito("ERRORE: data non valida \"$da\", serve AAAA-MM-GG.")
        val fine = (inizio.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, giorni.coerceIn(1, 31)) }
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            android.content.ContentUris.appendId(it, inizio.timeInMillis)
            android.content.ContentUris.appendId(it, fine.timeInMillis)
        }.build()
        val eventi = JSONArray()
        val giorno = SimpleDateFormat("dd/MM", Locale.ITALY)
        val ora = SimpleDateFormat("HH:mm", Locale.ITALY)
        app.contentResolver.query(
            uri,
            arrayOf(
                CalendarContract.Instances.BEGIN, CalendarContract.Instances.ALL_DAY,
                CalendarContract.Instances.TITLE, CalendarContract.Instances.EVENT_LOCATION,
            ),
            null, null, "${CalendarContract.Instances.BEGIN} ASC",
        )?.use { c ->
            while (c.moveToNext() && eventi.length() < 50) {
                val quando = java.util.Date(c.getLong(0))
                val tuttoIlGiorno = c.getInt(1) == 1
                eventi.put(JSONObject().apply {
                    put("titolo", c.getString(2).orEmpty())
                    put("quando", giorno.format(quando) + if (tuttoIlGiorno) " (tutto il giorno)" else " " + ora.format(quando))
                    c.getString(3)?.takeIf { it.isNotBlank() }?.let { put("luogo", it) }
                })
            }
        }
        if (eventi.length() == 0) return Esito.ok("Non hai eventi in agenda.")
        return Esito(eventi.toString())
    }

    private fun creaEvento(titolo: String, inizio: String, fine: String, luogo: String): Esito {
        if (!permesso(Manifest.permission.WRITE_CALENDAR)) return Esito(mancaPermesso("Calendario"))
        val tInizio = leggiData(inizio) ?: return Esito("ERRORE: ora di inizio non valida \"$inizio\".")
        val tFine = leggiData(fine) ?: (tInizio.clone() as Calendar).apply { add(Calendar.HOUR_OF_DAY, 1) }
        val calendario = calendarioPrincipale()
            ?: return Esito("ERRORE: non trovo un calendario in cui scrivere.")
        val valori = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendario)
            put(CalendarContract.Events.TITLE, titolo)
            put(CalendarContract.Events.DTSTART, tInizio.timeInMillis)
            put(CalendarContract.Events.DTEND, tFine.timeInMillis)
            put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
            if (luogo.isNotBlank()) put(CalendarContract.Events.EVENT_LOCATION, luogo)
        }
        app.contentResolver.insert(CalendarContract.Events.CONTENT_URI, valori)
            ?: return Esito("ERRORE: il calendario non ha salvato l'evento.")
        val quando = SimpleDateFormat("d/M 'alle' HH:mm", Locale.ITALY).format(tInizio.time)
        return Esito.ok("Ho aggiunto $titolo il $quando.")
    }

    private fun calendarioPrincipale(): Long? {
        app.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.IS_PRIMARY),
            "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ? AND ${CalendarContract.Calendars.VISIBLE} = 1",
            arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString()),
            "${CalendarContract.Calendars.IS_PRIMARY} DESC",
        )?.use { c -> if (c.moveToFirst()) return c.getLong(0) }
        return null
    }

    private fun leggiData(testo: String): Calendar? {
        if (testo.isBlank()) return null
        for (formato in listOf("yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd'T'HH:mm", "yyyy-MM-dd HH:mm", "yyyy-MM-dd")) {
            try {
                val f = SimpleDateFormat(formato, Locale.ITALY).apply { isLenient = false }
                val data = f.parse(testo.trim()) ?: continue
                return Calendar.getInstance().apply { time = data }
            } catch (e: java.text.ParseException) {
                // Prova il formato successivo.
            }
        }
        return null
    }

    private fun quantiFrase(n: Int, singolare: String, plurale: String) =
        if (n == 1) "Hai un $singolare" else "Hai $n $plurale"

    private fun punto(testo: String): String {
        val t = testo.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
        return if (t.isEmpty() || t.last() in ".!?") t else "$t."
    }

    companion object {
        private const val TAG = "Assistente"
        private const val SERVIZIO =
            "Il servizio di accessibilità dell'Assistente è spento: va attivato nelle Impostazioni."

        private fun funzione(
            nome: String, descrizione: String, parametri: JSONObject = JSONObject(),
            obbligatori: List<String> = emptyList(),
        ): JSONObject = JSONObject().put("type", "function").put(
            "function",
            JSONObject().put("name", nome).put("description", descrizione).put(
                "parameters",
                JSONObject().put("type", "object").put("properties", parametri)
                    .put("required", JSONArray(obbligatori)),
            ),
        )

        private fun tipo(t: String, descrizione: String? = null) =
            JSONObject().put("type", t).apply { if (descrizione != null) put("description", descrizione) }

        private fun scelta(valori: List<String>, descrizione: String? = null) =
            tipo("string", descrizione).put("enum", JSONArray(valori))

        private fun modalita() = scelta(
            listOf("leggi", "riassumi"),
            "leggi (default): l'utente vuole sentire il testo esatto, parola per parola." +
                " riassumi: solo se chiede un riassunto.",
        )

        /** Descrizione degli strumenti per il modello (function calling). */
        val DEFINIZIONI: JSONArray = JSONArray(listOf(
            funzione(
                "chiama", "Fa partire una telefonata a un contatto della rubrica o a un numero.",
                JSONObject().put("destinatario", tipo("string", "Nome in rubrica o numero.")),
                listOf("destinatario"),
            ),
            funzione("chiudi_chiamata", "Chiude la telefonata in corso."),
            funzione(
                "invia_sms", "Invia subito un SMS, senza chiedere conferma.",
                JSONObject()
                    .put("destinatario", tipo("string", "Nome in rubrica o numero."))
                    .put("testo", tipo("string", "Testo esatto del messaggio.")),
                listOf("destinatario", "testo"),
            ),
            funzione(
                "leggi_sms", "Legge o riassume gli ultimi SMS ricevuti (o inviati).",
                JSONObject()
                    .put("quanti", tipo("integer", "Quanti messaggi (default 5)."))
                    .put("da", tipo("string", "Solo quelli di questo contatto."))
                    .put("inviati", tipo("boolean", "True per gli SMS inviati."))
                    .put("modalita", modalita()),
            ),
            funzione(
                "chiamate_recenti", "Elenca le ultime chiamate: ricevute, fatte e perse.",
                JSONObject()
                    .put("quante", tipo("integer", "Quante chiamate (default 5)."))
                    .put("solo_perse", tipo("boolean")),
            ),
            funzione(
                "cerca_contatto", "Cerca un contatto in rubrica e ne restituisce il numero.",
                JSONObject().put("nome", tipo("string")), listOf("nome"),
            ),
            funzione(
                "crea_contatto", "Crea un nuovo contatto in rubrica.",
                JSONObject().put("nome", tipo("string")).put("numero", tipo("string")),
                listOf("nome", "numero"),
            ),
            funzione(
                "leggi_notifiche", "Legge o riassume le notifiche del telefono.",
                JSONObject().put("modalita", modalita()),
            ),
            funzione("wifi", "Accende o spegne il Wi-Fi.", JSONObject().put("acceso", tipo("boolean")), listOf("acceso")),
            funzione(
                "bluetooth", "Accende o spegne il Bluetooth.",
                JSONObject().put("acceso", tipo("boolean")), listOf("acceso"),
            ),
            funzione(
                "volume", "Cambia il volume.",
                JSONObject()
                    .put("azione", scelta(listOf("alza", "abbassa", "imposta", "muto")))
                    .put("percentuale", tipo("integer", "0-100, solo per imposta."))
                    .put("tipo", scelta(listOf("media", "suoneria", "sveglia", "chiamata"), "Default: media.")),
                listOf("azione"),
            ),
            funzione(
                "luminosita", "Imposta la luminosità dello schermo.",
                JSONObject().put("percentuale", tipo("integer", "0-100.")), listOf("percentuale"),
            ),
            funzione("torcia", "Accende o spegne la torcia.", JSONObject().put("accesa", tipo("boolean")), listOf("accesa")),
            funzione(
                "non_disturbare", "Attiva o disattiva la modalità Non disturbare.",
                JSONObject().put("attivo", tipo("boolean")), listOf("attivo"),
            ),
            funzione(
                "apri_app", "Apre un'app (es. Gmail, WhatsApp, Impostazioni).",
                JSONObject().put("nome", tipo("string")), listOf("nome"),
            ),
            funzione(
                "leggi_agenda", "Legge gli eventi del calendario in un intervallo di giorni.",
                JSONObject()
                    .put("da", tipo("string", "Data inizio AAAA-MM-GG."))
                    .put("giorni", tipo("integer", "Quanti giorni (default 1).")),
                listOf("da"),
            ),
            funzione(
                "crea_evento", "Crea un evento nel calendario.",
                JSONObject()
                    .put("titolo", tipo("string"))
                    .put("inizio", tipo("string", "AAAA-MM-GGTHH:MM"))
                    .put("fine", tipo("string", "AAAA-MM-GGTHH:MM (opzionale)."))
                    .put("luogo", tipo("string")),
                listOf("titolo", "inizio"),
            ),
            funzione(
                "descrivi_schermo",
                "Descrive cosa c'è sullo schermo del telefono. L'app Assistente viene tolta di mezzo" +
                    " prima: si vede la schermata Home o l'app che era aperta sotto. Per contare le app," +
                    " leggere icone o widget.",
                JSONObject().put("domanda", tipo("string", "Cosa interessa sapere.")),
            ),
            funzione(
                "usa_schermo",
                "Esegue un compito usando le app come farebbe una persona: guarda lo schermo, tocca e" +
                    " scrive. Usalo per email (Gmail), WhatsApp e tutto ciò che non ha uno strumento" +
                    " diretto. Più lento.",
                JSONObject().put("obiettivo", tipo("string", "Compito completo e preciso, in italiano.")),
                listOf("obiettivo"),
            ),
        ))
    }
}
