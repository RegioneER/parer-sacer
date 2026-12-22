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

import java.io.Serializable;

/**
 * Payload JSON dell'evento outbox della coda Indici AIP UD da elaborare (equivalente al testo
 * {@code "idElencoVersDaElab,idUnitaDoc"} e alla property {@code statoElencoUd} del messaggio JMS
 * su {@code IndiciAIPUDDaElabQueue}).
 */
public class PayloadCodaIndiciAipUdDaElab implements Serializable {

    private static final long serialVersionUID = 1L;

    private long idElencoVersDaElab;
    private long idUnitaDoc;
    private String statoElencoUd;

    public PayloadCodaIndiciAipUdDaElab() {
    }

    public PayloadCodaIndiciAipUdDaElab(long idElencoVersDaElab, long idUnitaDoc,
            String statoElencoUd) {
        this.idElencoVersDaElab = idElencoVersDaElab;
        this.idUnitaDoc = idUnitaDoc;
        this.statoElencoUd = statoElencoUd;
    }

    public long getIdElencoVersDaElab() {
        return idElencoVersDaElab;
    }

    public void setIdElencoVersDaElab(long idElencoVersDaElab) {
        this.idElencoVersDaElab = idElencoVersDaElab;
    }

    public long getIdUnitaDoc() {
        return idUnitaDoc;
    }

    public void setIdUnitaDoc(long idUnitaDoc) {
        this.idUnitaDoc = idUnitaDoc;
    }

    public String getStatoElencoUd() {
        return statoElencoUd;
    }

    public void setStatoElencoUd(String statoElencoUd) {
        this.statoElencoUd = statoElencoUd;
    }
}
