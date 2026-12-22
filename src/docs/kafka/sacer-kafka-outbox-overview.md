# SACER / SacerWS – Kafka e Transactional Outbox Pattern (panoramica)

> Versione sintetica per presentazione. Per i dettagli tecnici, l'analisi completa e il catalogo
> dei casi vedi [sacer-kafka-outbox.md](sacer-kafka-outbox.md).

| MEV | Progetto | Ambito |
|---|---|---|
| #40643 | SACER | Producer *Indice AIP UD* e *Indici AIP UD da elaborare* (`ARO_OUTBOX_EVENT`), tutti i consumer Kafka |
| #41381 | SacerWS | Producer *Elenchi da elaborare* (`VRS_OUTBOX_EVENT`) |

## 1. Obiettivo

- Affiancare **Apache Kafka** alle code JMS di SACER, seguendo il modello già adottato su **PING**.
- Garantire che un evento venga pubblicato **solo se** la transazione di business è andata a buon
  fine (**Transactional Outbox Pattern**).
- Mantenere la **convivenza con JMS**: un parametro applicativo seleziona il broker, e il
  ritorno a JMS è immediato.

## 2. Architettura

```mermaid
flowchart LR
    subgraph WS["SacerWS"]
        PW["Versamento / Aggiunta doc / Aggiornamento metadati"]
    end
    subgraph SA["SACER - job"]
        PS["Job indici AIP"]
    end
    subgraph DB["Oracle"]
        OV[("VRS_OUTBOX_EVENT")]
        OA[("ARO_OUTBOX_EVENT")]
    end
    CN["Kafka Connect<br/>JDBC Source Connector"]
    K["Apache Kafka<br/>3 topic + DLT"]
    subgraph SC["SACER - consumer Spring"]
        C1["Elenchi da elaborare"]
        C2["Indici AIP UD da elaborare"]
        C3["Indice AIP UD"]
    end

    PW -->|"stessa transazione"| OV
    PS -->|"stessa transazione"| OA
    OV --> CN
    OA --> CN
    CN --> K
    K --> C1
    K --> C2
    K --> C3
```

- I producer **non parlano con Kafka**: scrivono l'evento in una tabella outbox nella stessa
  transazione dei dati di business.
- Il **connettore** legge le nuove righe e le pubblica sui topic.
- I **consumer** sono tutti bean Spring `@KafkaListener` in SACER e riusano la stessa logica di
  business degli MDB JMS.

## 3. Code coinvolte

| Coda | Producer | Tabella outbox | Chiave Kafka | Topic |
|---|---|---|---|---|
| Elenchi da elaborare | SacerWS | `VRS_OUTBOX_EVENT` | `ID_STRUT` (ex `JMSXGroupID`) | `<prefix>.sacerws.elenchi_da_elab.raw` |
| Indici AIP UD da elaborare | SACER | `ARO_OUTBOX_EVENT` | `ID_UNITA_DOC` | `<prefix>.sacer.indici_aip_ud_da_elab.raw` |
| Indice AIP UD | SACER | `ARO_OUTBOX_EVENT` | `ID_UNITA_DOC` | `<prefix>.sacer.indice_aip_ud.raw` |

La **chiave** garantisce che gli eventi dello stesso oggetto finiscano sulla stessa partizione e
vengano quindi elaborati **in ordine e in serie**.

## 4. Flusso end-to-end

```mermaid
sequenceDiagram
    autonumber
    participant P as Producer
    participant O as Tabella outbox
    participant C as JDBC Connector
    participant K as Kafka
    participant L as Consumer SACER

    P->>O: INSERT evento (stessa transazione del business)
    C->>O: polling nuove righe
    C->>K: pubblica sul topic (chiave = AGGREGATEID)
    K->>L: consegna record
    L->>L: logica di business
    L->>O: PROCESSED = 1
    L->>K: commit offset
    Note over L,K: dopo 3 tentativi falliti il record va nel DLT
```

## 5. Convivenza JMS / Kafka

```mermaid
flowchart LR
    P["Producer"] --> S{"Parametro<br/>broker"}
    S -->|"JMS"| J["Coda JMS → MDB"]
    S -->|"KAFKA"| O["Outbox → Kafka → listener Spring"]
    J --> B["Logica di business comune"]
    O --> B
```

| Parametro (`APL_PARAM_APPLIC`) | Applicazione | Valori | Default |
|---|---|---|---|
| `PRODUCER_BROKER_TYPE_INDICI_AIP` | SACER | `JMS` \| `KAFKA` | `JMS` |
| `PRODUCER_BROKER_TYPE_ELENCHI_DA_ELAB` | SacerWS | `JMS` \| `KAFKA` | `JMS` |

## 6. Idempotenza

Il connettore garantisce una consegna **at-least-once**. Non c'è una transazione atomica tra Kafka
e il database. Un evento può quindi essere consegnato più di una volta, e il consumer deve
riconoscere i duplicati.

```mermaid
flowchart TD
    R["Record ricevuto"] --> T{"Evento outbox<br/>già PROCESSED?"}
    T -->|"sì"| S1["Skip"]
    T -->|"no / riga assente"| G["Lock dell'entità di business<br/>+ ricontrollo dello stato"]
    G -->|"stato atteso"| E["Elaborazione"]
    G -->|"stato già cambiato"| S2["Skip con log"]
    E --> U["PROCESSED = 1 e commit offset"]
```

| Livello | Cosa protegge |
|---|---|
| **Chiave di partizione** | I duplicati dello stesso oggetto arrivano in serie, non in parallelo |
| **Controllo tecnico** (`PROCESSED`) | Scarta subito i duplicati già elaborati |
| **Guardia di business** (lock + stato) | Copre i casi rari di concorrenza: rebalance o consumer "zombie", passaggio JMS↔Kafka, eventi diversi sullo stesso oggetto |

## 7. Partizionamento e concorrenza

| Ambiente | Nodi | Partizioni per topic | Concurrency per nodo | Consumer attivi |
|---|---|---|---|---|
| SNAP / TEST / PREPROD | 2 | 8 | 4 | 8 (1 per partizione) |
| PROD | 8 | 8 | 1 | 8 (1 per partizione) |

## 8. Benefici

- **Nessun evento perso o fantasma**: l'evento esiste solo se il business ha fatto commit.
- **Ordinamento per oggetto** garantito dalla chiave di partizione.
- **Errori tracciati**: i record falliti restano nei topic DLT con retention infinita.
- **Rilascio graduale e reversibile** grazie al parametro broker.
- **Allineamento con PING**: stesso modello architetturale e stesse convenzioni.
