package gov.cms.dpc.api.resources.r4;

import ca.uhn.fhir.rest.api.MethodOutcome;
import ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException;
import com.codahale.metrics.annotation.ExceptionMetered;
import com.codahale.metrics.annotation.Timed;
import gov.cms.dpc.api.APIHelpers;
import gov.cms.dpc.api.DPCAPIConfiguration;
import gov.cms.dpc.api.auth.annotations.Authorizer;
import gov.cms.dpc.api.auth.annotations.PathAuthorizer;
import gov.cms.dpc.api.auth.r4.OrganizationPrincipal;
import gov.cms.dpc.attribution.client.AttributionClient;
import gov.cms.dpc.attribution.client.search.RosterSearch;
import gov.cms.dpc.common.annotations.NoHtml;
import gov.cms.dpc.common.logging.SplunkTimestamp;
import gov.cms.dpc.fhir.DPCIdentifierSystem;
import gov.cms.dpc.fhir.DPCResourceType;
import gov.cms.dpc.fhir.FHIRHeaders;
import gov.cms.dpc.fhir.annotations.FHIR;
import gov.cms.dpc.fhir.annotations.FHIRAsync;
import gov.cms.dpc.fhir.annotations.Profiled;
import gov.cms.dpc.fhir.annotations.ProvenanceHeader;
import gov.cms.dpc.fhir.helpers.r4.FHIRHelpers;
import gov.cms.dpc.fhir.r4.FHIRExtractors;
import gov.cms.dpc.oneecosystem.client.OneEcosystemClient;
import gov.cms.dpc.oneecosystem.models.OneEcosystemExportRequest;
import gov.cms.dpc.oneecosystem.models.OneEcosystemExportResponse;
import gov.cms.dpc.queue.models.JobQueueBatch;
import gov.cms.dpc.queue.service.DataService;
import io.dropwizard.auth.Auth;
import io.swagger.annotations.*;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import org.apache.commons.collections.CollectionUtils;
import org.apache.hc.core5.http.HttpStatus;
import org.hl7.fhir.r4.model.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static gov.cms.dpc.api.APIHelpers.*;
import static gov.cms.dpc.fhir.FHIRMediaTypes.*;

@Api(value = "Group", authorizations = @Authorization(value = "access_token"))
public class GroupResource {

    private static final Logger logger = LoggerFactory.getLogger(GroupResource.class);
    private static final String RESOURCE_TYPE = "Group";

    private final String baseURL;
    private final AttributionClient attributionClient;
    private final OneEcosystemClient oneEcosystemClient;
    private final DataService dataService;
    private final DPCAPIConfiguration config;

    @Inject
    public GroupResource(DataService dataService,
                         @Named ("v3URL") String baseURL,
                         AttributionClient attributionClient,
                         OneEcosystemClient oneEcosystemClient,
                         DPCAPIConfiguration config) {
        this.dataService = dataService;
        this.baseURL = baseURL;
        this.attributionClient = attributionClient;
        this.oneEcosystemClient = oneEcosystemClient;
        this.config = config;
    }

    @POST
    @FHIR
    @Timed
    @ExceptionMetered
    @Authorizer
    @ApiOperation(value = "Create Attribution Group", notes = "FHIR endpoint to create an Attribution Group resource associated to the provider listed in the Group characteristics.")
    @ApiImplicitParams(
            @ApiImplicitParam(name = "X-Provenance", required = true, paramType = "header", type = "string", dataTypeClass = Provenance.class))
    @ApiResponses(value = {
            @ApiResponse(code = 201, message = "Successfully created Roster"),
            @ApiResponse(code = 200, message = "Roster already exists"),
            @ApiResponse(code = 422, message = "Provider in Provenance header does not match Provider in Roster")
    })
    public Response createRoster(@ApiParam(hidden = true) @Auth OrganizationPrincipal organizationPrincipal,
                                 @ApiParam(hidden = true) @Valid @Profiled @ProvenanceHeader Provenance rosterAttestation,
                                 Group attributionRoster) {
        // Log attestation
        logAndVerifyAttestation(rosterAttestation, null, attributionRoster);
        addOrganizationTag(attributionRoster, organizationPrincipal.getOrganization().getId());

        final MethodOutcome outcome = this.attributionClient.createRoster(attributionRoster);
        return FHIRHelpers.handleMethodOutcome(outcome);
    }

    @GET
    @FHIR
    @Timed
    @ExceptionMetered
    @Authorizer
    @ApiOperation(value = "Search for Attribution Groups", notes = "FHIR endpoint for searching for Attribution Groups." +
            "<p> If Provider NPI is given, all attribution groups for that provider will be returned. " +
            "If a Patient ID is given, all attribution groups for which that patient is a member will be returned.")
    public Bundle rosterSearch(@ApiParam(hidden = true)
                                                        @Auth OrganizationPrincipal organizationPrincipal,
                                                        @ApiParam(value = "Provider NPI")
                                                        @QueryParam(value = Group.SP_CHARACTERISTIC_VALUE)
                                                        @NoHtml String providerNPI,
                                                        @ApiParam(value = "Patient ID")
                                                        @QueryParam(value = Group.SP_MEMBER)
                                                        @NoHtml String patientID) {
        final RosterSearch query = new RosterSearch(null, organizationPrincipal.getID(), providerNPI, patientID);
        return this.attributionClient.searchRosters(query);
    }

    @GET
    @FHIR
    @Path("/{rosterID}")
    @PathAuthorizer(type = DPCResourceType.Group, pathParam = "rosterID")
    @Timed
    @ExceptionMetered
    @ApiOperation(value = "Fetch Attribution Roster", notes = "Fetch specific Attribution roster.")
    @ApiResponses(@ApiResponse(code = 404, message = "Cannot find Roster with given ID"))
    public Group getRoster(@ApiParam(value = "Attribution roster ID") @PathParam("rosterID") UUID rosterID) {
        requireRosterId(rosterID);
        return this.attributionClient.getRoster(rosterID);
    }

    @PUT
    @Path("/{rosterID}")
    @PathAuthorizer(type = DPCResourceType.Group, pathParam = "rosterID")
    @FHIR
    @Timed
    @ExceptionMetered
    @ApiOperation(value = "Update Attribution Group", notes = "Update specific Attribution Group." +
            "<p>Updates allow for adding or removing patients as members of an Attribution Group.")
    @ApiImplicitParams(
            @ApiImplicitParam(name = "X-Provenance", value = "Provenance Resource attesting to Group attribution", required = true, paramType = "header", type = "string", dataTypeClass = Provenance.class))
    @ApiResponses({
            @ApiResponse(code = 404, message = "Cannot find Roster with given ID"),
            @ApiResponse(code = 422, message = "Provider in Provenance header does not match Provider in Roster")
    })
    public Group updateRoster(@ApiParam(hidden = true) @Auth OrganizationPrincipal organizationPrincipal,
                              @ApiParam(value = "Attribution Group ID") @PathParam("rosterID") UUID rosterID,
                              @ApiParam(hidden = true) @Valid @Profiled @ProvenanceHeader Provenance rosterAttestation,
                              Group rosterUpdate) {
        logAndVerifyAttestation(rosterAttestation, rosterID, rosterUpdate);
        addOrganizationTag(rosterUpdate, organizationPrincipal.getOrganization().getId());

        requireRosterId(rosterID);
        return this.attributionClient.replaceRoster(rosterID, rosterUpdate);
    }

    @POST
    @Path("/{rosterID}/$member-add")
    @PathAuthorizer(type = DPCResourceType.Group, pathParam = "rosterID")
    @FHIR
    @Timed
    @ExceptionMetered
    @ApiOperation(value = "Add Group Members (Patients)", notes = "Update specific Attribution Group by adding Patient members given in the provided resource.")
    @ApiImplicitParams(
            @ApiImplicitParam(name = "X-Provenance", required = true, paramType = "header", type = "string", dataTypeClass = Provenance.class))
    @ApiResponses(@ApiResponse(code = 404, message = "Cannot find Roster with given ID"))
    public Group addRosterMembers(@ApiParam(hidden = true) @Auth OrganizationPrincipal organizationPrincipal,
                                  @ApiParam(value = "Attribution roster ID") @PathParam("rosterID") UUID rosterID,
                                  @ApiParam(hidden = true) @Valid @Profiled @ProvenanceHeader Provenance rosterAttestation,
                                  Group groupUpdate) {
        logAndVerifyAttestation(rosterAttestation, rosterID, groupUpdate);
        addOrganizationTag(groupUpdate, organizationPrincipal.getOrganization().getId());
        requireRosterId(rosterID);
        return this.attributionClient.addRosterMembers(rosterID, groupUpdate);
    }

    @POST
    @Path("/{rosterID}/$member-remove")
    @PathAuthorizer(type = DPCResourceType.Group, pathParam = "rosterID")
    @FHIR
    @Timed
    @ExceptionMetered
    @ApiOperation(value = "Remove Group members (Patients)", notes = "Update specific Attribution Group by removing members (Patients) given in the provided resource.")
    @ApiResponses(@ApiResponse(code = 404, message = "Cannot find Roster with given ID"))
    public Group removeRosterMembers(@ApiParam(value = "Attribution roster ID") @PathParam("rosterID") UUID rosterID,
                                     @ApiParam Group groupUpdate) {
        requireRosterId(rosterID);
        return this.attributionClient.removeRosterMembers(rosterID, groupUpdate);
    }

    @DELETE
    @FHIR
    @Path("/{rosterID}")
    @PathAuthorizer(type = DPCResourceType.Group, pathParam = "rosterID")
    @Timed
    @ExceptionMetered
    @ApiOperation(value = "Delete Attribution Group", notes = "Remove specific Attribution Group")
    @ApiResponses(@ApiResponse(code = 404, message = "Cannot find Roster with given ID"))
    public Response deleteRoster(@ApiParam(value = "Attribution roster ID") @PathParam("rosterID") UUID rosterID) {
        requireRosterId(rosterID);
        this.attributionClient.deleteRoster(rosterID);
        return Response.ok().build();
    }

    /**
     * Begin export process for the given roster.
     * On success, returns a {@link org.eclipse.jetty.http.HttpStatus#ACCEPTED_202} response with no content in the result.
     * The `Content-Location` header contains the URI to call when checking job status.
     *
     * @param rosterID      {@link String} ID of the Group to retrieve data for
     * @param resourceTypes - {@link String} of comma separated values corresponding to FHIR {@link DPCResourceType}
     * @param outputFormat  - Optional outputFormats parameter
     * @param sinceParam    - Optional since parameter
     * @return - {@link Response} specifying whether the request was successful.
     */
    @GET
    @Path("/{rosterID}/$export")
    @PathAuthorizer(type = DPCResourceType.Group, pathParam = "rosterID")
    @Timed
    @ExceptionMetered
    @FHIRAsync
    @ApiOperation(value = "Begin Group export request", tags = {"Group", "Bulk Data"},
            notes = "FHIR export operation which initiates a bulk data export for the given Group, " +
                    "routed through the shared export backend")
    @ApiImplicitParams(
            @ApiImplicitParam(name = "Prefer", required = true, paramType = "header", type = "string", value = "respond-async", dataTypeClass = String.class))
    @ApiResponses(
            @ApiResponse(code = 202, message = "Export request has started", responseHeaders = @ResponseHeader(name = "Content-Location", description = "URL to query job status", response = UUID.class)))
    public Response export(@ApiParam(hidden = true) @Auth OrganizationPrincipal organizationPrincipal,
                           @ApiParam(value = "Roster ID", required = true)
                           @PathParam("rosterID") @NoHtml String rosterID,
                           @ApiParam(value = "List of FHIR resources to export", allowableValues = "ExplanationOfBenefits, Coverage, Patient")
                           @QueryParam("_type") @NoHtml String resourceTypes,
                           @ApiParam(value = "Output format of requested data", allowableValues = FHIR_NDJSON + "," + APPLICATION_NDJSON + "," + NDJSON, defaultValue = FHIR_NDJSON)
                           @DefaultValue(FHIR_NDJSON) @QueryParam("_outputFormat") @NoHtml String outputFormat,
                           @ApiParam(value = "Resources will be included in the response if their state has changed after the supplied time.")
                           @QueryParam("_since") @NoHtml String sinceParam,
                           @ApiParam(hidden = true) @HeaderParam(FHIRHeaders.PREFER_HEADER) @Valid String prefer,
                           @Context HttpServletRequest request) {
        rosterID = sanitize(rosterID);
        sinceParam = sanitize(sinceParam);
        logger.info("Exporting data for roster: {} _since: {}", rosterID, sinceParam);
        final String eventTime = SplunkTimestamp.getSplunkTimestamp();

        // Check the parameters
        checkExportRequest(outputFormat, prefer);

        final UUID groupID = UUID.fromString(rosterID);
        final Group group = this.attributionClient.getRoster(groupID);

        // Get the attributed patients
        final List<String> attributedMbis = fetchPatientMBIs(group);
        if (CollectionUtils.isEmpty(attributedMbis)) {
            throw new WebApplicationException("No active attributed patients found for the group", Response.Status.NOT_ACCEPTABLE);
        }

        final UUID orgID = FHIRExtractors.getEntityUUID(organizationPrincipal.getOrganization().getId());
        final Organization organization = this.attributionClient.getOrganization(orgID);
        final String orgNPI = FHIRExtractors.findMatchingIdentifier(organization.getIdentifier(), DPCIdentifierSystem.NPPES).getValue();
        final String providerNPI = FHIRExtractors.getAttributedNPI(group);

        // Handle the _type and since query parameters
        final List<DPCResourceType> resources = handleTypeQueryParam(resourceTypes);
        final List<String> resourceNames = resources.stream().map(DPCResourceType::name).toList();
        final OffsetDateTime since = handleSinceQueryParam(sinceParam);
        final Instant sinceInstant = since == null ? Instant.EPOCH : since.toInstant();

        final String requestingIP = APIHelpers.fetchRequestingIP(request);
        final String requestUrl = APIHelpers.fetchRequestUrl(request);

        // Send export request to shared backend
        String exportQuery = this.baseURL + "/Group/" + groupID + "/$export";
        final OneEcosystemExportRequest exportRequest = new OneEcosystemExportRequest(attributedMbis, sinceInstant, resourceNames, exportQuery);
        final String requestTime = SplunkTimestamp.getSplunkTimestamp();

        final OneEcosystemExportResponse exportResponse;
        try {
            exportResponse = this.oneEcosystemClient.export(exportRequest);
        } catch (UncheckedIOException | IllegalStateException e) {
            logger.error("dpcMetric=oneEcosystemClientError,orgId={},orgNpi={},requestTime={},reason={}",
                    orgID, orgNPI, requestTime, e.getMessage());
            throw new WebApplicationException(Response.status(HttpStatus.SC_BAD_GATEWAY)
                    .type(FHIR_JSON)
                    .entity(buildOperationOutcome("Unable to reach the export service to start the export job: " + e.getMessage()))
                    .build());
        }

        if (exportResponse.statusCode() != 202) {
            logger.error("dpcMetric=exportRequestFailed,orgId={},orgNpi={},statusCode={},requestTime={}",
                    orgID, orgNPI, exportResponse.statusCode(), requestTime);
            throw new WebApplicationException(Response.status(HttpStatus.SC_BAD_GATEWAY)
                    .type(FHIR_JSON)
                    .entity(buildOperationOutcome("The export service rejected the export request: backend status code " + exportResponse.statusCode()))
                    .build());
        }

        logger.info("dpcMetric=exportRequestSent,orgId={},orgNpi={},statusCode={},requestTime={}",
                orgID, orgNPI, exportResponse.statusCode(), requestTime);
        final UUID jobId = extractJobId(exportResponse.contentLocation());

        final boolean isSmoke = config.getLookBackExemptOrgs().contains(orgID.toString());
        final JobQueueBatch batch = new JobQueueBatch.Builder()
                .jobID(jobId)
                .orgID(orgID)
                .orgNPI(orgNPI)
                .providerNPI(providerNPI)
                .patients(attributedMbis)
                .resourceTypes(resources)
                .since(since)
                .requestingIP(requestingIP)
                .requestUrl(requestUrl)
                .exportSource(JobQueueBatch.EXTERNAL_EXPORT_SOURCE)
                .exportVersion(JobQueueBatch.V3)
                .groupID(groupID)
                .isBulk(true)
                .build();
        this.dataService.createExternalJob(batch, isSmoke);

        final int totalPatients = attributedMbis.size();
        final String resourcesRequested = String.join(";", resourceNames);
        logger.info("dpcMetric=queueSubmitted,operation=/v3/Group/$export,jobID={},orgId={},orgNpi={},totalPatients={},resourcesRequested={},queueSubmitTime={}",
                jobId, orgID, orgNPI, totalPatients, resourcesRequested, eventTime);

        return Response.status(Response.Status.ACCEPTED).contentLocation(URI.create(this.baseURL + "/Jobs/" + jobId)).build();
    }

    private static String sanitize(String input) {
        return input == null ? null : input.replaceAll("[\r\n]", "_");
    }

    private List<String> fetchPatientMBIs(Group group) {
        if (group.getMember().isEmpty()) {
            throw new WebApplicationException("Cannot perform export with no beneficiaries", Response.Status.NOT_ACCEPTABLE);
        }

        final UUID groupID = UUID.fromString(group.getIdElement().getIdPart());
        final Bundle patients = this.attributionClient.getAttributedPatients(groupID, true);

        return patients
                .getEntry()
                .stream()
                .map(entry -> (Patient) entry.getResource())
                .map(FHIRExtractors::getPatientMBI)
                .toList();
    }

    private static OperationOutcome buildOperationOutcome(String error) {
        final OperationOutcome outcome = new OperationOutcome();
        outcome.addIssue()
                .setSeverity(OperationOutcome.IssueSeverity.ERROR)
                .setCode(OperationOutcome.IssueType.PROCESSING)
                .setDiagnostics(error);
        return outcome;
    }

    private UUID extractJobId(String contentLocation) {
        final String[] segments = contentLocation.split("/");
        return UUID.fromString(segments[segments.length - 1]);
    }

    private void requireRosterId(UUID rosterID) {
        if (rosterID == null) {
            throw new BadRequestException("rosterID is required");
        }
    }

    /**
     * Log the attribution attestation, as required by Office of Civil Rights.
     * <p>
     * We require the roster ID to be passed in from the query itself, rather than extracted from the {@link Group},
     * because it's possible for the {@link Group} ID to be empty if the user doesn't manually set it before uploading.
     *
     * @param provenance        - {@link Provenance} attestation to log
     * @param rosterID          - {@link UUID} of roster being updated
     * @param attributionRoster - {@link Group} roster being attested
     */
    private void logAndVerifyAttestation(Provenance provenance, UUID rosterID, Group attributionRoster) {
        final String groupIDLog = rosterID == null ? "" : String.format(" for roster %s", new IdType(RESOURCE_TYPE, rosterID.toString()));

        final CodeableConcept reason = provenance.getReasonFirstRep();

        final Provenance.ProvenanceAgentComponent performer = FHIRExtractors.getProvenancePerformer(provenance);
        final String practitionerUUID = performer.getOnBehalfOf().getReference();
        final List<String> attributedPatients = attributionRoster
                .getMember()
                .stream()
                .map(Group.GroupMemberComponent::getEntity)
                .map(Reference::getReference)
                .toList();

        logger.info("Organization {} is attesting a {} purpose between provider {} and patient(s) {}{}", performer.getWho().getReference(),
                reason.getCodingFirstRep().getCode(),
                practitionerUUID, attributedPatients, groupIDLog);

        verifyHeader(practitionerUUID, attributionRoster);
    }

    private void verifyHeader(String practitionerUUID, Group attributionRoster) {
        try {
            Practitioner practitioner = this.attributionClient.getPractitioner(FHIRExtractors.getEntityUUID(practitionerUUID));
            Identifier provenancePractitionerNPI = FHIRExtractors.findMatchingIdentifier(practitioner.getIdentifier(), DPCIdentifierSystem.NPPES);
            String groupPractitionerNPI = FHIRExtractors.getAttributedNPI(attributionRoster);

            if (!provenancePractitionerNPI.getValue().equals(groupPractitionerNPI)) {
                throw new WebApplicationException("Provenance header's provider does not match group provider", HttpStatus.SC_UNPROCESSABLE_CONTENT);
            }
        } catch (ResourceNotFoundException | IllegalArgumentException e) {
            throw new WebApplicationException("Could not find provider defined in provenance header", HttpStatus.SC_UNPROCESSABLE_CONTENT);
        }
    }
}
