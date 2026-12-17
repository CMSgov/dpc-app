package gov.cms.dpc.api.resources.r4;

import ca.uhn.fhir.rest.server.exceptions.BaseServerResponseException;
import com.github.benmanes.caffeine.cache.Cache;
import com.codahale.metrics.annotation.ExceptionMetered;
import com.codahale.metrics.annotation.Timed;
import gov.cms.dpc.api.auth.r4.OrganizationPrincipal;
import gov.cms.dpc.api.auth.annotations.Authorizer;
import gov.cms.dpc.api.core.CompressibleStreamingOutput;
import gov.cms.dpc.api.models.RangeHeader;
import gov.cms.dpc.attribution.client.AttributionClient;
import gov.cms.dpc.common.annotations.NoHtml;
import gov.cms.dpc.common.annotations.Public;
import gov.cms.dpc.common.utils.GzipUtil;
import gov.cms.dpc.fhir.DPCIdentifierSystem;
import gov.cms.dpc.fhir.r4.FHIRExtractors;
import gov.cms.dpc.queue.FileManager;
import io.dropwizard.auth.Auth;
import io.swagger.annotations.*;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.CacheControl;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import org.apache.commons.io.input.BoundedInputStream;
import org.apache.hc.core5.http.HttpHeaders;
import org.bouncycastle.jcajce.provider.digest.SHA256;
import org.bouncycastle.util.encoders.Hex;
import org.eclipse.jetty.http.HttpStatus;
import org.hl7.fhir.r4.model.OperationOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.DigestInputStream;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import static gov.cms.dpc.fhir.dropwizard.filters.StreamingContentSizeFilter.X_CONTENT_LENGTH;

/**
 * Streaming and range logic was taken from here:
 * https://github.com/aruld/jersey-streaming
 */
@Api(tags = { "Bulk Data", "Data" }, authorizations = @Authorization(value = "access_token"))
@Produces("application/ndjson")
public class DataResource {

    private static final Logger logger = LoggerFactory.getLogger(DataResource.class);
    private static final int CHUNK_SIZE = 1024 * 1024; // Return a maximum of 1MB chunks, but we can modify this later
                                                       // if we need to
    private static final String ACCEPTED_RANGE_VALUE = "bytes";

    private final FileManager manager;
    private final AttributionClient client;

    private final Cache<FileVersion, FileMetadata> fileMetadata;

    @Inject
    public DataResource(FileManager manager, AttributionClient client,
                        @Named("dataFileMetadataCache") Cache<FileVersion, FileMetadata> fileMetadata) {
        this.manager = manager;
        this.client = client;
        this.fileMetadata = fileMetadata;
    }

    @Path("/{jobID}/{fileID}.ndjson")
    @HEAD
    @Timed
    @ExceptionMetered
    @Authorizer
    @ApiOperation(value = "Metadata for downloading output files.", notes = "Retrieve the metadata for a corresponding `GET` request to download ndjson formatted output files from the server.")
    @ApiResponses({
            @ApiResponse(code = HttpStatus.OK_200, message = "File of newline-delimited JSON FHIR objects", responseHeaders = {
                    @ResponseHeader(name = HttpHeaders.ETAG, description = "SHA256 checksum of file"),
                    @ResponseHeader(name = HttpHeaders.CONTENT_LENGTH, description = "size of uncompressed file (in bytes)"),
                    @ResponseHeader(name = HttpHeaders.LAST_MODIFIED, description = "last modification timestamp of file (in milliseconds since Unix epoch)"),
                    @ResponseHeader(name = HttpHeaders.ACCEPT_RANGES, description = "Accepted HTTP range request (bytes only)")
            }),
            @ApiResponse(code = HttpStatus.NOT_MODIFIED_304, message = "No newer files available"),
            @ApiResponse(code = HttpStatus.UNAUTHORIZED_401, message = "Not authorized to download file"),
            @ApiResponse(code = HttpStatus.GONE_410, message = "File has been purged"),
            @ApiResponse(code = HttpStatus.INTERNAL_SERVER_ERROR_500, message = "An error occurred", response = OperationOutcome.class)
    })
    public Response exportFileHead(@ApiParam(hidden = true) @Auth OrganizationPrincipal organizationPrincipal,
            @HeaderParam(HttpHeaders.IF_NONE_MATCH) @ApiParam(value = "Download file only if provided SHA256 checksum doesn't match") Optional<String> fileChecksum,
            @HeaderParam(HttpHeaders.IF_MODIFIED_SINCE) @ApiParam(value = "Download file only if provided timestamp (milliseconds since Unix Epoch) is older than file modification timestamp", example = "1575394136") Optional<String> modifiedHeader,
            @PathParam("jobID") @ApiParam(required = true, value = "Export job ID") @NoHtml String jobID,
            @PathParam("fileID") @ApiParam(required = true, value = "NDJSON file name without extension", example = "728b270d-d7de-4143-82fe-d3ccd92cebe4-1-coverage") @NoHtml String fileID) {
        final UUID orgUUID = organizationPrincipal.getID();
        final FileManager.V3FilePointer filePointer = this.manager.getV3File(orgUUID, jobID, fileID);
        ensureFileExists(filePointer);
        final FileMetadata metadata = getFileMetadata(fileID, filePointer);

        if (returnCachedValue(filePointer, metadata, fileChecksum, modifiedHeader)) {
            return Response.status(Response.Status.NOT_MODIFIED).build();
        }

        return Response.ok()
                .header(HttpHeaders.ETAG, metadata.checksum())
                .header(HttpHeaders.CONTENT_LENGTH, metadata.uncompressedSize())
                .header(HttpHeaders.LAST_MODIFIED, filePointer.getCreationTime().toInstant().toEpochMilli())
                .header(HttpHeaders.ACCEPT_RANGES, ACCEPTED_RANGE_VALUE)
                .build();
    }

    @Path("/debug/hardcodedfile")
    @GET
    @Public
    public Response downloadHardcodedFile(@HeaderParam(HttpHeaders.RANGE) RangeHeader rangeHeader,
            @HeaderParam(HttpHeaders.IF_NONE_MATCH) Optional<String> fileChecksum,
            @HeaderParam(HttpHeaders.IF_MODIFIED_SINCE) Optional<String> modifiedHeader,
            @HeaderParam(HttpHeaders.ACCEPT_ENCODING) Optional<String> acceptEncoding) {
        final FileManager.V3FilePointer filePointer = this.manager.getHardcodedV3File();
        final String fileID = filePointer.getFile().getName();
        ensureFileExists(filePointer);
        final FileMetadata metadata = getFileMetadata(fileID, filePointer);
        final Response response = buildDefaultResponse(fileID, filePointer, metadata, false);

        final CacheControl cacheControl = new CacheControl();
            cacheControl.setNoCache(true);
            cacheControl.setNoStore(true);
        Response.ResponseBuilder responseBuilder = Response.fromResponse(response)
            .cacheControl(cacheControl);

        return responseBuilder.build();
    }

    @Path("/{jobID}/{fileID}.ndjson")
    @GET
    @Timed
    @ExceptionMetered
    @Authorizer
    @ApiOperation(value = "Download output files.", notes = "Download ndjson formatted output files from the server. " +
            "This endpoint supports returning partial results when the `" + HttpHeaders.RANGE + "` header is provided. "
            +
            "<p>This endpoint will return a `" + HttpStatus.NOT_MODIFIED_304 + "` response if the `"
            + HttpHeaders.IF_MODIFIED_SINCE + "` or `" + HttpHeaders.IF_NONE_MATCH
            + "` headers are provided and match an existing file.")
    @ApiResponses({
            @ApiResponse(code = HttpStatus.OK_200, message = "File of newline-delimited JSON FHIR objects", responseHeaders = {
                    @ResponseHeader(name = HttpHeaders.ETAG, description = "SHA256 checksum of file"),
                    @ResponseHeader(name = HttpHeaders.CONTENT_LENGTH, description = "size of file (in bytes)"),
                    @ResponseHeader(name = HttpHeaders.LAST_MODIFIED, description = "last modification timestamp of file (in milliseconds since Unix epoch)")
            }),
            @ApiResponse(code = HttpStatus.PARTIAL_CONTENT_206, message = "Returning a partial byte range of file", responseHeaders = {
                    @ResponseHeader(name = HttpHeaders.ACCEPT_RANGES, description = "Accepted HTTP range request (bytes only)"),
                    @ResponseHeader(name = HttpHeaders.CONTENT_RANGE, description = "HTTP range response (e.g. bytes 1-1234/{uncompressed file size}"),
            }),
            @ApiResponse(code = HttpStatus.NOT_MODIFIED_304, message = "No newer files available"),
            @ApiResponse(code = HttpStatus.UNAUTHORIZED_401, message = "Not authorized to download file"),
            @ApiResponse(code = HttpStatus.GONE_410, message = "File has been purged"),
            @ApiResponse(code = HttpStatus.RANGE_NOT_SATISFIABLE_416, message = "Range request is invalid"),
            @ApiResponse(code = HttpStatus.INTERNAL_SERVER_ERROR_500, message = "An error occurred", response = OperationOutcome.class)
    })
    public Response downloadExportFile(@ApiParam(hidden = true) @Auth OrganizationPrincipal organizationPrincipal,
            @HeaderParam(HttpHeaders.RANGE) @ApiParam(value = "HTTP Range request for partial file download", example = "bytes=0-1234") RangeHeader rangeHeader,
            @HeaderParam(HttpHeaders.IF_NONE_MATCH) @ApiParam(value = "Download file only if provided SHA256 checksum doesn't match") Optional<String> fileChecksum,
            @HeaderParam(HttpHeaders.IF_MODIFIED_SINCE) @ApiParam(value = "Download file only if provided timestamp (milliseconds since Unix Epoch) is older than file modification timestamp", example = "1575394136") Optional<String> modifiedHeader,
            @HeaderParam(HttpHeaders.ACCEPT_ENCODING) @ApiParam(value = "Accept-Encoding header", example = "gzip") Optional<String> acceptEncoding,
            @PathParam("jobID") @ApiParam(required = true, value = "Export job ID") @NoHtml String jobID,
            @PathParam("fileID") @ApiParam(required = true, value = "NDJSON file name without extension", example = "728b270d-d7de-4143-82fe-d3ccd92cebe4-1-coverage") @NoHtml String fileID) {

        final UUID orgUUID = organizationPrincipal.getID();
        final FileManager.V3FilePointer filePointer = this.manager.getV3File(orgUUID, jobID, fileID);
        ensureFileExists(filePointer);
        final FileMetadata metadata = getFileMetadata(fileID, filePointer);
        String orgNPI;
        try {
            orgNPI = FHIRExtractors.findMatchingIdentifier(
                    client.getOrganization(orgUUID).getIdentifier(),
                    DPCIdentifierSystem.NPPES)
                .getValue();
        } catch (BaseServerResponseException | IllegalArgumentException e) {
            logger.warn("Unable to resolve NPI for organization {}", orgUUID, e);
            orgNPI = null;
        }

        // If we're provided a file checksum, verify it matches, if so, return a 304
        if (returnCachedValue(filePointer, metadata, fileChecksum, modifiedHeader)) {
            return Response.status(Response.Status.NOT_MODIFIED).build();
        }

        final Response response;

        // Process the range request and return a partial stream, but only if they
        // request bytes, ignore everything else
        boolean compressResponse = shouldGzipCompress(acceptEncoding);
        if (rangeHeader != null) {
            response = buildRangedRequest(fileID, filePointer, metadata, rangeHeader);
        } else {
            // Return a non-ranged streamed response if the requester doesn't actually send
            // the range header, or if we don't understand the range unit
            response = buildDefaultResponse(fileID, filePointer, metadata, compressResponse);
        }

        // Set the cache control headers to make sure the file isn't retained in transit
        final CacheControl cacheControl = new CacheControl();
        cacheControl.setNoCache(true);
        cacheControl.setNoStore(true);
        Response.ResponseBuilder responseBuilder = Response.fromResponse(response)
            .cacheControl(cacheControl);

        logger.info("dpcMetric=fileDownloaded, orgId={}, orgNpi={}, status={}", orgUUID, orgNPI, response.getStatus());

        return responseBuilder.build();
    }

    private Response buildDefaultResponse(String fileID, FileManager.V3FilePointer filePointer,
                                          FileMetadata metadata, boolean compressResponse) {
        FileInputStream fileInputStream;
        try {
            fileInputStream = new FileInputStream(filePointer.getFile());
        } catch (IOException e) {
            throw fileReadFailure(fileID, filePointer, e);
        }

        StreamingOutput streamingOutput = new CompressibleStreamingOutput(fileInputStream, true, compressResponse);

        Response.ResponseBuilder builder = Response
            .status(Response.Status.OK)
            .entity(streamingOutput)
            .header(HttpHeaders.ETAG, metadata.checksum())
            .header(HttpHeaders.LAST_MODIFIED, filePointer.getCreationTime().toInstant().toEpochMilli());
        if (compressResponse) {
            builder.encoding("gzip");
        }

        return builder.build();
    }

    private Response buildRangedRequest(String fileID, FileManager.V3FilePointer filePointer,
                                        FileMetadata metadata, RangeHeader range) {
        if (!range.getUnit().equals(ACCEPTED_RANGE_VALUE)) {
            throw new WebApplicationException("Only `bytes` are acceptable as ranges",
                    Response.Status.REQUESTED_RANGE_NOT_SATISFIABLE);
        }
        final long rangeStart = range.getStart() < 0 ? 0 : range.getStart();
        if (range.getEnd().isPresent() && range.getEnd().get() < rangeStart) {
            throw new WebApplicationException("Range end cannot be before begin",
                    Response.Status.REQUESTED_RANGE_NOT_SATISFIABLE);
        }
        final long fileSize = metadata.uncompressedSize();
        if (rangeStart >= fileSize) {
            return Response.status(Response.Status.REQUESTED_RANGE_NOT_SATISFIABLE)
                    .header(HttpHeaders.CONTENT_RANGE, String.format("bytes */%d", fileSize))
                    .build();
        }
        final long rangeEnd = range.getEnd()
                .map(end -> Math.min(end, fileSize - 1))
                .orElseGet(() -> rangeStart + Math.min(CHUNK_SIZE, fileSize - rangeStart) - 1);
        final long len = rangeEnd - rangeStart + 1;

        // We need to get an uncompressed input stream, then move our cursor to the offset we want. We can't use a
        // RandomAccessFile because our file is more than likely compressed.
        try {
            InputStream uncompressedInputStream = filePointer.getUncompressedInputStream();

            // Build a new stream that starts at the beginning of our range and ends at the
            // end
            uncompressedInputStream.skipNBytes(rangeStart);
            BoundedInputStream boundedInputStream = BoundedInputStream.builder()
                    .setInputStream(uncompressedInputStream)
                    .setMaxCount(len)
                    .get();

            // The default DropWizard behavior is to not gzip compress responses when a range is requested, so we're
            // duplicating that here and we only create non-zipped responses.
            StreamingOutput streamingOutput = new CompressibleStreamingOutput(boundedInputStream, false, false);

            final String responseRange = String.format("bytes %d-%d/%d", rangeStart, rangeEnd, fileSize);
            return Response
                .status(Response.Status.PARTIAL_CONTENT)
                .entity(streamingOutput)
                .header(HttpHeaders.ACCEPT_RANGES, ACCEPTED_RANGE_VALUE)
                .header(HttpHeaders.CONTENT_RANGE, responseRange)
                // Set the X-Content-Length header, so we can manually override what Jersey does
                .header(X_CONTENT_LENGTH, len)
                .build();
        } catch (IOException e) {
            throw fileReadFailure(fileID, filePointer, e);
        }
    }

    private FileMetadata getFileMetadata(String fileID, FileManager.V3FilePointer filePointer) {
        final java.nio.file.Path path = filePointer.getFile().toPath().toAbsolutePath().normalize();
        final FileVersion version = new FileVersion(path, filePointer.getFileSize(),
                filePointer.getLastModifiedTime(), filePointer.getFileKey());
        return fileMetadata.get(version, key -> readFileMetadata(fileID, filePointer, key));
    }

    private FileMetadata readFileMetadata(String fileID, FileManager.V3FilePointer filePointer, FileVersion version) {
        final SHA256.Digest digest = new SHA256.Digest();
        try {
            final long uncompressedSize;
            try (InputStream stream = filePointer.getUncompressedInputStream();
                 DigestInputStream input = new DigestInputStream(stream, digest)) {
                uncompressedSize = input.transferTo(OutputStream.nullOutputStream());
            }
            final BasicFileAttributes attributes = Files.readAttributes(version.path(), BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            final FileVersion current = new FileVersion(version.path(), attributes.size(),
                    attributes.lastModifiedTime(), attributes.fileKey());
            if (!attributes.isRegularFile() || !version.equals(current)) {
                throw new IOException("Export file changed while reading metadata");
            }
            return new FileMetadata(Hex.toHexString(digest.digest()), uncompressedSize);
        } catch (IOException e) {
            logger.error("Unable to read export file metadata {}", version.path(), e);
            throw fileReadFailure(fileID, filePointer, e);
        }
    }

    // Try to distinguish between whether the file isn't there, or whether it's there and we just can't read it
    private WebApplicationException fileReadFailure(String fileID, FileManager.V3FilePointer filePointer, IOException cause) {
        final Response.Status status = Files.notExists(filePointer.getFile().toPath(), LinkOption.NOFOLLOW_LINKS)
                ? Response.Status.GONE : Response.Status.INTERNAL_SERVER_ERROR;
        return new WebApplicationException(String.format("Unable to open file `%s`.", fileID), cause, status);
    }

    private void ensureFileExists(FileManager.V3FilePointer filePointer) {
        if (Files.notExists(filePointer.getFile().toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new WebApplicationException("Export file has been purged", Response.Status.GONE);
        }
    }

    @SuppressWarnings("OptionalUsedAsFieldOrParameterType")
    private boolean returnCachedValue(FileManager.V3FilePointer filePointer, FileMetadata metadata,
            Optional<String> checksum, Optional<String> modifiedSince) {
        // If we're provided a file checksum, verify it matches, if so, return a 304
        if (checksum.isPresent() && checksum.get().equals(metadata.checksum())) {
            return true;
        }

        if (modifiedSince.isPresent()) {
            // Try to parse out the OffsetDateTime value
            final OffsetDateTime modifiedValue;
            try {
                modifiedValue = Instant.ofEpochMilli(Long.parseLong(modifiedSince.get())).atOffset(ZoneOffset.UTC);
            } catch (DateTimeParseException | NumberFormatException e) {
                logger.error("Unable to parse modified timestamp", e);
                return false;
            }
            // Verify that the creation timestamp is not after the value of the modified
            // header
            return !filePointer.getCreationTime().truncatedTo(ChronoUnit.MILLIS)
                    .isAfter(modifiedValue.truncatedTo(ChronoUnit.MILLIS));
        }
        return false;
    }

    // True if we should gzip our response, false otherwise
    @SuppressWarnings("OptionalUsedAsFieldOrParameterType")
    private boolean shouldGzipCompress(Optional<String> acceptEncoding) {
        return (acceptEncoding.isPresent()) && (acceptEncoding.get().toLowerCase().contains(GzipUtil.GZIP));
    }

    public record FileVersion(java.nio.file.Path path, long compressedSize, FileTime lastModified, Object fileKey) {
    }

    public record FileMetadata(String checksum, long uncompressedSize) {
    }
}
