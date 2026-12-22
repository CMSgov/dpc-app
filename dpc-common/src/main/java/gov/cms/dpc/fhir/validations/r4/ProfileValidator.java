package gov.cms.dpc.fhir.validations.r4;

import ca.uhn.fhir.validation.FhirValidator;
import ca.uhn.fhir.validation.ValidationOptions;
import gov.cms.dpc.fhir.annotations.Profiled;
import gov.cms.dpc.fhir.validations.profiles.r4.AttestationProfile;
import gov.cms.dpc.fhir.validations.profiles.r4.OrganizationProfile;
import gov.cms.dpc.fhir.validations.profiles.r4.PatientProfile;
import gov.cms.dpc.fhir.validations.profiles.r4.PractitionerProfile;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import org.hl7.fhir.r4.model.*;
import org.jspecify.annotations.NonNull;

public class ProfileValidator implements ConstraintValidator<Profiled, BaseResource> {

    private final FhirValidator validator;

    @Inject
    public ProfileValidator(@Named("r4") FhirValidator validator) {
        this.validator = validator;
    }

    @Override
    public boolean isValid(BaseResource value, ConstraintValidatorContext context) {
        context.disableDefaultConstraintViolation();

        if (value == null || !value.isResource()) {
            context.buildConstraintViolationWithTemplate("No resource provided").addConstraintViolation();
            return false;
        }
        final String profile = getProfile(value);

        final ValidationOptions options = new ValidationOptions().addProfile(profile);
        final var result = validator.validateWithResult(value, options);
        if (result.isSuccessful()) {
            return true;
        }

        result.getMessages().forEach(message -> context
                .buildConstraintViolationWithTemplate("{gov.cms.dpc.fhir.validations.ProfileValidator." + message.getMessage() + "}")
                .addConstraintViolation());
        return false;
    }

    private static @NonNull String getProfile(BaseResource value) {
        return switch (value) {
            case Organization o -> OrganizationProfile.PROFILE_URI;
            case Patient p -> PatientProfile.PROFILE_URI;
            case Practitioner pr -> PractitionerProfile.PROFILE_URI;
            case Provenance pv -> AttestationProfile.PROFILE_URI;
            default -> throw new IllegalArgumentException("No R4 profile configured for " + value.getClass().getName());
        };
    }
}
