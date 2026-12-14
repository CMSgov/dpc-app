package gov.cms.dpc.api.resources.r4;

import ca.uhn.fhir.parser.IParser;
import ca.uhn.fhir.rest.api.MethodOutcome;
import ca.uhn.fhir.rest.client.api.IGenericClient;
import ca.uhn.fhir.rest.gclient.ICreateTyped;
import ca.uhn.fhir.rest.gclient.IDeleteTyped;
import ca.uhn.fhir.rest.gclient.IReadExecutable;
import ca.uhn.fhir.rest.gclient.IUpdateExecutable;
import ca.uhn.fhir.rest.server.exceptions.InvalidRequestException;
import ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException;
import ca.uhn.fhir.rest.server.exceptions.UnprocessableEntityException;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import gov.cms.dpc.api.TestOrganizationContext;
import gov.cms.dpc.api.r4.APITestHelpers;
import gov.cms.dpc.api.r4.AbstractSecureApplicationTest;
import gov.cms.dpc.common.utils.NPIUtil;
import gov.cms.dpc.fhir.DPCIdentifierSystem;
import gov.cms.dpc.fhir.DPCResourceType;
import gov.cms.dpc.fhir.r4.FHIRExtractors;
import gov.cms.dpc.oneecosystem.client.MockOneEcosystemClient;
import gov.cms.dpc.testing.APIAuthHelpers;
import gov.cms.dpc.testing.BufferedLoggerHandler;
import gov.cms.dpc.testing.factories.r4.FHIRGroupBuilder;
import gov.cms.dpc.testing.utils.MBIUtil;
import jakarta.ws.rs.HttpMethod;
import org.apache.commons.io.IOUtils;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.ParseException;
import org.eclipse.jetty.http.HttpStatus;
import org.hl7.fhir.r4.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import static gov.cms.dpc.api.r4.APITestHelpers.*;
import static gov.cms.dpc.fhir.FHIRMediaTypes.FHIR_JSON;
import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(BufferedLoggerHandler.class)
public class GroupResourceTest extends AbstractSecureApplicationTest {

    private IGenericClient buildOrgClient(TestOrganizationContext orgContext) {
        return APIAuthHelpers.buildAuthenticatedClient(ctx, getBaseURL(), orgContext.getClientToken(), UUID.fromString(orgContext.getPublicKeyId()), orgContext.getPrivateKey());
    }

    @Test
    void testMissingProvenance() throws IOException {
        final IParser parser = ctx.newJsonParser();
        final IGenericClient client = APIAuthHelpers.buildAuthenticatedClient(ctx, getBaseURL(), ORGANIZATION_TOKEN, PUBLIC_KEY_ID, PRIVATE_KEY);
        setupPatientTest(client, parser);
        setupPractitionerTest(client, parser);

        // Create a patient
        final Bundle patientSearch = client
                .search()
                .forResource(Patient.class)
                .where(Patient.IDENTIFIER.exactly().systemAndCode(DPCIdentifierSystem.MBI.getSystem(), "4S41C00AA00"))
                .returnBundle(Bundle.class)
                .encodedJson()
                .execute();

        assertEquals(1, patientSearch.getTotal(), "Should have a single patient");

        final Patient patient = (Patient) patientSearch.getEntryFirstRep().getResource();

        // Create the practitioner
        final Bundle practSearch = client
                .search()
                .forResource(Practitioner.class)
                .where(Practitioner.IDENTIFIER.exactly().code("1232131239"))
                .returnBundle(Bundle.class)
                .encodedJson()
                .execute();

        assertEquals(1, practSearch.getTotal(), "Should have a specific provider");

        // Fetch the provider directly
        final Practitioner foundProvider = (Practitioner) practSearch.getEntryFirstRep().getResource();

        final Group group = FHIRGroupBuilder.newBuild()
                .attributedTo(FHIRExtractors.getProviderNPI(foundProvider))
                .withOrgTag(UUID.fromString(ORGANIZATION_ID))
                .withPatients(patient.getIdElement().getIdPart())
                .build();

        // Submit the group
        final ICreateTyped creation = client
                .create()
                .resource(group)
                .encodedJson();

        final InvalidRequestException invalidRequestException = assertThrows(InvalidRequestException.class, creation::execute, "Should throw a 400");
        final OperationOutcome operationOutcome = (OperationOutcome) invalidRequestException.getOperationOutcome();
        assertAll(() -> assertEquals(HttpStatus.BAD_REQUEST_400, invalidRequestException.getStatusCode(), "Should have 400 status"),
                () -> assertEquals("Must have X-Provenance header", operationOutcome.getIssueFirstRep().getDetails().getText(), "Should have correct message"));

        // Try again with provenance
        final Provenance provenance = createProvenance(
                ORGANIZATION_ID,
                "Practitioner/" + foundProvider.getIdElement().getIdPart(),
                List.of(patient.getIdElement().getValue()));

        creation.withAdditionalHeader("X-Provenance", ctx.newJsonParser().encodeResourceToString(provenance));
        creation.execute();
    }

    @Test
    void testInvalidInputsWhenCreatingGroup() throws IOException {
        final IParser parser = ctx.newJsonParser();
        final IGenericClient client = APIAuthHelpers.buildAuthenticatedClient(ctx, getBaseURL(), ORGANIZATION_TOKEN, PUBLIC_KEY_ID, PRIVATE_KEY);
        setupPatientTest(client, parser);
        setupPractitionerTest(client, parser);

        // Grab the created patient
        final Bundle patientSearch = client
                .search()
                .forResource(Patient.class)
                .where(Patient.IDENTIFIER.exactly().systemAndCode(DPCIdentifierSystem.MBI.getSystem(), "4S41C00AA00"))
                .returnBundle(Bundle.class)
                .encodedJson()
                .execute();

        assertEquals(1, patientSearch.getTotal(), "Should have a single patient");

        final Patient patient = (Patient) patientSearch.getEntryFirstRep().getResource();

        // Grab the created practitioner
        final Bundle practSearch = client
                .search()
                .forResource(Practitioner.class)
                .where(Practitioner.IDENTIFIER.exactly().code("1234329724"))
                .returnBundle(Bundle.class)
                .encodedJson()
                .execute();

        assertEquals(1, practSearch.getTotal(), "Should have a specific provider");

        // Fetch the provider directly
        final Practitioner foundProvider = (Practitioner) practSearch.getEntryFirstRep().getResource();

        final Group group = FHIRGroupBuilder.newBuild()
                .attributedTo(FHIRExtractors.getProviderNPI(foundProvider))
                .withOrgTag(UUID.fromString(ORGANIZATION_ID))
                .withPatients(patient.getIdElement().getValue())
                .build();

        final String safeCodeValue = group.getCharacteristicFirstRep().getCode().getCodingFirstRep().getCode();
        group.getCharacteristicFirstRep().getCode().getCodingFirstRep().setCode("<script>nope</script>");

        // Submit the group
        ICreateTyped invalidCreate = client
                .create()
                .resource(group)
                .encodedJson();
        assertThrows(InvalidRequestException.class, invalidCreate::execute);

        // Reset back to good safe value
        group.getCharacteristicFirstRep().getCode().getCodingFirstRep().setCode(safeCodeValue);

        // Test scripts in provenance
        final Provenance provenance = createProvenance(
                ORGANIZATION_ID,
                "Practitioner/" + foundProvider.getIdElement().getIdPart(),
                List.of(patient.getIdElement().getValue()));
        provenance.getReasonFirstRep().getCodingFirstRep().setCode("<script>nope</script>");

        // Provenance parser can't parse
        ICreateTyped unprocessableCreate = client
                .create()
                .resource(group)
                .encodedJson()
                .withAdditionalHeader("X-Provenance", ctx.newJsonParser().encodeResourceToString(provenance));
        assertThrows(UnprocessableEntityException.class, unprocessableCreate::execute);
    }

    @Test
    void testCreateInvalidGroup() throws IOException, URISyntaxException {
        Provenance provenance = createProvenance(ORGANIZATION_ID, "Practitioner/" + UUID.randomUUID(), List.of(UUID.randomUUID().toString()));

        URL url = new URI(getBaseURL() + "/Group").toURL();
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(HttpMethod.POST);
        conn.setRequestProperty(HttpHeaders.CONTENT_TYPE, "application/fhir+json");
        conn.setRequestProperty("X-Provenance", ctx.newJsonParser().encodeResourceToString(provenance));

        APIAuthHelpers.AuthResponse auth = APIAuthHelpers.jwtAuthFlow(getBaseURL(), ORGANIZATION_TOKEN, PUBLIC_KEY_ID, PRIVATE_KEY);
        conn.setRequestProperty(HttpHeaders.AUTHORIZATION, "Bearer " + auth.accessToken);

        conn.setDoOutput(true);
        final String reqBody = "{\"test\": \"test\"}";
        conn.getOutputStream().write(reqBody.getBytes());

        assertEquals(HttpStatus.BAD_REQUEST_400, conn.getResponseCode());

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getErrorStream()))) {
            StringBuilder respBuilder = new StringBuilder();
            String respLine;
            while ((respLine = reader.readLine()) != null) {
                respBuilder.append(respLine.trim());
            }
            String resp = respBuilder.toString();
            assertAll(() -> assertTrue(resp.contains("\"resourceType\":\"OperationOutcome\"")),
                    () -> assertTrue(resp.contains("Invalid JSON content")));
        }

        conn.disconnect();
    }

    @Test
    void testCreateGroupReturnsAppropriateHeaders() throws IOException {
        final IParser parser = ctx.newJsonParser();
        final IGenericClient client = APIAuthHelpers.buildAuthenticatedClient(ctx, getBaseURL(), ORGANIZATION_TOKEN, PUBLIC_KEY_ID, PRIVATE_KEY);
        setupPatientTest(client, parser);
        setupPractitionerTest(client, parser);

        // Grab the created patient
        final Bundle specificSearch = client
                .search()
                .forResource(Patient.class)
                .where(Patient.IDENTIFIER.exactly().systemAndCode(DPCIdentifierSystem.MBI.getSystem(), "4S41C00AA00"))
                .returnBundle(Bundle.class)
                .encodedJson()
                .execute();

        assertEquals(1, specificSearch.getTotal(), "Should have a single patient");

        final Patient patient = (Patient) specificSearch.getEntryFirstRep().getResource();

        // Grab the created practitioner
        final Bundle practSearch = client
                .search()
                .forResource(Practitioner.class)
                .where(Practitioner.IDENTIFIER.exactly().code("1234329724"))
                .returnBundle(Bundle.class)
                .encodedJson()
                .execute();

        assertEquals(1, practSearch.getTotal(), "Should have a specific provider");

        // Fetch the provider directly
        final Practitioner foundProvider = (Practitioner) practSearch.getEntryFirstRep().getResource();

        final Group group = FHIRGroupBuilder.newBuild()
                .attributedTo(FHIRExtractors.getProviderNPI(foundProvider))
                .withPatients(patient.getIdElement().getValue())
                .build();

        // Test scripts in provenance
        final Provenance provenance = createProvenance(
                ORGANIZATION_ID,
                "Practitioner/" + foundProvider.getIdElement().getIdPart(),
                List.of(patient.getIdElement().getValue()));

        MethodOutcome methodOutcome = client
                .create()
                .resource(group)
                .encodedJson()
                .withAdditionalHeader("X-Provenance", ctx.newJsonParser().encodeResourceToString(provenance))
                .execute();

        String location = methodOutcome.getResponseHeaders().get("location").getFirst();
        assertNotNull(location);

        Group foundGroup = client.read()
                .resource(Group.class)
                .withUrl(location)
                .encodedJson()
                .execute();

        assertEquals(group.getIdentifierFirstRep().getValue(), foundGroup.getIdentifierFirstRep().getValue());

        client.delete()
                .resource(foundGroup)
                .encodedJson()
                .execute();
    }

    @Test
    void testProvenanceHeaderAndGroupProviderMatch() {
        final IGenericClient client = APIAuthHelpers.buildAuthenticatedClient(ctx, getBaseURL(), ORGANIZATION_TOKEN, PUBLIC_KEY_ID, PRIVATE_KEY);
        final Patient patient = createAndSubmitPatient(ORGANIZATION_ID, client);
        Practitioner practitioner = createPractitionerResource(NPIUtil.generateNPI(), ORGANIZATION_ID);

        MethodOutcome outcome = client.create()
                .resource(practitioner)
                .encodedJson()
                .execute();

        Practitioner createdPractitioner = (Practitioner) outcome.getResource();

        // Group will have non-matching practitioner NPI
        Group group = FHIRGroupBuilder.newBuild()
                .attributedTo(NPIUtil.generateNPI())
                .withOrgTag(UUID.fromString(ORGANIZATION_ID))
                .withPatients(patient.getIdElement().getValue())
                .build();

        final Provenance provenance = createProvenance(
                ORGANIZATION_ID,
                "Practitioner/" + createdPractitioner.getIdElement().getIdPart(),
                List.of(patient.getIdElement().getValue()));

        ICreateTyped createGroup = client
                .create()
                .resource(group)
                .encodedJson()
                .withAdditionalHeader("X-Provenance", ctx.newJsonParser().encodeResourceToString(provenance));
        assertThrows(UnprocessableEntityException.class, createGroup::execute);

        group = FHIRGroupBuilder.newBuild()
                .attributedTo(FHIRExtractors.getProviderNPI(createdPractitioner))
                .withPatients(patient.getIdElement().getValue())
                .build();
        // Create provenance with unknown practitioner
        Provenance unknownProvenance = createProvenance(
                ORGANIZATION_ID,
                "Practitioner/" + UUID.randomUUID(),
                List.of(patient.getIdElement().getValue()));

        createGroup = client
                .create()
                .resource(group)
                .encodedJson()
                .withAdditionalHeader("X-Provenance", ctx.newJsonParser().encodeResourceToString(unknownProvenance));

        assertThrows(UnprocessableEntityException.class, createGroup::execute);

        client.delete()
                .resource(createdPractitioner)
                .encodedJson()
                .execute();
    }

    @Test
    void testGroupCanOnlyBeRetrievedByOwner() throws GeneralSecurityException, IOException, URISyntaxException, ParseException {
        final TestOrganizationContext orgAContext = registerAndSetupNewOrg();
        final TestOrganizationContext orgBContext = registerAndSetupNewOrg();
        final IGenericClient orgAClient = buildOrgClient(orgAContext);
        final IGenericClient orgBClient = buildOrgClient(orgBContext);

        Patient orgAPatient = createAndSubmitPatient(orgAContext.getOrgId(), orgAClient);
        Practitioner orgAPractitioner = createAndSubmitPractitioner(orgAContext.getOrgId(), orgAClient);
        Group orgAGroup = createAndSubmitGroup(orgAContext.getOrgId(), orgAPractitioner, Collections.singletonList(orgAPatient.getIdElement().getValue()), orgAClient);

        Patient orgBPatient = createAndSubmitPatient(orgBContext.getOrgId(), orgBClient);
        Practitioner orgBPractitioner = createAndSubmitPractitioner(orgBContext.getOrgId(), orgBClient);
        Group orgBGroup = createAndSubmitGroup(orgBContext.getOrgId(), orgBPractitioner, Collections.singletonList(orgBPatient.getIdElement().getValue()), orgBClient);

        String orgAGroupId = orgAGroup.getIdElement().getIdPart();
        String orgBGroupId = orgBGroup.getIdElement().getIdPart();

        Group foundGroup = orgAClient.read()
                .resource(Group.class)
                .withId(orgAGroupId)
                .encodedJson()
                .execute();
        assertNotNull(foundGroup, "Org A should have been able to retrieve their own group");
        assertEquals(orgAGroupId, foundGroup.getIdElement().getIdPart(), "Returned group ID should have been the same as requested ID");

        foundGroup = orgBClient.read()
                .resource(Group.class)
                .withId(orgBGroupId)
                .encodedJson()
                .execute();
        assertNotNull(foundGroup, "Org B should have been able to retrieve their own group");
        assertEquals(orgBGroupId, foundGroup.getIdElement().getIdPart(), "Returned group ID should have been the same as requested ID");

        IReadExecutable<Group> notFoundRead = orgBClient.read()
                .resource(Group.class)
                .withId(orgAGroupId)
                .encodedJson();
        assertThrows(ResourceNotFoundException.class, notFoundRead::execute,
                "Organization B should not be able to retrieve group from another organization (Org A)");

    }

    @Test
    void testOrgCanOnlyDeleteTheirOwnGroup() throws GeneralSecurityException, IOException, URISyntaxException, ParseException {
        final TestOrganizationContext orgAContext = registerAndSetupNewOrg();
        final TestOrganizationContext orgBContext = registerAndSetupNewOrg();
        final IGenericClient orgAClient = buildOrgClient(orgAContext);
        final IGenericClient orgBClient = buildOrgClient(orgBContext);

        final Patient orgAPatient = createAndSubmitPatient(orgAContext.getOrgId(), orgAClient);
        Practitioner orgAPractitioner = createAndSubmitPractitioner(orgAContext.getOrgId(), orgAClient);
        Group orgAGroup = createAndSubmitGroup(orgAContext.getOrgId(), orgAPractitioner, Collections.singletonList(orgAPatient.getIdElement().getValue()), orgAClient);

        final Patient orgBPatient = createAndSubmitPatient(orgBContext.getOrgId(), orgBClient);
        Practitioner orgBPractitioner = createAndSubmitPractitioner(orgBContext.getOrgId(), orgBClient);
        Group orgBGroup = createAndSubmitGroup(orgBContext.getOrgId(), orgBPractitioner, Collections.singletonList(orgBPatient.getIdElement().getValue()), orgBClient);

        Provenance provenance = APITestHelpers.createProvenance(orgBContext.getOrgId(), orgBPractitioner.getId(), Collections.singletonList(orgBPatient.getIdElement().getValue()));
        IDeleteTyped delete = orgBClient.delete()
                .resource(orgAGroup)
                .encodedJson()
                .withAdditionalHeader("X-Provenance", ctx.newJsonParser().encodeResourceToString(provenance));
        assertThrows(ResourceNotFoundException.class, delete::execute, "Organization should not be able to delete another organization's group.");

        MethodOutcome result = orgBClient
                .delete()
                .resource(orgBGroup)
                .withAdditionalHeader("X-Provenance", ctx.newJsonParser().encodeResourceToString(provenance))
                .execute();
        assertNull(result.getOperationOutcome(), "Organization should have been able to delete their own group.");
    }

    @Test
    void testOrgCanOnlyUpdateTheirOwnGroup() throws GeneralSecurityException, IOException, URISyntaxException, ParseException {
        final TestOrganizationContext orgAContext = registerAndSetupNewOrg();
        final TestOrganizationContext orgBContext = registerAndSetupNewOrg();
        final IGenericClient orgAClient = buildOrgClient(orgAContext);
        final IGenericClient orgBClient = buildOrgClient(orgBContext);

        final Patient orgAPatient = createAndSubmitPatient(orgAContext.getOrgId(), orgAClient);
        Practitioner orgAPractitioner = createAndSubmitPractitioner(orgAContext.getOrgId(), orgAClient);
        Group orgAGroup = createAndSubmitGroup(orgAContext.getOrgId(), orgAPractitioner, Collections.singletonList(orgAPatient.getIdElement().getValue()), orgAClient);

        final Patient orgBPatient = createAndSubmitPatient(orgBContext.getOrgId(), orgBClient);
        Practitioner orgBPractitioner = createAndSubmitPractitioner(orgBContext.getOrgId(), orgBClient);
        Group orgBGroup = createAndSubmitGroup(orgBContext.getOrgId(), orgBPractitioner, Collections.singletonList(orgBPatient.getIdElement().getValue()), orgBClient);

        Provenance provenance = createProvenance(orgBContext.getOrgId(), orgBPractitioner.getId(), Collections.singletonList(orgBPatient.getIdElement().getValue()));
        IUpdateExecutable notFoundUpdate = orgBClient.update().resource(orgAGroup)
                .encodedJson()
                .withAdditionalHeader("X-Provenance", ctx.newJsonParser().encodeResourceToString(provenance));
        assertThrows(ResourceNotFoundException.class, notFoundUpdate::execute,
                "Org should receive auth error when updating another org's group.");

        MethodOutcome response = orgBClient.update().resource(orgBGroup)
                .encodedJson()
                .withAdditionalHeader("X-Provenance", ctx.newJsonParser().encodeResourceToString(provenance))
                .execute();

        assertNotNull(response.getResource(), "Org B should have been able to retrieve their group");
    }

    @Test
    void testOrgCanOnlyListTheirOwnGroups() throws GeneralSecurityException, IOException, URISyntaxException, ParseException {
        final TestOrganizationContext orgAContext = registerAndSetupNewOrg();
        final TestOrganizationContext orgBContext = registerAndSetupNewOrg();
        final IGenericClient orgAClient = APIAuthHelpers.buildAuthenticatedClient(ctx, getBaseURL(), orgAContext.getClientToken(), UUID.fromString(orgAContext.getPublicKeyId()), orgAContext.getPrivateKey());
        final IGenericClient orgBClient = APIAuthHelpers.buildAuthenticatedClient(ctx, getBaseURL(), orgBContext.getClientToken(), UUID.fromString(orgBContext.getPublicKeyId()), orgBContext.getPrivateKey());

        final Patient orgAPatient = createAndSubmitPatient(orgAContext.getOrgId(), orgAClient);
        Practitioner orgAPractitioner = createAndSubmitPractitioner(orgAContext.getOrgId(), orgAClient);
        Group orgAGroup = createAndSubmitGroup(orgAContext.getOrgId(), orgAPractitioner, Collections.singletonList(orgAPatient.getIdElement().getValue()), orgAClient);

        final Patient orgBPatient = createAndSubmitPatient(orgBContext.getOrgId(), orgBClient);
        Practitioner orgBPractitioner = createAndSubmitPractitioner(orgBContext.getOrgId(), orgBClient);
        createAndSubmitGroup(orgBContext.getOrgId(), orgBPractitioner, Collections.singletonList(orgBPatient.getIdElement().getValue()), orgBClient);

        Bundle results = orgAClient.search()
                .forResource(DPCResourceType.Group.toString())
                .returnBundle(Bundle.class)
                .encodedJson()
                .execute();

        assertEquals(1, results.getTotal(), "Org A should only have one result.");
        assertEquals(orgAGroup.getId(), results.getEntryFirstRep().getResource().getId(), "Group returned should match uploaded group");
    }
    @Test
    void testOrgCanOnlyCreateGroupWithPatientsTheyManage() throws GeneralSecurityException, IOException, URISyntaxException, ParseException {
        final TestOrganizationContext orgAContext = registerAndSetupNewOrg();
        final TestOrganizationContext orgBContext = registerAndSetupNewOrg();
        final IGenericClient orgAClient = buildOrgClient(orgAContext);
        final IGenericClient orgBClient = buildOrgClient(orgBContext);

        // Setup Org A with a practitioner and patient.
        final Practitioner orgAPractitioner = createAndSubmitPractitioner(orgAContext.getOrgId(), orgAClient);
        final Patient orgAPatient = createAndSubmitPatient(orgAContext.getOrgId(), orgAClient);
        assertNotNull(orgAPatient, "Patient should have been created");

        // Setup OrgB with a practitioner
        final Practitioner orgBPractitioner = createAndSubmitPractitioner(orgBContext.getOrgId(), orgBClient);

        // Assert org A can add their own patient to roster successfully.
        final String orgAPatientId = orgAPatient.getIdElement().getValue();
        final Group orgAGroup = createAndSubmitGroup(orgAContext.getOrgId(), orgAPractitioner, Collections.singletonList(orgAPatientId), orgAClient);
        assertNotNull(orgAGroup, "Roster for Org A should have been created with patient they manage.");

        // Assert Org B can NOT add OrgA's patient
        String orgBGroupId = orgBContext.getOrgId();
        InvalidRequestException e = assertThrows(InvalidRequestException.class, () ->
                        createAndSubmitGroup(orgBGroupId, orgBPractitioner, Collections.singletonList(orgAPatientId), orgBClient),
                "Org should not be able to add patients they do not manage to their group.");

        assertTrue(e.getResponseBody().contains("All patients in group must exist"));
    }

    @Test
    void testOrgCanOnlyUpdateGroupWithPatientsTheyManage() throws GeneralSecurityException, IOException, URISyntaxException, ParseException {
        final TestOrganizationContext orgAContext = registerAndSetupNewOrg();
        final TestOrganizationContext orgBContext = registerAndSetupNewOrg();
        final IGenericClient orgAClient = buildOrgClient(orgAContext);
        final IGenericClient orgBClient = buildOrgClient(orgBContext);

        // Setup Org A with a practitioner, patient, and group.
        final Practitioner orgAPractitioner = createAndSubmitPractitioner(orgAContext.getOrgId(), orgAClient);
        final Patient orgAPatient = createAndSubmitPatient(orgAContext.getOrgId(), orgAClient);
        final Group orgAGroup = createAndSubmitGroup(orgAContext.getOrgId(), orgAPractitioner, Collections.singletonList(orgAPatient.getIdElement().getValue()), orgAClient);
        assertNotNull(orgAGroup, "Org should have been able to create group with patient they manage.");

        // Setup Org B with a practitioner, patient, and group.
        final Practitioner orgBPractitioner = createAndSubmitPractitioner(orgBContext.getOrgId(), orgBClient);
        final Patient orgBPatient = createAndSubmitPatient(orgBContext.getOrgId(), orgBClient);
        final Group orgBGroup = createAndSubmitGroup(orgBContext.getOrgId(), orgBPractitioner, Collections.singletonList(orgBPatient.getIdElement().getValue()), orgBClient);

        // Assert an org can NOT update their group with another org's patient.
        orgBGroup.addMember(new Group.GroupMemberComponent().setEntity(new Reference(orgAPatient.getId())));
        Provenance provenance = createProvenance(orgBContext.getOrgId(), orgBPractitioner.getId(), Collections.singletonList(orgBPatient.getIdElement().getValue()));
        IUpdateExecutable invalidUpdate = orgBClient.update()
                .resource(orgBGroup)
                .withId(orgBGroup.getId())
                .encodedJson()
                .withAdditionalHeader("X-Provenance", ctx.newJsonParser().encodeResourceToString(provenance));
        InvalidRequestException e = assertThrows(InvalidRequestException.class, invalidUpdate::execute,
                "Org B should not be able to update roster with patient managed by Org A");

        assertTrue(e.getResponseBody().contains("All patients in group must exist"));
    }

    @Test
    void testOrgCanOnlyAddPatientsTheyManageToGroup() throws IOException, URISyntaxException, GeneralSecurityException, ParseException {
        final TestOrganizationContext orgAContext = registerAndSetupNewOrg();
        final TestOrganizationContext orgBContext = registerAndSetupNewOrg();
        final IGenericClient orgAClient = buildOrgClient(orgAContext);
        final IGenericClient orgBClient = buildOrgClient(orgBContext);

        // Setup org A with a patient
        final Patient orgAPatient = createAndSubmitPatient(orgAContext.getOrgId(), orgAClient);

        // Setup org B with a practitioner, patient, and group.
        final Patient orgBPatient = createAndSubmitPatient(orgBContext.getOrgId(), orgBClient);
        final Practitioner orgBPractitioner = createAndSubmitPractitioner(orgBContext.getOrgId(), orgBClient);
        final Group orgBGroup = createAndSubmitGroup(orgBContext.getOrgId(), orgBPractitioner, Collections.singletonList(orgBPatient.getIdElement().getValue()), orgBClient);

        // Ensure Org B can not add Org A's patient to group
        orgBGroup.addMember(new Group.GroupMemberComponent().setEntity(new Reference(orgAPatient.getId())));

        URL url = new URI(getBaseURL() + "/Group/" + orgBGroup.getIdElement().getIdPart() + "/$member-add").toURL();
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(HttpMethod.POST);
        conn.setRequestProperty(HttpHeaders.CONTENT_TYPE, "application/fhir+json");
        conn.setDoOutput(true);

        APIAuthHelpers.AuthResponse auth = APIAuthHelpers.jwtAuthFlow(getBaseURL(), orgBContext.getClientToken(), UUID.fromString(orgBContext.getPublicKeyId()), orgBContext.getPrivateKey());
        conn.setRequestProperty(HttpHeaders.AUTHORIZATION, "Bearer " + auth.accessToken);

        Provenance provenance = createProvenance(
                orgBContext.getOrgId(),
                "Practitioner/" + orgBPractitioner.getIdElement().getIdPart(),
                Collections.singletonList(orgBPatient.getIdElement().getValue()));
        conn.setRequestProperty("X-Provenance", ctx.newJsonParser().encodeResourceToString(provenance));

        String reqBody = ctx.newJsonParser().encodeResourceToString(orgBGroup);
        conn.getOutputStream().write(reqBody.getBytes());

        assertEquals(HttpStatus.BAD_REQUEST_400, conn.getResponseCode());
        String body = new String(conn.getErrorStream().readAllBytes());
        assertTrue(body.contains("All patients in group must exist"));

        conn.disconnect();
    }

    @Test
    void testExportLogsRequestSentOnSuccess() throws GeneralSecurityException, IOException, URISyntaxException, ParseException {
        final TestOrganizationContext orgContext = registerAndSetupNewOrg();
        final IGenericClient client = APIAuthHelpers.buildAuthenticatedClient(ctx, getBaseURL(), orgContext.getClientToken(), UUID.fromString(orgContext.getPublicKeyId()), orgContext.getPrivateKey());

        final Practitioner practitioner = createAndSubmitPractitioner(orgContext.getOrgId(), client);
        final Patient patient = createAndSubmitPatient(orgContext.getOrgId(), client);
        final Group group = createAndSubmitGroup(orgContext.getOrgId(), practitioner, Collections.singletonList(patient.getIdElement().getValue()), client);

        Logger groupResourceLogger = (Logger) LoggerFactory.getLogger(GroupResource.class);
        ListAppender<ILoggingEvent> listAppender = new ListAppender<>();
        try {
            listAppender.start();
            groupResourceLogger.addAppender(listAppender);

            final URL url = new URI(getBaseURL() + "/Group/" + group.getIdElement().getIdPart() + "/$export").toURL();
            final HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(HttpMethod.GET);
            conn.setRequestProperty(HttpHeaders.ACCEPT, FHIR_JSON);
            conn.setRequestProperty("Prefer", "respond-async");

            final APIAuthHelpers.AuthResponse auth = APIAuthHelpers.jwtAuthFlow(
                    getBaseURL(), orgContext.getClientToken(), UUID.fromString(orgContext.getPublicKeyId()), orgContext.getPrivateKey());
            conn.setRequestProperty(HttpHeaders.AUTHORIZATION, "Bearer " + auth.accessToken);

            final int responseCode = conn.getResponseCode();
            assertEquals(HttpStatus.ACCEPTED_202, responseCode, "Expected export kick-off to be accepted");

            final String expectedPattern = "dpcMetric=exportRequestSent,orgId=" + Pattern.quote(orgContext.getOrgId())
                    + ",orgNpi=" + Pattern.quote(orgContext.getNpi())
                    + ",statusCode=202,requestTime=.+";

            assertTrue(listAppender.list.stream()
                            .anyMatch(event -> event.getFormattedMessage().matches(expectedPattern)),
                    "Expected an exportRequestSent info log on successful export kick-off");

            conn.disconnect();
        } finally {
            listAppender.stop();
        }
    }

    @Test
    void testExportLogsRequestFailedOnBackendError() throws GeneralSecurityException, IOException, URISyntaxException, ParseException {
        final TestOrganizationContext orgContext = registerAndSetupNewOrg();
        final IGenericClient client = APIAuthHelpers.buildAuthenticatedClient(ctx, getBaseURL(), orgContext.getClientToken(), UUID.fromString(orgContext.getPublicKeyId()), orgContext.getPrivateKey());

        final Practitioner practitioner = createAndSubmitPractitioner(orgContext.getOrgId(), client);
        final Patient patient = createAndSubmitPatient(MockOneEcosystemClient.TEST_PATIENT_EXPORT_FAILURE, orgContext.getOrgId(), client);
        final Group group = createAndSubmitGroup(orgContext.getOrgId(), practitioner, Collections.singletonList(patient.getIdElement().getValue()), client);

        Logger groupResourceLogger = (Logger) LoggerFactory.getLogger(GroupResource.class);
        ListAppender<ILoggingEvent> listAppender = new ListAppender<>();
        try {
            listAppender.start();
            groupResourceLogger.addAppender(listAppender);

            final URL url = new URI(getBaseURL() + "/Group/" + group.getIdElement().getIdPart() + "/$export").toURL();
            final HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(HttpMethod.GET);
            conn.setRequestProperty(HttpHeaders.ACCEPT, FHIR_JSON);
            conn.setRequestProperty("Prefer", "respond-async");

            final APIAuthHelpers.AuthResponse auth = APIAuthHelpers.jwtAuthFlow(
                    getBaseURL(), orgContext.getClientToken(), UUID.fromString(orgContext.getPublicKeyId()), orgContext.getPrivateKey());
            conn.setRequestProperty(HttpHeaders.AUTHORIZATION, "Bearer " + auth.accessToken);

            final int responseCode = conn.getResponseCode();
            assertEquals(HttpStatus.BAD_GATEWAY_502, responseCode, "Expected export kick-off to fail when the backend rejects the request");

            final String body = IOUtils.toString(conn.getErrorStream(), StandardCharsets.UTF_8);
            final OperationOutcome outcome = (OperationOutcome) ctx.newJsonParser().parseResource(body);
            assertAll(() -> assertEquals(1, outcome.getIssue().size()),
                    () -> assertEquals(OperationOutcome.IssueSeverity.FATAL, outcome.getIssueFirstRep().getSeverity()),
                    () -> assertEquals("The export service rejected the export request: 500",
                            outcome.getIssueFirstRep().getDetails().getText()));

            final String expectedPattern = "dpcMetric=exportRequestFailed,orgId=" + Pattern.quote(orgContext.getOrgId())
                    + ",orgNpi=" + Pattern.quote(orgContext.getNpi())
                    + ",statusCode=500,requestTime=.+";

            assertTrue(listAppender.list.stream()
                            .anyMatch(event -> event.getFormattedMessage().matches(expectedPattern)),
                    "Expected an oneEcosystemClientError error log when the backend cannot be reached");

            conn.disconnect();
        } finally {
            listAppender.stop();
        }
    }

    @Test
    void testExportLogsOneEcosystemUnreachable() throws GeneralSecurityException, IOException, URISyntaxException, ParseException {
        final TestOrganizationContext orgContext = registerAndSetupNewOrg();
        final IGenericClient client = APIAuthHelpers.buildAuthenticatedClient(ctx, getBaseURL(), orgContext.getClientToken(), UUID.fromString(orgContext.getPublicKeyId()), orgContext.getPrivateKey());

        final Practitioner practitioner = createAndSubmitPractitioner(orgContext.getOrgId(), client);
        final Patient patient = createAndSubmitPatient(MockOneEcosystemClient.TEST_PATIENT_EXPORT_UNREACHABLE, orgContext.getOrgId(), client);
        final Group group = createAndSubmitGroup(orgContext.getOrgId(), practitioner, Collections.singletonList(patient.getIdElement().getValue()), client);

        Logger groupResourceLogger = (Logger) LoggerFactory.getLogger(GroupResource.class);
        ListAppender<ILoggingEvent> listAppender = new ListAppender<>();
        try {
            listAppender.start();
            groupResourceLogger.addAppender(listAppender);

            final URL url = new URI(getBaseURL() + "/Group/" + group.getIdElement().getIdPart() + "/$export").toURL();
            final HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(HttpMethod.GET);
            conn.setRequestProperty(HttpHeaders.ACCEPT, FHIR_JSON);
            conn.setRequestProperty("Prefer", "respond-async");

            final APIAuthHelpers.AuthResponse auth = APIAuthHelpers.jwtAuthFlow(
                    getBaseURL(), orgContext.getClientToken(), UUID.fromString(orgContext.getPublicKeyId()), orgContext.getPrivateKey());
            conn.setRequestProperty(HttpHeaders.AUTHORIZATION, "Bearer " + auth.accessToken);

            final int responseCode = conn.getResponseCode();
            assertEquals(HttpStatus.BAD_GATEWAY_502, responseCode, "Expected export kick-off to fail when the backend is unreachable");

            final String body = IOUtils.toString(conn.getErrorStream(), StandardCharsets.UTF_8);
            final OperationOutcome outcome = (OperationOutcome) ctx.newJsonParser().parseResource(body);
            assertAll(() -> assertEquals(1, outcome.getIssue().size()),
                    () -> assertEquals(OperationOutcome.IssueSeverity.FATAL, outcome.getIssueFirstRep().getSeverity()),
                    () -> assertTrue(outcome.getIssueFirstRep().getDetails().getText()
                            .startsWith("Unable to reach the export service")));

            final String expectedPattern = "dpcMetric=oneEcosystemClientError,orgId=" + Pattern.quote(orgContext.getOrgId())
                    + ",orgNpi=" + Pattern.quote(orgContext.getNpi())
                    + ",requestTime=.+,reason=.+";

            assertTrue(listAppender.list.stream()
                            .anyMatch(event -> event.getFormattedMessage().matches(expectedPattern)),
                    "Expected an oneEcosystemUnreachable error log when the backend cannot be reached");

            conn.disconnect();
        } finally {
            listAppender.stop();
        }
    }

    private Patient createAndSubmitPatient(String orgId, IGenericClient client) {
        return createAndSubmitPatient(MBIUtil.generateMBI(), orgId, client);
    }

    private Patient createAndSubmitPatient(String mbi, String orgId, IGenericClient client) {
        final Patient patient = createPatientResource(mbi, orgId);
        final MethodOutcome methodOutcome = client.create()
                .resource(patient)
                .encodedJson()
                .execute();
        return (Patient) methodOutcome.getResource();
    }

    private Practitioner createAndSubmitPractitioner(String orgId, IGenericClient client) {
        Practitioner practitioner = createPractitionerResource(NPIUtil.generateNPI(), orgId);
        MethodOutcome methodOutcome = client.create()
                .resource(practitioner)
                .encodedJson()
                .execute();
        return (Practitioner) methodOutcome.getResource();
    }

    private Group createAndSubmitGroup(String orgId, Practitioner practitioner, List<String> patientIds, IGenericClient client) {
        final String practitionerId = practitioner.getId();
        final String practitionerNPI = practitioner.getIdentifierFirstRep().getValue();
        Group group = FHIRGroupBuilder.newBuild()
                .attributedTo(practitionerNPI)
                .withOrgTag(UUID.fromString(orgId))
                .withPatients(patientIds.toArray(String[]::new))
                .build();

        Provenance provenance = createProvenance(orgId, practitionerId, patientIds);

        final MethodOutcome outcome = client.create()
                .resource(group)
                .encodedJson()
                .withAdditionalHeader("X-Provenance", ctx.newJsonParser().encodeResourceToString(provenance))
                .execute();

        return (Group) outcome.getResource();
    }
}
