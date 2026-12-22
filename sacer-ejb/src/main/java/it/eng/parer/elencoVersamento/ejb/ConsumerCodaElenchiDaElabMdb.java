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

package it.eng.parer.elencoVersamento.ejb;

import javax.annotation.Resource;
import javax.ejb.ActivationConfigProperty;
import javax.ejb.EJB;
import javax.ejb.MessageDriven;
import javax.ejb.MessageDrivenContext;
import javax.ejb.TransactionAttribute;
import javax.ejb.TransactionAttributeType;
import javax.ejb.TransactionManagement;
import javax.ejb.TransactionManagementType;
import javax.jms.JMSException;
import javax.jms.Message;
import javax.jms.MessageListener;
import javax.jms.TextMessage;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import it.eng.parer.elencoVersamento.utils.PayLoad;

/**
 *
 * @author DiLorenzo_F
 */
@MessageDriven(name = "ConsumerCodaElenchiDaElabMdb", activationConfig = {
        @ActivationConfigProperty(propertyName = "acknowledgeMode", propertyValue = "Auto-acknowledge"),
        @ActivationConfigProperty(propertyName = "destinationType", propertyValue = "javax.jms.Queue"),
        @ActivationConfigProperty(propertyName = "destination", propertyValue = "jms/queue/ElenchiDaElabQueue"),
        @ActivationConfigProperty(propertyName = "transactionTimeout", propertyValue = "900") })
@TransactionManagement(TransactionManagementType.CONTAINER)
@TransactionAttribute(TransactionAttributeType.REQUIRED)
public class ConsumerCodaElenchiDaElabMdb implements MessageListener {

    private static final String DESC_CONSUMER = "Consumer coda degli elenchi da elaborare";

    Logger log = LoggerFactory.getLogger(ConsumerCodaElenchiDaElabMdb.class);

    @EJB
    private ElaboraCodaElenchiDaElabEjb elaboraCodaElenchiDaElabEjb;
    @Resource
    private MessageDrivenContext mdc;

    @Override
    public void onMessage(Message message) {

        try {
            log.debug("{}: inizio lavorazione messaggio", DESC_CONSUMER);

            TextMessage textMessage = (TextMessage) message;
            PayLoad payloadCodaElenchiDaElab = new ObjectMapper().readValue(textMessage.getText(),
                    PayLoad.class);

            elaboraCodaElenchiDaElabEjb.elaboraPayload(payloadCodaElenchiDaElab);

            log.debug("{}: fine lavorazione messaggio", DESC_CONSUMER);
        } catch (JMSException ex) {
            log.error("Errore nel consumer: JMSException {}",
                    ExceptionUtils.getRootCauseMessage(ex),
                    ex);
            mdc.setRollbackOnly();
        } catch (JsonProcessingException ex) {
            log.error(
                    "Errore nella deserializzazione del messaggio nel consumer: JsonProcessingException {}",
                    ExceptionUtils.getRootCauseMessage(ex), ex);
            mdc.setRollbackOnly();
        } catch (Exception ex) {
            log.error("Errore nell'esecuzione del Consumer di creazione automatica degli elenchi",
                    ex);
            mdc.setRollbackOnly();
        }
    }

}