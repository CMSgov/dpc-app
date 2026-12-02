package gov.cms.dpc.api.auth.macaroonauth.r4;

import gov.cms.dpc.api.auth.DPCAuthCredentials;
import gov.cms.dpc.api.auth.annotations.PathAuthorizer;
import gov.cms.dpc.api.auth.r4.OrganizationPrincipal;
import gov.cms.dpc.attribution.client.AttributionClient;
import gov.cms.dpc.attribution.client.search.PatientSearch;
import gov.cms.dpc.attribution.client.search.RosterSearch;
import io.dropwizard.auth.Authenticator;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.IdType;
import org.hl7.fhir.r4.model.Organization;

import java.util.Optional;
import java.util.UUID;

public class MacaroonsAuthenticator implements Authenticator<DPCAuthCredentials, OrganizationPrincipal> {

    private final AttributionClient client;

    @Inject
    public MacaroonsAuthenticator(AttributionClient client) {
        this.client = client;
    }

    @Override
    public Optional<OrganizationPrincipal> authenticate(DPCAuthCredentials credentials) {
        final Organization organization = new Organization();
        organization.setId(new IdType("Organization", credentials.getOrganizationId()));
        final OrganizationPrincipal principal = new OrganizationPrincipal(organization);
        final PathAuthorizer pathAuthorizer = credentials.getPathAuthorizer();
        if (pathAuthorizer == null) {
            return Optional.of(principal);
        }

        final String pathValue = credentials.getPathValue();
        return switch (pathAuthorizer.type()) {
            case Organization -> organization.getId().equals("Organization/" + pathValue)
                    ? Optional.of(principal) : Optional.empty();

            case Practitioner -> requireResource(
                    client.searchPractitioners(principal.getID(), UUID.fromString(pathValue)),
                    principal, "Practitioner");

            case Patient -> requireResource(
                    client.searchPatients(new PatientSearch(UUID.fromString(pathValue), null, principal.getID(), null, null, null)),
                    principal, "Patient");

            case Group -> requireResource(
                    client.searchRosters(new RosterSearch(UUID.fromString(pathValue), principal.getID(), null, null)),
                    principal, "Roster");

            default -> throw new IllegalStateException("No v3 path authorization for " + pathAuthorizer.type());
        };
    }

    private Optional<OrganizationPrincipal> requireResource(Bundle bundle, OrganizationPrincipal principal, String resourceName) {
        if (bundle.getEntry().isEmpty()) {
            throw new NotFoundException(resourceName + " not found");
        }
        return Optional.of(principal);
    }
}
