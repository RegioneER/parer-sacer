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

package it.eng.parer.job.outbox.dto;

import org.apache.avro.generic.GenericRecord;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Wrapper tipizzato sul {@link GenericRecord} prodotto da {@code KafkaAvroDeserializer} leggendo
 * una outbox table ({@code ARO_OUTBOX_EVENT} / {@code VRS_OUTBOX_EVENT}) tramite JDBC Source
 * Connector.
 * <p>
 * I campi {@code PROCESSED}, {@code PROCESSED_AT} e {@code ID_INCREMENT} sono esclusi dal connector
 * (SMT {@code ReplaceField}). I campi numerici sono letti come {@link Number} per non dipendere dal
 * tipo Avro generato da {@code numeric.mapping}.
 */
public class OutboxEvent {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final GenericRecord avroRecord;

    public OutboxEvent(GenericRecord avroRecord) {
        this.avroRecord = avroRecord;
    }

    /**
     * @return PK della outbox table (usata per il controllo di idempotenza) o {@code null}
     */
    public Long getIdOutboxEvent() {
        return getLong("ID_OUTBOX_EVENT");
    }

    /**
     * @return UUID dell'evento (colonna {@code ID}) o {@code null}
     */
    public String getId() {
        return getString("ID");
    }

    /**
     * @return tipo aggregato (determina il topic) o {@code null}
     */
    public String getAggregateType() {
        return getString("AGGREGATETYPE");
    }

    /**
     * @return id aggregato (chiave del messaggio Kafka) o {@code null}
     */
    public String getAggregateId() {
        return getString("AGGREGATEID");
    }

    /**
     * @return tipo evento o {@code null}
     */
    public String getType() {
        return getString("TYPE");
    }

    /**
     * @return payload JSON o {@code null}
     */
    public String getPayload() {
        return getString("PAYLOAD");
    }

    /**
     * @return timestamp di creazione (epoch ms) o {@code null}
     */
    public Long getCreatedAt() {
        return getLong("CREATED_AT");
    }

    /**
     * Deserializza il campo {@code PAYLOAD} (JSON) nel tipo indicato.
     *
     * @param targetType classe target
     * @param <T>        tipo di ritorno
     *
     * @return payload deserializzato
     *
     * @throws JsonProcessingException se il JSON non è valido o non mappabile
     */
    public <T> T getDeserializedPayload(Class<T> targetType) throws JsonProcessingException {
        return OBJECT_MAPPER.readValue(getPayload(), targetType);
    }

    @Override
    public String toString() {
        return "OutboxEvent[idOutboxEvent=" + getIdOutboxEvent() + ", id=" + getId()
                + ", aggregateType=" + getAggregateType() + ", aggregateId=" + getAggregateId()
                + ", type=" + getType() + "]";
    }

    private String getString(String field) {
        Object v = avroRecord.get(field);
        return v != null ? v.toString() : null;
    }

    private Long getLong(String field) {
        Object v = avroRecord.get(field);
        if (v == null) {
            return null;
        }
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        return Long.valueOf(v.toString());
    }
}
