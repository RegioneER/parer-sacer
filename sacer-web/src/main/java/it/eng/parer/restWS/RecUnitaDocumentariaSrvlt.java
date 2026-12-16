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

/*
 * To change this template, choose Tools | Templates and open the template in the editor.
 */
package it.eng.parer.restWS;

import static it.eng.spagoCore.ConfigProperties.StandardProperty.WS_INSTANCE_NAME;
import static it.eng.spagoCore.ConfigProperties.StandardProperty.WS_STAGING_UPLOAD_DIR;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.ejb.EJB;
import javax.servlet.ServletConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletOutputStream;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.xml.bind.JAXBException;
import javax.xml.bind.Marshaller;

import org.apache.commons.fileupload.FileItem;
import org.apache.commons.fileupload.FileUploadException;
import org.apache.commons.fileupload.disk.DiskFileItem;
import org.apache.commons.fileupload.disk.DiskFileItemFactory;
import org.apache.commons.fileupload.servlet.ServletFileUpload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import it.eng.parer.restWS.util.RequestPrsr;
import it.eng.parer.restWS.util.Response405;
import it.eng.parer.ws.dto.IRispostaWS.SeverityEnum;
import it.eng.parer.ws.ejb.XmlContextCache;
import it.eng.parer.ws.recupero.dto.ParametriParser;
import it.eng.parer.ws.recupero.dto.RecuperoExt;
import it.eng.parer.ws.recupero.dto.RispostaWSRecupero;
import it.eng.parer.ws.recupero.dto.WSDescRecUnitaDoc;
import it.eng.parer.ws.recupero.ejb.RecuperoSync;
import it.eng.parer.ws.recupero.ejb.RecuperoZipGen;
import it.eng.parer.ws.utils.AvanzamentoWs;
import it.eng.parer.ws.utils.MessaggiWSBundle;
import it.eng.parer.ws.versamento.dto.SyncFakeSessn;
import it.eng.parer.ws.xml.versRespStato.StatoConservazione;
import it.eng.spagoCore.ConfigSingleton;
import it.eng.spagoLite.security.KeycloakAuthorizationServlet;

/**
 *
 * @author Fioravanti_F
 */
@WebServlet(urlPatterns = {
        "/RecDIPUnitaDocumentariaSync" }, asyncSupported = true)
public class RecUnitaDocumentariaSrvlt extends KeycloakAuthorizationServlet {

    private static final long serialVersionUID = 1L;
    private static final Logger log = LoggerFactory.getLogger(RecUnitaDocumentariaSrvlt.class);
    private static final int BUFFERSIZE = 10 * 1024 * 1024;

    private String uploadDir;
    private String instanceName;

    @EJB(mappedName = "java:app/Parer-ejb/RecuperoSync")
    private RecuperoSync recuperoSync;

    @EJB(mappedName = "java:app/Parer-ejb/XmlContextCache")
    private XmlContextCache xmlContextCache;

    @Override
    public void init(ServletConfig config) throws ServletException {
        super.init(config);
        // custom
        uploadDir = ConfigSingleton.getInstance().getStringValue(WS_STAGING_UPLOAD_DIR.name());
        instanceName = ConfigSingleton.getInstance().getStringValue(WS_INSTANCE_NAME.name());
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp)
            throws ServletException, IOException {
        Response405.fancy405(resp, Response405.NomeWebServiceRest.REC_UNITA_DOC_SYNC);
    }

    /**
     * Handles the HTTP <code>POST</code> method.
     *
     * @param request  servlet request
     * @param response servlet response
     *
     * @throws ServletException if a servlet-specific error occurs
     * @throws IOException      if an I/O error occurs
     */
    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        RispostaWSRecupero rispostaWs;
        RecuperoExt myRecuperoExt;
        StatoConservazione myEsito;
        SyncFakeSessn sessioneFinta = new SyncFakeSessn();
        Iterator<FileItem> tmpIterator = null;
        DiskFileItem tmpFileItem = null;
        List<FileItem> fileItems = null;
        AvanzamentoWs tmpAvanzamento;
        RequestPrsr myRequestPrsr = new RequestPrsr();
        RequestPrsr.ReqPrsrConfig tmpPrsrConfig = new RequestPrsr().new ReqPrsrConfig();
        // valorizzato a true quando la generazione+invio è avvenuta in streaming diretto sulla
        // response (vedi sotto): in tal caso il blocco "rispondi" più sotto va saltato perché la
        // response è già stata scritta (in tutto o in parte).
        boolean responseGiaInviata = false;
        // esito del ramo "FileUnzippato" (false se non applicabile, cioè richiesta di zip
        // completo, oppure fast-path riuscito o errore): true se si è ripiegato sul comportamento
        // storico a file temporaneo, usato più sotto per instradare esplicitamente il blocco
        // "rispondi" invece di dedurre il fallback da severity+responseGiaInviata.
        boolean fallbackFileUnzippato = false;

        rispostaWs = new RispostaWSRecupero();
        myRecuperoExt = new RecuperoExt();
        myRecuperoExt.setDescrizione(new WSDescRecUnitaDoc());

        tmpAvanzamento = AvanzamentoWs.nuovoAvanzamentoWS(instanceName,
                AvanzamentoWs.Funzioni.Recupero);
        tmpAvanzamento.logAvanzamento();

        recuperoSync.initRispostaWs(rispostaWs, tmpAvanzamento, myRecuperoExt);
        myEsito = rispostaWs.getIstanzaEsito();

        // configura il parser del WS - è un parser generico e deve adattarsi a tutti i ws di
        // recupero
        myRecuperoExt.getParametriParser()
                .setPresenzaUtenteAlternativo(ParametriParser.TipiPresenzaTag.Opzionale);
        myRecuperoExt.getParametriParser()
                .setPresenzaDocumento(ParametriParser.TipiPresenzaTag.Opzionale);
        myRecuperoExt.getParametriParser()
                .setPresenzaComponente(ParametriParser.TipiPresenzaTag.Opzionale);
        myRecuperoExt.getParametriParser()
                .setPresenzaTipoDocumento(ParametriParser.TipiPresenzaTag.Opzionale);
        /**
         * MEV #21799 : la verifica di abilitazione al servizio viene effettuata solo su <UserId>
         * (automa)
         */
        // myRecuperoExt.getParametriParser().setGestioneUtenteAlternativo(ParametriParser.TipiGestione.Gestito);
        myRecuperoExt.getParametriParser()
                .setGestioneDocumento(ParametriParser.TipiGestione.Gestito);
        myRecuperoExt.getParametriParser()
                .setGestioneComponente(ParametriParser.TipiGestione.Gestito);
        myRecuperoExt.getParametriParser()
                .setGestioneTipoDocumento(ParametriParser.TipiGestione.Gestito);
        //

        sessioneFinta.setTmApertura(new Date());
        //
        sessioneFinta.setIpChiamante(myRequestPrsr.leggiIpVersante(request));
        // MEV#33897 - Eliminazione controllo LOGINNAME/PASSWORD nella chiamata ai servizi di
        // recupero con certificato
        sessioneFinta.setCertCommonName(myRequestPrsr.leggiCertCommonName(request));

        if (rispostaWs.getSeverity() == SeverityEnum.OK) {
            // Check that we have a file upload request
            boolean isMultipart = ServletFileUpload.isMultipartContent(request);
            if (isMultipart) {
                // Create a factory for disk-based file items
                DiskFileItemFactory factory = new DiskFileItemFactory();

                // maximum size that will be stored in memory
                factory.setSizeThreshold(1);

                factory.setRepository(new File(uploadDir));

                // Create a new file upload handler
                ServletFileUpload upload = new ServletFileUpload(factory);

                tmpAvanzamento.setFase("Servlet pronta a ricevere i file").logAvanzamento();
                try {

                    tmpAvanzamento.setCheckPoint(AvanzamentoWs.CheckPoints.TrasferimentoPayloadIn)
                            .setFase("pronto a ricevere").logAvanzamento();

                    //
                    tmpPrsrConfig.setLeggiFile(false);
                    tmpPrsrConfig.setLeggindiceMM(false);
                    tmpPrsrConfig.setAvanzamentoWs(tmpAvanzamento);
                    tmpPrsrConfig.setSessioneFinta(sessioneFinta);
                    tmpPrsrConfig.setRequest(request);
                    tmpPrsrConfig.setUploadHandler(upload);
                    //
                    // fileItems = myRequestPrsr.parseWithCommonName(rispostaWs, tmpPrsrConfig);
                    // MEV#33897 - Eliminazione controllo LOGINNAME/PASSWORD nella chiamata ai
                    // servizi di recupero con
                    // certificato
                    // Oauth2 - Verifica se la richiesta è autenticata con token Oauth2
                    boolean hasAuthHeader = hasAuthorizationHeader(request);

                    if (hasAuthHeader) {
                        fileItems = myRequestPrsr.parse(rispostaWs, tmpPrsrConfig,
                                getAccessToken(request));
                    } else {
                        fileItems = myRequestPrsr.parse(rispostaWs, tmpPrsrConfig,
                                sessioneFinta.getCertCommonName() == null ? false : true);
                    }
                    //
                    if (rispostaWs.getSeverity() != SeverityEnum.OK) {
                        rispostaWs.setEsitoWsError(rispostaWs.getErrorCode(),
                                rispostaWs.getErrorMessage());
                    }

                    tmpAvanzamento
                            .setCheckPoint(AvanzamentoWs.CheckPoints.VerificaStrutturaChiamataWs)
                            .setFase("completata").logAvanzamento();

                    /*
                     * *****************************************************************************
                     * *** fine della verifica della struttura/signature del web service. Verifica
                     * dei dati effettivamente versati
                     * *****************************************************************************
                     * ***
                     */
                    // testa se la versione è corretta
                    if (rispostaWs.getSeverity() == SeverityEnum.OK) {
                        tmpAvanzamento.setCheckPoint(AvanzamentoWs.CheckPoints.VerificaSemantica)
                                .setFase("verifica versione").logAvanzamento();
                        recuperoSync.verificaVersione(sessioneFinta.getVersioneWS(), rispostaWs,
                                myRecuperoExt);
                    }

                    // testa le credenziali utente, tramite ejb
                    myEsito = rispostaWs.getIstanzaEsito();
                    if (rispostaWs.getSeverity() == SeverityEnum.OK) {
                        tmpAvanzamento.setFase("verifica credenziali").logAvanzamento();
                        recuperoSync.verificaCredenziali(sessioneFinta.getLoginName(),
                                sessioneFinta.getPassword(), sessioneFinta.getIpChiamante(),
                                rispostaWs, myRecuperoExt, sessioneFinta.getCertCommonName(),
                                hasAuthHeader);
                    }

                    // verifica formale e semantica dell'XML di versamento
                    myEsito = rispostaWs.getIstanzaEsito();
                    if (rispostaWs.getSeverity() == SeverityEnum.OK) {
                        tmpAvanzamento.setFase("verifica xml").logAvanzamento();

                        recuperoSync.parseXML(sessioneFinta.getDatiIndiceSipXml(), rispostaWs,
                                myRecuperoExt);
                    }

                    // prepara e invia risposta
                    myEsito = rispostaWs.getIstanzaEsito();
                    if (rispostaWs.getSeverity() == SeverityEnum.OK) {
                        // MEV performance: il ramo "FileUnzippato" (estrazione di un singolo
                        // componente non compresso) richiede di conoscere il numero di entry
                        // finali dello zip. Quando è possibile stabilirlo a costo pressoché nullo
                        // (query di conteggio, senza toccare i blob) che sarà prodotto esattamente
                        // 1 componente, lo si streamma direttamente sulla response, senza file
                        // temporaneo né contenitore zip; negli altri casi (minoritari) si ripiega
                        // sul comportamento storico basato su file temporaneo (vedi blocco
                        // "rispondi" più sotto, che gestisce anche l'ispezione post-generazione
                        // del file temporaneo prodotto in questo caso).
                        boolean fileUnzippatoRichiesto = myRecuperoExt.getStrutturaRecupero()
                                .getParametri() != null
                                && Boolean.TRUE.equals(myRecuperoExt.getStrutturaRecupero()
                                        .getParametri().isFileUnzippato());

                        if (fileUnzippatoRichiesto) {
                            final AtomicBoolean headersInviati = new AtomicBoolean(false);
                            RecuperoZipGen.HeaderCallback headerCallback = (contentType,
                                    fileName) -> {
                                headersInviati.set(true);
                                response.setStatus(HttpServletResponse.SC_OK);
                                response.setContentType(contentType);
                                response.setHeader("Content-Disposition",
                                        "attachment; filename=\"" + fileName + "\"");
                            };
                            fallbackFileUnzippato = recuperoSync.recuperaOggettoFileUnzippato(
                                    rispostaWs, myRecuperoExt, uploadDir,
                                    response.getOutputStream(), headerCallback);
                            responseGiaInviata = headersInviati.get();
                        } else {
                            // Collassa generazione + invio in un'unica fase: lo zip viene scritto
                            // direttamente sullo stream della response, senza passare da un file
                            // temporaneo su disco. Il Content-Length non viene impostato (la
                            // dimensione non è nota a priori): il container userà il transfer
                            // chunked previsto da HTTP/1.1.
                            final AtomicBoolean headersInviati = new AtomicBoolean(false);
                            RecuperoZipGen.HeaderCallback headerCallback = (contentType,
                                    fileName) -> {
                                headersInviati.set(true);
                                response.setStatus(HttpServletResponse.SC_OK);
                                response.setContentType(contentType);
                                response.setHeader("Content-Disposition",
                                        "attachment; filename=\"" + fileName + "\"");
                            };
                            recuperoSync.recuperaOggettoStream(rispostaWs, myRecuperoExt,
                                    response.getOutputStream(), headerCallback);
                            responseGiaInviata = headersInviati.get();
                        }
                    }

                    myEsito = rispostaWs.getIstanzaEsito();
                } catch (FileUploadException e1) {
                    rispostaWs.setSeverity(SeverityEnum.ERROR);
                    rispostaWs.setEsitoWsErrBundle(MessaggiWSBundle.ERR_666,
                            "Eccezione generica nella servlet recupero sync " + e1.getMessage());
                    log.error("Eccezione nella servlet recupero sync", e1);
                } catch (Exception e1) {
                    rispostaWs.setSeverity(SeverityEnum.ERROR);
                    rispostaWs.setEsitoWsErrBundle(MessaggiWSBundle.ERR_666,
                            "Eccezione generica nella servlet recupero sync " + e1.getMessage());
                    log.error("Eccezione generica nella servlet recupero sync", e1);
                } finally {
                    if (fileItems != null) {
                        // elimina i file temporanei
                        tmpAvanzamento.setCheckPoint(AvanzamentoWs.CheckPoints.Pulizia).setFase("")
                                .logAvanzamento();
                        tmpIterator = fileItems.iterator();
                        while (tmpIterator.hasNext()) {
                            tmpFileItem = (DiskFileItem) tmpIterator.next();
                            tmpFileItem.delete();
                        }
                    }
                }
            } else {
                rispostaWs.setSeverity(SeverityEnum.ERROR);
                rispostaWs.setEsitoWsErrBundle(MessaggiWSBundle.WS_CHECK,
                        "La chiamata non è multipart/formdata ");
                log.error(
                        "Errore nella servlet recupero sync: la chiamata non è multipart/formdata ");
            }
        }

        // rispondi
        tmpAvanzamento.setCheckPoint(AvanzamentoWs.CheckPoints.InvioRisposta).setFase("")
                .logAvanzamento();

        if (responseGiaInviata) {
            // La generazione+invio è già avvenuta in streaming diretto sulla response (vedi
            // sopra):
            // gli header sono già stati (parzialmente o totalmente) inviati al client, quindi non
            // è
            // più possibile fare response.reset()/scrivere un'eventuale risposta di errore.
            tmpAvanzamento.setCheckPoint(AvanzamentoWs.CheckPoints.Fine).setFase("")
                    .logAvanzamento();
            return;
        }

        response.reset();
        response.setStatus(HttpServletResponse.SC_OK);

        try {
            if (rispostaWs.getSeverity() == SeverityEnum.OK) {
                // MEV#38961 - Recupero componente unzippato
                // Se si è chiesto di unzippare l'unico file richiesto (deve essere stato passato
                // l'ID
                // del documento!)
                // invece di strimmare tutto lo zip, viene aperto estratto l'unico file al suo
                // interno
                // e strimmato quello sull'output della servlet con contenuto generico
                // octet/stream
                // NB: si arriva qui solo se il fast-path di streaming diretto NON ha già inviato
                // la response (responseGiaInviata=false): per il ramo FileUnzippato questo
                // corrisponde esattamente al caso di fallback (file accessori presenti, oppure
                // singolo componente proveniente solo da recupero DIP), che ha comunque prodotto
                // lo zip temporaneo storico da ispezionare/estrarre qui sotto. Il caso "zip
                // completo" (fileUnzippatoRichiesto=false) non arriva mai qui con severity=OK,
                // perché in quel ramo la response viene sempre già inviata in streaming diretto
                // (vedi sopra): fallbackFileUnzippato=false in questo punto sarebbe quindi uno
                // stato incoerente/imprevisto, gestito difensivamente sotto.
                if (fallbackFileUnzippato) {
                    File zipFile = rispostaWs.getRifFileBinario().getFileSuDisco();
                    try (ServletOutputStream out = response.getOutputStream();
                            ZipInputStream zis = new ZipInputStream(new FileInputStream(zipFile))) {

                        ZipEntry entry = zis.getNextEntry();

                        // MEV#40093 - Utilizzo del parametro <FileUnzippato> limitato al recupero
                        // del
                        // componente
                        // Se nello zip generato si trova più di un componente (più file) e si è
                        // richiesto di unzippare il componente allora genera un errore applicativo
                        // altrimenti scarica lo zip con tutto dentro.
                        ZipEntry entry2 = zis.getNextEntry();
                        if (entry2 != null) {
                            rispostaWs.setSeverity(SeverityEnum.ERROR);
                            rispostaWs.setEsitoWsErrBundle(MessaggiWSBundle.COMP_003_006,
                                    "Trovati più record per il componente richiesto!");
                            log.info("Trovati più record per il componente richiesto!");

                            response.setContentType("application/xml; charset=\"utf-8\"");

                            try (OutputStreamWriter tmpStreamWriter = new OutputStreamWriter(out,
                                    StandardCharsets.UTF_8);) {
                                Marshaller marshaller = xmlContextCache
                                        .getVersRespStatoCtx_StatoConservazione()
                                        .createMarshaller();
                                marshaller.setProperty(Marshaller.JAXB_FORMATTED_OUTPUT,
                                        Boolean.TRUE);
                                marshaller.marshal(myEsito, tmpStreamWriter);
                            } catch (JAXBException | IOException e) {
                                log.error("Eccezione nella servlet recupero sync", e);
                            }
                            tmpAvanzamento.setCheckPoint(AvanzamentoWs.CheckPoints.Fine).setFase("")
                                    .logAvanzamento();
                        } else {
                            // --------------------------------------------------------------------------------------
                            zis.close();
                            try (ServletOutputStream out2 = response.getOutputStream();
                                    ZipInputStream zis2 = new ZipInputStream(
                                            new FileInputStream(zipFile))) {
                                entry = zis2.getNextEntry();
                                long entrySize = entry.getSize();
                                // Determina il tipo MIME del file estratto
                                // String mimeType = "application/pdf";
                                String mimeType = "application/octet-stream";

                                // Imposta gli header per il download
                                response.setContentType(mimeType);
                                String nomeFileDaScaricare = entry.getName();
                                int posizioneUltimoSlash = nomeFileDaScaricare.lastIndexOf("/");
                                if (posizioneUltimoSlash > 0) {
                                    nomeFileDaScaricare = nomeFileDaScaricare
                                            .substring(posizioneUltimoSlash + 1);
                                }
                                response.setHeader("Content-Disposition",
                                        "attachment; filename=\"" + nomeFileDaScaricare + "\"");
                                response.setHeader("Content-Length", String.valueOf(entrySize));
                                // -------------------------------------------------------------------------------------

                                byte[] buffer = new byte[BUFFERSIZE];
                                int bytesRead;
                                while ((bytesRead = zis2.read(buffer)) != -1) {
                                    out2.write(buffer, 0, bytesRead);
                                }
                                out2.flush();
                                zis2.closeEntry();
                            } catch (IOException e) {
                                log.error(
                                        "Eccezione nella servlet recupero sync (streaming componente unzippato)",
                                        e);
                            }
                            // -------------------------------------------------------------------------------------
                        }
                    } catch (Exception e) {
                        log.error(
                                "Eccezione nella servlet recupero sync (recupero componente unzippato)",
                                e);
                    } // fine try with resources

                } else {
                    // Stato incoerente/imprevisto: con le logiche attuali non dovrebbe mai
                    // verificarsi (vedi commento sopra), ma viene gestito esplicitamente invece di
                    // eseguire silenziosamente il vecchio codice "zip completo da file temporaneo"
                    // (che qui presupporrebbe un file temporaneo in realtà mai generato in questo
                    // flusso, con conseguente NullPointerException su getRifFileBinario()).
                    log.error(
                            "Stato incoerente nella servlet recupero sync: severity OK, response non "
                                    + "ancora inviata, ma nessun fallback su file temporaneo registrato");
                    rispostaWs.setSeverity(SeverityEnum.ERROR);
                    rispostaWs.setEsitoWsErrBundle(MessaggiWSBundle.ERR_666,
                            "Errore interno: stato di generazione risposta incoerente.");
                    response.setContentType("application/xml; charset=\"utf-8\"");
                    try (ServletOutputStream out = response.getOutputStream();
                            OutputStreamWriter tmpStreamWriter = new OutputStreamWriter(out,
                                    StandardCharsets.UTF_8)) {
                        Marshaller marshaller = xmlContextCache
                                .getVersRespStatoCtx_StatoConservazione().createMarshaller();
                        marshaller.setProperty(Marshaller.JAXB_FORMATTED_OUTPUT, Boolean.TRUE);
                        marshaller.marshal(rispostaWs.getIstanzaEsito(), tmpStreamWriter);
                    } catch (JAXBException | IOException e) {
                        log.error("Eccezione nella servlet recupero sync", e);
                    }
                }

            } else {
                response.setContentType("application/xml; charset=\"utf-8\"");

                try (ServletOutputStream out = response.getOutputStream();
                        OutputStreamWriter tmpStreamWriter = new OutputStreamWriter(out,
                                StandardCharsets.UTF_8);) {

                    Marshaller marshaller = xmlContextCache.getVersRespStatoCtx_StatoConservazione()
                            .createMarshaller();
                    marshaller.setProperty(Marshaller.JAXB_FORMATTED_OUTPUT, Boolean.TRUE);
                    marshaller.marshal(myEsito, tmpStreamWriter);
                } catch (JAXBException | IOException e) {
                    log.error("Eccezione nella servlet recupero sync", e);
                }
            }

        } finally {
            // elimina il file zip, in ogni caso
            if (rispostaWs.getRifFileBinario() != null
                    && rispostaWs.getRifFileBinario().getFileSuDisco() != null) {
                File zipDaEliminare = rispostaWs.getRifFileBinario().getFileSuDisco();
                if (zipDaEliminare != null && !zipDaEliminare.delete() && zipDaEliminare.exists()) {
                    log.info("CANCELLAZIONE FILE lato servlet: {}",
                            zipDaEliminare.getAbsolutePath());
                    log.warn("Impossibile eliminare il file zip temporaneo: {}",
                            zipDaEliminare.getAbsolutePath());
                }
            }
            tmpAvanzamento.setCheckPoint(AvanzamentoWs.CheckPoints.Fine).setFase("")
                    .logAvanzamento();
        }
    }

    /**
     * Returns a short description of the servlet.
     *
     * @return a String containing servlet description
     */
    @Override
    public String getServletInfo() {
        return "Short description";
    }
}
