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

package it.eng.parer.elencoVersamento.spring;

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

import it.eng.parer.elencoVersamento.ejb.ElaboraCodaElenchiDaElabEjb;
import it.eng.parer.elencoVersamento.utils.PayLoad;
import it.eng.parer.entity.VrsOutboxEvent;
import it.eng.parer.job.outbox.OutboxConstants;
import it.eng.parer.job.outbox.OutboxConsumerSupport;
import it.eng.parer.job.outbox.dto.OutboxEvent;

/**
 * Consumer Kafka (Spring) della coda degli elenchi da elaborare: equivalente di
 * {@link it.eng.parer.elencoVersamento.ejb.ConsumerCodaElenchiDaElabMdb} per gli eventi prodotti da
 * SacerWS tramite Outbox Pattern su {@code VRS_OUTBOX_EVENT}.
 * <p>
 * L'ordinamento per struttura (JMSXGroupID su JMS) è garantito dalla chiave del messaggio Kafka
 * ({@code AGGREGATEID} = idStrut) → stessa partizione.
 * <p>
 * Bean registrato da {@code KafkaConfiguration} (sacer-web); escluso dalla discovery CDI.
 */
@Vetoed
public class ConsumerCodaElenchiDaElabBean {

    private static final String DESC_CONSUMER = "Consumer Kafka coda degli elenchi da elaborare";

    private static final Logger log = LoggerFactory.getLogger(ConsumerCodaElenchiDaElabBean.class);

    @PersistenceContext
    private EntityManager entityManager;

    @EJB
    private ElaboraCodaElenchiDaElabEjb elaboraCodaElenchiDaElabEjb;

    // timeout transazione allineato al transactionTimeout dell'MDB
    @KafkaListener(id = "#{systemProperties['kafka.prefix']}.ConsumerGroupElenchiDaElab", groupId = "#{systemProperties['kafka.prefix']}.spring-sacer.elenchi_da_elab", topics = "#{systemProperties['kafka.prefix']}.sacerws.elenchi_da_elab.raw", concurrency = "#{systemProperties['kafka.concurrency.sacer.elenchi-da-elab']}", properties = {
            "max.poll.interval.ms=1200000" })
    @Transactional(timeout = 900)
    public void listen(GenericRecord avroRecord) {
        OutboxEvent event = new OutboxEvent(avroRecord);
        try {
            log.debug("{} :: inizio a processare il messaggio {}", DESC_CONSUMER, event);
            // check idempotenza tecnica (id evento) prima della business logic: i duplicati
            // concorrenti
            // sono gestiti dalle guardie (lock + controllo stato) della business logic
            VrsOutboxEvent outboxEvent = event.getIdOutboxEvent() != null
                    ? entityManager.find(VrsOutboxEvent.class, event.getIdOutboxEvent())
                    : null;
            if (outboxEvent != null
                    && Integer.valueOf(OutboxConstants.PROCESSED)
                            .equals(outboxEvent.getProcessed())) {
                log.warn("{} :: messaggio {} già processato, skip", DESC_CONSUMER, event);
            } else {
                PayLoad payload = event.getDeserializedPayload(PayLoad.class);
                elaboraCodaElenchiDaElabEjb.elaboraPayload(payload);
                aggiornaOutboxEvent(outboxEvent, event);
            }
            log.debug("{} :: il consumer ha terminato", DESC_CONSUMER);
        } catch (Exception ex) {
            throw OutboxConsumerSupport.toListenerException(log, DESC_CONSUMER, ex);
        }
    }

    private void aggiornaOutboxEvent(VrsOutboxEvent outboxEvent, OutboxEvent event) {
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
