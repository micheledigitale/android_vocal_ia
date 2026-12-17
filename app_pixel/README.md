# App Assistente per Pixel (autonoma)

L'app funziona **da sola sul telefono**: niente Mac, niente server Python.
Tieni premuto il pulsante giallo, parla, rilascia. L'audio va direttamente a
OpenRouter (Gemini), e l'app esegue il comando con le API di Android.

| Cosa | Come lo fa |
|---|---|
| Chiamate, chiudere la chiamata, chiamate recenti | API Telefono e registro chiamate |
| SMS: invio (senza conferma) e lettura | `SmsManager` e archivio SMS |
| Contatti: ricerca "a orecchio", nuovo contatto | Rubrica di Android |
| Calendario: leggere e creare eventi | Calendario di Android |
| Notifiche | Accesso alle notifiche |
| Volume, torcia, luminosità, Non disturbare, aprire app | API di sistema |
| Wi-Fi e Bluetooth | Apre il pannello e il servizio di accessibilità tocca l'interruttore |
| Gmail, WhatsApp, tutto il resto; "cosa c'è sullo schermo?" | Agente che guarda lo schermo e tocca, tramite il servizio di accessibilità |

Serve solo una connessione a internet (Wi-Fi o dati) e una chiave OpenRouter.

## Prima installazione (una volta)

Sul Mac serve solo `adb` (cartella `~/platform-tools`, già presente) e il
telefono collegato col cavo con il debug USB attivo.

1. Se sul telefono c'è la vecchia versione (0.x, quella che parlava col Mac),
   disinstallala una volta, perché era firmata con un'altra chiave:

   ```bash
   ~/platform-tools/adb uninstall it.assistente.vocale
   ```

2. Installa l'ultima versione:

   ```bash
   cd android_vocal_ia/app_pixel
   ./installa.sh
   ```

   Lo script scarica l'APK dalla release
   [app-ultima](https://github.com/micheledigitale/android_vocal_ia/releases/tag/app-ultima),
   lo installa, dà i permessi (microfono, telefono, SMS, contatti, calendario,
   luminosità, Non disturbare, notifiche) e attiva il servizio di accessibilità
   **aggiungendolo** a quelli già attivi: TalkBack resta acceso.

3. Sul telefono apri **Assistente**, tocca **Impostazioni** in basso, incolla
   la chiave OpenRouter e premi **Salva**. Nella stessa schermata vedi se
   manca qualche permesso, con i pulsanti per darlo a mano.

Da qui in poi il cavo non serve più.

## Aggiornare

Ogni push che tocca `app_pixel/` compila un nuovo APK (workflow
**App Pixel (APK)**) e sostituisce la release `app-ultima`. Per aggiornare il
telefono:

```bash
cd android_vocal_ia/app_pixel
./installa.sh
```

È sempre `adb install -r`: la chiave OpenRouter e le impostazioni restano.
Funziona perché ogni APK è firmato con la stessa chiave
(`firma/assistente.jks`, vedi [firma/LEGGIMI.md](firma/LEGGIMI.md)) e ha un
numero di versione più alto del precedente (numero del run di CI). La versione
installata si legge in fondo alla schermata Impostazioni.

Senza lo script: scarica `assistente.apk` dalla release (o l'artefatto
`assistente-apk` del run) e lancia `adb install -r assistente.apk`.

Wi-Fi in alternativa al cavo: `adb pair` / `adb connect` (Debug wireless nelle
Opzioni sviluppatore), poi lo stesso script.

## Se qualcosa non va

- **"Manca la chiave di OpenRouter"**: Impostazioni nell'app, incolla la chiave.
- **Schermo, Wi-Fi o Bluetooth non funzionano**: il servizio di accessibilità è
  spento. Impostazioni del telefono > Accessibilità > Assistente. Se Android
  dice "Impostazione con limitazioni", apri Info app > menu ⋮ > *Consenti
  impostazioni con limitazioni* e riprova. Lo script lo attiva già via adb.
- **Notifiche non lette**: Impostazioni > Notifiche > Accesso alle notifiche >
  Assistente.
- **Log** (per capire tempi ed errori): `adb logcat -s Assistente`.

## Sviluppo

- Codice in `app/src/main/java/it/assistente/vocale/`, Kotlin senza librerie
  esterne: `Cervello.kt` (conversazione e strumenti scelti dal modello),
  `Strumenti.kt`, `AgenteSchermo.kt`, `ServizioAccessibilita.kt`,
  `OpenRouter.kt`, `Rubrica.kt`.
- Non serve Android Studio: compila GitHub Actions.
- Modelli predefiniti: `google/gemini-3.5-flash-lite` per ascoltare e decidere,
  `google/gemini-3.5-flash` per lo schermo; si cambiano dalle Impostazioni.
- La cartella `assistente/` (Python, Mac + adb) è la versione precedente e non
  serve più per usare l'app.
