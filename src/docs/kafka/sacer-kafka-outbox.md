# Integrazione Apache Kafka e Transactional Outbox Pattern in SACER / SacerWS

Panoramica dell'integrazione di **Apache Kafka** come broker di messaggistica per le code
asincrone di SACER e SacerWS, con supporto al **Transactional Outbox Pattern** e al
**JDBC Source Connector** di Kafka Connect, in affiancamento al broker JMS "embedded"
esistente (ActiveMQ Artemis / JBoss EAP).

La soluzione riprende il modello già realizzato su PING (MEV #40642) e lo adatta alle
specificità di SACER. Il documento descrive il lavoro svolto, le scelte tecniche e
architetturali, il funzionamento del sistema e l'analisi effettuata (in particolare su
gestione dei timestamp, partizionamento e idempotenza dei consumer).

| MEV | Progetto | Ambito |
|---|---|---|
| #40643 | SACER | Producer code *Indice AIP UD* e *Indici AIP UD da elaborare*, tabella `ARO_OUTBOX_EVENT`, tutti i consumer Kafka |
| #41381 | SacerWS | Producer coda *Elenchi da elaborare*, tabella `VRS_OUTBOX_EVENT` |

## Indice

1. [Scenario](#scenario)
2. [Soluzione](#soluzione)
3. [Code coinvolte](#code-coinvolte)
4. [Le tabelle outbox](#le-tabelle-outbox-aro_outbox_event-e-vrs_outbox_event)
5. [Gestione dei timestamp (UTC)](#gestione-dei-timestamp-utc)
6. [Producer](#producer)
7. [Consumer](#consumer)
8. [Partizionamento e concorrenza](#partizionamento-e-concorrenza)
9. [Idempotenza dei consumer](#idempotenza-dei-consumer)
10. [Confronto JMS vs Kafka](#confronto-jms-vs-kafka)
11. [Coesistenza e fallback JMS / Kafka](#coesistenza-e-fallback-jms--kafka)
12. [Configurazione del JDBC Source Connector](#configurazione-del-jdbc-source-connector)
13. [Parametri di configurazione](#parametri-di-configurazione)
14. [Rilascio](#rilascio)
15. [Monitoraggio e best practices](#monitoraggio-e-best-practices)
16. [Differenze rispetto a PING](#differenze-rispetto-a-ping)
17. [Punti aperti](#punti-aperti)

---

## Scenario

SACER utilizza code JMS (broker embedded in JBoss EAP) per disaccoppiare i job schedulati e i
servizi di versamento dalle elaborazioni asincrone legate a elenchi di versamento e indici AIP.
Le code oggetto dell'intervento sono tre:

- **Elenchi da elaborare** (`ElenchiDaElabQueue`): alimentata da **SacerWS** a ogni versamento
  di unità documentaria, aggiunta documento o aggiornamento metadati; il consumer inserisce
  l'oggetto versato nell'elenco di versamento corretto secondo i criteri di raggruppamento.
- **Indici AIP UD da elaborare**: alimentata dal job SACER *Coda indici AIP da elaborare*
  (fase 2 degli elenchi validati); il consumer verifica l'unità documentaria nell'elenco e la
  registra per la generazione dell'indice AIP.
- **Indice AIP UD**: alimentata dal job SACER *Creazione indice AIP*; il consumer genera
  l'indice AIP dell'unità documentaria.

```mermaid
flowchart LR
    subgraph WS["JBoss EAP - SacerWS"]
        PWS["Servizi di versamento<br/>(VersamentoSync, AggiuntaAllSync,<br/>SalvataggioUpdVersamento)"]
    end
    subgraph SACER["JBoss EAP - SACER"]
        J1["Job Coda indici AIP<br/>da elaborare"]
        J2["Job Creazione<br/>indice AIP"]
        Q1["ElenchiDaElabQueue"]
        Q2["Coda Indici AIP UD<br/>da elaborare"]
        Q3["Coda Indice AIP UD"]
        M1["ConsumerCodaElenchiDaElabMdb"]
        M2["ConsumerCodaIndiciAipDaElabMdb"]
        M3["ConsumerCodaIndiceAipUnitaDocMdb"]
    end
    DB[("Oracle DB<br/>schema SACER")]

    PWS -->|"JMS send (XA)"| Q1 --> M1
    J1 -->|"JMS send (XA)"| Q2 --> M2
    J2 -->|"JMS send (XA)"| Q3 --> M3
    PWS & J1 & J2 -->|"UPDATE stato"| DB
    M1 & M2 & M3 -->|"elaborazione"| DB
```

Il broker JMS embedded garantisce l'atomicità tramite **transazioni XA**: l'invio del messaggio
e l'aggiornamento dello stato applicativo avvengono nello stesso commit distribuito coordinato
da JBoss. Allo stesso modo, lato consumer, la presa in carico del messaggio e le scritture sul
database fanno parte della stessa transazione XA.

Spostando il broker su **Apache Kafka remoto** le transazioni XA non sono più disponibili
(Kafka non implementa il protocollo XA). Si presenta quindi il problema del **dual-write**:
aggiornare il database e pubblicare su Kafka sono due operazioni distinte, non coordinabili in
un unico commit, con il rischio di inconsistenze in caso di errore tra le due.

## Soluzione

Si adotta il **Transactional Outbox Pattern**: invece di scrivere direttamente su Kafka, il
producer inserisce un evento in una **tabella outbox** del database **nella stessa
transazione** che aggiorna lo stato applicativo. Il **JDBC Source Connector** di Kafka Connect
legge periodicamente la tabella e pubblica gli eventi su Kafka. I consumer sono **Spring bean
con `@KafkaListener`**, tutti deployati in SACER.

Sono previste **due tabelle outbox**, una per applicazione producer:

- `ARO_OUTBOX_EVENT` — scritta da SACER, unica per le code *Indice AIP UD* e *Indici AIP UD da
  elaborare* (il topic di destinazione è determinato da `AGGREGATETYPE`);
- `VRS_OUTBOX_EVENT` — scritta da SacerWS, dedicata alla coda *Elenchi da elaborare*.

La separazione per applicazione rende ogni producer proprietario della propria tabella (DDL,
connettore, prefisso dei topic, job di pulizia) e permette di abilitare/disabilitare Kafka in
modo indipendente sui due applicativi.

```mermaid
flowchart LR
    subgraph WS["JBoss EAP - SacerWS"]
        PWS["Producer versamento<br/>(JmsProducerUtilEjb)"]
    end
    subgraph SACER["JBoss EAP - SACER"]
        PJ["Producer job<br/>(Creazione indice AIP,<br/>Coda indici AIP da elab.)"]
        L1["ConsumerCodaElenchiDaElabBean"]
        L2["ConsumerCodaIndiciAipUdDaElabBean"]
        L3["ConsumerCodaIndiceAipUdBean"]
    end
    subgraph DB["Oracle DB - schema SACER"]
        BT["Tabelle applicative<br/>(ARO_UNITA_DOC, ARO_DOC,<br/>ELV_ELENCO_VERS, ...)"]
        OV["VRS_OUTBOX_EVENT"]
        OA["ARO_OUTBOX_EVENT"]
    end
    subgraph Infra["Infrastruttura Kafka"]
        C1["sacerws-msg-relay<br/>JDBC Source Connector"]
        C2["sacer-msg-relay<br/>JDBC Source Connector"]
        K["Apache Kafka<br/>topic *.raw / *.raw.DLT"]
        SR["Schema Registry<br/>(Avro)"]
    end

    PWS -->|"stessa transazione"| BT
    PWS -->|"stessa transazione"| OV
    PJ -->|"stessa transazione"| BT
    PJ -->|"stessa transazione"| OA
    C1 -->|"polling"| OV
    C2 -->|"polling"| OA
    C1 & C2 -->|"publish"| K
    C1 & C2 -.-> SR
    K --> L1 & L2 & L3
    L1 & L2 & L3 -->|"business logic +<br/>PROCESSED=1"| DB
```

La garanzia fondamentale è che l'insert nella tabella outbox e l'aggiornamento dello stato
applicativo sono **atomici**: se la transazione fa rollback nessun evento viene pubblicato; se
fa commit, il connettore troverà l'evento e lo pubblicherà su Kafka.

## Code coinvolte

| | Elenchi da elaborare | Indici AIP UD da elaborare | Indice AIP UD |
|---|---|---|---|
| **Producer** | SacerWS: `VersamentoSyncBase`, `AggiuntaAllSync`, `SalvataggioUpdVersamento` (tramite `JmsProducerUtilEjb.manageMessageGroupingCodaElenchiDaElab`) | SACER job: `CodaIndiciAipUdDaElabEjb.elaboraUdPerLeFasi` | SACER job: `CreazioneIndiceAipEjb` → `ElaborazioneRigaIndiceAipDaElab.gestisciIndiceAipDaElaborareNelJob` |
| **Tabella outbox** | `VRS_OUTBOX_EVENT` | `ARO_OUTBOX_EVENT` | `ARO_OUTBOX_EVENT` |
| **`AGGREGATETYPE`** | `ELENCHI_DA_ELAB` | `INDICI_AIP_UD_DA_ELAB` | `INDICE_AIP_UD` |
| **`TYPE`** | `CodaElenchiDaElab` | `CodaIndiciAIPUDDaElab` | `CodaIndiceAipUnitaDoc` |
| **`AGGREGATEID` (chiave Kafka)** | `ID_STRUT` (ex `JMSXGroupID`) | `ID_UNITA_DOC` | `ID_UNITA_DOC` |
| **Topic** | `<prefix>.sacerws.elenchi_da_elab.raw` | `<prefix>.sacer.indici_aip_ud_da_elab.raw` | `<prefix>.sacer.indice_aip_ud.raw` |
| **Payload** | `PayLoad` (idStrut, id, tipoEntitaSacer, stato, aaKeyUnitaDoc, dtCreazione, idCriterio, idLogJob, isTheFirst, isTheLast) | `PayloadCodaIndiciAipUdDaElab` (idElencoVersDaElab, idUnitaDoc, statoElencoUd) | `PayloadCodaIndiceAipUd` (idIndiceAipDaElab) |
| **Consumer JMS** | `ConsumerCodaElenchiDaElabMdb` | `ConsumerCodaIndiciAipDaElabMdb` | `ConsumerCodaIndiceAipUnitaDocMdb` |
| **Consumer Kafka** | `ConsumerCodaElenchiDaElabBean` | `ConsumerCodaIndiciAipUdDaElabBean` | `ConsumerCodaIndiceAipUdBean` |
| **Logica comune JMS/Kafka** | `ElaboraCodaElenchiDaElabEjb.elaboraPayload` | `ElaboraCodaIndiciAipDaElabEjb.elaboraMessaggioCoda` | `ElaborazioneRigaIndiceAipDaElab.gestisciIndiceAipDaElab` |
| **Timeout transazione** | 900 s | 1800 s | 7200 s |
| **Parametro broker** | `PRODUCER_BROKER_TYPE_ELENCHI_DA_ELAB` | `PRODUCER_BROKER_TYPE_INDICI_AIP` | `PRODUCER_BROKER_TYPE_INDICI_AIP` |

Il nome del topic è derivato da `AGGREGATETYPE` dalla catena di trasformazioni del connettore
(vedi [Configurazione del JDBC Source Connector](#configurazione-del-jdbc-source-connector)):
i valori di `AGGREGATETYPE` in `OutboxConstants` devono restare allineati ai nomi dei topic.

La scelta della chiave replica la semantica di ordinamento JMS: per *Elenchi da elaborare*
`ID_STRUT` corrisponde al `JMSXGroupID` usato finora (serializzazione per struttura, necessaria
perché gli oggetti della stessa struttura alimentano gli stessi elenchi); per le code degli
indici AIP la chiave `ID_UNITA_DOC` serializza gli eventi della stessa unità documentaria.

## Le tabelle outbox: `ARO_OUTBOX_EVENT` e `VRS_OUTBOX_EVENT`

Le due tabelle hanno struttura identica, che riprende le convenzioni di **Debezium** per il
pattern outbox (`id`, `aggregatetype`, `aggregateid`, `type`, `payload`), adottate come
standard nell'ecosistema Kafka indipendentemente dal connettore utilizzato.

```mermaid
erDiagram
    ARO_OUTBOX_EVENT {
        NUMBER ID_OUTBOX_EVENT PK "identity - id per idempotenza consumer"
        VARCHAR2 ID UK "UUID evento - tracing"
        VARCHAR2 AGGREGATETYPE "routing verso il topic"
        VARCHAR2 AGGREGATEID "chiave Kafka - partizione"
        VARCHAR2 TYPE "tipo evento"
        CLOB PAYLOAD "JSON - CHECK IS JSON"
        NUMBER ID_INCREMENT UK "DEFAULT sequence - colonna incrementing"
        TIMESTAMP CREATED_AT "DEFAULT UTC - colonna timestamp"
        NUMBER PROCESSED "0 pendente - 1 elaborato"
        TIMESTAMP PROCESSED_AT "UTC - usato dal cleanup"
    }
```

| Colonna | Valorizzazione | Utilizzo |
|---|---|---|
| `ID_OUTBOX_EVENT` | Identity | Chiave primaria, letta dai consumer per il controllo di idempotenza |
| `ID` | UUID applicativo | Tracing distribuito producer → consumer |
| `AGGREGATETYPE` | Producer | Determina il topic di destinazione |
| `AGGREGATEID` | Producer | Chiave del messaggio Kafka → partizione |
| `TYPE` | Producer | Tipo evento (stesso valore della property JMS `tipoPayload`) |
| `PAYLOAD` | Producer | JSON, constraint `IS JSON` |
| `ID_INCREMENT` | `DEFAULT S<tab>_INC.NEXTVAL` | Colonna *incrementing* del connettore |
| `CREATED_AT` | `DEFAULT SYS_EXTRACT_UTC(SYSTIMESTAMP)` | Colonna *timestamp* del connettore (UTC) |
| `PROCESSED` / `PROCESSED_AT` | Consumer | Idempotenza e job di pulizia |

`ID_INCREMENT` e `CREATED_AT` sono valorizzati dal database: le entity JPA (`AroOutboxEvent`,
`VrsOutboxEvent`) li mappano come non inseribili.

Scelte di dettaglio:

- **Sequence `NOCACHE NOORDER`**: `NOCACHE` rende i valori monotoni anche in RAC (un unico
  punto di allocazione), `ORDER` non aggiunge garanzie utili perché il connettore ordina per
  `(CREATED_AT, ID_INCREMENT)` e l'ordinamento rilevante è quello per chiave sul topic.
  Allineato a PING.
- **Indici**: `(CREATED_AT, ID_INCREMENT)` per la query di polling del connettore;
  `(PROCESSED, PROCESSED_AT)` per il job di pulizia e per la query di monitoraggio.
- **Pulizia**: job Oracle Scheduler giornalieri (`JOB_CLEANUP_ARO_OUTBOX_EVENT` alle 02:00,
  `JOB_CLEANUP_VRS_OUTBOX_EVENT` alle 02:30) che eliminano in batch da 10.000 righe gli eventi
  con `PROCESSED=1` e `PROCESSED_AT` più vecchio di **4 giorni**. La retention è volutamente
  superiore alla retention dei topic (3 giorni): un record ancora presente sul topic ha sempre
  la sua riga outbox.

## Gestione dei timestamp (UTC)

### Perché UTC

In modalità `timestamp+incrementing` il connettore legge le righe con
`CREATED_AT < now - timestamp.delay.interval.ms`, dove *now* è ottenuto dal DB
(`SELECT CURRENT_TIMESTAMP FROM DUAL`) e convertito con `db.timezone`, e procede in avanti
memorizzando l'ultima coppia `(CREATED_AT, ID_INCREMENT)` letta.

Se `CREATED_AT` fosse in ora locale (come avviene su PING, dove `CURRENT_TIMESTAMP` restituisce
l'ora della sessione *Europe/Berlin*), al **passaggio dall'ora legale all'ora solare** l'orologio
locale torna indietro di un'ora:

```mermaid
sequenceDiagram
    participant P as Producer
    participant T as Outbox (ora locale)
    participant C as Connector
    Note over P,C: Ultima domenica di ottobre, ore 02:59 CEST
    P->>T: INSERT evento A, CREATED_AT 02:59:50
    C->>T: poll
    T-->>C: evento A
    Note over C: offset salvato = 02:59:50
    Note over P,C: Alle 03:00 CEST l'orologio torna alle 02:00 CET
    P->>T: INSERT evento B, CREATED_AT 02:10:00
    C->>T: poll WHERE CREATED_AT > 02:59:50
    T-->>C: nessuna riga
    Note over C: evento B mai pubblicato - PERSO
```

Tutti gli eventi inseriti tra le 02:00 e le 02:59:50 della seconda occorrenza dell'ora vengono
saltati. Con `CREATED_AT` in **UTC** la sequenza dei timestamp è sempre monotona e il problema
non si presenta.

### Scelte adottate

- `CREATED_AT DEFAULT SYS_EXTRACT_UTC(SYSTIMESTAMP)`: valore UTC calcolato dal DB, indipendente
  dal fuso della sessione e dell'application server; `PROCESSED_AT` è valorizzato dal consumer
  con `LocalDateTime.now(ZoneOffset.UTC)`.
- Connettore con `db.timezone=UTC`, così che il *now* usato per il confronto sia coerente.
- Colonna di tipo `TIMESTAMP` semplice: il JDBC Source Connector **non supporta** colonne
  `TIMESTAMP WITH TIME ZONE` / `WITH LOCAL TIME ZONE` (i tipi Oracle -101/-102 non sono mappati
  in `GenericDatabaseDialect` e la colonna timestamp risulta "non trovata"), quindi l'offset
  `+01:00` restituito da `SYSTIMESTAMP` non può essere conservato nella colonna.
- `timestamp.delay.interval.ms=15000` (PING: 2000): margine per le transazioni lunghe dei job
  producer, che inseriscono l'evento all'inizio della transazione e committano più tardi. Una
  riga committata dopo `CREATED_AT + delay` viene saltata dal connettore: il ritardo deve
  coprire il tempo tra insert e commit.

Per la lettura in ora locale (consultazione/monitoraggio):

```sql
SELECT ID_OUTBOX_EVENT,
       CAST(FROM_TZ(CREATED_AT, 'UTC') AT TIME ZONE 'Europe/Rome' AS TIMESTAMP) AS CREATED_AT_LOCAL
  FROM ARO_OUTBOX_EVENT;
```

## Producer

La scelta del broker è controllata da un **parametro applicativo** letto a ogni esecuzione
(`APL_PARAM_APPLIC`, livello APPLIC, valori `JMS` | `KAFKA`, default `JMS`). In assenza del
parametro il comportamento è JMS (`getValoreParamApplicByApplicIfPresent` +
`CostantiDB.BrokerType.isKafka`).

```mermaid
flowchart TD
    S["Producer (job SACER / servizio SacerWS)"] --> R{"PRODUCER_BROKER_TYPE_*"}
    R -->|"JMS o assente"| J["Aggiorna stato applicativo<br/>+ send JMS (XA)"]
    R -->|"KAFKA"| O["Aggiorna stato applicativo<br/>+ INSERT tabella outbox<br/>(stessa transazione)"]
```

- **SACER – Indice AIP UD**: `CreazioneIndiceAipEjb` legge il parametro una volta per
  esecuzione e lo passa a `gestisciIndiceAipDaElaborareNelJob` (REQUIRES_NEW), che imposta
  `FL_IN_CODA=1` su `ARO_INDICE_AIP_UD_DA_ELAB` e registra l'evento in `ARO_OUTBOX_EVENT`.
- **SACER – Indici AIP UD da elaborare**: `CodaIndiciAipUdDaElabEjb` legge il parametro e lo
  propaga fino a `elaboraUdPerLeFasi` (REQUIRES_NEW), che porta ud/doc/upd nello stato
  `IN_CODA_JMS_INDICE_AIP_DA_ELAB` e registra l'evento. Il nome dello stato è rimasto
  invariato anche per Kafka per non impattare viste e logiche esistenti.
- **SacerWS – Elenchi da elaborare**: `JmsProducerUtilEjb.manageMessageGroupingCodaElenchiDaElab`
  sceglie tra `manageMessageGroupingInFormatoJson` (JMS, con `JMSXGroupID`) e
  `manageMessageGroupingOutboxPattern` (insert su `VRS_OUTBOX_EVENT` con `AGGREGATEID = groupId`).
  L'inserimento avviene nella transazione del versamento.

## Consumer

### Logica condivisa JMS / Kafka

La business logic dei tre MDB è stata estratta in EJB condivisi, invocati sia dagli MDB JMS sia
dai listener Kafka: i due canali eseguono esattamente lo stesso codice applicativo.

```mermaid
flowchart LR
    M1["ConsumerCodaElenchiDaElabMdb"] --> E1["ElaboraCodaElenchiDaElabEjb<br/>.elaboraPayload"]
    K1["ConsumerCodaElenchiDaElabBean"] --> E1
    M2["ConsumerCodaIndiciAipDaElabMdb"] --> E2["ElaboraCodaIndiciAipDaElabEjb<br/>.elaboraMessaggioCoda"]
    K2["ConsumerCodaIndiciAipUdDaElabBean"] --> E2
    M3["ConsumerCodaIndiceAipUnitaDocMdb"] --> E3["ElaborazioneRigaIndiceAipDaElab<br/>.gestisciIndiceAipDaElab"]
    K3["ConsumerCodaIndiceAipUdBean"] --> E3
    E1 --> T1["ElencoVersamentoEjb<br/>.manageUd/Doc/UpdConsumer<br/>(REQUIRES_NEW)"]
    E2 --> T2["elaboraUDFase2<br/>(REQUIRES_NEW)"]
```

I metodi `manageUdJms` / `manageDocJms` / `manageUpdJms` sono stati rinominati in
`manageUdConsumer` / `manageDocConsumer` / `manageUpdConsumer`, nome indipendente dal broker e
valido anche dopo la dismissione di JMS.

### Struttura del listener

Ogni listener è un bean Spring con `@KafkaListener` e `@Transactional` (JTA, timeout allineato
al `transactionTimeout` dell'MDB corrispondente):

```mermaid
sequenceDiagram
    participant K as Kafka
    participant L as KafkaListener
    participant O as Tabella outbox
    participant B as EJB business (condiviso con JMS)
    participant EH as DefaultErrorHandler
    K->>L: record Avro (chiave = AGGREGATEID)
    L->>O: find(ID_OUTBOX_EVENT)
    alt riga presente e PROCESSED = 1
        L-->>K: skip (warn) - offset committato
    else riga assente o PROCESSED = 0
        L->>B: elaborazione (lock + controllo stato)
        B-->>L: ok
        L->>O: PROCESSED=1, PROCESSED_AT=now UTC (se riga presente)
        L-->>K: commit JTA, poi commit offset (AckMode.RECORD)
    end
    opt eccezione
        L->>EH: rollback JTA, rilancio
        EH->>EH: retry 1s, 2s, 4s
        EH->>K: pubblicazione su topic .DLT, commit offset
    end
```

La traduzione delle eccezioni è centralizzata in `OutboxConsumerSupport.toListenerException`:
`SecurityException` e `IllegalStateException` (es. stato non previsto nel payload) sono
**non-retryable** e vanno direttamente in DLT, insieme a `JsonProcessingException` (payload non
deserializzabile); ogni altro errore è incapsulato in `SacerRuntimeException` e ritentato.

### Configurazione Spring Kafka (`KafkaConfiguration`, sacer-web)

| Impostazione | Valore | Motivazione |
|---|---|---|
| `enable.auto.commit` | `false` | commit dell'offset gestito dal container |
| `AckMode` | `RECORD` | commit dell'offset dopo ogni record elaborato con successo (o inviato in DLT) |
| `max.poll.records` | `1` | un record per poll: evita che elaborazioni lunghe saturino `max.poll.interval.ms` |
| `max.poll.interval.ms` | per listener: 1.200.000 / 2.100.000 / 7.500.000 | sempre maggiore del timeout di transazione (900 / 1800 / 7200 s) + margine, per evitare rebalance durante l'elaborazione |
| `auto.offset.reset` | `earliest` | vedi sotto |
| `isolation.level` | `read_committed` | ininfluente (il connettore non produce in transazione) |
| Deserializer | `ErrorHandlingDeserializer` + `KafkaAvroDeserializer` | record `GenericRecord` validati dallo Schema Registry |
| Error handler | `DefaultErrorHandler` + `DeadLetterPublishingRecoverer` | backoff esponenziale 1s → 2s → 4s (max 7s), poi DLT sulla stessa partizione |
| DLT | `<topic>.DLT`, retention infinita | conservazione degli eventi in errore per analisi e rielaborazione |
| Transaction manager | `JtaTransactionManager` | il listener partecipa alla transazione JTA di JBoss con gli EJB |

**`auto.offset.reset=earliest`**: la proprietà si applica solo quando il consumer group non ha
un offset committato valido; non influisce su riavvii e redeploy ordinari, in cui i consumer
ripartono dall'ultimo offset committato. Con `latest`, nei casi seguenti i consumer si
posizionerebbero in coda al topic **perdendo** i record già pubblicati:

- primo avvio del consumer group (primo rilascio, cambio `kafka.prefix` o `groupId`) con eventi
  già pubblicati dal connettore;
- offset scaduti (group senza consumer attivi oltre `offsets.retention.minutes`, default 7 gg);
- offset fuori range (consumer fermi oltre la retention del topic);
- aggiunta di partizioni (record prodotti sulle nuove partizioni prima della loro rilevazione).

Con `earliest` si rilegge al più il contenuto del topic (3 giorni): i record già elaborati sono
scartati dall'idempotenza dei consumer.

## Partizionamento e concorrenza

I topic hanno **8 partizioni** e fattore di replica 2. La chiave del record (`AGGREGATEID`)
determina la partizione: tutti gli eventi con la stessa chiave finiscono nella stessa
partizione e sono elaborati **in ordine, da un solo consumer alla volta**.

La `concurrency` del listener è per nodo; i consumer attivi sono
`min(partizioni, nodi × concurrency)`. La configurazione scelta assegna **una partizione per
consumer** in tutti gli ambienti, così che un messaggio lungo (es. generazione indice AIP) non
blocchi altre partizioni:

| Ambiente | Nodi | `kafka.concurrency.sacer.*` | Consumer attivi |
|---|---|---|---|
| SNAP / TEST / PREPROD | 2 | 4 | 8 |
| PROD | 8 | 1 | 8 |

```mermaid
flowchart LR
    subgraph Topic["topic - 8 partizioni"]
        P0["P0"]
        P1["P1"]
        P2["P2"]
        P3["P3"]
        P4["P4"]
        P5["P5"]
        P6["P6"]
        P7["P7"]
    end
    subgraph N1["Nodo 1 - concurrency 4"]
        C0["consumer 1"]
        C1["consumer 2"]
        C2["consumer 3"]
        C3["consumer 4"]
    end
    subgraph N2["Nodo 2 - concurrency 4"]
        C4["consumer 5"]
        C5["consumer 6"]
        C6["consumer 7"]
        C7["consumer 8"]
    end
    P0 --> C0
    P1 --> C1
    P2 --> C2
    P3 --> C3
    P4 --> C4
    P5 --> C5
    P6 --> C6
    P7 --> C7
```

Esempio per SNAP/TEST/PREPROD; in PROD ogni nodo ospita un consumer con una partizione.
L'assegnazione effettiva delle partizioni è decisa dal group coordinator di Kafka.

Vincoli:

- il numero di partizioni di un topic **non può essere ridotto**;
- aumentarlo cambia l'assegnazione chiave → partizione: durante la transizione non è garantito
  l'ordinamento per chiave (da pianificare a code vuote);
- a parità di carico, il parallelismo massimo è 8 per coda (con JMS i pool MDB erano per nodo:
  2 indice AIP, 3 indici da elaborare, 5 elenchi).

## Idempotenza dei consumer

### Semantica di consegna

- Il **JDBC Source Connector** garantisce una consegna **at-least-once**: non implementa il
  supporto exactly-once lato source (KIP-618) e salva i propri offset in modo asincrono, quindi
  dopo un riavvio può ripubblicare righe già inviate.
- Il **consumer** fa commit dell'offset solo dopo l'elaborazione con successo (`AckMode.RECORD`,
  senza `KafkaTransactionManager`). Poiché l'elaborazione scrive su un sistema esterno (Oracle),
  **non è possibile rendere atomici commit sul DB e commit dell'offset**: un crash tra i due
  produce una riconsegna.

Ne consegue che i consumer **devono** gestire i duplicati.

### Due livelli di protezione

1. **Controllo tecnico (Idempotent Consumer)** nel listener: lettura della riga outbox per
   `ID_OUTBOX_EVENT`, scarto se `PROCESSED=1`. È una scorciatoia economica che evita di
   eseguire la business logic per i duplicati dello stesso evento. Non è bloccante: se la riga
   non esiste più (eliminata dal job di pulizia) il messaggio prosegue verso il livello 2.
2. **Idempotenza di business** negli EJB: controllo dello stato applicativo **dopo aver
   acquisito il lock** sull'entità, nella stessa transazione in cui avvengono le scritture
   (stesso schema di PING, `controllaLockStatoVerHash`). Copre anche gli eventi diversi relativi
   alla stessa entità e i casi di elaborazione concorrente.

La scelta di **non** applicare un lock sulla riga outbox è deliberata: grazie alla chiave di
partizionamento i duplicati arrivano in serie e sono già gestiti dalla business logic; il
rafforzamento serve solo per i rari casi di concorrenza, e va posto sull'entità di business,
dove protegge anche il canale JMS e gli eventi distinti per la stessa entità.

### Guardie di business per coda

| Coda | Metodo (transazione) | Lock | Controllo dopo il lock | Esito duplicato |
|---|---|---|---|---|
| Indice AIP UD | `gestisciIndiceAipDaElab` (transazione del listener) | `ARO_INDICE_AIP_UD_DA_ELAB` (`findByIdWithLock`) | la riga esiste (viene eliminata a fine elaborazione) | riga assente → nessuna azione |
| Indici AIP UD da elaborare | `elaboraUDFase2` (REQUIRES_NEW) | `ARO_UNITA_DOC` (`retrieveAndLockUnitaDocById`) | `checkStatoElencoUdPerLeFasi`: elenco e ud ancora `IN_CODA_JMS_INDICE_AIP_DA_ELAB` | stato cambiato → warn + skip |
| Elenchi da elaborare | `manageUd/Doc/UpdConsumer` (REQUIRES_NEW) | `ARO_UNITA_DOC` / `ARO_DOC` / `ARO_UPD_UNITA_DOC` (`lockAndCheckStato*`, `find` con `PESSIMISTIC_WRITE`) | stato elenco dell'oggetto ancora uguale a `statoDaElab` (`IN_ATTESA_SCHED`) | stato cambiato → warn + skip |

Note implementative:

- il controllo è sempre `if (stato ok) { elaborazione } else { log skip }`, senza `return`
  anticipati;
- il lock con rilettura (`find` con `PESSIMISTIC_WRITE`) è necessario: la sequenza precedente
  `find` + `em.lock` acquisiva il lock ma lasciava nel contesto di persistenza lo stato letto
  prima del lock;
- il lock successivo già presente in `manageUd/Doc/Upd` non esegue un ulteriore
  `SELECT ... FOR UPDATE` (entità già bloccata nella transazione);
- il controllo deve stare nella transazione `REQUIRES_NEW` interna, non in quella esterna del
  listener: un lock nella transazione esterna bloccherebbe la transazione interna sulla stessa
  riga;
- i controlli di stato sono null-safe (`statoAtteso.equals(entita.getStato())`) e
  `checkStatoElencoUdPerLeFasi` usa `getResultList`: un'entità non più presente (es. ud
  annullata, riga outbox già eliminata) produce uno skip e non un errore che porterebbe il
  record in DLT.

### Flusso di elaborazione di un duplicato in serie

```mermaid
sequenceDiagram
    participant K as Kafka (partizione P)
    participant L as Listener
    participant O as Outbox
    participant B as Business (REQUIRES_NEW)
    K->>L: offset 41 - evento E1 (ud 100)
    L->>O: find E1 - PROCESSED=0
    L->>B: lock ud 100, stato atteso? si
    B-->>L: elaborazione + commit
    L->>O: PROCESSED=1 - commit
    Note over L,K: crash prima del commit dell'offset 41
    K->>L: offset 41 - E1 riconsegnato
    L->>O: find E1 - PROCESSED=1
    L-->>K: skip, commit offset 41
    Note over L,O: se la riga E1 fosse già stata eliminata
    L->>B: lock ud 100, stato atteso? no
    B-->>L: warn + skip
```

### Flusso di elaborazione concorrente (consumer "zombie")

Il caso si verifica solo se il consumer A perde l'assegnazione della partizione mentre sta
ancora elaborando (perdita della sessione verso il broker per rete/pausa JVM, o superamento di
`max.poll.interval.ms`), e il consumer B riceve lo stesso record:

```mermaid
sequenceDiagram
    participant A as Consumer A (zombie)
    participant B as Consumer B
    participant DB as Entità di business
    A->>DB: SELECT FOR UPDATE ud 100
    Note over A,B: rebalance, partizione assegnata a B
    B->>DB: SELECT FOR UPDATE ud 100
    Note over B: attesa sul lock
    A->>DB: elaborazione, stato aggiornato, commit
    DB-->>B: lock acquisito, stato riletto
    B->>B: stato non più quello atteso - warn + skip
```

### Catalogo dei casi

| # | Origine | Caso | Gestione |
|---|---|---|---|
| A1 | Connettore | Riavvio task/worker prima del salvataggio dei suoi offset: ripubblicazione | Duplicato in serie (stessa chiave, stessa partizione): `PROCESSED=1` |
| A2 | Connettore | Retry del producer interno del connettore | Duplicato in serie: `PROCESSED=1` |
| A3 | Connettore | Reset offset / ricreazione connettore: rilettura dell'intera tabella | Righe processate: `PROCESSED=1`; righe in attesa: in serie dopo l'originale |
| A4 | Connettore | `UPDATE` di `PROCESSED` da parte del consumer | Nessuna ripubblicazione (`CREATED_AT`, `ID_INCREMENT` invariati) |
| B1 | Kafka | Crash del consumer dopo il commit DB e prima del commit offset | `PROCESSED=1` |
| B2 | Kafka | Commit offset fallito per rebalance | `PROCESSED=1` |
| B3 | Kafka | Eccezione dopo il commit della transazione interna REQUIRES_NEW (outbox ancora `PROCESSED=0`) | Retry: guardia di business, stato già cambiato → skip |
| B4 | Kafka | Reset offset (`earliest`) o rielaborazione da DLT, riga outbox eliminata | Riga assente → guardia di business |
| C1 | Kafka | Consumer zombie con transazione ancora attiva | Lock sull'entità: B attende, rilegge lo stato e scarta |
| C2 | Kafka | Consumer lento oltre `max.poll.interval.ms` | Il timeout di transazione (< `max.poll.interval.ms`) ha già annullato la transazione esterna; l'eventuale transazione interna committata è coperta dalla guardia |
| D1 | Dominio | Eventi distinti per la stessa entità (stessa chiave) | In serie; guardia di business (il controllo tecnico non li riconosce) |
| E1 | Coesistenza | Messaggio JMS e evento Kafka per la stessa entità a cavallo del cambio parametro | Elaborazione concorrente MDB/listener: coperta dalla guardia di business (lock + stato) |
| E2 | Batch JMS | Job `CREAZIONE_ELENCHI_VERS` in modalità batch JMS con parametro elenchi = `KAFKA` | Configurazione da evitare (vedi vincoli operativi) |

### Perché con JMS non serviva

Con JMS la presa in carico del messaggio fa parte della **stessa transazione XA** delle
scritture sul DB: il broker riconsegna un messaggio solo dopo un rollback o la caduta del
consumer, quindi quando la prima elaborazione è già conclusa. Il message grouping
(`JMSXGroupID`) serializza inoltre per struttura. Con JMS possono quindi presentarsi solo
duplicati in serie, coperti dai controlli di stato preesistenti. Con Kafka il commit
dell'offset è separato dalla transazione DB e il broker può riassegnare una partizione mentre il
consumer sta ancora lavorando: da qui la necessità di eseguire il controllo di stato sotto lock.

## Confronto JMS vs Kafka

| Aspetto | JMS embedded (XA) | Kafka + Outbox |
|---|---|---|
| Atomicità producer | XA (DB + broker) | Transazione locale DB (insert outbox) |
| Atomicità consumer | XA (presa in carico + DB) | Nessuna tra offset e DB: idempotenza applicativa |
| Semantica di consegna | exactly-once effettivo (salvo rollback) | at-least-once (connettore e consumer) |
| Duplicati | Solo dopo rollback, in serie | Anche senza errori applicativi (riavvii, rebalance) |
| Ordinamento | Per `JMSXGroupID` | Per chiave di partizione |
| Parallelismo | Pool MDB per nodo | `min(partizioni, nodi × concurrency)` |
| Gestione errori | Redelivery + DLQ del broker | Retry con backoff + DLT con retention infinita |
| Latenza | Immediata | Polling (5s) + delay (15s) |
| Osservabilità | Console JBoss | Tabella outbox, topic, DLT, consumer lag |
| Scalabilità / disaccoppiamento | Broker interno al cluster applicativo | Broker esterno condiviso, replay possibile |

## Coesistenza e fallback JMS / Kafka

JMS e Kafka **coesistono**: MDB e `@KafkaListener` sono sempre attivi nel container; i
parametri applicativi controllano esclusivamente il percorso usato dai **producer**.

```mermaid
flowchart TD
    P1["PRODUCER_BROKER_TYPE_INDICI_AIP<br/>(SACER)"]
    P2["PRODUCER_BROKER_TYPE_ELENCHI_DA_ELAB<br/>(SacerWS)"]
    P1 -->|"JMS"| J1["Code JMS indici AIP"]
    P1 -->|"KAFKA"| K1["ARO_OUTBOX_EVENT → topic sacer.*"]
    P2 -->|"JMS"| J2["ElenchiDaElabQueue"]
    P2 -->|"KAFKA"| K2["VRS_OUTBOX_EVENT → topic sacerws.*"]
    J1 & J2 --> MDB["MDB JMS"]
    K1 & K2 --> KL["Spring KafkaListener"]
    MDB & KL --> EJB["EJB di business condivisi"]
```

Questo permette:

- **transizione graduale per ambiente e per applicazione** (SACER e SacerWS indipendenti);
- **fallback immediato** modificando il valore del parametro, senza redeploy;
- **invarianza al primo deploy**: default `JMS` in tutti gli ambienti (anche in assenza del
  parametro).

### Vincoli operativi

- **Cambio di broker**: eseguirlo preferibilmente a code JMS vuote (o con producer fermi), per
  evitare che la stessa entità sia presente contemporaneamente sulla coda JMS e sul topic
  (caso E1, comunque coperto dalle guardie di business).
- **Job `CREAZIONE_ELENCHI_VERS` in modalità batch JMS**: con
  `PRODUCER_BROKER_TYPE_ELENCHI_DA_ELAB=KAFKA` non abilitare la modalità batch JMS
  (`FL_ABILITA_JOB_ELENCHI_BATCH=true` con `JMS_SESSION_ELENCHI_BATCH` valorizzato), che produce
  sulla coda `ElenchiDaElabQueue`: i due canali lavorerebbero in parallelo sulle stesse
  strutture senza la serializzazione per chiave. La dismissione di questa modalità è oggetto di
  una MEV dedicata.
- Il parametro elenchi è letto da SacerWS ma risiede in `APL_PARAM_APPLIC` dello schema SACER
  (condiviso).

## Configurazione del JDBC Source Connector

Due connettori, uno per tabella (`src/docs/kafka/sacer-msg-relay-jdbc-source-connector.json` in
SACER, `src/docs/kafka/sacerws-msg-relay-jdbc-source-connector.json` in SacerWS), con la stessa
configurazione salvo tabella e prefisso:

| Proprietà | Valore | Note |
|---|---|---|
| `mode` | `timestamp+incrementing` | `CREATED_AT` + `ID_INCREMENT` |
| `timestamp.delay.interval.ms` | `15000` | margine per i commit ritardati dei job |
| `db.timezone` | `UTC` | coerente con `CREATED_AT` |
| `poll.interval.ms` / `batch.max.rows` | `5000` / `500` | |
| `numeric.mapping` | `best_fit` | |
| `value.converter` | `AvroConverter` + Schema Registry | |
| `key.converter` | `StringConverter` | chiave = `AGGREGATEID` |
| `topic.creation.default.partitions` | `8` | allineato a `kafka.partitions` |
| `topic.creation.default.retention.ms` | `259200000` (3 giorni) | inferiore alla retention outbox (4 giorni) |

Catena di trasformazioni (SMT):

```mermaid
flowchart LR
    R["Riga outbox"] --> A["SetKey + ExtractKey<br/>chiave = AGGREGATEID"]
    A --> B["ReplaceField<br/>esclude PROCESSED,<br/>PROCESSED_AT, ID_INCREMENT"]
    B --> C["ExtractTopic<br/>topic = AGGREGATETYPE"]
    C --> D["ChangeTopicCase<br/>UPPER_UNDERSCORE →<br/>lower_underscore"]
    D --> E["AddPrefix (RegexRouter)<br/>prefix.sacer.$0.raw<br/>prefix.sacerws.$0.raw"]
```

La scelta del JDBC Source Connector (polling) è adeguata alla natura batch delle code SACER.
**Debezium** (CDC dal redo log) e **Oracle GoldenGate** restano evoluzioni possibili qualora
l'infrastruttura venga predisposta.

## Parametri di configurazione

### Parametri applicativi DB (`APL_PARAM_APPLIC`)

| Parametro | Applicazione | Livello | Valori | Default |
|---|---|---|---|---|
| `PRODUCER_BROKER_TYPE_INDICI_AIP` | SACER (job indice AIP e indici AIP da elaborare) | APPLIC | `JMS` \| `KAFKA` | `JMS` |
| `PRODUCER_BROKER_TYPE_ELENCHI_DA_ELAB` | SacerWS (versamento, aggiunta doc, aggiornamento metadati) | APPLIC | `JMS` \| `KAFKA` | `JMS` |

### System properties JBoss (SACER)

| Property | Descrizione |
|---|---|
| `kafka.bootstrap.servers` | Lista broker Kafka |
| `kafka.sasl.username` / `kafka.sasl.password` | Credenziali SASL |
| `kafka.schema.registry.url` | URL Schema Registry |
| `kafka.prefix` | Prefisso di topic e consumer group (es. `parer-prod`) |
| `kafka.partitions` / `kafka.replicas` | Partizioni e repliche dei topic creati al deploy |
| `kafka.concurrency.sacer.indice-aip-ud` | Concurrency listener Indice AIP UD |
| `kafka.concurrency.sacer.indici-aip-ud-da-elab` | Concurrency listener Indici AIP UD da elaborare |
| `kafka.concurrency.sacer.elenchi-da-elab` | Concurrency listener Elenchi da elaborare |

SacerWS non ha client Kafka (solo producer su outbox): non richiede system properties.

Topic e consumer group:

| Listener | Topic | Group id |
|---|---|---|
| Indice AIP UD | `<prefix>.sacer.indice_aip_ud.raw` | `<prefix>.spring-sacer.indice_aip_ud` |
| Indici AIP UD da elaborare | `<prefix>.sacer.indici_aip_ud_da_elab.raw` | `<prefix>.spring-sacer.indici_aip_ud_da_elab` |
| Elenchi da elaborare | `<prefix>.sacerws.elenchi_da_elab.raw` | `<prefix>.spring-sacer.elenchi_da_elab` |

## Rilascio

Script in `sql-svil`:

| Percorso | Script |
|---|---|
| `Sacer\Branch\MEV 40643` | `01 - add table ARO_OUTBOX_EVENT.sql`, `02 - add job JOB_CLEANUP_ARO_OUTBOX_EVENT.sql`, `03 - add param PRODUCER_BROKER_TYPE_INDICI_AIP.sql`, `aggiunta-system-prop-kafka.cli` |
| `Sacer web service\Branch\MEV 41381` | `01 - add table VRS_OUTBOX_EVENT.sql`, `02 - add job JOB_CLEANUP_VRS_OUTBOX_EVENT.sql`, `03 - add param PRODUCER_BROKER_TYPE_ELENCHI_DA_ELAB.sql` |

Sequenza consigliata:

```mermaid
flowchart TD
    A["1. Script DB SACER e SacerWS<br/>(tabelle, job cleanup, parametri = JMS)"] --> B["2. System properties JBoss SACER<br/>(CLI, batch per ambiente)"]
    B --> C["3. Deploy SACER e SacerWS<br/>(topic creati al deploy, listener attivi)"]
    C --> D["4. Creazione connettori JDBC<br/>(utente in sola lettura sulle tabelle outbox)"]
    D --> E["5. Svuotamento code JMS<br/>e cambio parametro a KAFKA per ambiente"]
    E --> F["6. Monitoraggio outbox, lag, DLT"]
```

## Monitoraggio e best practices

- **Eventi non elaborati**: un accumulo di righe con `PROCESSED=0` indica problemi a connettore,
  broker o consumer (gli eventi finiti in DLT restano anch'essi `PROCESSED=0`):

  ```sql
  SELECT AGGREGATETYPE, COUNT(*), MIN(CREATED_AT)
    FROM ARO_OUTBOX_EVENT
   WHERE PROCESSED = 0
     AND CREATED_AT < SYS_EXTRACT_UTC(SYSTIMESTAMP) - INTERVAL '10' MINUTE
   GROUP BY AGGREGATETYPE;
  ```

- **Dead Letter Topic**: monitorare i topic `*.raw.DLT`; la retention infinita consente la
  rielaborazione dopo la correzione della causa.
- **Consumer lag** per group id: indicatore diretto di sotto-dimensionamento della concurrency.
- **Job di pulizia**: verificare l'esito dei job Oracle Scheduler `JOB_CLEANUP_*_OUTBOX_EVENT`.
- **Idempotenza**: ogni nuovo consumer deve prevedere il controllo tecnico su `PROCESSED` e la
  guardia di business con lock e controllo di stato nella transazione delle scritture.
- **Log**: i log dei consumer usano i placeholder SLF4J (`{}`), senza `isDebugEnabled()` né
  concatenazioni.

## Differenze rispetto a PING

| Aspetto | PING | SACER / SacerWS |
|---|---|---|
| Tabelle outbox | `PIG_OUTBOX_EVENT` | `ARO_OUTBOX_EVENT` (SACER), `VRS_OUTBOX_EVENT` (SacerWS) |
| `CREATED_AT` | Ora locale (`CURRENT_TIMESTAMP`) | UTC (`SYS_EXTRACT_UTC(SYSTIMESTAMP)`), `db.timezone=UTC` |
| `timestamp.delay.interval.ms` | 2000 | 15000 |
| Retention outbox | 1 giorno | 4 giorni (> retention topic) |
| Producer e consumer | Stessa applicazione | Producer su SACER e SacerWS, consumer tutti su SACER |
| Parametri broker | `PRODUCER_BROKER_TYPE` | Uno per applicazione/coda |
| Logica JMS/Kafka | Consumer distinti | EJB di business condivisi tra MDB e listener |
| Guardie di business | Lock + stato (es. `controllaLockStatoVerHash`) | Stesso schema, con controlli null-safe |
| `auto.offset.reset` | `latest` | `earliest` (integrazione proposta anche per PING) |

## Punti aperti

- Valori di `cd_versione_app_ini` negli script dei parametri da confermare.
- Verifica del `default-timeout` del sottosistema transazioni JBoss, che limita la durata delle
  transazioni interne `REQUIRES_NEW` (caso C2).
- Limite preesistente di `ELV_V_LIS_UD_BY_STATO`: per i rami *MODIF_DOC*, se doc/upd della
  stessa ud nello stesso elenco hanno stati diversi, il controllo considera lo stato della prima
  riga letta.
- MEV PING: `auto.offset.reset=earliest` e gestione null-safe delle entità nelle guardie dei
  consumer.
