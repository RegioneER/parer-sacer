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

/**
 * Costanti dell'Outbox Pattern.
 * <p>
 * Il JDBC Source Connector ricava il topic da {@code AGGREGATETYPE} convertendolo da
 * {@code UPPER_UNDERSCORE} a {@code lower_underscore} e applicando prefisso/suffisso
 * ({@code <prefix>.sacer.<aggregatetype>.raw} per {@code ARO_OUTBOX_EVENT},
 * {@code <prefix>.sacerws.<aggregatetype>.raw} per {@code VRS_OUTBOX_EVENT}): i valori di
 * {@code AGGREGATETYPE} devono quindi restare allineati ai nomi dei topic.
 */
public final class OutboxConstants {

    private OutboxConstants() {
    }

    /** Coda Indice AIP UD → topic {@code <prefix>.sacer.indice_aip_ud.raw}. */
    public static final String AGGREGATE_TYPE_INDICE_AIP_UD = "INDICE_AIP_UD";
    /** Coda Indici AIP UD da elaborare → topic {@code <prefix>.sacer.indici_aip_ud_da_elab.raw}. */
    public static final String AGGREGATE_TYPE_INDICI_AIP_UD_DA_ELAB = "INDICI_AIP_UD_DA_ELAB";
    /** Coda Elenchi da elaborare (SacerWS) → topic {@code <prefix>.sacerws.elenchi_da_elab.raw}. */
    public static final String AGGREGATE_TYPE_ELENCHI_DA_ELAB = "ELENCHI_DA_ELAB";

    /** Tipo evento (stesso valore della property JMS {@code tipoPayload}). */
    public static final String TYPE_CODA_INDICE_AIP_UNITA_DOC = "CodaIndiceAipUnitaDoc";
    /** Tipo evento (stesso valore della property JMS {@code tipoPayload}). */
    public static final String TYPE_CODA_INDICI_AIP_UD_DA_ELAB = "CodaIndiciAIPUDDaElab";
    /** Tipo evento (stesso valore della property JMS {@code tipoPayload}). */
    public static final String TYPE_CODA_ELENCHI_DA_ELAB = "CodaElenchiDaElab";

    /** Valore della colonna {@code PROCESSED} per gli eventi già consumati. */
    public static final int PROCESSED = 1;
}
