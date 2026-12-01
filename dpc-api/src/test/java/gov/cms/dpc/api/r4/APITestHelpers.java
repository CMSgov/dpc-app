package gov.cms.dpc.api.r4;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.parser.IParser;
import ca.uhn.fhir.rest.client.api.IGenericClient;
import ca.uhn.fhir.rest.client.api.ServerValidationModeEnum;
import ca.uhn.fhir.rest.client.interceptor.LoggingInterceptor;
import gov.cms.dpc.fhir.DPCIdentifierSystem;
import gov.cms.dpc.testing.APIAuthHelpers;
import gov.cms.dpc.testing.factories.r4.FHIRPatientBuilder;
import gov.cms.dpc.testing.factories.r4.FHIRPractitionerBuilder;
import io.dropwizard.testing.DropwizardTestSupport;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.eclipse.jetty.http.HttpStatus;
import org.hl7.fhir.r4.model.*;
import ru.vyarus.dropwizard.guice.module.context.SharedConfigurationState;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Date;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class APITestHelpers {
    private static final String ATTRIBUTION_URL = "http://localhost:3500/r4";
    private static final String ATTRIBUTION_TRUNCATE_TASK = "http://localhost:9902/tasks/truncate";
    private static final String CONSENT_TRUNCATE_TASK = "http://localhost:9901/tasks/truncate";
    private static final String CONFIG_PATH = "src/test/resources/test.application.yml";
    public static final String ORGANIZATION_ID = "46ac7ad6-7487-4dd0-baa0-6e2c8cae76a0";
    public static String ORGANIZATION_NPI = "1111111112";

    public static IGenericClient buildAttributionClient(FhirContext context) {
        context.getRestfulClientFactory().setServerValidationMode(ServerValidationModeEnum.NEVER);
        IGenericClient client = context.newRestfulGenericClient(ATTRIBUTION_URL);

        LoggingInterceptor loggingInterceptor = new LoggingInterceptor();
        loggingInterceptor.setLogRequestSummary(false);
        loggingInterceptor.setLogResponseSummary(false);
        client.registerInterceptor(loggingInterceptor);
        client.registerInterceptor(new APIAuthHelpers.RepeatableResponseInterceptor());

        return client;
    }

    public static <C extends io.dropwizard.core.Configuration> void setupApplication(DropwizardTestSupport<C> application)
            throws Exception {
        truncateDatabase();
        application.before();
        SharedConfigurationState.clear();
        application.getApplication().run("db", "drop-all", "--confirm-delete-everything", CONFIG_PATH);
        SharedConfigurationState.clear();
        application.getApplication().run("db", "migrate", CONFIG_PATH);
    }

    private static void truncateDatabase() throws IOException {
        try (CloseableHttpClient client = HttpClients.createDefault()) {
            for (String url : List.of(ATTRIBUTION_TRUNCATE_TASK, CONSENT_TRUNCATE_TASK)) {
                try (CloseableHttpResponse response = client.execute(new HttpPost(url))) {
                    assertEquals(HttpStatus.OK_200, response.getCode(), "Should have truncated DB at " + url);
                }
            }
        }
    }

    public static <C extends io.dropwizard.core.Configuration> void checkHealth(DropwizardTestSupport<C> application)
            throws IOException {
        String healthURI = String.format("http://localhost:%s/healthcheck", application.getAdminPort());
        try (CloseableHttpClient client = HttpClients.createDefault()) {
            try (CloseableHttpResponse response = client.execute(new HttpGet(healthURI))) {
                assertEquals(HttpStatus.OK_200, response.getCode(), "Should be healthy");
            }
        }
    }

    public static Provenance createProvenance(String orgId, String practitionerId, List<String> patientIds) {
        if (patientIds.isEmpty()) {
            throw new IllegalArgumentException("R4 Provenance requires at least one patient target");
        }

        final Coding reasonCoding = new Coding().setSystem("http://hl7.org/fhir/v3/ActReason").setCode("TREAT");

        final Coding roleCode = new Coding()
                .setSystem("http://hl7.org/fhir/v3/RoleClass")
                .setCode("AGNT");

        final CodeableConcept roleConcept = new CodeableConcept().addCoding(roleCode);
        final Provenance.ProvenanceAgentComponent component = new Provenance.ProvenanceAgentComponent()
                .setRole(Collections.singletonList(roleConcept))
                .setWho(new Reference(new IdType("Organization", new IdType(orgId).getIdPart())))
                .setOnBehalfOf(new Reference(new IdType("Practitioner", new IdType(practitionerId).getIdPart())));

        final Provenance provenance = new Provenance()
                .setRecorded(Date.valueOf(Instant.now().atZone(ZoneOffset.UTC).toLocalDate()))
                .setReason(Collections.singletonList(new CodeableConcept().addCoding(reasonCoding)))
                .addAgent(component);

        for (String patientId : patientIds) {
            provenance.addTarget(new Reference(new IdType("Patient", new IdType(patientId).getIdPart())));
        }
        return provenance;
    }

    public static Patient createPatientWithMbi(String mbi) {
        Patient patient = new Patient();
        patient.addIdentifier().setSystem(DPCIdentifierSystem.MBI.getSystem()).setValue(mbi);
        return patient;
    }

    public static Practitioner createPractitionerResource(String npi, String orgId) {
        return FHIRPractitionerBuilder.newBuilder()
                .withNpi(npi)
                .withOrgTag(orgId)
                .withName("Test", "Practitioner")
                .withId(UUID.randomUUID())
                .build();
    }

    public static Patient createPatientResource(String mbi, String orgId) {
        return FHIRPatientBuilder.newBuild()
                .withMbi(mbi)
                .withBirthDate("1990-01-01")
                .withName("Test", "Patient")
                .withGender(Enumerations.AdministrativeGender.OTHER)
                .managedBy(orgId)
                .withId(UUID.randomUUID())
                .build();
    }

    public static void setupPractitionerTest(IGenericClient client, IParser parser) throws IOException {
        try (InputStream inputStream = APITestHelpers.class.getClassLoader().getResourceAsStream("r4/provider_bundle.json")) {
            final Parameters providerParameters = (Parameters) parser.parseResource(inputStream);

            client
                    .operation()
                    .onType(Practitioner.class)
                    .named("submit")
                    .withParameters(providerParameters)
                    .encodedJson()
                    .execute();
        }
    }

    public static void setupPatientTest(IGenericClient client, IParser parser) throws IOException {
        try (InputStream inputStream = APITestHelpers.class.getClassLoader().getResourceAsStream("r4/patient_bundle.json")) {
            final Parameters patientParameters = (Parameters) parser.parseResource(inputStream);

            client
                    .operation()
                    .onType(Patient.class)
                    .named("submit")
                    .withParameters(patientParameters)
                    .encodedJson()
                    .execute();
        }
    }
}
