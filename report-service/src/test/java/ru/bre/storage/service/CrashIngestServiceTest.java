package ru.bre.storage.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.mock.web.MockMultipartHttpServletRequest;
import ru.bre.storage.exception.CrashArtifactTooLargeException;
import ru.bre.storage.exception.CrashIngestRejectedException;
import ru.bre.storage.exception.ReportException;
import ru.bre.storage.model.CrashReport;
import ru.bre.storage.repository.CrashReportRepository;
import ru.bre.storage.util.MessagePackFixture;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CrashIngestServiceTest {

    private static final String PROJECT_ID = "1";
    private static final String GUID = "2b0c1b43-7bdf-4d9f-a3c4-6d4a0b9c3f11";
    private static final String SESSION_ID = "eaa55e3a-cad1-4da8-821d-aed33c44bc82";
    private static final String DUMP_SHA256 = sha256Hex("dump-bytes");

    @Mock
    private CrashReportRepository repository;

    @Mock
    private ReportService reportService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AtomicReference<String> sentSubject = new AtomicReference<>();
    private final AtomicReference<String> sentText = new AtomicReference<>();
    private final Map<String, byte[]> sentAttachments = new LinkedHashMap<>();

    private CrashIngestService service;

    @BeforeEach
    void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);
        service = new CrashIngestService(repository, reportService, objectMapper, 1024, 1024, 2048);
        doAnswer(invocation -> {
            sentSubject.set(invocation.getArgument(0));
            sentText.set(invocation.getArgument(1));
            List<ReportService.EmailAttachment> attachments = invocation.getArgument(2);
            sentAttachments.clear();
            for (ReportService.EmailAttachment attachment : attachments) {
                sentAttachments.put(attachment.name(), Files.readAllBytes(attachment.file().toPath()));
            }
            return null;
        }).when(reportService).sendEmail(anyString(), anyString(), anyList());
    }

    @Test
    void testAcceptsMinidumpAndEmailsDumpLogAndMetadata() throws Exception {
        when(repository.insertIfAbsent(anyString(), eq(PROJECT_ID), eq(GUID), eq(DUMP_SHA256),
                eq("playtest-0.3.0"), eq(SESSION_ID), anyString(), anyString())).thenReturn(1);

        CrashIngestService.IngestResult result = service.acceptMinidump(PROJECT_ID, requestWithSentryTags());

        assertEquals(CrashIngestService.IngestResult.STORED, result);
        assertTrue(sentSubject.get().contains("report="));
        assertTrue(sentSubject.get().contains("build=playtest-0.3.0"));
        assertTrue(sentSubject.get().contains("session=" + SESSION_ID));
        assertTrue(sentText.get().contains("Crashpad GUID: " + GUID));
        assertTrue(sentText.get().contains("Session ID: " + SESSION_ID));
        assertEquals(3, sentAttachments.size());
        assertArrayEquals("dump-bytes".getBytes(StandardCharsets.UTF_8), sentAttachments.get(GUID + ".dmp"));
        assertArrayEquals("log-bytes".getBytes(StandardCharsets.UTF_8), sentAttachments.get("godot.log"));

        JsonNode metadata = objectMapper.readTree(sentAttachments.get("crash-metadata.json"));
        assertEquals(GUID, metadata.path("fields").path("guid").asText());
        assertEquals(2, metadata.path("files").size());
        verify(repository).markEmailSent(anyString());
    }

    @Test
    void testExtractsTagsFromFlatFields() {
        when(repository.insertIfAbsent(anyString(), eq(PROJECT_ID), eq(GUID), eq(DUMP_SHA256),
                eq("build-flat"), eq("session-flat"), anyString(), anyString())).thenReturn(1);

        MockMultipartHttpServletRequest request = new MockMultipartHttpServletRequest();
        request.addFile(dump());
        request.addParameter("guid", GUID);
        request.addParameter("build_id", "build-flat");
        request.addParameter("session_id", "session-flat");

        assertEquals(CrashIngestService.IngestResult.STORED, service.acceptMinidump(PROJECT_ID, request));
        assertTrue(sentSubject.get().contains("build=build-flat"));
        assertTrue(sentSubject.get().contains("session=session-flat"));
    }

    @Test
    void testExtractsTagsFromSentryEventAttachment() {
        MockMultipartHttpServletRequest request = new MockMultipartHttpServletRequest();
        request.addFile(dump());
        request.addFile(new MockMultipartFile(CrashIngestService.SENTRY_EVENT_PART,
                CrashIngestService.SENTRY_EVENT_PART, MediaType.APPLICATION_OCTET_STREAM_VALUE,
                MessagePackFixture.eventWithTags(Map.of("build_id", "mp-build", "session_id", "mp-session"))));
        request.addParameter("guid", GUID);
        when(repository.insertIfAbsent(anyString(), eq(PROJECT_ID), eq(GUID), eq(DUMP_SHA256), eq("mp-build"),
                eq("mp-session"), anyString(), anyString())).thenReturn(1);

        assertEquals(CrashIngestService.IngestResult.STORED, service.acceptMinidump(PROJECT_ID, request));
        assertTrue(sentSubject.get().contains("build=mp-build"));
        assertTrue(sentSubject.get().contains("session=mp-session"));
    }

    @Test
    void testBrokenSentryEventAttachmentStillStoresReport() {
        MockMultipartHttpServletRequest request = new MockMultipartHttpServletRequest();
        request.addFile(dump());
        request.addFile(new MockMultipartFile(CrashIngestService.SENTRY_EVENT_PART,
                CrashIngestService.SENTRY_EVENT_PART, MediaType.APPLICATION_OCTET_STREAM_VALUE,
                "not-msgpack".getBytes(StandardCharsets.UTF_8)));
        request.addParameter("guid", GUID);
        when(repository.insertIfAbsent(anyString(), eq(PROJECT_ID), eq(GUID), eq(DUMP_SHA256), isNull(), isNull(),
                anyString(), anyString())).thenReturn(1);

        assertEquals(CrashIngestService.IngestResult.STORED, service.acceptMinidump(PROJECT_ID, request));
        assertFalse(sentSubject.get().contains("build="));
        assertEquals(3, sentAttachments.size());
    }

    @Test
    void testSameDumpIsNotEmailedRegardlessOfGuid() {
        when(repository.findByProjectIdAndDumpSha256(PROJECT_ID, DUMP_SHA256))
                .thenReturn(Optional.of(report(Instant.now())));

        assertEquals(CrashIngestService.IngestResult.DUPLICATE,
                service.acceptMinidump(PROJECT_ID, requestWithSentryTags("another-client-guid")));

        verify(repository, never()).insertIfAbsent(anyString(), anyString(), any(), any(), any(), any(),
                anyString(), anyString());
        verifyNoInteractions(reportService);
    }

    @Test
    void testDifferentCrashesOfSameClientCreateTwoReports() {
        when(repository.insertIfAbsent(anyString(), eq(PROJECT_ID), eq(GUID), any(), any(), any(),
                anyString(), anyString())).thenReturn(1);

        service.acceptMinidump(PROJECT_ID, requestWithDump(GUID, "first-crash-dump"));
        service.acceptMinidump(PROJECT_ID, requestWithDump(GUID, "second-crash-dump"));

        ArgumentCaptor<String> shaCaptor = ArgumentCaptor.forClass(String.class);
        verify(repository, times(2)).insertIfAbsent(anyString(), eq(PROJECT_ID), eq(GUID), shaCaptor.capture(),
                any(), any(), anyString(), anyString());
        assertEquals(2, new HashSet<>(shaCaptor.getAllValues()).size());
        verify(reportService, times(2)).sendEmail(anyString(), anyString(), anyList());
    }

    @Test
    void testRedeliversEmailForStoredButUnsentReport() {
        CrashReport pending = report(null);
        when(repository.findByProjectIdAndDumpSha256(PROJECT_ID, DUMP_SHA256)).thenReturn(Optional.of(pending));
        when(repository.insertIfAbsent(anyString(), eq(PROJECT_ID), eq(GUID), eq(DUMP_SHA256), any(), any(),
                anyString(), anyString())).thenReturn(0);

        assertEquals(CrashIngestService.IngestResult.REDELIVERED,
                service.acceptMinidump(PROJECT_ID, requestWithSentryTags()));

        assertEquals(pending.getEmailSubject(), sentSubject.get());
        verify(repository).markEmailSent(pending.getReportId().toString());
    }

    @Test
    void testSmtpFailureLeavesReportForRetry() {
        when(repository.insertIfAbsent(anyString(), eq(PROJECT_ID), eq(GUID), eq(DUMP_SHA256), any(), any(),
                anyString(), anyString())).thenReturn(1);
        doThrow(new ReportException(new IllegalStateException("smtp down")))
                .when(reportService).sendEmail(anyString(), anyString(), anyList());

        assertThrows(ReportException.class, () -> service.acceptMinidump(PROJECT_ID, requestWithSentryTags()));

        verify(repository, never()).markEmailSent(anyString());
    }

    @Test
    void testRejectsMinidumpWithoutDumpPart() {
        MockMultipartHttpServletRequest request = new MockMultipartHttpServletRequest();
        request.addParameter("guid", GUID);

        assertThrows(CrashIngestRejectedException.class, () -> service.acceptMinidump(PROJECT_ID, request));
        verifyNoInteractions(repository, reportService);
    }

    @Test
    void testRejectsOversizedMinidump() {
        MockMultipartHttpServletRequest request = new MockMultipartHttpServletRequest();
        request.addFile(new MockMultipartFile("upload_file_minidump", "big.dmp",
                MediaType.APPLICATION_OCTET_STREAM_VALUE, new byte[2048]));

        assertThrows(CrashArtifactTooLargeException.class, () -> service.acceptMinidump(PROJECT_ID, request));
        verifyNoInteractions(repository, reportService);
    }

    @Test
    void testEnvelopeIsEmailedRaw() {
        byte[] body = "{\"event_id\":\"abc123\"}\n{\"type\":\"event\"}\n".getBytes(StandardCharsets.UTF_8);

        service.acceptEnvelope(PROJECT_ID, body);

        assertTrue(sentSubject.get().contains("event=abc123"));
        assertArrayEquals(body, sentAttachments.get("envelope-abc123.txt"));
        verifyNoInteractions(repository);
    }

    @Test
    void testSessionEnvelopeIsNotEmailed() {
        byte[] body = "{\"event_id\":\"abc123\"}\n{\"type\":\"session\"}\n{\"sid\":\"x\"}\n"
                .getBytes(StandardCharsets.UTF_8);

        service.acceptEnvelope(PROJECT_ID, body);

        verifyNoInteractions(reportService);
    }

    private MockMultipartHttpServletRequest requestWithSentryTags() {
        return requestWithSentryTags(GUID);
    }

    private MockMultipartHttpServletRequest requestWithSentryTags(String guid) {
        MockMultipartHttpServletRequest request = new MockMultipartHttpServletRequest();
        request.addFile(dump());
        request.addFile(new MockMultipartFile("attachment0", "godot.log",
                MediaType.TEXT_PLAIN_VALUE, "log-bytes".getBytes(StandardCharsets.UTF_8)));
        request.addParameter("guid", guid);
        request.addParameter("sentry",
                "{\"tags\":{\"build_id\":\"playtest-0.3.0\",\"session_id\":\"" + SESSION_ID + "\"}}");
        return request;
    }

    private MockMultipartHttpServletRequest requestWithDump(String guid, String dumpContent) {
        MockMultipartHttpServletRequest request = new MockMultipartHttpServletRequest();
        request.addFile(new MockMultipartFile(CrashIngestService.MINIDUMP_PART, "crash.dmp",
                MediaType.APPLICATION_OCTET_STREAM_VALUE, dumpContent.getBytes(StandardCharsets.UTF_8)));
        request.addParameter("guid", guid);
        return request;
    }

    private MockMultipartFile dump() {
        return new MockMultipartFile(CrashIngestService.MINIDUMP_PART, "crash.dmp",
                MediaType.APPLICATION_OCTET_STREAM_VALUE, "dump-bytes".getBytes(StandardCharsets.UTF_8));
    }

    private CrashReport report(Instant emailSentAt) {
        CrashReport report = new CrashReport();
        report.setReportId(UUID.randomUUID());
        report.setProjectId(PROJECT_ID);
        report.setCrashpadGuid(GUID);
        report.setDumpSha256(DUMP_SHA256);
        report.setReceivedAt(Instant.now());
        report.setEmailSubject("[crash] !mrak report=" + report.getReportId());
        report.setEmailSentAt(emailSentAt);
        return report;
    }

    private static String sha256Hex(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0x0f, 16));
                hex.append(Character.forDigit(b & 0x0f, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
