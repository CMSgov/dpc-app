package gov.cms.dpc.queue;

import gov.cms.dpc.common.annotations.ExportPath;
import gov.cms.dpc.common.annotations.OneEcosystemExportPath;
import gov.cms.dpc.queue.models.JobQueueBatch;
import gov.cms.dpc.queue.models.JobQueueBatchFile;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.bouncycastle.util.encoders.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.zip.GZIPInputStream;

public class FileManager {

    private static final Logger logger = LoggerFactory.getLogger(FileManager.class);

    private final String fileLocation;
    private final String oneEcosystemFileLocation;
    private final IJobQueue jobQueue;

    @Inject
    public FileManager(@ExportPath String fileLocation, @OneEcosystemExportPath String oneEcosystemFileLocation,
                       IJobQueue jobQueue) {
        this.fileLocation = fileLocation;
        this.oneEcosystemFileLocation = oneEcosystemFileLocation;
        this.jobQueue = jobQueue;
    }

    // TODO: Remove once we get rid of /v1
    // v1 files are named *.ndjson.gz and are compressed
    public FilePointer getFile(UUID organizationID, String fileID) {
        return getFile(organizationID, fileID, false);
    }

    // v3 files are named *.ndjson, but are always gzip compressed (despite not having a .gz file extension)
    public V3FilePointer getV3File(UUID organizationID, String jobID, String fileID) {
        // Make sure they didn't get cute with the file name
        if (fileID.isBlank() || !Paths.get(fileID).getFileName().toString().equals(fileID)
                || fileID.equals(".") || fileID.equals("..") || fileID.contains("\\")) {
            throw new WebApplicationException("Invalid file name", Response.Status.NOT_FOUND);
        }
        final Path directory = getV3JobDirectory(organizationID, jobID);
        final Path path = directory.resolve(fileID + ".ndjson");
        final BasicFileAttributes attributes = getV3Attributes(path);
        if (!attributes.isRegularFile()) {
            throw new WebApplicationException("Cannot find file", Response.Status.NOT_FOUND);
        }

        return new V3FilePointer(path, UUID.fromString(jobID), attributes);
    }

    public V3FilePointer getHardcodedV3File() {
        final String jobId = "135596";
        final String fileId = "367e3f34-5056-4b61-b381-89465900c819";
        Path directory = Paths.get(oneEcosystemFileLocation).resolve(jobId):
        final Path path = directory.resolve(fileId + ".ndjson");
        final BasicFileAttributes attributes = getV3Attributes(path);
//        final Path path = Path.of("/app/oneecosystem-data/dpc/135596", "367e3f34-5056-4b61-b381-89465900c819.ndjson");
        return new V3FilePointer(path, UUID.fromString("135596"), attributes);
    }


    private Path getV3JobDirectory(UUID organizationID, String jobID) {
        final UUID jobUUID;
        try {
            jobUUID = UUID.fromString(jobID);
        } catch (IllegalArgumentException e) {
            throw new WebApplicationException("Invalid job ID", Response.Status.NOT_FOUND);
        }
        final JobQueueBatch batch = jobQueue.getJobBatches(jobUUID).stream().findFirst()
                .orElseThrow(() -> new WebApplicationException("Cannot find job", Response.Status.NOT_FOUND));
        if (!organizationID.equals(batch.getOrgID()) || Boolean.FALSE.equals(batch.isV3())) {
            throw new WebApplicationException("Cannot find job", Response.Status.NOT_FOUND);
        }
        final Path directory = Paths.get(oneEcosystemFileLocation).resolve(jobUUID.toString());
        if (!getV3Attributes(directory).isDirectory()) {
            throw new WebApplicationException("Cannot find export directory", Response.Status.NOT_FOUND);
        }
        return directory;
    }

    private BasicFileAttributes getV3Attributes(Path path) {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            throw new WebApplicationException("Export file has been purged", e, Response.Status.GONE);
        } catch (IOException e) {
            logger.error("Unable to read export path {}", path, e);
            throw new WebApplicationException("Cannot read export path", e, Response.Status.INTERNAL_SERVER_ERROR);
        }
    }

    private FilePointer getFile(UUID organizationID, String fileID, boolean ndjsonIsCompressed) {
        final JobQueueBatchFile batchFile = this.jobQueue.getJobBatchFile(organizationID, fileID)
                .orElseThrow(() -> new WebApplicationException("Cannot find file", Response.Status.NOT_FOUND));

        return getFile(batchFile, ndjsonIsCompressed);
    }

    public FilePointer getFile(JobQueueBatchFile batchFile) {
        return getFile(batchFile, false);
    }

    private FilePointer getFile(JobQueueBatchFile batchFile, boolean ndjsonIsCompressed) {
        final JobQueueBatch jobQueueBatch = this.jobQueue.getBatch(batchFile.getBatchID())
            .orElseThrow(() -> new WebApplicationException("Cannot export job for file", Response.Status.NOT_FOUND));

        // File might be compressed or not
        final Path compressedPath = Paths.get(String.format("%s/%s.ndjson.gz", fileLocation, batchFile.getFileName()));
        final Path nonCompressedPath = Paths.get(String.format("%s/%s.ndjson", fileLocation, batchFile.getFileName()));

        Path path;
        boolean compressed;
        if (Files.exists(compressedPath)) {
            path = compressedPath;
            compressed = true;
        } else if(Files.exists(nonCompressedPath)) {
            path = nonCompressedPath;
            compressed = ndjsonIsCompressed;
        } else {
            logger.error("Unable to find compressed or non-compressed file: {}", batchFile.getFileName());
            throw new WebApplicationException("Cannot find file", Response.Status.INTERNAL_SERVER_ERROR);
        }
        logger.debug("Streaming file {}", path);

        return new FilePointer(Hex.toHexString(batchFile.getChecksum()),
            batchFile.getFileLength(),
            batchFile.getJobID(),
            jobQueueBatch.getStartTime().orElseThrow(() -> new IllegalStateException("Cannot find start time of completed job")),
            new File(path.toString()),
            compressed);
    }

    public static class V3FilePointer {

        private final Path path;
        private final UUID jobID;
        private final BasicFileAttributes attributes;

        public V3FilePointer(Path path, UUID jobID, BasicFileAttributes attributes) {
            this.path = path;
            this.jobID = jobID;
            this.attributes = attributes;
        }

        public File getFile() {
            return path.toFile();
        }

        public long getFileSize() {
            return attributes.size();
        }

        public UUID getJobID() {
            return jobID;
        }

        public OffsetDateTime getCreationTime() {
            return attributes.lastModifiedTime().toInstant().atOffset(ZoneOffset.UTC);
        }

        public Object getFileKey() {
            return attributes.fileKey();
        }

        public FileTime getLastModifiedTime() {
            return attributes.lastModifiedTime();
        }

        public InputStream getUncompressedInputStream() throws IOException {
            final InputStream fileStream = Files.newInputStream(path);
            try {
                return new GZIPInputStream(fileStream);
            } catch (IOException e) {
                try {
                    fileStream.close();
                } catch (IOException closeError) {
                    e.addSuppressed(closeError);
                }
                throw e;
            }
        }
    }

    public static class FilePointer {

        private final String checksum;
        private final long fileSize;
        private final UUID jobID;
        private final OffsetDateTime creationTime;
        private final File file;
        private final boolean compressed;

        public FilePointer(String checksum, long fileSize, UUID jobID, OffsetDateTime creationTime, File file, boolean compressed) {
            this.checksum = checksum;
            this.fileSize = fileSize;
            this.jobID = jobID;
            this.creationTime = creationTime;
            this.file = file;
            this.compressed = compressed;
        }

        public String getChecksum() {
            return checksum;
        }

        public long getFileSize() {
            return fileSize;
        }

        public UUID getJobID() {
            return jobID;
        }

        public OffsetDateTime getCreationTime() {
            return creationTime;
        }

        public File getFile() {
            return file;
        }

        public boolean isCompressed() { return compressed; }

        public InputStream getUncompressedInputStream() throws IOException {
            if (compressed) {
                return new GZIPInputStream(new FileInputStream(file));
            } else {
                return new FileInputStream(file);
            }
        }
    }
}
