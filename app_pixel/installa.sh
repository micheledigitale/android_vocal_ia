#!/usr/bin/env bash
# Installa o aggiorna l'app Assistente sul telefono collegato con adb.
#
#   ./installa.sh                 scarica l'ultima versione da GitHub e la installa
#   ./installa.sh percorso.apk    installa un APK già scaricato
#
# Dà anche i permessi (microfono, SMS, contatti...) e attiva il servizio di
# accessibilità e l'accesso alle notifiche, senza toccare TalkBack.
set -euo pipefail

PACCHETTO=it.assistente.vocale
URL=https://github.com/micheledigitale/android_vocal_ia/releases/download/app-ultima/assistente.apk

ADB=${ADB_PATH:-$(command -v adb || true)}
[ -z "$ADB" ] && [ -x "$HOME/platform-tools/adb" ] && ADB="$HOME/platform-tools/adb"
[ -z "$ADB" ] && { echo "adb non trovato (imposta ADB_PATH)."; exit 1; }

if [ $# -ge 1 ]; then
  APK=$1
else
  APK="${TMPDIR:-/tmp}/assistente.apk"
  echo "Scarico l'ultima versione..."
  curl -fL --progress-bar -o "$APK" "$URL"
fi

"$ADB" get-state >/dev/null || { echo "Nessun telefono collegato."; exit 1; }

echo "Installo $APK ..."
if ! "$ADB" install -r "$APK"; then
  echo
  echo "Installazione rifiutata. Se dice INSTALL_FAILED_UPDATE_INCOMPATIBLE la"
  echo "versione sul telefono ha un'altra firma: disinstallala una volta con"
  echo "  $ADB uninstall $PACCHETTO"
  echo "e rilancia questo script."
  exit 1
fi

echo "Do i permessi..."
for p in RECORD_AUDIO CALL_PHONE ANSWER_PHONE_CALLS SEND_SMS READ_SMS READ_CONTACTS \
         WRITE_CONTACTS READ_CALL_LOG READ_CALENDAR WRITE_CALENDAR; do
  "$ADB" shell pm grant $PACCHETTO android.permission.$p 2>/dev/null || echo "  (non dato: $p)"
done
"$ADB" shell appops set $PACCHETTO WRITE_SETTINGS allow || true
"$ADB" shell cmd notification allow_dnd $PACCHETTO || true
"$ADB" shell cmd notification allow_listener $PACCHETTO/$PACCHETTO.AscoltaNotifiche || true

# Servizio di accessibilità: si aggiunge a quelli già attivi (es. TalkBack).
SERVIZIO=$PACCHETTO/$PACCHETTO.ServizioAccessibilita
ATTIVI=$("$ADB" shell settings get secure enabled_accessibility_services | tr -d '\r')
if [[ "$ATTIVI" != *"$SERVIZIO"* ]]; then
  if [ -z "$ATTIVI" ] || [ "$ATTIVI" = "null" ]; then NUOVI=$SERVIZIO; else NUOVI="$ATTIVI:$SERVIZIO"; fi
  "$ADB" shell settings put secure enabled_accessibility_services "$NUOVI"
  "$ADB" shell settings put secure accessibility_enabled 1
fi

VERSIONE=$("$ADB" shell dumpsys package $PACCHETTO | grep -m1 versionName | tr -d ' \r')
echo "Fatto: $VERSIONE. Apri l'app Assistente sul telefono."
