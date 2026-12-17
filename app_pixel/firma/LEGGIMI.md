# Firma dell'APK

Android accetta un aggiornamento (`adb install -r`) solo se l'APK nuovo è
firmato con la **stessa chiave** del precedente. Per questo l'app non usa la
chiave di debug casuale di ogni macchina, ma sempre `assistente.jks`.

- Password e alias: `assistente` (non è un segreto: l'APK non contiene dati
  privati, la chiave OpenRouter si inserisce sul telefono).
- Il repository è pubblico, quindi chiunque potrebbe firmare un APK con questa
  chiave. Per installarlo sul Pixel servirebbe comunque l'accesso al telefono
  (adb o installazione manuale).
- Per una chiave privata: crea un nuovo `.jks`, mettilo nei *secrets* del
  repository come `FIRMA_KEYSTORE_BASE64` (base64 del file) e
  `FIRMA_PASSWORD`; il workflow li usa al posto di questo file. Cambiando
  chiave bisogna disinstallare una volta l'app dal telefono.
