/*
 * Engineering Ingegneria Informatica S.p.A.
 *
 * Copyright (C) 2023 Regione Emilia-Romagna <p/> This program is free software: you can
 * redistribute it and/or modify it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or (at your option)
 * any later version. <p/> This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU Affero General Public License for more details. <p/> You should
 * have received a copy of the GNU Affero General Public License along with this program. If not,
 * see <https://www.gnu.org/licenses/>.
 */

package it.eng.parer.job.indiceAip.spring;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

import javax.ejb.EJB;
import javax.enterprise.inject.Vetoed;
import javax.persistence.EntityManager;
import javax.persistence.PersistenceContext;

import org.apache.avro.generic.GenericRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.transaction.annotation.Transactional;

import it.eng.parer.entity.AroOutboxEvent;
import it.eng.parer.job.indiceAip.ejb.ElaborazioneRigaIndiceAipDaElab;
import it.eng.parer.job.outbox.OutboxConstants;
import it.eng.parer.job.outbox.OutboxConsumerSupport;
import it.eng.parer.job.outbox.dto.OutboxEvent;
import it.eng.parer.job.outbox.dto.PayloadCodaIndiceAipUd;

/**
 * Consumer Kafka (Spring) della coda Indice AIP UD: equivalente di
 * {@link it.eng.parer.job.indiceAip.ejb.ConsumerCodaIndiceAipUnitaDocMdb} per gli eventi prodotti
 * tramite Outbox Pattern su {@code ARO_OUTBOX_EVENT}.
 * <p>
 * Bean registrato da {@code KafkaConfiguration} (sacer-web); escluso dalla discovery CDI.
 */
@Vetoed
public class ConsumerCodaIndiceAipUdBean {

    private static final String DESC_CONSUMER = "Consumer Kafka coda indice Aip Unità doc";

    private static final Logger log = LoggerFactory.getLogger(ConsumerCodaIndiceAipUdBean.class);

    @PersistenceContext
    private EntityManager entityManager;

    @EJB
    private ElaborazioneRigaIndiceAipDaElab elaborazioneRigaIndiceAipDaElab;

    // timeout transazione allineato al transactionTimeout dell'MDB (MEV#30195);
    // max.poll.interval.ms > timeout per evitare il rebalance durante l'elaborazione
    @KafkaListener(id = "#{systemProperties['kafka.prefix']}.ConsumerGroupIndiceAipUd", groupId = "#{systemProperties['kafka.prefix']}.spring-sacer.indice_aip_ud", topics = "#{systemProperties['kafka.prefix']}.sacer.indice_aip_ud.raw", concurrency = "#{systemProperties['kafka.concurrency.sacer.indice-aip-ud']}", properties = {
            "max.poll.interval.ms=7500000" })
    @Transactional(timeout = 7200)
    public void listen(GenericRecord avroRecord) {
        OutboxEvent event = new OutboxEvent(avroRecord);
        try {
            log.debug("{} :: inizio a processare il messaggio {}", DESC_CONSUMER, event);
            // check idempotenza tecnica (id evento) prima della business logic: i duplicati
            // concorrenti
            // sono gestiti dalle guardie (lock + controllo stato) della business logic
            AroOutboxEvent outboxEvent = event.getIdOutboxEvent() != null
                    ? entityManager.find(AroOutboxEvent.class, event.getIdOutboxEvent())
                    : null;
            if (outboxEvent != null
                    && Integer.valueOf(OutboxConstants.PROCESSED)
                            .equals(outboxEvent.getProcessed())) {
                log.warn("{} :: messaggio {} già processato, skip", DESC_CONSUMER, event);
            } else {
                PayloadCodaIndiceAipUd payload = event
                        .getDeserializedPayload(PayloadCodaIndiceAipUd.class);
                elaborazioneRigaIndiceAipDaElab
                        .gestisciIndiceAipDaElab(payload.getIdIndiceAipDaElab());
                aggiornaOutboxEvent(outboxEvent, event);
            }
            log.debug("{} :: il consumer ha terminato", DESC_CONSUMER);
        } catch (Exception ex) {
            throw OutboxConsumerSupport.toListenerException(log, DESC_CONSUMER, ex);
        }
    }

    private void aggiornaOutboxEvent(AroOutboxEvent outboxEvent, OutboxEvent event) {
        if (outboxEvent != null) {
            outboxEvent.setProcessed(OutboxConstants.PROCESSED);
            outboxEvent.setProcessedAt(LocalDateTime.now(ZoneOffset.UTC));
            entityManager.flush();
        } else {
            log.warn("{} :: outboxEvent {} non trovato, impossibile aggiornare lo stato processed",
                    DESC_CONSUMER, event);
        }
    }
}
