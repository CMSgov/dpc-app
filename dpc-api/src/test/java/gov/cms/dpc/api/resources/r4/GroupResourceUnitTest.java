package gov.cms.dpc.api.resources.r4;

import ca.uhn.fhir.rest.api.MethodOutcome;
import ca.uhn.fhir.rest.client.api.IGenericClient;
import ca.uhn.fhir.rest.gclient.IReadExecutable;
import ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.common.net.HttpHeaders;
import gov.cms.dpc.api.APIHelpers;
import gov.cms.dpc.api.DPCAPIConfiguration;
import gov.cms.dpc.api.auth.r4.OrganizationPrincipal;
import gov.cms.dpc.api.r4.APITestHelpers;
import gov.cms.dpc.attribution.client.AttributionClient;
import gov.cms.dpc.common.utils.NPIUtil;
import gov.cms.dpc.fhir.DPCIdentifierSystem;
import gov.cms.dpc.fhir.FHIRMediaTypes;
import gov.cms.dpc.fhir.r4.FHIRExtractors;
import gov.cms.dpc.oneecosystem.client.OneEcosystemClient;
import gov.cms.dpc.oneecosystem.models.OneEcosystemExportRequest;
import gov.cms.dpc.oneecosystem.models.OneEcosystemExportResponse;
import gov.cms.dpc.queue.models.JobQueueBatch;
import gov.cms.dpc.queue.service.DataService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.apache.hc.core5.http.HttpStatus;
import org.hl7.fhir.r4.model.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static gov.cms.dpc.fhir.FHIRMediaTypes.FHIR_JSON;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.mockito.MockitoAnnotations.openMocks;

@SuppressWarnings("unchecked")
public class GroupResourceUnitTest {

    private static final String BASE_URL = "http://localhost:3002/v3";
    private static final String RESOURCE_TYPES = JobQueueBatch.validResourceTypes.stream()
            .map(Enum::toString)
            .collect(Collectors.joining(","));

    @Mock
    AttributionClient attributionClient;

    @Mock(answer = Answers.RETURNS_DEEP_STUBS)
    IGenericClient attributionSTU3Client;

    @Mock
    OneEcosystemClient oneEcosystemClient;

    @Mock
    DataService mockDataService;

    @Mock
    HttpServletRequest request;

    DPCAPIConfiguration config = new DPCAPIConfiguration();

    GroupResource resource;

    Logger groupResourceLogger;
    ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    void setUp() {
        openMocks(this);
        resource = new GroupResource(mockDataService, BASE_URL, attributionClient, oneEcosystemClient, config);

        groupResourceLogger = (Logger) LoggerFactory.getLogger(GroupResource.class);
        logAppender = new ListAppender<>();
        logAppender.start();
        groupResourceLogger.addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        groupResourceLogger.detachAppender(logAppender);
        logAppender.stop();
    }

    private void stubOrgAndProviderNpi(OrganizationPrincipal organizationPrincipal, Group group) {
        Organization organization = organizationPrincipal.getOrganization();
        UUID orgId = FHIRExtractors.getEntityUUID(organization.getId());

        Identifier orgNpiIdentifier = new Identifier();
        orgNpiIdentifier.setSystem(DPCIdentifierSystem.NPPES.getSystem()).setValue(NPIUtil.generateNPI());
        organization.setIdentifier(List.of(orgNpiIdentifier));

        group.addCharacteristic().getCode().addCoding().setCode("attributed-to");
        CodeableConcept providerNpiConcept = new CodeableConcept();
        providerNpiConcept.addCoding().setSystem(DPCIdentifierSystem.NPPES.getSystem()).setCode(NPIUtil.generateNPI());
        group.getCharacteristicFirstRep().setValue(providerNpiConcept);

        IReadExecutable<Organization> orgReadExec = mock(IReadExecutable.class);
        when(attributionSTU3Client.read().resource(Organization.class).withId(orgId.toString()).encodedJson()).thenReturn(orgReadExec);
        when(orgReadExec.execute()).thenReturn(organization);
    }

    private void checkLog(Level level, String metric, String orgId, String orgNpi, int statusCode) {
        ILoggingEvent event = logAppender.list.stream()
                .filter(e -> e.getFormattedMessage().contains("dpcMetric=exportRequest"))
                .toList()
                .getLast();
        String expectedPattern = "^dpcMetric=" + metric
                + ",orgId=" + Pattern.quote(orgId)
                + ",orgNpi=" + Pattern.quote(orgNpi)
                + ",statusCode=" + statusCode
                + ",requestTime=.+$";

        assertEquals(level, event.getLevel());
        assertTrue(event.getFormattedMessage().matches(expectedPattern));
    }

    @Test
    void testCreateRoster() {
        String practitionerNPI = NPIUtil.generateNPI();
        UUID practitionerId = UUID.randomUUID();
        UUID orgId = UUID.randomUUID();
        Organization organization = new Organization();
        organization.setId(orgId.toString());
        OrganizationPrincipal organizationPrincipal = new OrganizationPrincipal(organization);

        Provenance provenance = new Provenance();
        Provenance.ProvenanceAgentComponent provenanceAgent = new Provenance.ProvenanceAgentComponent();
        provenanceAgent.addRole().addCoding().setCode("AGNT");
        provenanceAgent.setWho(new Reference("Organization/" + UUID.randomUUID()));
        provenanceAgent.setOnBehalfOf(new Reference("Practitioner/" + practitionerId));
        provenance.addAgent(provenanceAgent);

        Group group = new Group();
        group.addCharacteristic().getCode().addCoding().setCode("attributed-to");
        CodeableConcept codeableConcept = new CodeableConcept();
        codeableConcept.addCoding().setSystem(DPCIdentifierSystem.NPPES.getSystem()).setCode(practitionerNPI);
        group.getCharacteristicFirstRep().setValue(codeableConcept);

        UUID createdGroupId = UUID.randomUUID();
        group.setId("https://attribution.internal:9902/v3/Group/" + createdGroupId);

        MethodOutcome outcome = new MethodOutcome();
        outcome.setResource(group);
        outcome.setCreated(true);
        when(attributionClient.createRoster(group)).thenReturn(outcome);

        Identifier identifier = new Identifier();
        identifier.setSystem(DPCIdentifierSystem.NPPES.getSystem());
        identifier.setValue(practitionerNPI);
        Practitioner practitioner = new Practitioner();
        practitioner.setIdentifier(List.of(identifier));
        when(attributionClient.getPractitioner(practitionerId)).thenReturn(practitioner);

        Response response = resource.createRoster(organizationPrincipal, provenance, group);
        Group result = (Group) response.getEntity();

        assertEquals("Organization ID", result.getMeta().getTag(DPCIdentifierSystem.DPC.getSystem(), orgId.toString()).getDisplay());
        assertEquals(group, result);
        assertEquals(Response.Status.CREATED.getStatusCode(), response.getStatus());
        assertEquals("v3/Group/" + createdGroupId, response.getHeaderString("Location"));
    }

    @Test
    void testCreateRosterUsesCorrectTag() {
        UUID orgId = UUID.randomUUID();
        Organization organization = new Organization();
        organization.setId(orgId.toString());
        OrganizationPrincipal organizationPrincipal = new OrganizationPrincipal(organization);

        String practitionerNPI = NPIUtil.generateNPI();
        UUID practitionerId = UUID.randomUUID();

        Provenance provenance = new Provenance();
        Provenance.ProvenanceAgentComponent provenanceAgent = new Provenance.ProvenanceAgentComponent();
        provenanceAgent.addRole().addCoding().setCode("AGNT");
        provenanceAgent.setWho(new Reference("Organization/" + UUID.randomUUID()));
        provenanceAgent.setOnBehalfOf(new Reference("Practitioner/" + practitionerId));
        provenance.addAgent(provenanceAgent);

        Group groupWithBadTag = new Group();
        groupWithBadTag.getMeta().addTag(DPCIdentifierSystem.DPC.getSystem(), UUID.randomUUID().toString(), "Organization ID");
        groupWithBadTag.addCharacteristic().getCode().addCoding().setCode("attributed-to");
        CodeableConcept codeableConcept = new CodeableConcept();
        codeableConcept.addCoding().setSystem(DPCIdentifierSystem.NPPES.getSystem()).setCode(practitionerNPI);
        groupWithBadTag.getCharacteristicFirstRep().setValue(codeableConcept);

        Identifier identifier = new Identifier();
        identifier.setSystem(DPCIdentifierSystem.NPPES.getSystem());
        identifier.setValue(practitionerNPI);
        Practitioner practitioner = new Practitioner();
        practitioner.setIdentifier(List.of(identifier));
        when(attributionClient.getPractitioner(practitionerId)).thenReturn(practitioner);

        MethodOutcome outcome = new MethodOutcome();
        outcome.setResource(new Group());
        when(attributionClient.createRoster(any(Group.class))).thenReturn(outcome);

        resource.createRoster(organizationPrincipal, provenance, groupWithBadTag);

        ArgumentCaptor<Group> groupArg = ArgumentCaptor.forClass(Group.class);
        verify(attributionClient, times(1)).createRoster(groupArg.capture());

        Group capturedGroup = groupArg.getValue();
        assertEquals(organization.getId(), capturedGroup.getMeta().getTagFirstRep().getCode());
    }

    @Test
    void testCreateRosterNonMatchingNPI() {
        UUID practitionerId = UUID.randomUUID();
        UUID orgId = UUID.randomUUID();
        Organization organization = new Organization();
        organization.setId(orgId.toString());
        OrganizationPrincipal organizationPrincipal = new OrganizationPrincipal(organization);

        Provenance provenance = new Provenance();
        Provenance.ProvenanceAgentComponent provenanceAgent = new Provenance.ProvenanceAgentComponent();
        provenanceAgent.addRole().addCoding().setCode("AGNT");
        provenanceAgent.setWho(new Reference("Organization/" + UUID.randomUUID()));
        provenanceAgent.setOnBehalfOf(new Reference("Practitioner/" + practitionerId));
        provenance.addAgent(provenanceAgent);

        Group group = new Group();
        group.addCharacteristic().getCode().addCoding().setCode("attributed-to");
        CodeableConcept codeableConcept = new CodeableConcept();
        codeableConcept.addCoding().setSystem(DPCIdentifierSystem.NPPES.getSystem()).setCode(NPIUtil.generateNPI());
        group.getCharacteristicFirstRep().setValue(codeableConcept);

        Identifier identifier = new Identifier();
        identifier.setSystem(DPCIdentifierSystem.NPPES.getSystem());
        identifier.setValue(NPIUtil.generateNPI());
        Practitioner practitioner = new Practitioner();
        practitioner.setIdentifier(List.of(identifier));
        when(attributionClient.getPractitioner(practitionerId)).thenReturn(practitioner);

        assertThrows(WebApplicationException.class, () -> resource.createRoster(organizationPrincipal, provenance, group));
    }

    @Test
    void testCreateRosterProviderNotFound() {
        UUID practitionerId = UUID.randomUUID();
        UUID orgId = UUID.randomUUID();
        Organization organization = new Organization();
        organization.setId(orgId.toString());
        OrganizationPrincipal organizationPrincipal = new OrganizationPrincipal(organization);

        Provenance provenance = new Provenance();
        Provenance.ProvenanceAgentComponent provenanceAgent = new Provenance.ProvenanceAgentComponent();
        provenanceAgent.addRole().addCoding().setCode("AGNT");
        provenanceAgent.setWho(new Reference("Organization/" + UUID.randomUUID()));
        provenanceAgent.setOnBehalfOf(new Reference("Practitioner/" + practitionerId));
        provenance.addAgent(provenanceAgent);

        Group group = new Group();
        group.addCharacteristic().getCode().addCoding().setCode("attributed-to");
        CodeableConcept codeableConcept = new CodeableConcept();
        codeableConcept.addCoding().setSystem(DPCIdentifierSystem.NPPES.getSystem()).setCode(NPIUtil.generateNPI());
        group.getCharacteristicFirstRep().setValue(codeableConcept);

        when(attributionClient.getPractitioner(practitionerId)).thenThrow(new ResourceNotFoundException("practitioner not found"));

        assertThrows(WebApplicationException.class, () -> resource.createRoster(organizationPrincipal, provenance, group));
    }

    @Test
    void testExportWithValidSinceParam() {
        Organization organization = new Organization();
        String orgId = UUID.randomUUID().toString();
        organization.setId(orgId);
        OrganizationPrincipal organizationPrincipal = new OrganizationPrincipal(organization);

        String groupId = UUID.randomUUID().toString();

        Group group = new Group();
        group.setId(groupId);
        group.addMember().setEntity(new Reference("Patient/" + UUID.randomUUID()));

        stubOrgAndProviderNpi(organizationPrincipal, group);
        String orgNpi = APIHelpers.getOrganizationNPI(organizationPrincipal).get();

        when(attributionClient.getOrganization(UUID.fromString(orgId))).thenReturn(organization);
        when(attributionClient.getRoster(UUID.fromString(groupId))).thenReturn(group);

        Bundle patients = new Bundle();
        patients.addEntry(new Bundle.BundleEntryComponent().setResource(APITestHelpers.createPatientWithMbi("9S79A00AA00")));
        when(attributionClient.getAttributedPatients(UUID.fromString(groupId), true)).thenReturn(patients);

        when(oneEcosystemClient.export(any())).thenReturn(
                new OneEcosystemExportResponse(202, "https://localhost:3002/api/v3/jobs/" + UUID.randomUUID()));

        when(request.getRequestURL()).thenReturn(new StringBuffer("http://localhost:3002/v3/Group/" + groupId + "/$export"));

        String since = "2020-05-26T16:43:01.780Z";
        Response response = resource.export(organizationPrincipal, groupId, RESOURCE_TYPES, FHIRMediaTypes.NDJSON, since, "respond-async", request);
        assertEquals(Response.Status.ACCEPTED.getStatusCode(), response.getStatus(), "Expected ACCEPTED response code");
        checkLog(Level.INFO, "exportRequestSent", orgId, orgNpi, 202);

        since = "2020-05-26T16:43:01.780+10:00";
        response = resource.export(organizationPrincipal, groupId, RESOURCE_TYPES, FHIRMediaTypes.NDJSON, since, "respond-async", request);
        assertEquals(Response.Status.ACCEPTED.getStatusCode(), response.getStatus(), "Expected ACCEPTED response code");
        checkLog(Level.INFO, "exportRequestSent", orgId, orgNpi, 202);

        since = OffsetDateTime.now(ZoneId.of("America/Puerto_Rico")).minusSeconds(5).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        response = resource.export(organizationPrincipal, groupId, RESOURCE_TYPES, FHIRMediaTypes.NDJSON, since, "respond-async", request);
        assertEquals(Response.Status.ACCEPTED.getStatusCode(), response.getStatus(), "Expected ACCEPTED response code");
        checkLog(Level.INFO, "exportRequestSent", orgId, orgNpi, 202);

        verify(request, times(3)).getHeader(HttpHeaders.X_FORWARDED_FOR);
        verify(request, times(3)).getRemoteAddr();
    }

    @Test
    void testExportWithInvalidTimes() {
        Organization organization = new Organization();
        String orgId = UUID.randomUUID().toString();
        organization.setId(orgId);
        OrganizationPrincipal organizationPrincipal = new OrganizationPrincipal(organization);

        String groupId = UUID.randomUUID().toString();
        Group group = new Group();
        group.setId(groupId);
        group.addMember().setEntity(new Reference("Patient/" + UUID.randomUUID()));

        stubOrgAndProviderNpi(organizationPrincipal, group);

        when(attributionClient.getOrganization(UUID.fromString(orgId))).thenReturn(organization);
        when(attributionClient.getRoster(UUID.fromString(groupId))).thenReturn(group);

        when(request.getRequestURL()).thenReturn(new StringBuffer("http://localhost:3002/v3/Group/" + groupId + "/$export"));

        Bundle patients = new Bundle();
        patients.addEntry(new Bundle.BundleEntryComponent().setResource(APITestHelpers.createPatientWithMbi("9S79A00AA00")));
        when(attributionClient.getAttributedPatients(UUID.fromString(groupId), true)).thenReturn(patients);

        final String timezoneFutureSince = OffsetDateTime.now(ZoneId.of("America/Puerto_Rico")).plusSeconds(10).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        BadRequestException exception = assertThrows(BadRequestException.class, () -> {
            resource.export(organizationPrincipal, groupId, RESOURCE_TYPES, FHIRMediaTypes.NDJSON, timezoneFutureSince, "respond-async", request);
        });
        assertEquals("'_since' query parameter cannot be a future date", exception.getMessage());

        final String futureSince = OffsetDateTime.now().plusDays(2).toString();
        exception = assertThrows(BadRequestException.class, () -> {
            resource.export(organizationPrincipal, groupId, RESOURCE_TYPES, FHIRMediaTypes.NDJSON, futureSince, "respond-async", request);
        });
        assertEquals("'_since' query parameter cannot be a future date", exception.getMessage());

        final String badFormatSince = "2020-05-2X616:43:01.780+10:00";
        WebApplicationException badFormat = assertThrows(WebApplicationException.class, () -> {
            resource.export(organizationPrincipal, groupId, RESOURCE_TYPES, FHIRMediaTypes.NDJSON, badFormatSince, "respond-async", request);
        });
        assertEquals(Response.Status.BAD_REQUEST.getStatusCode(), badFormat.getResponse().getStatus());

        verifyNoInteractions(request);
    }

    @Test
    void testExportWithInvalidPreferHeaders() {
        Organization organization = new Organization();
        OrganizationPrincipal organizationPrincipal = new OrganizationPrincipal(organization);

        List<String> invalidPrefers = Arrays.asList(null, "", "badPrefer");
        invalidPrefers.forEach(
                prefer -> assertThrows(BadRequestException.class, () ->
                        resource.export(organizationPrincipal, "fakeId", null, FHIRMediaTypes.NDJSON, "fakeSince", prefer, request))
        );
    }

    @Test
    void testOutputFormatSetting() {
        Organization organization = new Organization();
        UUID orgId = UUID.randomUUID();
        organization.setId(orgId.toString());
        OrganizationPrincipal organizationPrincipal = new OrganizationPrincipal(organization);

        String groupId = UUID.randomUUID().toString();
        Group fakeGroup = new Group();
        fakeGroup.setId(groupId);
        fakeGroup.addMember().setEntity(new Reference("Patient/" + UUID.randomUUID()));

        stubOrgAndProviderNpi(organizationPrincipal, fakeGroup);
        String orgNpi = APIHelpers.getOrganizationNPI(organizationPrincipal).get();

        when(attributionClient.getOrganization(orgId)).thenReturn(organization);
        when(attributionClient.getRoster(any(UUID.class))).thenReturn(fakeGroup);

        Patient fakePatient = APITestHelpers.createPatientWithMbi("2S51C00AA00");
        Bundle fakeBundle = new Bundle();
        fakeBundle.getEntry().add(new Bundle.BundleEntryComponent().setResource(fakePatient));
        when(attributionClient.getAttributedPatients(any(UUID.class), eq(true))).thenReturn(fakeBundle);

        when(oneEcosystemClient.export(any())).thenReturn(
                new OneEcosystemExportResponse(202, "https://localhost:3002/api/v3/jobs/" + UUID.randomUUID()));

        when(request.getRequestURL()).thenReturn(new StringBuffer("http://localhost:3002/v3/Group/" + groupId + "/$export"));

        assertDoesNotThrow(() ->
                resource.export(organizationPrincipal, groupId, "Coverage", FHIRMediaTypes.APPLICATION_NDJSON, "2017-01-01T00:00:00Z", "respond-async", request));
        checkLog(Level.INFO, "exportRequestSent", orgId.toString(), orgNpi, 202);

        assertDoesNotThrow(() ->
                resource.export(organizationPrincipal, groupId, "Coverage", FHIRMediaTypes.FHIR_NDJSON, "2017-01-01T00:00:00Z", "respond-async", request));
        checkLog(Level.INFO, "exportRequestSent", orgId.toString(), orgNpi, 202);

        assertDoesNotThrow(() ->
                resource.export(organizationPrincipal, groupId, "Coverage", FHIRMediaTypes.NDJSON, "2017-01-01T00:00:00Z", "respond-async", request));
        checkLog(Level.INFO, "exportRequestSent", orgId.toString(), orgNpi, 202);

        assertThrows(BadRequestException.class, () ->
                resource.export(organizationPrincipal, groupId, "Coverage", FHIR_JSON, "2017-01-01T00:00:00Z", "respond-async", request));

        assertThrows(BadRequestException.class, () ->
                resource.export(organizationPrincipal, groupId, "Coverage", null, "2017-01-01T00:00:00Z",  "respond-async", request));

        assertThrows(BadRequestException.class, () ->
                resource.export(organizationPrincipal, groupId, "Coverage", "", "2017-01-01T00:00:00Z", "respond-async", request));

        // 3 non-bad requests
        verify(request, times(3)).getHeader(HttpHeaders.X_FORWARDED_FOR);
        verify(request, times(3)).getRemoteAddr();

        ArgumentCaptor<OneEcosystemExportRequest> exportRequestCaptor = ArgumentCaptor.forClass(OneEcosystemExportRequest.class);
        verify(oneEcosystemClient, times(3)).export(exportRequestCaptor.capture());
        exportRequestCaptor.getAllValues().forEach(req ->
                assertEquals(List.of("Coverage"), req.resourceTypes()));
    }

    @Test
    void testExportWithExpiredPatient() {
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID().toString());
        OrganizationPrincipal organizationPrincipal = new OrganizationPrincipal(organization);

        String groupId = UUID.randomUUID().toString();
        Group group = new Group();
        group.setId(groupId);
        group.addMember().setEntity(new Reference("Patient/" + UUID.randomUUID()));

        when(attributionClient.getRoster(UUID.fromString(groupId))).thenReturn(group);
        when(attributionClient.getAttributedPatients(UUID.fromString(groupId), true)).thenReturn(new Bundle());

        String since = "2020-05-26T16:43:01.780Z";
        assertThrows(WebApplicationException.class, () ->
                resource.export(organizationPrincipal, groupId, null, FHIRMediaTypes.NDJSON, since, "respond-async", request));
    }

    @Test
    void testExportLogsErrorOnNonAcceptedResponse() {
        Organization organization = new Organization();
        String orgId = UUID.randomUUID().toString();
        organization.setId(orgId);
        OrganizationPrincipal organizationPrincipal = new OrganizationPrincipal(organization);

        String groupId = UUID.randomUUID().toString();
        Group group = new Group();
        group.setId(groupId);
        group.addMember().setEntity(new Reference("Patient/" + UUID.randomUUID()));

        stubOrgAndProviderNpi(organizationPrincipal, group);
        String orgNpi = APIHelpers.getOrganizationNPI(organizationPrincipal).get();

        when(attributionClient.getOrganization(UUID.fromString(orgId))).thenReturn(organization);
        when(attributionClient.getRoster(UUID.fromString(groupId))).thenReturn(group);

        Bundle patients = new Bundle();
        patients.addEntry(new Bundle.BundleEntryComponent().setResource(APITestHelpers.createPatientWithMbi("9S79A00AA00")));
        when(attributionClient.getAttributedPatients(UUID.fromString(groupId), true)).thenReturn(patients);

        when(oneEcosystemClient.export(any())).thenReturn(new OneEcosystemExportResponse(500, null));

        when(request.getRequestURL()).thenReturn(new StringBuffer("http://localhost:3002/v3/Group/" + groupId + "/$export"));

        String since = "2020-05-26T16:43:01.780Z";
        WebApplicationException exception = assertThrows(WebApplicationException.class, () ->
                resource.export(organizationPrincipal, groupId, RESOURCE_TYPES, FHIRMediaTypes.NDJSON, since, "respond-async", request));
        assertEquals(HttpStatus.SC_BAD_GATEWAY, exception.getResponse().getStatus(), "Expected a 502 when BCDA does not return 202");

        final OperationOutcome outcome = (OperationOutcome) exception.getResponse().getEntity();
        assertAll(() -> assertEquals(1, outcome.getIssue().size()),
                () -> assertEquals(OperationOutcome.IssueSeverity.ERROR, outcome.getIssueFirstRep().getSeverity()),
                () -> assertEquals(OperationOutcome.IssueType.PROCESSING, outcome.getIssueFirstRep().getCode()),
                () -> assertTrue(outcome.getIssueFirstRep().getDiagnostics().contains("The export service rejected the export request")),
                () -> assertTrue(outcome.getIssueFirstRep().getDiagnostics().contains("500")));

        checkLog(Level.ERROR, "exportRequestFailed", orgId, orgNpi, 500);
    }

    @Test
    void testExportThrowsOperationOutcomeWhenServiceUnreachable() {
        Organization organization = new Organization();
        String orgId = UUID.randomUUID().toString();
        organization.setId(orgId);
        OrganizationPrincipal organizationPrincipal = new OrganizationPrincipal(organization);

        String groupId = UUID.randomUUID().toString();
        Group group = new Group();
        group.setId(groupId);
        group.addMember().setEntity(new Reference("Patient/" + UUID.randomUUID()));

        stubOrgAndProviderNpi(organizationPrincipal, group);

        when(attributionClient.getOrganization(UUID.fromString(orgId))).thenReturn(organization);
        when(attributionClient.getRoster(UUID.fromString(groupId))).thenReturn(group);

        Bundle patients = new Bundle();
        patients.addEntry(new Bundle.BundleEntryComponent().setResource(APITestHelpers.createPatientWithMbi("9S79A00AA00")));
        when(attributionClient.getAttributedPatients(UUID.fromString(groupId), true)).thenReturn(patients);

        when(oneEcosystemClient.export(any())).thenThrow(new UncheckedIOException(new IOException("connection refused")));

        when(request.getRequestURL()).thenReturn(new StringBuffer("http://localhost:3002/v3/Group/" + groupId + "/$export"));

        String since = "2020-05-26T16:43:01.780Z";
        WebApplicationException exception = assertThrows(WebApplicationException.class, () ->
                resource.export(organizationPrincipal, groupId, RESOURCE_TYPES, FHIRMediaTypes.NDJSON, since, "respond-async", request));
        assertEquals(HttpStatus.SC_BAD_GATEWAY, exception.getResponse().getStatus(), "Expected a 502 when the export backend is unreachable");

        final OperationOutcome outcome = (OperationOutcome) exception.getResponse().getEntity();
        assertAll(() -> assertEquals(1, outcome.getIssue().size()),
                () -> assertEquals(OperationOutcome.IssueSeverity.ERROR, outcome.getIssueFirstRep().getSeverity()),
                () -> assertEquals(OperationOutcome.IssueType.PROCESSING, outcome.getIssueFirstRep().getCode()),
                () -> assertTrue(outcome.getIssueFirstRep().getDiagnostics().contains("Unable to reach the export service to start the export job")),
                () -> assertTrue(outcome.getIssueFirstRep().getDiagnostics().contains("connection refused")));

        final ILoggingEvent event = logAppender.list.stream()
                .filter(e -> e.getFormattedMessage().contains("dpcMetric=oneEcosystemClientError"))
                .toList()
                .getLast();
        assertEquals(Level.ERROR, event.getLevel());
    }
}
