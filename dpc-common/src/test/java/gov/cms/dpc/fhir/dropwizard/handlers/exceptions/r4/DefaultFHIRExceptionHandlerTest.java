package gov.cms.dpc.fhir.dropwizard.handlers.exceptions.r4;

import gov.cms.dpc.fhir.annotations.FHIR;
import gov.cms.dpc.fhir.annotations.FHIRAsync;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Response;
import org.eclipse.jetty.http.HttpStatus;
import org.hl7.fhir.r4.model.OperationOutcome;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;


public class DefaultFHIRExceptionHandlerTest {

    @Test
    void testToResponse_nonFhirException() {
        final DefaultFHIRExceptionHandler handler = new DefaultFHIRExceptionHandler(Mockito.mock(ResourceInfo.class));

        Response response = handler.toResponse(new Exception());
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR_500, response.getStatus());
    }

    @Test
    void testToResponse_fhirException_webApplicationException() throws NoSuchMethodException {
        ResourceInfo info = Mockito.mock(ResourceInfo.class);
        Mockito.when(info.getResourceClass()).thenAnswer(answer -> FHIRResourceClass.class);
        Method method = FHIRResourceClass.class.getMethod("export");
        Mockito.when(info.getResourceMethod()).thenAnswer(answer -> method);
        final DefaultFHIRExceptionHandler handler = new DefaultFHIRExceptionHandler(info);

        String errMsg = "FHIR exception";
        Response response = handler.toResponse(new WebApplicationException(errMsg, HttpStatus.NOT_FOUND_404));
        assertEquals(HttpStatus.NOT_FOUND_404, response.getStatus());

        OperationOutcome.OperationOutcomeIssueComponent issue = ((OperationOutcome) response.getEntity()).getIssueFirstRep();
        assertEquals(OperationOutcome.IssueSeverity.FATAL, issue.getSeverity());
        assertEquals(errMsg, issue.getDetails().getText());
    }

    @Test
    void testToResponse_fhirException_otherException() throws NoSuchMethodException {
        ResourceInfo info = Mockito.mock(ResourceInfo.class);
        Mockito.when(info.getResourceClass()).thenAnswer(answer -> FHIRResourceClass.class);
        Method method = FHIRResourceClass.class.getMethod("export");
        Mockito.when(info.getResourceMethod()).thenAnswer(answer -> method);
        final DefaultFHIRExceptionHandler handler = new DefaultFHIRExceptionHandler(info);

        String errMsg = "FHIR exception";
        Response response = handler.toResponse(new Exception(errMsg));
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR_500, response.getStatus());

        OperationOutcome.OperationOutcomeIssueComponent issue = ((OperationOutcome) response.getEntity()).getIssueFirstRep();
        assertEquals(OperationOutcome.IssueSeverity.FATAL, issue.getSeverity());
        assertEquals(errMsg, issue.getDetails().getText());
    }

    @Test
    void testToResponse_fhirAsyncException_webApplicationException() throws NoSuchMethodException {
        ResourceInfo info = Mockito.mock(ResourceInfo.class);
        Mockito.when(info.getResourceClass()).thenAnswer(answer -> FHIRResourceClass.class);
        Method method = FHIRResourceClass.class.getMethod("exportAsync");
        Mockito.when(info.getResourceMethod()).thenAnswer(answer -> method);
        final DefaultFHIRExceptionHandler handler = new DefaultFHIRExceptionHandler(info);

        String errMsg = "OneEcosystemClient is down";
        Response response = handler.toResponse(new WebApplicationException(errMsg, HttpStatus.BAD_GATEWAY_502));
        assertEquals(HttpStatus.BAD_GATEWAY_502, response.getStatus());

        OperationOutcome.OperationOutcomeIssueComponent issue = ((OperationOutcome) response.getEntity()).getIssueFirstRep();
        assertEquals(OperationOutcome.IssueSeverity.FATAL, issue.getSeverity());
        assertEquals(errMsg, issue.getDetails().getText());
    }

    @Test
    void testToResponse_fhirAsyncException_otherException() throws NoSuchMethodException {
        ResourceInfo info = Mockito.mock(ResourceInfo.class);
        Mockito.when(info.getResourceClass()).thenAnswer(answer -> FHIRResourceClass.class);
        Method method = FHIRResourceClass.class.getMethod("exportAsync");
        Mockito.when(info.getResourceMethod()).thenAnswer(answer -> method);
        final DefaultFHIRExceptionHandler handler = new DefaultFHIRExceptionHandler(info);

        String errMsg = "unexpected client failure";
        Response response = handler.toResponse(new Exception(errMsg));
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR_500, response.getStatus());

        OperationOutcome.OperationOutcomeIssueComponent issue = ((OperationOutcome) response.getEntity()).getIssueFirstRep();
        assertEquals(OperationOutcome.IssueSeverity.FATAL, issue.getSeverity());
        assertEquals(errMsg, issue.getDetails().getText());
    }

    static class FHIRResourceClass {
        @FHIR
        public void export() {
            // test method
        }

        @FHIRAsync
        public void exportAsync() {
            // test method
        }
    }
}
