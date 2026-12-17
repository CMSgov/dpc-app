package gov.cms.dpc.api.resources.r4;

import ca.uhn.fhir.context.FhirContext;
import com.github.benmanes.caffeine.cache.Caffeine;
import gov.cms.dpc.api.r4.APITestHelpers;
import gov.cms.dpc.api.auth.staticauth.StaticAuthFilter;
import gov.cms.dpc.api.auth.staticauth.StaticAuthenticator;
import gov.cms.dpc.api.converters.ChecksumConverterProvider;
import gov.cms.dpc.api.converters.HttpRangeHeaderParamConverterProvider;
import gov.cms.dpc.attribution.client.AttributionClient;
import gov.cms.dpc.queue.FileManager;
import gov.cms.dpc.common.utils.GzipUtil;
import gov.cms.dpc.common.utils.NPIUtil;
import gov.cms.dpc.fhir.DPCIdentifierSystem;
import gov.cms.dpc.fhir.dropwizard.filters.StreamingContentSizeFilter;
import gov.cms.dpc.testing.BufferedLoggerHandler;
import io.dropwizard.testing.junit5.DropwizardExtensionsSupport;
import io.dropwizard.testing.junit5.ResourceExtension;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.apache.commons.io.FileUtils;
import org.bouncycastle.jcajce.provider.digest.SHA256;
import org.bouncycastle.util.encoders.Hex;
import org.eclipse.jetty.http.HttpStatus;
import org.hl7.fhir.r4.model.Organization;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Stream;

import static org.apache.hc.core5.http.HttpHeaders.CONTENT_RANGE;
import static org.apache.hc.core5.http.HttpHeaders.RANGE;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(DropwizardExtensionsSupport.class)
@ExtendWith(BufferedLoggerHandler.class)
@SuppressWarnings("InnerClassMayBeStatic")
class DataResourceUnitTest {

    private static final String JOB_ID = "123e4567-e89b-12d3-a456-426614174000";
    private static final String FILE_ID = JOB_ID + "-Patient";
    private static final String DOWNLOAD_PATH = "/v3/Data/" + JOB_ID + "/" + FILE_ID + ".ndjson";

    private static final FileManager manager = mock(FileManager.class);
    private static final AttributionClient client = mock(AttributionClient.class);
    private static final ResourceExtension RESOURCE = buildDataResource();

    private DataResourceUnitTest() {
        // Not used
    }

    @BeforeEach
    void setup() {
        reset(manager, client);

        final Organization org = new Organization();
        final String orgNPI = NPIUtil.generateNPI();
        org.addIdentifier().setSystem(DPCIdentifierSystem.NPPES.getSystem()).setValue(orgNPI);
        when(client.getOrganization(Mockito.any(UUID.class))).thenReturn(org);
    }

    static Stream<Arguments> downloadArgs() {
        return Stream.of(
            Arguments.of(Collections.EMPTY_MAP),
            Arguments.of(Map.of(HttpHeaders.ACCEPT_ENCODING, GzipUtil.GZIP))
        );
    }

    @ParameterizedTest
    @MethodSource("downloadArgs")
    void canDownloadFiles(Map<String, String> requestHeaders) throws IOException {
        final String testData = "This is a test";

        when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString())).thenAnswer(answer -> {
            final File tempPath = FileUtils.getTempDirectory();
            File file = File.createTempFile("test", ".ndjson", tempPath);
            FileUtils.writeByteArrayToFile(file, GzipUtil.compress(testData));
            return v3File(file.toPath());
        });

        boolean expectGzipCompressed =
            requestHeaders.containsKey(HttpHeaders.ACCEPT_ENCODING) && requestHeaders.get(HttpHeaders.ACCEPT_ENCODING).contains("gzip");

        Invocation.Builder requestBuilder = RESOURCE.target(DOWNLOAD_PATH)
            .request()
            .header(HttpHeaders.ACCEPT, "application/ndjson");

        for (Map.Entry<String, String> header : requestHeaders.entrySet()) {
            requestBuilder.header(header.getKey(), header.getValue());
        }
        final Response response = requestBuilder.get();

        String responseBody = readResponse(response, expectGzipCompressed);

        assertAll(() -> assertEquals("This is a test", responseBody, "Should have correct string"),
            () -> assertEquals(HttpStatus.OK_200, response.getStatus(), "Should have ok status"),
            () -> assertEquals(checksumOf(testData), response.getHeaderString(HttpHeaders.ETAG), "Should have eTag"));
        verify(manager).getV3File(Mockito.any(UUID.class), eq(JOB_ID), eq(FILE_ID));
    }

    @Test
    void olderExistingFileRemainsDownloadable(@TempDir Path directory) throws IOException {
        final Path file = Files.write(directory.resolve("test.ndjson"), GzipUtil.compress("This is a test"));
        Files.setLastModifiedTime(file, FileTime.from(OffsetDateTime.now(ZoneOffset.UTC).minusDays(3).toInstant()));
        when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString())).thenReturn(
            v3File(file));

        assertEquals("This is a test", readResponse(RESOURCE.target(DOWNLOAD_PATH).request().get(), false));
        final Response head = RESOURCE.target(DOWNLOAD_PATH).request().head();
        assertEquals(HttpStatus.OK_200, head.getStatus());
        final String checksum = head.getHeaderString(HttpHeaders.ETAG);
        assertEquals(HttpStatus.NOT_MODIFIED_304, RESOURCE.target(DOWNLOAD_PATH).request()
            .header(HttpHeaders.IF_NONE_MATCH, checksum).get().getStatus());
        assertEquals(HttpStatus.NOT_MODIFIED_304, RESOURCE.target(DOWNLOAD_PATH).request()
            .header(HttpHeaders.IF_NONE_MATCH, checksum).head().getStatus());
    }

    @Test
    void missingFileReturnsGoneEvenWithConditionalHeaders() {
        when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString()))
            .thenThrow(new WebApplicationException("Export file has been purged", Response.Status.GONE));
        assertEquals(HttpStatus.GONE_410, RESOURCE.target(DOWNLOAD_PATH).request().get().getStatus());
        assertEquals(HttpStatus.GONE_410, RESOURCE.target(DOWNLOAD_PATH).request().head().getStatus());
        assertEquals(HttpStatus.GONE_410, RESOURCE.target(DOWNLOAD_PATH).request()
            .header(HttpHeaders.IF_NONE_MATCH, "matching").get().getStatus());
        assertEquals(HttpStatus.GONE_410, RESOURCE.target(DOWNLOAD_PATH).request()
            .header(HttpHeaders.IF_NONE_MATCH, "matching").head().getStatus());
    }

    @Test
    void filePurgedAfterLookupReturnsGone(@TempDir Path directory) throws IOException {
        final Path file = Files.write(directory.resolve("test.ndjson"), GzipUtil.compress("This is a test"));
        when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString())).thenReturn(
            v3File(file));
        Files.delete(file);

        assertEquals(HttpStatus.GONE_410, RESOURCE.target(DOWNLOAD_PATH).request().get().getStatus());
        assertEquals(HttpStatus.GONE_410, RESOURCE.target(DOWNLOAD_PATH).request().head().getStatus());
        assertEquals(HttpStatus.GONE_410, RESOURCE.target(DOWNLOAD_PATH).request()
            .header(RANGE, "bytes=0-1").get().getStatus());
        assertEquals(HttpStatus.GONE_410, RESOURCE.target(DOWNLOAD_PATH).request()
            .header(HttpHeaders.IF_NONE_MATCH, "matching").get().getStatus());
        assertEquals(HttpStatus.GONE_410, RESOURCE.target(DOWNLOAD_PATH).request()
            .header(HttpHeaders.IF_NONE_MATCH, "matching").head().getStatus());
    }

    @ParameterizedTest
    @MethodSource("downloadArgs")
    void canDownloadFileRanges(Map<String, String> requestHeaders) throws IOException {
        final File tempPath = FileUtils.getTempDirectory();
        final int length = 4 * 1024 * 1024;
        final String randomString = buildRandomString();

        File file = File.createTempFile("test", ".ndjson", tempPath);
        FileUtils.writeByteArrayToFile(file, GzipUtil.compress(randomString));

        when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString())).thenReturn(
            v3File(file.toPath())
        );

        Response head = RESOURCE.target(DOWNLOAD_PATH).request().head();
        assertEquals(String.valueOf(length), head.getHeaderString(HttpHeaders.CONTENT_LENGTH));

        // HTTP range ends are inclusive
        Invocation.Builder requestBuilder = RESOURCE.target(DOWNLOAD_PATH)
            .request()
            .header(org.apache.hc.core5.http.HttpHeaders.RANGE, "bytes=0-1")
            .header(org.apache.hc.core5.http.HttpHeaders.ACCEPT, "application/ndjson");

        for (Map.Entry<String, String> header : requestHeaders.entrySet()) {
            requestBuilder.header(header.getKey(), header.getValue());
        }
        Response response = requestBuilder.get();
        String responseBody = readResponse(response, false);

        assertEquals(HttpStatus.PARTIAL_CONTENT_206, response.getStatus(), "Should have partial content status");
        assertEquals(randomString.substring(0, 2), responseBody, "Should return both requested bytes");
        assertEquals("bytes 0-1/" + length, response.getHeaderString(CONTENT_RANGE));
        assertEquals("2", response.getHeaderString(HttpHeaders.CONTENT_LENGTH));

        // Request 500 kb, with an offset
        int start = 30;
        int end = 500 * 1024 + start;
        requestBuilder = RESOURCE.target(DOWNLOAD_PATH)
            .request()
            .header(org.apache.hc.core5.http.HttpHeaders.RANGE, String.format("bytes=%d-%s", start, end))
            .header(org.apache.hc.core5.http.HttpHeaders.ACCEPT, "application/ndjson");

        for (Map.Entry<String, String> header : requestHeaders.entrySet()) {
            requestBuilder.header(header.getKey(), header.getValue());
        }
        response = requestBuilder.get();
        responseBody = readResponse(response, false);

        assertEquals(HttpStatus.PARTIAL_CONTENT_206, response.getStatus(), "Should have partial content status");
        assertEquals(randomString.substring(start, end + 1), responseBody, "Response should match");
        assertEquals(String.format("bytes %d-%d/%d", start, end, length), response.getHeaderString(CONTENT_RANGE));
        assertEquals(String.valueOf(end - start + 1), response.getHeaderString(HttpHeaders.CONTENT_LENGTH));

        // Request the entire file
        requestBuilder = RESOURCE.target(DOWNLOAD_PATH)
            .request()
            .header(org.apache.hc.core5.http.HttpHeaders.RANGE, String.format("bytes=%d-%s", 0, length))
            .header(org.apache.hc.core5.http.HttpHeaders.ACCEPT, "application/ndjson");

        for (Map.Entry<String, String> header : requestHeaders.entrySet()) {
            requestBuilder.header(header.getKey(), header.getValue());
        }
        response = requestBuilder.get();
        responseBody = readResponse(response, false);

        assertEquals(HttpStatus.PARTIAL_CONTENT_206, response.getStatus(), "Should have partial content status");
        assertEquals(randomString, responseBody, "Response should match");
        assertEquals(String.format("bytes 0-%d/%d", length - 1, length), response.getHeaderString(CONTENT_RANGE));
        assertEquals(String.valueOf(length), response.getHeaderString(HttpHeaders.CONTENT_LENGTH));

        // Request the entire file, without the ending value, which returns one chunk
        requestBuilder = RESOURCE.target(DOWNLOAD_PATH)
            .request()
            .header(org.apache.hc.core5.http.HttpHeaders.RANGE, String.format("bytes=%d-", 0))
            .header(org.apache.hc.core5.http.HttpHeaders.ACCEPT, "application/ndjson");

        for (Map.Entry<String, String> header : requestHeaders.entrySet()) {
            requestBuilder.header(header.getKey(), header.getValue());
        }
        response = requestBuilder.get();
        responseBody = readResponse(response, false);

        assertEquals(HttpStatus.PARTIAL_CONTENT_206, response.getStatus(), "Should have partial content status");
        assertEquals(randomString.substring(0, 1024 * 1024), responseBody, "Response should match");
        assertEquals("bytes 0-1048575/" + length, response.getHeaderString(CONTENT_RANGE));
        assertEquals("1048576", response.getHeaderString(HttpHeaders.CONTENT_LENGTH));

        response = RESOURCE.target(DOWNLOAD_PATH).request()
            .header(RANGE, "bytes=" + (length - 1) + "-").get();
        assertEquals(HttpStatus.PARTIAL_CONTENT_206, response.getStatus());
        assertEquals(String.valueOf(randomString.charAt(length - 1)), readResponse(response, false));
        assertEquals(String.format("bytes %d-%d/%d", length - 1, length - 1, length),
            response.getHeaderString(CONTENT_RANGE));
        assertEquals("1", response.getHeaderString(HttpHeaders.CONTENT_LENGTH));

        response = RESOURCE.target(DOWNLOAD_PATH).request()
            .header(RANGE, "bytes=" + length + "-").get();
        assertEquals(Response.Status.REQUESTED_RANGE_NOT_SATISFIABLE.getStatusCode(), response.getStatus());
        assertEquals("bytes */" + length, response.getHeaderString(CONTENT_RANGE));

        // Request file with an invalid range
        requestBuilder = RESOURCE.target(DOWNLOAD_PATH)
            .request()
            .header(org.apache.hc.core5.http.HttpHeaders.RANGE, "bytes=50-0")
            .header(org.apache.hc.core5.http.HttpHeaders.ACCEPT, "application/ndjson");
        for (Map.Entry<String, String> header : requestHeaders.entrySet()) {
            requestBuilder.header(header.getKey(), header.getValue());
        }
        response = requestBuilder.get();

        assertEquals(Response.Status.REQUESTED_RANGE_NOT_SATISFIABLE.getStatusCode(), response.getStatus());
    }

    @ParameterizedTest
    @MethodSource("downloadArgs")
    void canDownloadSingleByteRange(Map<String, String> requestHeaders,
                                    @TempDir Path directory) throws IOException {
        final String content = "This is a test";
        final Path path = directory.resolve("test.ndjson");
        Files.write(path, GzipUtil.compress(content));
        when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString())).thenReturn(
            v3File(path)
        );

        Invocation.Builder requestBuilder = RESOURCE.target(DOWNLOAD_PATH).request()
            .header(RANGE, "bytes=0-0");
        for (Map.Entry<String, String> header : requestHeaders.entrySet()) {
            requestBuilder.header(header.getKey(), header.getValue());
        }
        Response response = requestBuilder.get();

        assertEquals(HttpStatus.PARTIAL_CONTENT_206, response.getStatus());
        assertEquals(content.substring(0, 1), readResponse(response, false));
        assertEquals("bytes 0-0/" + content.length(), response.getHeaderString(CONTENT_RANGE));
        assertEquals("1", response.getHeaderString(HttpHeaders.CONTENT_LENGTH));
    }

    @Test
    void emptyFileHasNoSatisfiableRange(@TempDir Path directory) throws IOException {
        final Path path = directory.resolve("empty.ndjson");
        Files.write(path, GzipUtil.compress(""));
        when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString())).thenReturn(
            v3File(path)
        );

        final Response response = RESOURCE.target(DOWNLOAD_PATH).request()
            .header(RANGE, "bytes=0-0").get();
        assertEquals(Response.Status.REQUESTED_RANGE_NOT_SATISFIABLE.getStatusCode(), response.getStatus());
        assertEquals("bytes */0", response.getHeaderString(CONTENT_RANGE));
    }

    @Test
    void rangeSpansConcatenatedGzipMembers(@TempDir Path directory) throws IOException {
        final Path path = directory.resolve("multiple.ndjson");
        Files.write(path, GzipUtil.compress("first"));
        Files.write(path, GzipUtil.compress("second"), StandardOpenOption.APPEND);
        when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString())).thenReturn(
            v3File(path)
        );

        final Response response = RESOURCE.target(DOWNLOAD_PATH).request()
            .header(RANGE, "bytes=3-8").get();
        assertEquals(HttpStatus.PARTIAL_CONTENT_206, response.getStatus());
        assertEquals("stseco", readResponse(response, false));
        assertEquals("bytes 3-8/11", response.getHeaderString(CONTENT_RANGE));
        assertEquals("6", response.getHeaderString(HttpHeaders.CONTENT_LENGTH));
    }

    @Test
    void cachesMetadataAcrossRequestsAndInvalidatesOnFileChange(@TempDir Path directory) throws IOException {
        final Path path = directory.resolve("cached.ndjson");
        Files.write(path, GzipUtil.compress("test data"));
        FileManager.V3FilePointer pointer = spy(v3File(path));
        when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString())).thenReturn(pointer);

        final Response head = RESOURCE.target(DOWNLOAD_PATH).request().head();
        assertEquals("9", head.getHeaderString(HttpHeaders.CONTENT_LENGTH));
        assertEquals(checksumOf("test data"), head.getHeaderString(HttpHeaders.ETAG));
        assertEquals("9", RESOURCE.target(DOWNLOAD_PATH).request().head().getHeaderString(HttpHeaders.CONTENT_LENGTH));
        assertEquals(HttpStatus.NOT_MODIFIED_304, RESOURCE.target(DOWNLOAD_PATH).request()
            .header(HttpHeaders.IF_NONE_MATCH, checksumOf("test data")).get().getStatus());
        verify(pointer, times(1)).getUncompressedInputStream();

        Files.write(path, GzipUtil.compress("new stuff"));
        assertEquals(pointer.getFileSize(), Files.size(path));
        Files.setLastModifiedTime(path, FileTime.from(pointer.getCreationTime().toInstant().plusSeconds(5)));
        FileManager.V3FilePointer updated = spy(v3File(path));
        when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString())).thenReturn(updated);
        final Response updatedHead = RESOURCE.target(DOWNLOAD_PATH).request().head();
        assertEquals("9", updatedHead.getHeaderString(HttpHeaders.CONTENT_LENGTH));
        assertEquals(checksumOf("new stuff"), updatedHead.getHeaderString(HttpHeaders.ETAG));
        verify(updated, times(1)).getUncompressedInputStream();

        assertEquals(HttpStatus.PARTIAL_CONTENT_206, RESOURCE.target(DOWNLOAD_PATH).request()
            .header(RANGE, "bytes=0-0").get().getStatus());
        verify(updated, times(2)).getUncompressedInputStream();
    }

    @Test
    void warmCacheStillChecksAuthorizationAndFileExistence(@TempDir Path directory) throws IOException {
        final Path path = Files.write(directory.resolve("cached.ndjson"), GzipUtil.compress("test data"));
        when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString())).thenReturn(v3File(path));
        assertEquals(HttpStatus.OK_200, RESOURCE.target(DOWNLOAD_PATH).request().head().getStatus());

        when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString()))
            .thenThrow(new WebApplicationException("Cannot find job", Response.Status.NOT_FOUND));
        assertEquals(HttpStatus.NOT_FOUND_404, RESOURCE.target(DOWNLOAD_PATH).request().head().getStatus());

        doReturn(v3File(path)).when(manager).getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString());
        Files.delete(path);
        assertEquals(HttpStatus.GONE_410, RESOURCE.target(DOWNLOAD_PATH).request()
            .header(HttpHeaders.IF_NONE_MATCH, checksumOf("test data")).head().getStatus());
    }

    @Test
    void corruptGzipDoesNotCacheFailure(@TempDir Path directory) throws IOException {
        final Path path = Files.writeString(directory.resolve("corrupt.ndjson"), "not gzip");
        FileManager.V3FilePointer pointer = spy(v3File(path));
        when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString())).thenReturn(pointer);
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR_500, RESOURCE.target(DOWNLOAD_PATH).request().head().getStatus());
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR_500, RESOURCE.target(DOWNLOAD_PATH).request().head().getStatus());
        verify(pointer, times(2)).getUncompressedInputStream();

        Files.write(path, GzipUtil.compress("recovered"));
        when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString())).thenReturn(v3File(path));
        final Response response = RESOURCE.target(DOWNLOAD_PATH).request().head();
        assertEquals(HttpStatus.OK_200, response.getStatus());
        assertEquals(String.valueOf("recovered".length()), response.getHeaderString(HttpHeaders.CONTENT_LENGTH));
    }

    @Test
    void doesNotReturnMetadataIfFileChangesDuringScan(@TempDir Path directory) throws IOException {
        final Path path = Files.write(directory.resolve("changing.ndjson"), GzipUtil.compress("test data"));
        FileManager.V3FilePointer pointer = spy(v3File(path));
        doAnswer(invocation -> new FilterInputStream((InputStream) invocation.callRealMethod()) {
            @Override
            public void close() throws IOException {
                super.close();
                Files.setLastModifiedTime(path, FileTime.from(pointer.getCreationTime().toInstant().plusSeconds(5)));
            }
        }).when(pointer).getUncompressedInputStream();

        when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString())).thenReturn(pointer);
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR_500, RESOURCE.target(DOWNLOAD_PATH).request().head().getStatus());

        when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString())).thenReturn(v3File(path));
        assertEquals(HttpStatus.OK_200, RESOURCE.target(DOWNLOAD_PATH).request().head().getStatus());
    }

    @Test
    void testNonByteRange() {
        when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString())).thenAnswer(answer -> {
            final File tempPath = FileUtils.getTempDirectory();
            final File file = File.createTempFile("test", ".ndjson", tempPath);
            FileUtils.writeByteArrayToFile(file, GzipUtil.compress("This is a test"));
            return v3File(file.toPath());
        });

        final Response response = RESOURCE.target(DOWNLOAD_PATH)
                .request()
                .header(org.apache.hc.core5.http.HttpHeaders.ACCEPT, "application/ndjson")
                .header(org.apache.hc.core5.http.HttpHeaders.RANGE, "frames=0-1")
                .get();

        assertAll(() -> assertEquals(Response.Status.REQUESTED_RANGE_NOT_SATISFIABLE.getStatusCode(), response.getStatus(), "Should have correct status code"),
                () -> assertEquals("{\"code\":416,\"message\":\"Only `bytes` are acceptable as ranges\"}", response.readEntity(String.class), "Should have correct error message"));
    }

    @Nested
    @DisplayName("Test Cache Header responses")
    class CacheHeaderTests {

        private final OffsetDateTime modifiedDate = LocalDate.of(2017, 3, 11).atStartOfDay(ZoneOffset.UTC).toOffsetDateTime();

        @BeforeEach
        void setupETagTests() {

            when(manager.getV3File(Mockito.any(), Mockito.anyString(), Mockito.anyString())).thenAnswer(answer -> {
                final File tempPath = FileUtils.getTempDirectory();
                final File file = File.createTempFile("test", ".ndjson", tempPath);
                FileUtils.writeByteArrayToFile(file, GzipUtil.compress("This is a test"));
                Files.setLastModifiedTime(file.toPath(), FileTime.from(modifiedDate.toInstant()));
                return v3File(file.toPath());
            });
        }

        @HttpParamTest
        void testMissingETagHeader(String method) {
            final Invocation.Builder builder = RESOURCE.target(DOWNLOAD_PATH)
                    .request();

            final Response response = createHTTPMethodCall(method, builder);

            assertAll(() -> assertEquals(Response.Status.OK.getStatusCode(), response.getStatus(), "Should have downloaded"));
        }

        @HttpParamTest
        void testMismatchingETagHeader(String method) {
            final Invocation.Builder builder = RESOURCE.target(DOWNLOAD_PATH)
                    .request()
                    .header(org.apache.hc.core5.http.HttpHeaders.ACCEPT, "application/ndjson")
                    .header(HttpHeaders.IF_NONE_MATCH, "Not a real value");

            final Response response = createHTTPMethodCall(method, builder);

            assertAll(() -> assertEquals(Response.Status.OK.getStatusCode(), response.getStatus(), "Should have downloaded"));
        }

        @HttpParamTest
        void testCorrectETagHeader(String method) {
            final Invocation.Builder builder = RESOURCE.target(DOWNLOAD_PATH)
                    .request()
                    .header(HttpHeaders.IF_NONE_MATCH, checksumOf("This is a test"));

            final Response response = createHTTPMethodCall(method, builder);

            assertAll(() -> assertEquals(Response.Status.NOT_MODIFIED.getStatusCode(), response.getStatus(), "Should have downloaded"));
        }

        @HttpParamTest
        void testWeakETagHeader(String method) {
            final Invocation.Builder builder = RESOURCE.target(DOWNLOAD_PATH)
                    .request()
                    .header(org.apache.hc.core5.http.HttpHeaders.ACCEPT, "application/ndjson")
                    .header(HttpHeaders.IF_NONE_MATCH, checksumOf("This is a test") + "--gzip");

            final Response response = createHTTPMethodCall(method, builder);

            assertAll(() -> assertEquals(Response.Status.NOT_MODIFIED.getStatusCode(), response.getStatus(), "Should have downloaded"));
        }

        @HttpParamTest
        void testModifiedTimestamp(String method) {

            final Invocation.Builder builder = RESOURCE.target(DOWNLOAD_PATH)
                    .request()
                    .header(org.apache.hc.core5.http.HttpHeaders.ACCEPT, "application/ndjson")
                    .header(HttpHeaders.IF_MODIFIED_SINCE, modifiedDate.toInstant().toEpochMilli());

            final Response response = createHTTPMethodCall(method, builder);

            assertAll(() -> assertEquals(Response.Status.NOT_MODIFIED.getStatusCode(), response.getStatus(), "Should have downloaded"));
        }

        @HttpParamTest
        void testMalformedModifiedTimestamp(String method) {
            final Invocation.Builder builder = RESOURCE.target(DOWNLOAD_PATH)
                    .request()
                    .header(HttpHeaders.IF_MODIFIED_SINCE, "Not a real value");

            final Response response = createHTTPMethodCall(method, builder);

            assertAll(() -> assertEquals(Response.Status.OK.getStatusCode(), response.getStatus(), "Should have downloaded"));
        }

        private Response createHTTPMethodCall(String method, Invocation.Builder builder) {
            if (method.equals("HEAD")) {
                return builder.head();
            } else if (method.equals("GET")) {
                return builder.get();
            }
            throw new IllegalStateException(String.format("HTTP Method %s is not supported", method));
        }
    }

    private static ResourceExtension buildDataResource() {

        final DataResource dataResource = new DataResource(manager, client,
            Caffeine.newBuilder().maximumSize(10).build());
        final FhirContext ctx = FhirContext.forR4();
        final StaticAuthFilter staticFilter = new StaticAuthFilter(new StaticAuthenticator());

        return APITestHelpers.buildResourceExtension(ctx,
                Collections.singletonList(new BaseResource(null, null, dataResource, null, null, null, null, null, null, null)),
                List.of(staticFilter,
                        new HttpRangeHeaderParamConverterProvider(),
                        new ChecksumConverterProvider(),
                        new StreamingContentSizeFilter()), false);
    }

    private static FileManager.V3FilePointer v3File(Path path) throws IOException {
        return new FileManager.V3FilePointer(path, UUID.fromString(JOB_ID),
            Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS));
    }

    private static String checksumOf(String content) {
        return Hex.toHexString(new SHA256.Digest().digest(content.getBytes(StandardCharsets.UTF_8)));
    }

    private static String buildRandomString() throws IOException {
        Random rnd = new Random();
        try (StringWriter writer = new StringWriter()) {
            for (int i = 0; i < (long) 4194304; i++) {
                char c = (char) (rnd.nextInt(26) + 'a');
                writer.write(c);
            }
            writer.flush();
            return writer.toString();
        }
    }

    private String readCompressedResponse(Response response) throws IOException {
        final InputStream output = response.readEntity(InputStream.class);
        return GzipUtil.decompress(output.readAllBytes());
    }

    private String readResponse(Response response, boolean isCompressed) throws IOException {
        if (isCompressed) {
            return readCompressedResponse(response);
        } else {
            final InputStream inputStream = response.readEntity(InputStream.class);
            return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Retention(RetentionPolicy.RUNTIME)
    @ParameterizedTest(name = "{arguments} request")
    @ValueSource(strings = {"HEAD", "GET"})
    @interface HttpParamTest {
    }
}
