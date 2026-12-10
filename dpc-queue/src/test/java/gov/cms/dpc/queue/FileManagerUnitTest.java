package gov.cms.dpc.queue;

import gov.cms.dpc.common.utils.GzipUtil;
import gov.cms.dpc.queue.models.JobQueueBatch;
import gov.cms.dpc.queue.models.JobQueueBatchFile;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.apache.commons.io.FileUtils;
import org.bouncycastle.util.encoders.Hex;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FileManagerUnitTest {
	private final String exportPath = "/tmp";
	private final String oneEcosystemExportPath = exportPath + "/oneecosystem-data";
	private final String fileId = "fileId";
	private final UUID organizationID = UUID.randomUUID();
	private final UUID batchID = UUID.randomUUID();
	private final IJobQueue queue = mock(IJobQueue.class);

	@Test
	void getsCompressedFile() {
		String fileName = "fileName";
		JobQueueBatch batch = mock(JobQueueBatch.class);
		JobQueueBatchFile batchFile = mock(JobQueueBatchFile.class);

		when(queue.getJobBatchFile(organizationID, fileId)).thenReturn(Optional.of(batchFile));
		when(queue.getBatch(batchID)).thenReturn(Optional.of(batch));
		when(batchFile.getBatchID()).thenReturn(batchID);
		when(batchFile.getFileName()).thenReturn(fileName);
		when(batchFile.getChecksum()).thenReturn(new byte[] {1, 2, 3});
		when(batch.getStartTime()).thenReturn(Optional.of(OffsetDateTime.now()));

		FileManager fileManager = new FileManager(exportPath, oneEcosystemExportPath, queue);
		Path path = Paths.get(String.format("%s/%s.ndjson.gz", exportPath, fileName));

		try (MockedStatic<Files> mockedFiles = mockStatic(Files.class)) {
			mockedFiles.when(() -> Files.exists(path)).thenReturn(true);
			FileManager.FilePointer filePointer = fileManager.getFile(organizationID, fileId);
			assertEquals(fileName + ".ndjson.gz", filePointer.getFile().getName());
			assertTrue(filePointer.isCompressed());
		}
	}

	@Test
	void getsUnCompressedFile() {
		String fileName = "fileName";
		JobQueueBatch batch = mock(JobQueueBatch.class);
		JobQueueBatchFile batchFile = mock(JobQueueBatchFile.class);

		when(queue.getJobBatchFile(organizationID, fileId)).thenReturn(Optional.of(batchFile));
		when(queue.getBatch(batchID)).thenReturn(Optional.of(batch));
		when(batchFile.getBatchID()).thenReturn(batchID);
		when(batchFile.getFileName()).thenReturn(fileName);
		when(batchFile.getChecksum()).thenReturn(new byte[] {1, 2, 3});
		when(batch.getStartTime()).thenReturn(Optional.of(OffsetDateTime.now()));

		FileManager fileManager = new FileManager(exportPath, oneEcosystemExportPath, queue);
		Path path = Paths.get(String.format("%s/%s.ndjson", exportPath, fileName));

		try (MockedStatic<Files> mockedFiles = mockStatic(Files.class)) {
			mockedFiles.when(() -> Files.exists(path)).thenReturn(true);
			FileManager.FilePointer filePointer = fileManager.getFile(organizationID, fileId);
			assertEquals(fileName + ".ndjson", filePointer.getFile().getName());
			assertFalse(filePointer.isCompressed());
		}
	}

	@Test
	void r4ReadsGzipFileFromJobDirectory(@TempDir Path directory) throws Exception {
		String fileName = "fileName";
		String content = "test data";
		UUID jobID = UUID.randomUUID();
		Path jobDirectory = Files.createDirectory(directory.resolve(jobID.toString()));
		Path path = jobDirectory.resolve(fileName + ".ndjson");
		Files.write(path, GzipUtil.compress(content));
		Path legacyDirectory = Files.createDirectory(directory.resolve("legacy"));
		Files.write(legacyDirectory.resolve(fileName + ".ndjson"), GzipUtil.compress("wrong root"));
		Instant modified = Instant.now().minusSeconds(3 * 24 * 60 * 60);
		Files.setLastModifiedTime(path, FileTime.from(modified));
		stubV3Job(jobID);

		FileManager fileManager = new FileManager(directory.resolve("legacy").toString(), directory.toString(), queue);
		FileManager.FilePointer filePointer = fileManager.getV3File(organizationID, jobID.toString(), fileName);
		assertEquals(path.toFile(), filePointer.getFile());
		assertTrue(filePointer.isCompressed());
		assertEquals(Files.size(path), filePointer.getFileSize());
		assertEquals(jobID, filePointer.getJobID());
		assertEquals(Files.getLastModifiedTime(path).toInstant().atOffset(ZoneOffset.UTC), filePointer.getCreationTime());
		assertEquals(Hex.toHexString(MessageDigest.getInstance("SHA-256")
			.digest(content.getBytes(StandardCharsets.UTF_8))), filePointer.getChecksum());
		try (InputStream stream = filePointer.getUncompressedInputStream()) {
			assertEquals(content, new String(stream.readAllBytes(), StandardCharsets.UTF_8));
		}
	}

	@Test
	void r4RejectsOtherJobsAndUnsafeFiles(@TempDir Path directory) throws IOException {
		UUID jobID = UUID.randomUUID();
		String jobId = jobID.toString();
		UUID otherOrganization = UUID.randomUUID();
		String otherJobId = UUID.randomUUID().toString();
		Path jobDirectory = Files.createDirectory(directory.resolve(jobId));
		Files.write(jobDirectory.resolve("file.ndjson"), GzipUtil.compress("test"));
		Path legacyDirectory = Files.createDirectory(directory.resolve("legacy"));
		Files.write(legacyDirectory.resolve("legacy.ndjson"), GzipUtil.compress("legacy"));
		FileManager fileManager = new FileManager(directory.resolve("legacy").toString(), directory.toString(), queue);
		stubV3Job(jobID);

		assertEquals(Response.Status.NOT_FOUND.getStatusCode(), assertThrows(WebApplicationException.class,
			() -> fileManager.getV3File(otherOrganization, jobId, "file")).getResponse().getStatus());
		assertEquals(Response.Status.NOT_FOUND.getStatusCode(), assertThrows(WebApplicationException.class,
			() -> fileManager.getV3File(organizationID, otherJobId, "file")).getResponse().getStatus());
		assertEquals(Response.Status.NOT_FOUND.getStatusCode(), assertThrows(WebApplicationException.class,
			() -> fileManager.getV3File(organizationID, jobId, "../file")).getResponse().getStatus());
		assertEquals(Response.Status.GONE.getStatusCode(), assertThrows(WebApplicationException.class,
			() -> fileManager.getV3File(organizationID, jobId, "missing")).getResponse().getStatus());
		assertEquals(Response.Status.GONE.getStatusCode(), assertThrows(WebApplicationException.class,
			() -> fileManager.getV3File(organizationID, jobId, "legacy")).getResponse().getStatus());
		assertEquals(Response.Status.NOT_FOUND.getStatusCode(), assertThrows(WebApplicationException.class,
			() -> fileManager.getV3File(organizationID, "not-a-uuid", "file")).getResponse().getStatus());
	}

	@Test
	void r4ReturnsGoneForMissingJobDirectory(@TempDir Path directory) {
		UUID jobID = UUID.randomUUID();
		String jobId = jobID.toString();
		stubV3Job(jobID);
		FileManager fileManager = new FileManager(directory.resolve("legacy").toString(), directory.toString(), queue);

		assertEquals(Response.Status.GONE.getStatusCode(), assertThrows(WebApplicationException.class,
			() -> fileManager.getV3File(organizationID, jobId, "file")).getResponse().getStatus());
	}

	@Test
	void r4DoesNotTreatInvalidFileContentsAsPurge(@TempDir Path directory) throws IOException {
		UUID jobID = UUID.randomUUID();
		String jobId = jobID.toString();
		Path jobDirectory = Files.createDirectory(directory.resolve(jobId));
		Files.writeString(jobDirectory.resolve("corrupt.ndjson"), "not gzip");
		Files.createDirectory(jobDirectory.resolve("notAFile.ndjson"));
		stubV3Job(jobID);
		FileManager fileManager = new FileManager(directory.resolve("legacy").toString(), directory.toString(), queue);

		assertEquals(Response.Status.INTERNAL_SERVER_ERROR.getStatusCode(), assertThrows(WebApplicationException.class,
			() -> fileManager.getV3File(organizationID, jobId, "corrupt")).getResponse().getStatus());
		assertEquals(Response.Status.NOT_FOUND.getStatusCode(), assertThrows(WebApplicationException.class,
			() -> fileManager.getV3File(organizationID, jobId, "notAFile")).getResponse().getStatus());
	}

	private void stubV3Job(UUID jobID) {
		JobQueueBatch batch = mock(JobQueueBatch.class);
		when(batch.getOrgID()).thenReturn(organizationID);
		when(batch.isV3()).thenReturn(true);
		when(queue.getJobBatches(jobID)).thenReturn(List.of(batch));
	}

	@Test
	void handlesMissingBatchFile() {
		when(queue.getJobBatchFile(organizationID, fileId)).thenReturn(Optional.empty());
		FileManager fileManager = new FileManager(exportPath, oneEcosystemExportPath, queue);
		WebApplicationException e = assertThrows(WebApplicationException.class, () -> fileManager.getFile(organizationID, fileId));
		assertEquals(Response.Status.NOT_FOUND.getStatusCode(), e.getResponse().getStatus());
	}

	@Test
	void handlesMissingBatch() {
		JobQueueBatchFile batchFile = mock(JobQueueBatchFile.class);

		when(queue.getJobBatchFile(organizationID, fileId)).thenReturn(Optional.of(batchFile));
		when(queue.getBatch(batchID)).thenReturn(Optional.empty());

		FileManager fileManager = new FileManager(exportPath, oneEcosystemExportPath, queue);
		WebApplicationException e = assertThrows(WebApplicationException.class, () -> fileManager.getFile(organizationID, fileId));
		assertEquals(Response.Status.NOT_FOUND.getStatusCode(), e.getResponse().getStatus());
	}

	@Test
	void handlesMissingFile() {
		String fileName = "fileName";
		JobQueueBatch batch = mock(JobQueueBatch.class);
		JobQueueBatchFile batchFile = mock(JobQueueBatchFile.class);

		when(queue.getBatch(batchID)).thenReturn(Optional.of(batch));
		when(batchFile.getFileName()).thenReturn(fileName);
		when(batchFile.getBatchID()).thenReturn(batchID);

		FileManager fileManager = new FileManager(exportPath, oneEcosystemExportPath, queue);
		WebApplicationException e = assertThrows(WebApplicationException.class, () -> fileManager.getFile(batchFile));
		assertEquals(Response.Status.INTERNAL_SERVER_ERROR.getStatusCode(), e.getResponse().getStatus());
	}

	@Test
	void filePointerGetters() {
		String checksum = "checksum";
		int fileSize = 1024;
		UUID jobID = UUID.randomUUID();
		OffsetDateTime creationTime = OffsetDateTime.now();
		File file = mock(File.class);
		boolean compressed = false;

		FileManager.FilePointer filePointer = new  FileManager.FilePointer(
			checksum,
			fileSize,
			jobID,
			creationTime,
			file,
			compressed
		);

		assertEquals(checksum, filePointer.getChecksum());
		assertEquals(fileSize, filePointer.getFileSize());
		assertEquals(jobID, filePointer.getJobID());
		assertEquals(creationTime, filePointer.getCreationTime());
		assertEquals(file, filePointer.getFile());
		assertEquals(compressed, filePointer.isCompressed());
	}

	@Test
	void filePointerGetsUncompressedStreamFromUncompressedFile() throws IOException {
		String testData = "test data";

		String checksum = "checksum";
		int fileSize = 1024;
		UUID jobID = UUID.randomUUID();
		OffsetDateTime creationTime = OffsetDateTime.now();
		boolean compressed = false;

		File tempPath = FileUtils.getTempDirectory();
		File file = File.createTempFile("test", ".ndjson", tempPath);
		FileUtils.write(file, testData, StandardCharsets.UTF_8);

		FileManager.FilePointer filePointer = new  FileManager.FilePointer(
			checksum,
			fileSize,
			jobID,
			creationTime,
			file,
			compressed
		);

		InputStream inputStream = filePointer.getUncompressedInputStream();
		assertEquals(testData, new String(inputStream.readAllBytes(), StandardCharsets.UTF_8));
	}

	@Test
	void filePointerGetsUncompressedStreamFromCompressedFile() throws IOException {
		String testData = "test data";

		String checksum = "checksum";
		int fileSize = 1024;
		UUID jobID = UUID.randomUUID();
		OffsetDateTime creationTime = OffsetDateTime.now();
		boolean compressed = true;

		File tempPath = FileUtils.getTempDirectory();
		File file = File.createTempFile("test", ".ndjson.gz", tempPath);
		FileUtils.writeByteArrayToFile(file, GzipUtil.compress(testData));

		FileManager.FilePointer filePointer = new  FileManager.FilePointer(
			checksum,
			fileSize,
			jobID,
			creationTime,
			file,
			compressed
		);

		InputStream inputStream = filePointer.getUncompressedInputStream();
		assertEquals(testData, new String(inputStream.readAllBytes(), StandardCharsets.UTF_8));
	}
}
