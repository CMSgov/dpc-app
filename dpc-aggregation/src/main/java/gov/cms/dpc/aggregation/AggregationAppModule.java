package gov.cms.dpc.aggregation;

import ca.uhn.fhir.context.FhirContext;
import com.codahale.metrics.MetricRegistry;
import com.google.inject.Binder;
import com.google.inject.Provides;
import gov.cms.dpc.aggregation.engine.AggregationEngine;
import gov.cms.dpc.aggregation.engine.JobBatchProcessor;
import gov.cms.dpc.aggregation.engine.OperationsConfig;
import gov.cms.dpc.aggregation.health.AggregationEngineHealthCheck;
import gov.cms.dpc.aggregation.service.*;
import gov.cms.dpc.aggregation.tasks.TruncateDatabase;
import gov.cms.dpc.common.annotations.ExportPath;
import gov.cms.dpc.common.annotations.JobTimeout;
import gov.cms.dpc.common.annotations.OneEcosystemExportPath;
import gov.cms.dpc.common.hibernate.consent.DPCConsentManagedSessionFactory;
import gov.cms.dpc.common.jdbi.ConsentDAO;
import gov.cms.dpc.fhir.hapi.ContextUtils;
import gov.cms.dpc.queue.models.JobQueueBatch;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import org.hibernate.SessionFactory;
import ru.vyarus.dropwizard.guice.module.support.DropwizardAwareModule;

public class AggregationAppModule extends DropwizardAwareModule<DPCAggregationConfiguration> {


    AggregationAppModule() {
        // Not used
    }

    @Override
    public void configure() {
        Binder binder = binder();
        binder.bind(AggregationEngine.class);
        binder.bind(AggregationManager.class).asEagerSingleton();
        binder.bind(JobBatchProcessor.class);
        binder.bind(AggregationEngineHealthCheck.class);

        binder.bind(ConsentDAO.class);
        binder.bind(TruncateDatabase.class);

        // Healthchecks
        // Additional health-checks can be added here
        // By default, Dropwizard adds a check for Hibernate and each additional database (e.g. auth, queue, etc)
        // We also have JobQueueHealthy which ensures the queue is operation correctly
        // We have the BlueButton Client healthcheck as well, which adds itself based on configuration
    }

    @Provides
    @Singleton
    @Named("stu3")
    public FhirContext provideSTU3Context() {
        final var fhirContext = FhirContext.forDstu3();

        // Setup the context with model scans (avoids doing this on the fetch threads and perhaps multithreaded bug)
        ContextUtils.prefetchResourceModels(fhirContext, JobQueueBatch.validResourceTypes);
        return fhirContext;
    }

    @Provides
    @Singleton
    @Named("fhirContextR4")
    public FhirContext provideR4Context() {
        final var fhirContext = FhirContext.forR4();

        // Setup the context with model scans (avoids doing this on the fetch threads and perhaps multithreaded bug)
        ContextUtils.prefetchResourceModels(fhirContext, JobQueueBatch.validResourceTypes);
        return fhirContext;
    }

    @Provides
    @Singleton
    @Named("fhirContextConsentSTU3")
    public FhirContext provideConsentSTU3Context() {
        final var fhirContext = FhirContext.forDstu3();

        // Setup the context with model scans (avoids doing this on the fetch threads and perhaps multithreaded bug)
        ContextUtils.prefetchResourceModels(fhirContext, JobQueueBatch.validResourceTypes);
        return fhirContext;
    }

    @Provides
    @Singleton
    MetricRegistry provideMetricRegistry() {
        return environment().metrics();
    }

    @Provides
    @ExportPath
    public String provideExportPath() {
        return configuration().getExportPath();
    }

    // Will never be used by aggregation, but the FileManager asks for it so we have to have something
    @Provides
    @OneEcosystemExportPath
    public String provideOneEcosystemExportPath(@ExportPath String exportPath) {
        return "fake_path";
    }

    @Provides
    OperationsConfig provideOperationsConfig() {
        final var config = configuration();

        return new OperationsConfig(
            config.getResourcesPerFileCount(),
            config.getExportPath(),
            config.getRetryCount(),
            config.getPollingFrequency(),
            config.getLookBackMonths(),
            config.getLookBackExemptOrgs(),
            config.getFetchWarnThresholdSeconds()
        );
    }

    @Provides
    @JobTimeout
    public int provideJobTimeoutInSeconds() {
        return configuration().getJobTimeoutInSeconds();
    }

    @Provides
    LookBackService provideLookBackService(OperationsConfig operationsConfig) {
        //Configuring to skip look back when look back months is less than 0
        if (operationsConfig.getLookBackMonths() < 0) {
            return new EveryoneGetsDataLookBackServiceImpl();
        }
        return new LookBackServiceImpl(operationsConfig);
    }

    @Provides
    @Named("fhirReferenceURL")
    public String provideFhirReferenceURL() { return configuration().getFhirReferenceURL(); }

    @Provides
    // We can suppress this because the SessionFactory is managed
    @SuppressWarnings("CloseableProvides")
    SessionFactory provideSessionFactory(DPCConsentManagedSessionFactory factory) {
        return factory.getSessionFactory();
    }

    @Provides
    @Named("consentDAO")
    ConsentDAO provideConsentDAO(SessionFactory factory) {
        return new ConsentDAO(new DPCConsentManagedSessionFactory(factory));
    }

    @Provides
    ConsentService provideConsentService(@Named("consentDAO") ConsentDAO consentDAO, @Named("fhirReferenceURL") String fhirReferenceURL) {
        return new ConsentServiceImpl(consentDAO, fhirReferenceURL);
    }
}
