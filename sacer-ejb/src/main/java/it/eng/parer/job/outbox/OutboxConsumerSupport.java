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

package it.eng.parer.job.outbox;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.slf4j.Logger;

import it.eng.parer.exception.ParerErrorCategory.SacerErrorCategory;
import it.eng.parer.exception.SacerRuntimeException;

/**
 * Supporto comune ai consumer Kafka (Spring) delle code outbox.
 */
public final class OutboxConsumerSupport {

    private OutboxConsumerSupport() {
    }

    /**
     * Traduce l'eccezione sollevata durante l'elaborazione di un record nell'eccezione da
     * rilanciare al listener container.
     * <p>
     * Se la causa radice è non-retryable (configurata nel {@code DefaultErrorHandler}) viene
     * rilanciata direttamente → DLT senza retry; in tutti gli altri casi viene rilanciata una
     * {@link SacerRuntimeException} → retry con backoff → DLT.
     *
     * @param log      logger del consumer
     * @param consumer descrizione del consumer
     * @param ex       eccezione originale
     *
     * @return eccezione da rilanciare
     */
    public static RuntimeException toListenerException(Logger log, String consumer, Exception ex) {
        log.error("{} :: errore nel consumer, rollback transazione: {}", consumer,
                ExceptionUtils.getRootCauseMessage(ex), ex);
        Throwable rootCause = ExceptionUtils.getRootCause(ex);
        if (rootCause == null) {
            rootCause = ex;
        }
        if (rootCause instanceof SecurityException) {
            return (SecurityException) rootCause;
        }
        if (rootCause instanceof IllegalStateException) {
            return (IllegalStateException) rootCause;
        }
        return new SacerRuntimeException(ex.getMessage(), ex, SacerErrorCategory.INTERNAL_ERROR);
    }
}
