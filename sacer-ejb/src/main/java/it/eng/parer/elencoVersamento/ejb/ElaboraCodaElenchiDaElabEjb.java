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

import java.math.BigDecimal;
import java.util.Date;
import java.util.List;
import java.util.Set;

import javax.ejb.EJB;
import javax.ejb.LocalBean;
import javax.ejb.Stateless;
import javax.ejb.TransactionAttribute;
import javax.ejb.TransactionAttributeType;
import javax.inject.Inject;
import javax.validation.ConstraintViolation;
import javax.validation.Validator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import it.eng.parer.elencoVersamento.helper.ElencoVersamentoHelper;
import it.eng.parer.elencoVersamento.utils.ElencoEnums;
import it.eng.parer.elencoVersamento.utils.PayLoad;
import it.eng.parer.elencoVersamento.validation.CriterioRaggrValidation;
import it.eng.parer.entity.AroDoc;
import it.eng.parer.entity.AroUnitaDoc;
import it.eng.parer.entity.AroUpdUnitaDoc;
import it.eng.parer.entity.DecCriterioRaggr;
import it.eng.parer.entity.OrgStrut;
import it.eng.parer.exception.ParerInternalError;
import it.eng.parer.helper.GenericHelper;
import it.eng.parer.web.util.Constants.TipoEntitaSacer;

/**
 * Logica di elaborazione dei messaggi della coda degli elenchi da elaborare, comune al consumer JMS
 * {@link ConsumerCodaElenchiDaElabMdb} e al consumer Kafka.
 *
 * @author DiLorenzo_F
 */
@SuppressWarnings("unchecked")
@Stateless
@LocalBean
public class ElaboraCodaElenchiDaElabEjb {

    public static final String LOG_CRITERIO = "Criterio della struttura '{}' trovato: nome criterio = '{}' (id = '{}')";
    private static final String DESC_CONSUMER = "Consumer coda degli elenchi da elaborare";

    Logger log = LoggerFactory.getLogger(ElaboraCodaElenchiDaElabEjb.class);

    @EJB
    private ElencoVersamentoHelper evHelper;
    @EJB
    private ElencoVersamentoEjb elencoVersEjb;
    @EJB
    private GenericHelper genericHelper;

    @Inject
    private Validator validator;

    /**
     * Elabora il payload di un messaggio della coda degli elenchi da elaborare.
     *
     * @param payloadCodaElenchiDaElab payload del messaggio
     *
     * @throws IllegalStateException se lo stato non è previsto
     * @throws Exception             errore generico
     */
    @TransactionAttribute(TransactionAttributeType.REQUIRED)
    public void elaboraPayload(PayLoad payloadCodaElenchiDaElab) throws Exception {
        long idStrut = payloadCodaElenchiDaElab.getIdStrut();
        BigDecimal id = BigDecimal.valueOf(payloadCodaElenchiDaElab.getId());
        BigDecimal aaKeyUnitaDoc = BigDecimal
                .valueOf(payloadCodaElenchiDaElab.getAaKeyUnitaDoc());
        Date dtCreazione = new Date(payloadCodaElenchiDaElab.getDtCreazione());
        TipoEntitaSacer tipoEntitaSacer = TipoEntitaSacer
                .valueOf(payloadCodaElenchiDaElab.getTipoEntitaSacer());
        String statoDaElab = payloadCodaElenchiDaElab.getStato();
        // MEV#27891
        Long idCriterio = payloadCodaElenchiDaElab.getIdCriterio();
        Long idLogJob = payloadCodaElenchiDaElab.getIdLogJob();
        // end MEV#27891
        // MAC#28020
        Boolean isTheFirst = payloadCodaElenchiDaElab.isIsTheFirst();
        Boolean isTheLast = payloadCodaElenchiDaElab.isIsTheLast();
        // end MAC#28020

        OrgStrut struttura = genericHelper.findById(OrgStrut.class, new BigDecimal(idStrut));
        log.debug("Struttura: id ='{}' nome = '{}'", idStrut, struttura.getNmStrut());

        if (ElencoEnums.UdDocStatusEnum.IN_ATTESA_SCHED.name().equals(statoDaElab)) {

            /*
             * determino tutti i criteri di raggruppamento appartenenti alla struttura versante
             * corrente, il cui intervallo (data istituzione - data soppressione) includa la data
             * corrente (con estremi compresi); i criteri sono selezionati in ordine di data
             * istituzione
             */
            List<DecCriterioRaggr> criteriRaggr = evHelper.retrieveCriterioByStrut(struttura,
                    dtCreazione);

            for (DecCriterioRaggr criterio : criteriRaggr) {

                log.debug(LOG_CRITERIO, struttura.getNmStrut(), criterio.getNmCriterioRaggr(),
                        criterio.getIdCriterioRaggr());

                /* Definisco numero elenchi creati in un giorno nullo */
                Long numElenchi = null;
                /*
                 * Determino se per il criterio il numero massimo di elenchi che si può creare in un
                 * giorno e' non nullo
                 */
                if (criterio.getNiMaxElenchiByGg() != null) {
                    long countElenchiNonAperti = evHelper.countElenchiGgByCritNonAperti(
                            new BigDecimal(criterio.getIdCriterioRaggr()));
                    long countElenchiAperti = evHelper.countElenchiGgByCritAperti(
                            new BigDecimal(criterio.getIdCriterioRaggr()));
                    if (countElenchiNonAperti >= criterio.getNiMaxElenchiByGg().longValue()) {
                        continue;
                    } else {
                        numElenchi = countElenchiNonAperti + countElenchiAperti;
                    }
                }

                managePayloadByCriterio(struttura, criterio, id, tipoEntitaSacer, statoDaElab,
                        dtCreazione, aaKeyUnitaDoc, null, true, true, numElenchi);
            }

            /* Cambio stato alla ud/doc/upd corrente, non selezionata dai criteri */
            evHelper.setNonSelezSchedJms(struttura, id, tipoEntitaSacer);

        } else if (ElencoEnums.UdDocStatusEnum.NON_SELEZ_SCHED.name().equals(statoDaElab)) {

            DecCriterioRaggr criterio = evHelper.retrieveCriterioByid(idCriterio);

            log.debug(LOG_CRITERIO, struttura.getNmStrut(), criterio.getNmCriterioRaggr(),
                    criterio.getIdCriterioRaggr());

            /* Definisco numero elenchi creati in un giorno nullo */
            Long numElenchi = null;
            boolean skipMessage = false;

            /*
             * Determino se per il criterio il numero massimo di elenchi che si può creare in un
             * giorno e' non nullo
             */
            if (criterio.getNiMaxElenchiByGg() != null) {
                long countElenchiNonAperti = evHelper.countElenchiGgByCritNonAperti(
                        new BigDecimal(criterio.getIdCriterioRaggr()));
                long countElenchiAperti = evHelper.countElenchiGgByCritAperti(
                        new BigDecimal(criterio.getIdCriterioRaggr()));
                if (countElenchiNonAperti >= criterio.getNiMaxElenchiByGg().longValue()) {
                    skipMessage = true;
                } else {
                    numElenchi = countElenchiNonAperti + countElenchiAperti;
                }
            }

            if (!skipMessage) {
                managePayload(struttura, criterio, id, tipoEntitaSacer, statoDaElab,
                        dtCreazione, aaKeyUnitaDoc, idLogJob, isTheLast, isTheFirst,
                        numElenchi);
            }
        } else {
            throw new IllegalStateException(DESC_CONSUMER + ": errore, STATO non previsto!");
        }

    }

    public void managePayload(OrgStrut struttura, DecCriterioRaggr criterio, BigDecimal id,
            TipoEntitaSacer tipoEntitaSacer, String statoDaElab, Date dtCreazione,
            BigDecimal aaKeyUnitaDoc, Long idLogJob, Boolean isTheLast, Boolean isTheFirst,
            Long numElenchi) throws Exception {
        try {
            switch (tipoEntitaSacer) {
            case UNI_DOC:
                AroUnitaDoc ud = evHelper.retrieveUnitaDocById(id.longValue());
                if (ud != null && statoDaElab.equals(ud.getTiStatoUdElencoVers())) {
                    elencoVersEjb.manageUdConsumer(id, aaKeyUnitaDoc, criterio.getIdCriterioRaggr(),
                            struttura.getIdStrut(), idLogJob, isTheLast, isTheFirst, numElenchi,
                            statoDaElab);
                }
                break;
            case DOC:
                AroDoc doc = evHelper.retrieveDocById(id.longValue());
                if (doc != null && statoDaElab.equals(doc.getTiStatoDocElencoVers())) {
                    elencoVersEjb.manageDocConsumer(id, aaKeyUnitaDoc,
                            criterio.getIdCriterioRaggr(),
                            struttura.getIdStrut(), idLogJob, isTheLast, isTheFirst, numElenchi,
                            statoDaElab);
                }
                break;
            case UPD:
                AroUpdUnitaDoc upd = evHelper.retrieveUpdById(id.longValue());
                if (upd != null && upd.getTiStatoUpdElencoVers() != null
                        && statoDaElab.equals(upd.getTiStatoUpdElencoVers().name())) {
                    elencoVersEjb.manageUpdConsumer(id, aaKeyUnitaDoc,
                            criterio.getIdCriterioRaggr(),
                            struttura.getIdStrut(), idLogJob, isTheLast, isTheFirst, numElenchi,
                            statoDaElab);
                }
                break;
            }

        } catch (ParerInternalError ex) {
            log.warn(
                    "Attenzione: possibile errore nella configurazione del criterio. Salto a quello successivo");
        }
    }

    @SuppressWarnings("rawtypes")
    public void managePayloadByCriterio(OrgStrut struttura, DecCriterioRaggr criterio,
            BigDecimal id, TipoEntitaSacer tipoEntitaSacer, String statoDaElab, Date dtCreazione,
            BigDecimal aaKeyUnitaDoc, Long idLogJob, Boolean isTheLast, Boolean isTheFirst,
            Long numElenchi) throws Exception {

        try {
            switch (tipoEntitaSacer) {
            case UNI_DOC:
                AroUnitaDoc ud = evHelper.retrieveUnitaDocById(id.longValue());
                if (ud != null && statoDaElab.equals(ud.getTiStatoUdElencoVers())) {

                    CriterioRaggrValidation<AroUnitaDoc> critRaggrValidation = new CriterioRaggrValidation<>(
                            criterio, ud, aaKeyUnitaDoc, dtCreazione);
                    Set<ConstraintViolation<CriterioRaggrValidation>> violations = validator
                            .validate(critRaggrValidation);
                    if (violations.isEmpty()) {
                        elencoVersEjb.manageUdConsumer(id, aaKeyUnitaDoc,
                                criterio.getIdCriterioRaggr(),
                                struttura.getIdStrut(), idLogJob, isTheLast, isTheFirst,
                                numElenchi, statoDaElab);
                    }
                }
                break;
            case DOC:
                AroDoc doc = evHelper.retrieveDocById(id.longValue());
                if (doc != null && statoDaElab.equals(doc.getTiStatoDocElencoVers())) {

                    CriterioRaggrValidation critRaggrValidation = new CriterioRaggrValidation(
                            criterio, doc, aaKeyUnitaDoc, dtCreazione);
                    Set<ConstraintViolation<CriterioRaggrValidation>> violations = validator
                            .validate(critRaggrValidation);
                    if (violations.isEmpty()) {
                        elencoVersEjb.manageDocConsumer(id, aaKeyUnitaDoc,
                                criterio.getIdCriterioRaggr(),
                                struttura.getIdStrut(), idLogJob, isTheLast, isTheFirst,
                                numElenchi, statoDaElab);
                    }
                }
                break;
            case UPD:
                AroUpdUnitaDoc upd = evHelper.retrieveUpdById(id.longValue());
                if (upd != null && upd.getTiStatoUpdElencoVers() != null
                        && statoDaElab.equals(upd.getTiStatoUpdElencoVers().name())) {

                    CriterioRaggrValidation critRaggrValidation = new CriterioRaggrValidation(
                            criterio, upd, aaKeyUnitaDoc, dtCreazione);
                    Set<ConstraintViolation<CriterioRaggrValidation>> violations = validator
                            .validate(critRaggrValidation);
                    if (violations.isEmpty()) {
                        elencoVersEjb.manageUpdConsumer(id, aaKeyUnitaDoc,
                                criterio.getIdCriterioRaggr(),
                                struttura.getIdStrut(), idLogJob, isTheLast, isTheFirst,
                                numElenchi, statoDaElab);
                    }
                }
                break;
            }
        } catch (ParerInternalError ex) {
            log.warn(
                    "Attenzione: possibile errore nella configurazione del criterio. Salto a quello successivo");
        }
    }

}