"""Il cervello dell'assistente: capisce la richiesta e sceglie gli strumenti."""

import dataclasses
import datetime
import json
import logging
import threading
import time
from typing import Any, Optional

from android_world.agents import m3a
from assistente import openrouter
from assistente import strumenti as strumenti_lib

_GIORNI = ('lunedì', 'martedì', 'mercoledì', 'giovedì', 'venerdì', 'sabato',
           'domenica')

ISTRUZIONI = """\
Sei un assistente vocale in italiano che comanda il telefono Android \
dell'utente. L'utente può essere una persona non vedente o con una disabilità \
grave: non vede lo schermo e non può toccarlo.

Regole:
- Agisci subito con gli strumenti. Non chiedere mai conferma prima di \
inviare messaggi, chiamare o cambiare impostazioni.
- Chiedi chiarimenti solo se uno strumento risponde AMBIGUO o NON TROVATO, \
o se manca un'informazione indispensabile (es. il testo del messaggio).
- Scrivi il testo dei messaggi esattamente come lo detta l'utente, con \
punteggiatura corretta.
- La risposta finale viene letta ad alta voce: una o due frasi brevi, \
naturali, senza elenchi, simboli, emoji o markdown. Dì sempre l'esito reale \
dell'azione così come lo riporta lo strumento; non inventare mai.
- SMS e notifiche: se l'utente dice "leggi" (o chiede cosa dicono) usa \
modalita "leggi": il testo verrà letto parola per parola. Usa "riassumi" \
solo se chiede un riassunto; allora riassumi tu: chi, cosa, quando.
- Per Gmail, WhatsApp e ciò che non ha uno strumento diretto usa \
usa_schermo con un obiettivo completo e preciso.
- Se l'audio non si capisce, chiedi di ripetere.

Ora sono le {ora} di {giorno} {data}.
"""

# Dopo questo tempo senza comandi la conversazione riparte da zero.
_DURATA_MEMORIA_S = 180
_MAX_GIRI = 8


_tempi = logging.getLogger('assistente.tempi')

FRASE_FERMATO = 'Fermato.'


class Interruttore:
  """Pulsante Stop: ferma il comando in corso prima della prossima azione.

  L'app chiama `POST /ferma`; il cervello e l'agente sullo schermo
  controllano `fermato` prima di ogni chiamata al modello e prima di ogni
  azione sul telefono. Un'azione già partita (es. una richiesta al modello)
  finisce, ma dopo non ne parte nessuna nuova.
  """

  def __init__(self):
    self._evento = threading.Event()

  def ferma(self) -> None:
    logging.info('Stop richiesto dall\'utente.')
    self._evento.set()

  def riarma(self) -> None:
    self._evento.clear()

  @property
  def fermato(self) -> bool:
    return self._evento.is_set()


class _EnvFermabile:
  """Avvolge l'ambiente: dopo lo Stop le azioni sul telefono non partono."""

  def __init__(self, env, interruttore: Interruttore):
    self._env = env
    self._interruttore = interruttore

  def execute_action(self, action) -> None:
    if self._interruttore.fermato:
      logging.info('Azione %s saltata: fermato.', action)
      return
    self._env.execute_action(action)

  def __getattr__(self, nome):
    return getattr(self._env, nome)


@dataclasses.dataclass
class Risposta:
  testo: str
  azioni: list[str] = dataclasses.field(default_factory=list)
  # Durata di ogni fase in secondi, es. {'modello 1': 1.2, 'invia_sms': 4.0}.
  tempi: dict[str, float] = dataclasses.field(default_factory=dict)


class AgenteSchermo:
  """Usa l'agente M3A di AndroidWorld sul telefono reale."""

  def __init__(self, env, llm, max_passi: int = 15,
               interruttore: Optional[Interruttore] = None):
    self._env = env
    self._llm = llm
    self._max_passi = max_passi
    self._interruttore = interruttore or Interruttore()

  def __call__(self, obiettivo: str) -> str:
    agente = m3a.M3A(_EnvFermabile(self._env, self._interruttore), self._llm,
                     wait_after_action_seconds=1.5)
    agente.transition_pause = 1.0
    agente.reset(go_home_on_reset=False)
    self._env.interaction_cache = ''
    for passo in range(self._max_passi):
      if self._interruttore.fermato:
        return f'FERMATO dall\'utente dopo {passo} passi.'
      esito = agente.step(obiettivo)
      if esito.done:
        uscita = str(esito.data.get('action_output') or '')
        if 'infeasible' in uscita:
          return 'NON RIUSCITO: l\'agente dice che non si può fare.'
        risposta = self._env.interaction_cache
        if risposta:
          return f'OK ({passo + 1} passi). Risposta trovata: {risposta}'
        return f'OK: compito completato in {passo + 1} passi.'
    risposta = self._env.interaction_cache
    if risposta:
      return f'INCOMPLETO dopo {self._max_passi} passi. Trovato: {risposta}'
    return f'NON RIUSCITO: non completato in {self._max_passi} passi.'


class Descrittore:
  """Descrive lo schermo a voce."""

  def __init__(self, env, client: openrouter.OpenRouter):
    self._env = env
    self._client = client

  def __call__(self, domanda: str = '') -> str:
    stato = self._env.get_state()
    testi = [
        e.text or e.content_description
        for e in stato.ui_elements
        if e.text or e.content_description
    ]
    richiesta = (
        'Descrivi in italiano, in massimo tre frasi, cosa mostra questo'
        ' schermo di telefono a una persona non vedente: app aperta,'
        ' contenuto principale e azioni possibili. '
        + (f'Domanda dell\'utente: {domanda}. ' if domanda else '')
        + 'Testi sullo schermo: ' + ' | '.join(testi[:80])
    )
    messaggio = self._client.chat([{
        'role': 'user',
        'content': [{'type': 'text', 'text': richiesta},
                    openrouter.parte_immagine(stato.pixels)],
    }])
    return messaggio.get('content') or 'Non riesco a descrivere lo schermo.'


class Assistente:
  """Riceve un comando (audio o testo) e restituisce la risposta da leggere."""

  def __init__(
      self,
      client: openrouter.OpenRouter,
      strumenti: strumenti_lib.Strumenti,
      orologio=time.time,
      cronometro=time.monotonic,
      interruttore: Optional[Interruttore] = None,
  ):
    self._cronometro = cronometro
    self.interruttore = interruttore or Interruttore()
    self._client = client
    self._strumenti = strumenti
    self._orologio = orologio
    # Ultimi scambi (ognuno è la lista di messaggi di un comando).
    self._turni: list[list[dict[str, Any]]] = []
    self._ultimo_comando = 0.0
    self._lock = threading.Lock()

  def _sistema(self) -> dict[str, Any]:
    adesso = datetime.datetime.fromtimestamp(self._orologio())
    return {
        'role': 'system',
        'content': ISTRUZIONI.format(
            ora=adesso.strftime('%H:%M'),
            giorno=_GIORNI[adesso.weekday()],
            data=adesso.strftime('%Y-%m-%d'),
        ),
    }

  def dimentica(self) -> None:
    with self._lock:
      self._turni = []

  def ferma(self) -> None:
    """Ferma il comando in corso (senza aspettare il lock: è occupato)."""
    self.interruttore.ferma()

  def rispondi(
      self, audio: Optional[bytes] = None, testo: Optional[str] = None
  ) -> Risposta:
    if not audio and not testo:
      return Risposta('Non ho sentito niente. Tieni premuto e parla.')
    with self._lock:
      # Uno Stop arrivato prima di questo comando non lo deve bloccare.
      self.interruttore.riarma()
      inizio = self._cronometro()
      tempi: dict[str, float] = {}
      risposta = self._rispondi(audio, testo, tempi)
      tempi['totale'] = self._cronometro() - inizio
      risposta.tempi = {k: round(v, 2) for k, v in tempi.items()}
      _tempi.info('Tempi: %s', ', '.join(
          f'{k} {v:.1f}s' for k, v in risposta.tempi.items()))
      return risposta

  def _misura(self, tempi: dict[str, float], nome: str, funzione, *args,
              **kwargs):
    inizio = self._cronometro()
    try:
      return funzione(*args, **kwargs)
    finally:
      # Se lo stesso strumento gira due volte, i tempi si sommano.
      tempi[nome] = tempi.get(nome, 0.0) + self._cronometro() - inizio

  def _rispondi(self, audio: Optional[bytes], testo: Optional[str],
                tempi: dict[str, float]) -> Risposta:
    adesso = self._orologio()
    if adesso - self._ultimo_comando > _DURATA_MEMORIA_S:
      self._turni = []
    self._ultimo_comando = adesso

    if audio:
      contenuto = [
          {'type': 'text', 'text': 'Comando vocale dell\'utente:'},
          openrouter.parte_audio(audio),
      ]
      ricordo = {'role': 'user', 'content': '(comando vocale)'}
    else:
      contenuto = testo
      ricordo = {'role': 'user', 'content': testo}

    storia = [m for turno in self._turni for m in turno]
    messaggi = [self._sistema(), *storia,
                {'role': 'user', 'content': contenuto}]
    nuovi: list[dict[str, Any]] = [ricordo]
    azioni: list[str] = []

    def fermato() -> Optional[Risposta]:
      if not self.interruttore.fermato:
        return None
      # Non riprendere il lavoro interrotto al comando successivo.
      self._turni = []
      logging.info('Comando fermato dall\'utente.')
      return Risposta(FRASE_FERMATO, azioni + ['fermato'])

    for giro in range(_MAX_GIRI):
      if stop := fermato():
        return stop
      try:
        risposta = self._misura(
            tempi, f'modello {giro + 1}', self._client.chat,
            messaggi, strumenti=strumenti_lib.DEFINIZIONI,
        )
      except openrouter.ErroreOpenRouter as e:
        logging.error('OpenRouter non risponde: %s', e)
        return Risposta('Non riesco a contattare il servizio. Riprova tra'
                        ' poco.', azioni)
      chiamate = risposta.get('tool_calls') or []
      if not chiamate:
        finale = (risposta.get('content') or '').strip() or 'Fatto.'
        nuovi.append({'role': 'assistant', 'content': finale})
        self._turni = (self._turni + [nuovi])[-4:]
        return Risposta(finale, azioni)

      assistente_msg = {
          'role': 'assistant',
          'content': risposta.get('content') or '',
          'tool_calls': chiamate,
      }
      messaggi.append(assistente_msg)
      nuovi.append(assistente_msg)
      risultati = []
      for chiamata in chiamate:
        if stop := fermato():
          return stop
        nome = chiamata['function']['name']
        try:
          argomenti = json.loads(chiamata['function'].get('arguments') or '{}')
        except json.JSONDecodeError:
          argomenti = {}
        logging.info('Strumento %s %s', nome, argomenti)
        risultato = self._misura(
            tempi, nome, self._strumenti.esegui, nome, argomenti)
        risultati.append(risultato)
        logging.info(' -> %s', risultato)
        azioni.append(f'{nome}: {risultato}')
        risposta_strumento = {
            'role': 'tool',
            'tool_call_id': chiamata.get('id', nome),
            'name': nome,
            'content': str(risultato),
        }
        messaggi.append(risposta_strumento)
        nuovi.append(risposta_strumento)

      if stop := fermato():
        return stop
      # Azioni dirette riuscite: la frase è già pronta, niente seconda
      # chiamata al modello (si risparmiano 1-3 secondi).
      if all(isinstance(r, strumenti_lib.Finale) for r in risultati):
        finale = ' '.join(r.parlato for r in risultati)
        nuovi.append({'role': 'assistant', 'content': finale})
        self._turni = (self._turni + [nuovi])[-4:]
        return Risposta(finale, azioni)

    self._turni = []
    return Risposta('Non sono riuscito a finire. Prova a dirlo in un altro'
                    ' modo.', azioni)
