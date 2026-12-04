package uk.gov.crowncommercial.dts.scale.cat.controller;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.apache.commons.io.IOUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.util.StopWatch;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import com.fasterxml.jackson.databind.JsonNode;
import uk.gov.crowncommercial.dts.scale.cat.exception.NotSupportedException;
import uk.gov.crowncommercial.dts.scale.cat.exception.ResourceNotFoundException;
import uk.gov.crowncommercial.dts.scale.cat.interceptors.TrackExecutionTime;
import uk.gov.crowncommercial.dts.scale.cat.model.*;
import uk.gov.crowncommercial.dts.scale.cat.model.assessment.SupplierScore;
import uk.gov.crowncommercial.dts.scale.cat.model.events.ExitAwardRequest;
import uk.gov.crowncommercial.dts.scale.cat.model.generated.*;
import uk.gov.crowncommercial.dts.scale.cat.service.*;
import uk.gov.crowncommercial.dts.scale.cat.service.ca.AssessmentScoreExportService;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;
import static uk.gov.crowncommercial.dts.scale.cat.config.Constants.TENDER_DB_ONLY_EVENT_TYPES;

/**
 *
 */
@RestController
@RequestMapping(path = "/tenders/projects/{procID}/events", produces = APPLICATION_JSON_VALUE)
@RequiredArgsConstructor
@Slf4j
@Validated
public class EventsController extends AbstractRestController {

  private final ProcurementEventService procurementEventService;
  private final AssessmentScoreExportService scoreExportService;
  private final QuestionAndAnswerService questionAndAnswerService;

  private final EventTransitionService eventTransitionService;
  private final DocGenService docGenService;
  private static final String EXPORT_BUYER_DOCUMENTS_NAME = "buyer_attachments";
  private static final String USE_QUESTION_GROUPS = "use-question-groups";
  private static final String QUESTION_GROUP_PREFIX = "question-group-";
  private static final String SELECT_QUESTION_GROUP_QUESTION = "Select question group";
  private static final String STAGE_NUMBER = "stage";

  private static final String EXPORT_SUPPLIER_RESPONSE_DOCUMENTS_NAME = "responses_%s";
  private static final String EXPORT_SINGLE_SUPPLIER_RESPONSE_DOCUMENTS_NAME = "response_%s_%s";
  private static final String ERR_MSG_FMT_LOT_NOT_IDENTIFIED = "Procurement Event cannot be created before a Lot is identified for this assessment";

  private static final Pattern OCDS_ID_REGEX = Pattern.compile("^ocds-[a-z0-9]{6}-[a-zA-Z0-9-]{1,50}$");
  private static final Pattern SUPPLIER_ID_REGEX = Pattern.compile("^[a-zA-Z0-9-]{1,64}$");

  @Value("${config.api-key}")
  private String serviceApiKey;

  @GetMapping
  @TrackExecutionTime
  public List<EventSummary> getEventsForProject(@PathVariable("procID") final Integer procId,
      final JwtAuthenticationToken authentication) {

    var principal = getPrincipalFromJwt(authentication);
    log.info("getEventsForProject invoked on behalf of principal: {}", principal);

    return procurementEventService.getEventsForProject(procId, principal);
  }

  @GetMapping("/apiKey")
  @TrackExecutionTime
  public ResponseEntity<List<EventSummary>> getEventsForProjectByApiKey(@PathVariable("procID") final Integer procId,
                                                        @RequestParam("apiKey") final String apiKey) {
    log.info("getEventsForProjectByApiKey invoked on behalf of procID: {}", procId);
    log.info("Service api key configuration: {}", serviceApiKey);
    log.info("Service api key in request: {}", apiKey);
    if (serviceApiKey.equals(apiKey)) {
      return ResponseEntity.ok(procurementEventService.getEventsForProject(procId, null));
    } else  {
      return ResponseEntity.badRequest().build();
    }
  }

  @PostMapping
  @TrackExecutionTime
  public EventSummary createProcurementEvent(@PathVariable("procID") final Integer procId, @RequestBody final CreateEvent createEvent, final String isGcloudEventStr, final JwtAuthenticationToken authentication) {

    var principal = getPrincipalFromJwt(authentication);
    log.info("createProcuremenEvent invoked on behalf of principal: {}", principal);

    // Before we perform any action here we need to check if we're dealing with a GCloud event - there's an additional step if we are
    Boolean isGcloudEvent = Boolean.parseBoolean(isGcloudEventStr);
    if (isGcloudEvent) {
      // As this is a GCloud event, check that the lot has been identified for this assessment - we can't proceed if it's not
      if (!procurementEventService.isLotIdentifiedForGcloudAssessment(procId)) {
        // Lot has not been identified - throw an error
        throw new NotSupportedException(ERR_MSG_FMT_LOT_NOT_IDENTIFIED);
      }
    }

    if(null != createEvent.getNonOCDS() && null != createEvent.getNonOCDS().getEventType()) {
      DefineEventType eventType = createEvent.getNonOCDS().getEventType();
     String eventTypeValue = createEvent.getNonOCDS().getEventType().getValue();
      if(TENDER_DB_ONLY_EVENT_TYPES.contains(ViewEventType.fromValue(eventTypeValue))){
        createEvent.getNonOCDS().setEventType(null);
        EventSummary summary = procurementEventService.createEvent(procId, createEvent, null, principal);
        String eventId = summary.getId();
        UpdateEvent event = new UpdateEvent();
        event.setEventType(eventType);
        event.setTemplateGroupId(createEvent.getNonOCDS().getTemplateGroupId());
        EventSummary updSummary = procurementEventService.updateProcurementEvent(procId, eventId, event, principal);
        summary.setEventType(updSummary.getEventType());
        summary.setAssessmentId(updSummary.getAssessmentId());
        return summary;
      }
    }

    return procurementEventService.createEvent(procId, createEvent, null, principal);
  }

  @GetMapping("/{eventID}")
  @TrackExecutionTime
  public EventDetail getEvent(@PathVariable("procID") final Integer procId,
      @PathVariable("eventID") final String eventId, final JwtAuthenticationToken authentication) {

    try {
      var principal = getPrincipalFromJwt(authentication);
      log.info("getEvent invoked on behalf of principal: {}", principal);

      return procurementEventService.getEvent(procId, eventId, null);
    } catch(Exception ex) {
      log.error("Failed to get event details. error: {}", ex.getMessage());
    }

    return null;
  }

  @GetMapping("/{eventID}/stage/{stageNumber}")
  @TrackExecutionTime
  public EventDetail getEventWithStageNumber(
      @PathVariable("procID") final Integer procId,
      @PathVariable("eventID") final String eventId,
      @PathVariable("stageNumber") final Integer stageNumber,
      final JwtAuthenticationToken authentication) {

    try {
      var principal = getPrincipalFromJwt(authentication);
      log.info("getEvent invoked on behalf of principal: {}, stageNumber: {}", principal, stageNumber);

      return procurementEventService.getEvent(procId, eventId, stageNumber);
    } catch(Exception ex) {
      log.error("Failed to get event details. error: {}", ex.getMessage());
    }

    return null;
  }

  @GetMapping("/{eventID}/stage/{stageNumber}/lite")
  @TrackExecutionTime
  public String getEventNoJaggaer(@PathVariable("procID") final Integer procId, @PathVariable("eventID") final String eventId, @PathVariable("stageNumber") final Integer stageNumber, final JwtAuthenticationToken authentication) {
    // First check if the Event ID passed to us are in a valid format
    if (eventId == null || !OCDS_ID_REGEX.matcher(eventId).matches()) {
      throw new NotSupportedException("Invalid Event ID format");
    }

    // We're good, so continue
    try {
      var principal = getPrincipalFromJwt(authentication);
      log.info("getEvent invoked on behalf of principal: {}", principal);

      var event = procurementEventService.getEventNoJaggaer(procId, eventId, stageNumber);

      return event.getProcurementTemplatePayloadRaw();
    } catch(Exception ex) {
      log.error("Failed to get event details. error: {}", ex.getMessage());
    }

    return null;
  }

  @PutMapping("/{eventID}/stage/{stageNumber}/lite")
  @TrackExecutionTime
  public String saveEventPayload(@PathVariable("procID") final Integer procId, @PathVariable("eventID") final String eventId, @PathVariable("stageNumber") final Integer stageNumber, @RequestBody JsonNode payload, final JwtAuthenticationToken authentication) {
      try {
          var principal = getPrincipalFromJwt(authentication);
          log.info("PUT event invoked by principal: {}", principal);

          log.info("Received payload: {}", payload.toPrettyString());

          boolean status = procurementEventService.saveEventPayload(procId, eventId, stageNumber, payload);

          if (status) {
            return "OK";
          } else {
            return "NOT_FOUND";
          }
      } catch (Exception ex) {
          log.error("Failed to save event details. error: {}", ex.getMessage(), ex);
          throw ex;
      }
  }

  @PutMapping("/{eventID}/testing/{testingValue}")
  @TrackExecutionTime
  public String updateIsTestOnlyFlag(@PathVariable("procID") final Integer procId, @PathVariable("eventID") final String eventId, @PathVariable("testingValue") final String testingValue, @RequestBody JsonNode unused, final JwtAuthenticationToken authentication) {
      try {
          var principal = getPrincipalFromJwt(authentication);
          log.info("PUT event invoked by principal: {}", principal);

          log.info("Received testingValue: {}", testingValue);

          Boolean newTestingFlagValue = null == testingValue ? null : "true".equalsIgnoreCase(testingValue) ? Boolean.TRUE : null;

          boolean status = procurementEventService.updateIsTestOnlyFlag(procId, eventId, newTestingFlagValue);

          if (status) {
            return "OK";
          } else {
            return "NOT_FOUND";
          }
      } catch (Exception ex) {
          log.error("Failed to updateIsTestOnlyFlag. error: {}", ex.getMessage(), ex);
          throw ex;
      }
  }

  @GetMapping("/{eventID}/review")
  @TrackExecutionTime
  public EventDetail getEventReview(@PathVariable("procID") final Integer procId, @PathVariable("eventID") final String eventId, final JwtAuthenticationToken authentication) {
    String principal = getPrincipalFromJwt(authentication);
    log.info("getEventReview invoked on behalf of principal: {}", principal);

    // Fetch the event review model
    return procurementEventService.getEventReview(procId, eventId, null);
  }

  @GetMapping("/{eventID}/review/stage/{stageNumber}")
  @TrackExecutionTime
  public EventDetail getEventReviewWithStageNumber(@PathVariable("procID") final Integer procId, @PathVariable("eventID") final String eventId, @PathVariable("stageNumber") final Integer stageNumber, final JwtAuthenticationToken authentication) {
    String principal = getPrincipalFromJwt(authentication);
    log.info("getEventReview invoked on behalf of principal: {}, stageNumber: {}", principal, stageNumber);

    // Fetch the event review model
    return procurementEventService.getEventReview(procId, eventId, stageNumber);
  }

  @PutMapping("/{eventID}")
  @TrackExecutionTime
  public EventSummary updateProcurementEvent(@PathVariable("procID") final Integer procId,
      @PathVariable("eventID") final String eventId,
      @Valid @RequestBody final UpdateEvent updateEvent,
      final JwtAuthenticationToken authentication) {

    var principal = getPrincipalFromJwt(authentication);
    log.info("updateProcurementEvent invoked on behalf of principal: {}", principal);

    return procurementEventService.updateProcurementEvent(procId, eventId, updateEvent, principal);
  }

  @GetMapping("/{eventID}/suppliers")
  @TrackExecutionTime
  public EventSuppliers getSuppliers(
      @PathVariable("procID") final Integer procId, @PathVariable("eventID") final String eventId,
      final JwtAuthenticationToken authentication) {

    var principal = getPrincipalFromJwt(authentication);
    log.info("getSuppliers invoked on behalf of principal: {}", principal);

    return procurementEventService.getSuppliers(procId, eventId);
  }

  @GetMapping("/{eventID}/scores/export")
  @TrackExecutionTime
  public ResponseEntity<InputStreamResource> exportScroes(
          @PathVariable("procID") final Integer procId, @PathVariable("eventID") final String eventId,
          final JwtAuthenticationToken authentication,
          @RequestParam(name="maxScore", required = false) Float maxScore,
          @RequestParam(name="minScore", required = false) Float minScore,
          @RequestHeader(name = "mime-type", required = false,
                  defaultValue = "text/csv") final String mimeType) {

    var principal = getPrincipalFromJwt(authentication);
    log.info("getSuppliers invoked on behalf of principal: {}", principal);

    List<SupplierScore> scores = scoreExportService.getScores(procId, eventId, minScore, maxScore, Optional.of(principal));
    return scoreExportService.export(procId, eventId, scores, mimeType);
  }

  @GetMapping("/{eventID}/suppliers/{supplierID}")
  @TrackExecutionTime
  public OrganizationReference1 getSupplierInfo(@PathVariable("procID") final Integer procId, @PathVariable("eventID") final String eventId, @PathVariable("supplierID") final String suppplierId, final JwtAuthenticationToken authentication) {

    var principal = getPrincipalFromJwt(authentication);
    log.info("getSupplierInfo invoked on behalf of principal: {}", principal);

    // First check if the Event ID and Supplier ID passed to us are in a valid format
    if (eventId == null || !OCDS_ID_REGEX.matcher(eventId).matches()) {
      throw new ResourceNotFoundException("Invalid Event ID format");
    }

    if (suppplierId == null || !SUPPLIER_ID_REGEX.matcher(suppplierId).matches()) {
      throw new ResourceNotFoundException("Invalid Supplier ID format");
    }

    // They are valid so proceed with lookup
    return procurementEventService.getSupplierInfo(procId, eventId,suppplierId);
  }

  @PostMapping("/{eventID}/suppliers")
  @TrackExecutionTime
  public EventSuppliers addSupplier(@PathVariable("procID") final Integer procId,
      @PathVariable("eventID") final String eventId,
      @RequestBody final EventSuppliers eventSuppliers,
      final JwtAuthenticationToken authentication) {

    var principal = getPrincipalFromJwt(authentication);
    log.info("getSuppliers invoked on behalf of principal: {}", principal);

    return procurementEventService.addSuppliers(procId, eventId, eventSuppliers,
        eventSuppliers.getOverwriteSuppliers() == null ?
            false :
            eventSuppliers.getOverwriteSuppliers(), principal);
  }

  @DeleteMapping("/{eventID}/suppliers/{supplierID}")
  @TrackExecutionTime
  public String deleteSupplier(@PathVariable("procID") final Integer procId,
      @PathVariable("eventID") final String eventId,
      @PathVariable("supplierID") final String supplierId,
      final JwtAuthenticationToken authentication) {

    var principal = getPrincipalFromJwt(authentication);
    log.info("deleteSupplier invoked on behalf of principal: {}", principal);

    procurementEventService.deleteSupplier(procId, eventId, supplierId, principal);

    return "OK";
  }

  @GetMapping("/{eventID}/documents")
  @TrackExecutionTime
  public Collection<DocumentSummary> getDocumentSummaries(
      @PathVariable("procID") final Integer procId, @PathVariable("eventID") final String eventId,
      final JwtAuthenticationToken authentication) {

    var principal = getPrincipalFromJwt(authentication);
    log.info("getDocumentSummaries invoked on behalf of principal: {}", principal);

    return procurementEventService.getDocumentSummaries(procId, eventId);
  }

  @PutMapping("/{eventID}/documents")
  @TrackExecutionTime
  public DocumentSummary uploadDocument(@PathVariable("procID") final Integer procId,
      @PathVariable("eventID") final String eventId,
      @RequestParam("data") final MultipartFile multipartFile,
      @RequestParam("audience") final String audience,
      @RequestParam(value = "description", required = false) final String description,
      final JwtAuthenticationToken authentication) {

    var principal = getPrincipalFromJwt(authentication);
    log.info("uploadDocument invoked on behalf of principal: {}", principal);

    // passed in as string to allow for lower case
    var audienceType = DocumentAudienceType.valueOf(audience.toUpperCase());
    return procurementEventService.uploadDocument(procId, eventId, multipartFile, audienceType,
        description, principal);
  }

  @GetMapping(value = "/{eventID}/documents/{documentID}")
  @TrackExecutionTime
  public void getDocument(@PathVariable("procID") final Integer procId,
                                              @PathVariable("eventID") final String eventId,
                                              @PathVariable("documentID") final String documentId,
                                              HttpServletResponse response,
                                              final JwtAuthenticationToken authentication) throws IOException {

    var principal = getPrincipalFromJwt(authentication);
    log.info("getDocument invoked on behalf of principal: {}", principal);

    var document = procurementEventService.getDocument(procId, eventId, documentId, principal);
    var documentKey = DocumentKey.fromString(documentId);

    response.setContentType(document.getContentType().toString());
    response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
            "attachment; filename=\"" + documentKey.getFileName() + "\"");
    IOUtils.copy(document.getStreamData(), response.getOutputStream());
    response.flushBuffer();
  }

  @DeleteMapping(value = "/{eventID}/documents/{documentID}")
  @TrackExecutionTime
  public StringValueResponse deleteDocument(@PathVariable("procID") final Integer procId,
      @PathVariable("eventID") final String eventId,
      @PathVariable("documentID") final String documentId,
      final JwtAuthenticationToken authentication) {

    var principal = getPrincipalFromJwt(authentication);
    log.info("deleteDocument invoked on behalf of principal: {}", principal);

    procurementEventService.deleteDocument(procId, eventId, documentId);

    return new StringValueResponse("OK");
  }

  /**
   * Generates documents for a given event
   */
  @PutMapping("/{eventID}/documents/generate")
  @TrackExecutionTime
  public StringValueResponse generateEventDocs(
          @PathVariable("procID") final Integer projectId,
          @PathVariable("eventID") final String eventId,
          @RequestParam(defaultValue = "false") Boolean isLastStageEvent,
          final JwtAuthenticationToken authentication) {
    // Firstly validate the user auth
    String principal = getPrincipalFromJwt(authentication);

    // Now generate the documents for this event
    docGenService.generateAndUploadDocuments(projectId, eventId, isLastStageEvent);

    // Job done, return an indicator to represent this
    return new StringValueResponse("OK");
  }

  /**
   * Publishes a given event for a project
   */
  @PutMapping("/{eventID}/publish")
  @TrackExecutionTime
  public StringValueResponse publishEvent(@PathVariable("procID") final Integer procId,
                                          @PathVariable("eventID") final String eventId,
                                          @RequestParam(defaultValue = "false") Boolean isLastStageEvent,
                                          @RequestBody @Valid final PublishDates publishDates,
                                          final JwtAuthenticationToken authentication) {
    // Firstly validate the user auth
    String principal = getPrincipalFromJwt(authentication);
    log.info("publishEvent invoked on behalf of principal: {}", principal);

    // Next step is generating the necessary documents for the event
    docGenService.generateAndUploadDocuments(procId, eventId, isLastStageEvent);

    // Documents should now be generated, so publish the event now
    procurementEventService.publishEvent(procId, eventId, publishDates, principal);

    // Job done, return an indicator to represent this
    return new StringValueResponse("OK");
  }

  /**
   * Publishes DOS7 MI project
   */
  @PutMapping("/{eventID}/publish/DOS7/MI")
  @TrackExecutionTime
  public StringValueResponse publishDOS7MIProject(@PathVariable("procID") final Integer procId,
                                                  @PathVariable("eventID") final String eventId,
                                                  final JwtAuthenticationToken authentication) {
    // NCAS-1492: Publish the event now
    procurementEventService.publishDOS7MIEvent(procId, eventId);
    return new StringValueResponse("OK");
  }

  @PutMapping("/{eventID}/complete")
  @TrackExecutionTime
  public StringValueResponse completeEvent(@PathVariable("procID") final Integer procId, @PathVariable("eventID") final String eventId, final JwtAuthenticationToken authentication) {
    String principal = getPrincipalFromJwt(authentication);
    log.info("completeEvent invoked on behalf of principal: {}", principal);

    procurementEventService.completeEvent(procId, eventId, principal);

    return new StringValueResponse("OK");
  }

  @GetMapping("/{eventID}/documents/export")
  @TrackExecutionTime
  public ResponseEntity<StreamingResponseBody> exportDocuments(
      @PathVariable("procID") final Integer procId,
      @PathVariable("eventID") final String eventId,
      @RequestParam final Boolean isLastStage,
      @RequestParam final Boolean isMultiStage,
      @RequestParam final Integer totalNumberOfStages,
      @RequestParam final Integer currentStage,
      HttpServletResponse response,
      final JwtAuthenticationToken authentication) {

    var principal = Objects.nonNull(authentication) ? getPrincipalFromJwt(authentication) : "";

    log.info("Export documents invoked on behalf of principal: {}", principal);

    // list of attachments for download
    List<DocumentAttachment> exportDocuments =
        procurementEventService.exportDocuments(procId, eventId, isLastStage, isMultiStage, totalNumberOfStages, currentStage, principal);

    if(exportDocuments == null || exportDocuments.isEmpty()) {
        log.error("Document export failed either on S3 or from DocGenService or Jaggaer, check log for ProcurementEventService for more details");
        return ResponseEntity.notFound().build();
    }

    StreamingResponseBody streamResponseBody = out -> {
      final ZipOutputStream zipOutputStream = new ZipOutputStream(response.getOutputStream());
      ZipEntry zipEntry = null;
      for (DocumentAttachment documentAttachment : exportDocuments) {
        zipEntry = new ZipEntry(documentAttachment.getFileName());
        zipOutputStream.putNextEntry(zipEntry);
        try (InputStream is = new ByteArrayInputStream(documentAttachment.getData())) {
          IOUtils.copy(is, zipOutputStream);
        }
      }

      // set zip size in response
      response.setContentLength((int) (zipEntry != null ? zipEntry.getSize() : 0));
      if (zipOutputStream != null) {
        zipOutputStream.close();
      }
    };

    response.setContentType("application/zip");
    response.setHeader("Content-Disposition", "attachment; filename=" + EXPORT_BUYER_DOCUMENTS_NAME + ".zip");
    response.addHeader("Pragma", "no-cache");
    response.addHeader("Expires", "0");

    return ResponseEntity.ok(streamResponseBody);
  }

  @PutMapping("/{eventID}/publish/extend")
  @TrackExecutionTime
  public StringValueResponse extendEvent(@PathVariable("procID") final Integer procId,
      @PathVariable("eventID") final String eventId,
      @RequestBody @Valid final ExtendCriteria extendCriteria,
      final JwtAuthenticationToken authentication) {

    var principal = getPrincipalFromJwt(authentication);
    log.info("extendEvent invoked on behalf of principal: {}", principal);

    procurementEventService.extendEvent(procId, eventId, extendCriteria, principal);
    return new StringValueResponse("OK");
  }

  /**
   * Returns details of responses from suppliers to a given project / event combination
   */
  @GetMapping("/{eventID}/responses")
  @TrackExecutionTime
  public ResponseSummary getSupplierResponses(@PathVariable("procID") final Integer procId, @PathVariable("eventID") final String eventId, final JwtAuthenticationToken authentication) {
    // First validate the authentication passed to us, and then fetch the data for return
    getPrincipalFromJwt(authentication);

    return procurementEventService.getSupplierResponses(procId, eventId);
  }

  /**
   * Closes a given event
   */
  @PutMapping("/{eventID}/termination")
  @TrackExecutionTime
  public StringValueResponse terminateEvent(@PathVariable("procID") final Integer procId, @PathVariable("eventID") final String eventId, @RequestBody @Valid final TerminationEvent type, final JwtAuthenticationToken authentication) {
    var principal = getPrincipalFromJwt(authentication);
    log.info("terminateEvent invoked on behalf of principal: {}", principal);

    eventTransitionService.terminateEvent(procId, eventId, type.getTerminationType(), principal, 
                                        type.getCancellationReason(), type.getCancellationReasonDetail());

    return new StringValueResponse("OK");
  }

  @GetMapping("/{eventID}/responses/export")
  @TrackExecutionTime
  public  ResponseEntity<StreamingResponseBody> exportAllResponses(
          @PathVariable("procID") final Integer procId, @PathVariable("eventID") final String eventId,
          HttpServletResponse response, final JwtAuthenticationToken authentication){

    var principal = getPrincipalFromJwt(authentication);
    log.info("getDocumentSummaries invoked on behalf of principal: {}", principal);

    List<SupplierAttachmentResponse> supplierAttachmentResponseList=procurementEventService.getSupplierAttachmentResponses(principal,procId, eventId);

    StreamingResponseBody streamResponseBody =
        out -> {
          final ZipOutputStream zipOutputStream = new ZipOutputStream(response.getOutputStream());
          ZipEntry zipEntry = null;

          for (SupplierAttachmentResponse supplierAttachmentResponse :
              supplierAttachmentResponseList) {

            zipEntry = getZipEntryForSupplierResponse(supplierAttachmentResponse, zipOutputStream, zipEntry);
          }
          // set zip size in response
          response.setContentLength((int) (zipEntry != null ? zipEntry.getSize() : 0));

          if (zipOutputStream != null) {
            zipOutputStream.close();
          }
        };

    response.setContentType("application/zip");
    response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
            "attachment; filename=" + String.format(EXPORT_SUPPLIER_RESPONSE_DOCUMENTS_NAME,eventId) + ".zip");
    response.addHeader(HttpHeaders.PRAGMA, "no-cache");
    response.addHeader(HttpHeaders.EXPIRES, "0");
    return ResponseEntity.ok(streamResponseBody);

  }

  @GetMapping("/{eventID}/responses/{supplierID}/export")
  @TrackExecutionTime
  public  ResponseEntity<StreamingResponseBody> exportSupplierResponse(
          @PathVariable("procID") final Integer procId, @PathVariable("eventID") final String eventId,
          @PathVariable("supplierID") final String supplierId,
          HttpServletResponse response, final JwtAuthenticationToken authentication){

    var principal = getPrincipalFromJwt(authentication);
    log.info("getResponses invoked on behalf of principal: {}", principal);

    SupplierAttachmentResponse supplierAttachmentResponse = procurementEventService.getSupplierAttachmentResponse(principal, procId, eventId, supplierId);

    StreamingResponseBody streamResponseBody = out -> {
      final ZipOutputStream zipOutputStream = new ZipOutputStream(response.getOutputStream());
      ZipEntry zipEntry = null;

      zipEntry = getZipEntryForSupplierResponse(supplierAttachmentResponse, zipOutputStream, zipEntry);
      // set zip size in response
      response.setContentLength((int) (zipEntry != null ? zipEntry.getSize() : 0));
      if (zipOutputStream != null) {
        zipOutputStream.close();
      }
    };
    response.setContentType("application/zip");
    response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
            "attachment; filename=" + String.format(EXPORT_SINGLE_SUPPLIER_RESPONSE_DOCUMENTS_NAME,eventId,supplierAttachmentResponse.getSupplierName().replaceAll("\\s","_")) + ".zip");
    response.addHeader(HttpHeaders.PRAGMA, "no-cache");
    response.addHeader(HttpHeaders.EXPIRES, "0");
    return ResponseEntity.ok(streamResponseBody);

  }
  
  @PostMapping("/{eventID}/startEvaluation")
  @TrackExecutionTime
  public StringValueResponse startEvaluation(@PathVariable("procID") final Integer procId,
      @PathVariable("eventID") final String eventId, final JwtAuthenticationToken authentication) {

    var principal = getPrincipalFromJwt(authentication);
    log.info("startEvaluation invoked on behalf of principal: {}", principal);

    StopWatch watch = new StopWatch();
    watch.start();
    procurementEventService.startEvaluation(principal, procId, eventId);
    watch.stop();
    log.info(
        "startEvaluation : Total time taken to Start Evaluation for procID {} : eventId :{} : Timetaken : {}  ",
        procId, eventId, watch.getLastTaskTimeMillis());

    return new StringValueResponse("OK");
  }

  /**
   * Exit award event
   */
  @PostMapping("/{eventID}/exit-award")
  @TrackExecutionTime
  public EventSummary saveExitAwardData(
      @PathVariable("procID") final Integer procId,
      @PathVariable("eventID") final String eventId,
      @Valid @RequestBody final ExitAwardRequest exitAwardRequest,
      final JwtAuthenticationToken authentication) {

    var principal = getPrincipalFromJwt(authentication);
    log.info("saveExitAwardData invoked on behalf of principal: {}", principal);

    return procurementEventService.saveExitAwardData(procId, eventId, exitAwardRequest, principal);
  }

  @DeleteMapping("/{eventID}/stageCount/{totalNumberOfStages}")
  @TrackExecutionTime
  public StringValueResponse deleteEvent(@PathVariable("procID") final Integer procId, @PathVariable("eventID") final String eventId, @PathVariable("totalNumberOfStages") final Integer totalNumberOfStages, final JwtAuthenticationToken authentication) {
    var principal = getPrincipalFromJwt(authentication);
    log.info("deleteSupplier invoked on behalf of principal: {}", principal);

    procurementEventService.deleteEvent(procId, eventId, totalNumberOfStages, principal);

    return new StringValueResponse("OK");
  }

  @GetMapping("/{eventID}/stage/{stageNumber}/use-question-groups/{groupType}")
  @TrackExecutionTime
  public QuestionGroupNamesRead getUseQuestionGroups(
      @Valid @PathVariable("procID") final Integer procId,
      @Valid @PathVariable("eventID") final String eventId,
      @Valid @PathVariable("stageNumber") final Integer stageNumber,
      @PathVariable("groupType") final String groupType,
      final JwtAuthenticationToken authentication) {
    String principal = getPrincipalFromJwt(authentication);
    log.info("getUseQuestionGroups invoked on behalf of principal: {}", principal);

    if (null == stageNumber) {
        log.error("getQuestionGroups - no stageNumber provided: {}", principal);
        return null;
    }

    if (null == groupType || groupType.isBlank()) {
        log.error("getUseQuestionGroups - no groupType provided: {}", principal);
        return null;
    }

    return readUseQuestionGroups(procId, eventId, stageNumber, groupType, principal);
  }

  @PostMapping("/{eventID}/stage/{stageNumber}/use-question-groups/{groupType}")
  @TrackExecutionTime
  public StringValueResponse saveUseQuestionGroups(
      @Valid @RequestBody final QuestionGroupNamesWrite requestModel,
      @PathVariable("procID") final Integer procId,
      @PathVariable("eventID") final String eventId,
      @Valid @PathVariable("stageNumber") final Integer stageNumber,
      @PathVariable("groupType") final String groupType,
      final JwtAuthenticationToken authentication) {
    var principal = getPrincipalFromJwt(authentication);
    log.info("saveUseQuestionGroups invoked on behalf of principal: {}", principal);

    if (null == requestModel || null == stageNumber || null == groupType || groupType.isBlank()) {
        log.error("saveUseQuestionGroups - invalid data provided: {}", principal);
        return new StringValueResponse("ERROR");
    }

    QuestionGroupNamesRead existingUsequestionGroups = readUseQuestionGroups(procId, eventId, stageNumber, groupType, principal);

    if (null != existingUsequestionGroups && null != existingUsequestionGroups.getUseQuestionGroupsQaId()) {
        Integer qaId = existingUsequestionGroups.getUseQuestionGroupsQaId();
        questionAndAnswerService.deleteQuestionAndAnswerByQaIdFromRepo(procId, eventId, qaId, principal);
    }

    if (null == requestModel.getUseQuestionGroups()) {
        log.error("saveUseQuestionGroups - no value provided: {}", principal);
        return new StringValueResponse("ERROR");
    }

    // create the new question groups
    QandA newEntry = new QandA();
    newEntry.setQuestion(groupType + "-" + STAGE_NUMBER + "-" + stageNumber + "-" + USE_QUESTION_GROUPS);
    newEntry.setAnswer(requestModel.getUseQuestionGroups().toString());

    questionAndAnswerService.createOrUpdateQuestionAndAnswer(principal, procId, eventId, newEntry, null);

    return new StringValueResponse("OK");
  }

  @GetMapping("/{eventID}/stage/{stageNumber}/question-groups/{groupType}")
  @TrackExecutionTime
  public QuestionGroupNamesRead getQuestionGroups(
      @Valid @PathVariable("procID") final Integer procId,
      @Valid @PathVariable("eventID") final String eventId,
      @Valid @PathVariable("stageNumber") final Integer stageNumber,
      @PathVariable("groupType") final String groupType,
      final JwtAuthenticationToken authentication) {
    String principal = getPrincipalFromJwt(authentication);
    log.info("getQuestionGroups invoked on behalf of principal: {}", principal);

    if (null == stageNumber) {
        log.error("getQuestionGroups - no stageNumber provided: {}", principal);
        return null;
    }

    if (null == groupType || groupType.isBlank()) {
        log.error("getQuestionGroups - no groupType provided: {}", principal);
        return null;
    }

    return readQuestionGroups(procId, eventId, stageNumber, groupType, principal);
  }

  @PostMapping("/{eventID}/stage/{stageNumber}/question-groups/{groupType}")
  @TrackExecutionTime
  public StringValueResponse saveQuestionGroups(
      @Valid @RequestBody final QuestionGroupNamesWrite requestModel,
      @PathVariable("procID") final Integer procId,
      @PathVariable("eventID") final String eventId,
      @Valid @PathVariable("stageNumber") final Integer stageNumber,
      @PathVariable("groupType") final String groupType,
      final JwtAuthenticationToken authentication) {
    var principal = getPrincipalFromJwt(authentication);
    log.info("saveQuestionGroups invoked on behalf of principal: {}", principal);

    if (null == requestModel || null == stageNumber || null == groupType || groupType.isBlank()) {
        log.error("saveQuestionGroups - invalid data provided: {}", principal);
        return new StringValueResponse("ERROR");
    }

    QuestionGroupNamesRead existingGroupNames = readQuestionGroups(procId, eventId, stageNumber, groupType, principal);

    if (null != existingGroupNames && null != existingGroupNames.getQaIds() && !existingGroupNames.getQaIds().isEmpty()) {
        for (String qaId : existingGroupNames.getQaIds()) {
            questionAndAnswerService.deleteQuestionAndAnswerByQaIdFromRepo(procId, eventId, Integer.valueOf(qaId), principal);
        }
    }

    if (null == requestModel.getQuestionGroups() || requestModel.getQuestionGroups().isEmpty()) {
        log.debug("saveQuestionGroups - no question groups provided: {}", principal);
        return new StringValueResponse("ERROR");
    }

    int i = 0;

    // create the new question groups
    for (String questionGroupName : requestModel.getQuestionGroups()) {
        QandA newEntry = new QandA();

        newEntry.setQuestion(groupType + "-" + STAGE_NUMBER + "-" + stageNumber + "-" + QUESTION_GROUP_PREFIX + i++);
        newEntry.setAnswer(questionGroupName);

        questionAndAnswerService.createOrUpdateQuestionAndAnswer(principal, procId, eventId, newEntry, null);
    }

    if (null != existingGroupNames && null != existingGroupNames.getQuestionGroups() && !existingGroupNames.getQuestionGroups().isEmpty()) {
        // unassign any questions which have already been assigned to this question group

        List<String> questionGroupsToRemove = existingGroupNames.getQuestionGroups().stream()
                             .filter(e -> !requestModel.getQuestionGroups().contains(e))
                             .collect(Collectors.toList());

        questionAndAnswerService.deleteSpecificAnswersForGivenQuestion(principal, procId, eventId, SELECT_QUESTION_GROUP_QUESTION, questionGroupsToRemove);
    }

    return new StringValueResponse("OK");
  }

  private QuestionGroupNamesRead readUseQuestionGroups(final Integer procId, final String eventId, final Integer stageNumber, final String groupType, String principal) {
      QandAWithProjectDetails response = questionAndAnswerService.getQuestionAndAnswerByEvent(procId, eventId, principal);

      if (null == response || null == response.getQandA() || response.getQandA().isEmpty()) {
          return null;
      }

      final String fullPrefix = groupType + "-" + STAGE_NUMBER + "-" + stageNumber + "-" + USE_QUESTION_GROUPS;

      final QuestionGroupNamesRead questionGroups = new QuestionGroupNamesRead();

      for (QandA responseData: response.getQandA()) {
            if (responseData.getQuestion().equals(fullPrefix)) {
                if (null != responseData.getAnswer() && !responseData.getAnswer().isBlank()) {
                    questionGroups.useQuestionGroups(Boolean.valueOf(responseData.getAnswer()));
                    questionGroups.useQuestionGroupsQaId(responseData.getId().intValue());
                    return questionGroups;
                }
            }
      }

      return null;
  }

  private QuestionGroupNamesRead readQuestionGroups(final Integer procId, final String eventId, final Integer stageNumber, final String groupType, String principal)
  {
      QandAWithProjectDetails response = questionAndAnswerService.getQuestionAndAnswerByEvent(procId, eventId, principal);

      if (null == response || null == response.getQandA() || response.getQandA().isEmpty()) {
          return null;
      }

      final String fullPrefix = groupType + "-" + STAGE_NUMBER + "-" + stageNumber + "-" + QUESTION_GROUP_PREFIX;

      // note we use a map to ensure we can ultimately return the list in numeric order;
      // just reading directly from the DB does not always give the order we need
      Map<Integer, QandA> questionMap = new HashMap<>();

      for (QandA question: response.getQandA()) {
          if (question.getQuestion().startsWith(fullPrefix)) {
              if (null != question.getAnswer() && !question.getAnswer().isBlank()) {
                  // extract the numeric index from the question name, such as: award-criteria-question-group-3
                  String index = question.getQuestion().substring(question.getQuestion().lastIndexOf("-") + 1);
                  // then add this question into the map based on this index
                  questionMap.put(Integer.valueOf(index), question);
              }
          }
      }

      final QuestionGroupNamesRead questionGroups = new QuestionGroupNamesRead();

      for (int i=0; i < questionMap.size(); i++) {
          QandA question = questionMap.get(i);
          questionGroups.addQuestionGroupsItem(question.getAnswer());
          Integer thisId = question.getId().intValue();
          questionGroups.addQaIdsItem(thisId.toString());
      }

      return questionGroups;
  }

  private ZipEntry getZipEntryForSupplierResponse(SupplierAttachmentResponse supplierAttachmentResponse, ZipOutputStream zipOutputStream, ZipEntry zipEntry) throws IOException {
    List<ParameterInfo> parameterInfoList =
            supplierAttachmentResponse.getParameterInfoList();

    for (ParameterInfo parameterInfo : parameterInfoList) {
      for (AttachmentInfo attachmentInfo : parameterInfo.getAttachmentInfoList()) {
        var docAttachment  =
                procurementEventService.downloadAttachment(
                        Integer.parseInt(attachmentInfo.getAttachmentId()),
                        attachmentInfo.getAttachmentName());

        var filename =
            String.join(
                "_",
                supplierAttachmentResponse.getSupplierId().toString(),
                attachmentInfo.getParameterId().toString(),
                supplierAttachmentResponse.getSupplierName());
        filename =
            filename.concat(
                attachmentInfo
                    .getAttachmentName()
                    .substring(attachmentInfo.getAttachmentName().indexOf('.')));

        zipEntry =
                new ZipEntry(filename);

        zipOutputStream.putNextEntry(zipEntry);
        try (InputStream is = new ByteArrayInputStream(docAttachment.getData())) {
          IOUtils.copy(is, zipOutputStream);
        }
      }
    }
    return zipEntry;
  }
}
