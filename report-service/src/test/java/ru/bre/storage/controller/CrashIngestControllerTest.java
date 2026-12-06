package ru.bre.storage.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import ru.bre.storage.config.CrashGzipMultipartFilter;
import ru.bre.storage.exception.CrashArtifactTooLargeException;
import ru.bre.storage.exception.CrashIngestRejectedException;
import ru.bre.storage.service.CrashIngestService;
import ru.bre.storage.util.MultipartFixture;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CrashIngestControllerTest {

    private static final String PROJECT_ID = "1";
    private static final String PUBLIC_KEY = "test-dsn-key";
    private static final String SENTRY_AUTH =
            "Sentry sentry_version=7, sentry_key=" + PUBLIC_KEY + ", sentry_client=sentry.godot/2.5.1";

    private CrashIngestService crashIngestService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        crashIngestService = mock(CrashIngestService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(
                        new CrashIngestController(crashIngestService, PROJECT_ID, PUBLIC_KEY, 1024))
                .build();
    }

    @Test
    void testAcceptMinidumpWithHeaderKey() throws Exception {
        mockMvc.perform(multipart("/crash-ingest/api/1/minidump/")
                        .file(dump())
                        .param("guid", "guid-1")
                        .header("X-Sentry-Auth", SENTRY_AUTH))
                .andExpect(status().isOk());

        verify(crashIngestService).acceptMinidump(eq(PROJECT_ID), any());
    }

    @Test
    void testAcceptMinidumpWithoutTrailingSlashAndQueryKey() throws Exception {
        mockMvc.perform(multipart("/crash-ingest/api/1/minidump")
                        .file(dump())
                        .param("guid", "guid-1")
                        .param("sentry_key", PUBLIC_KEY))
                .andExpect(status().isOk());

        verify(crashIngestService).acceptMinidump(eq(PROJECT_ID), any());
    }

    @Test
    void testRejectMinidumpWithoutKey() throws Exception {
        mockMvc.perform(multipart("/crash-ingest/api/1/minidump/").file(dump()))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(crashIngestService);
    }

    @Test
    void testRejectMinidumpWithWrongKey() throws Exception {
        mockMvc.perform(multipart("/crash-ingest/api/1/minidump/")
                        .file(dump())
                        .header("X-Sentry-Auth", "Sentry sentry_key=wrong"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(crashIngestService);
    }

    @Test
    void testRejectUnknownProject() throws Exception {
        mockMvc.perform(multipart("/crash-ingest/api/2/minidump/")
                        .file(dump())
                        .header("X-Sentry-Auth", SENTRY_AUTH))
                .andExpect(status().isNotFound());

        verifyNoInteractions(crashIngestService);
    }

    @Test
    void testRejectWhenKeyNotConfigured() throws Exception {
        MockMvc unconfigured = MockMvcBuilders.standaloneSetup(
                        new CrashIngestController(crashIngestService, PROJECT_ID, "", 1024))
                .build();

        unconfigured.perform(multipart("/crash-ingest/api/1/minidump/").file(dump()))
                .andExpect(status().isServiceUnavailable());

        verifyNoInteractions(crashIngestService);
    }

    @Test
    void testRejectNonMultipartBody() throws Exception {
        mockMvc.perform(post("/crash-ingest/api/1/minidump/")
                        .param("sentry_key", PUBLIC_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnsupportedMediaType());

        verifyNoInteractions(crashIngestService);
    }

    @Test
    void testMinidumpRejectedByService() throws Exception {
        when(crashIngestService.acceptMinidump(eq(PROJECT_ID), any()))
                .thenThrow(new CrashIngestRejectedException("upload_file_minidump is required"));

        mockMvc.perform(multipart("/crash-ingest/api/1/minidump/")
                        .param("guid", "guid-1")
                        .param("sentry_key", PUBLIC_KEY))
                .andExpect(status().isBadRequest());
    }

    @Test
    void testMinidumpTooLarge() throws Exception {
        when(crashIngestService.acceptMinidump(eq(PROJECT_ID), any()))
                .thenThrow(new CrashArtifactTooLargeException("Minidump exceeds limit"));

        mockMvc.perform(multipart("/crash-ingest/api/1/minidump/")
                        .file(dump())
                        .param("sentry_key", PUBLIC_KEY))
                .andExpect(status().isPayloadTooLarge());
    }

    @Test
    void testAcceptGzipMinidumpThroughFilter() throws Exception {
        String boundary = "----gzipboundary";
        byte[] raw = MultipartFixture.multipart(boundary,
                MultipartFixture.field("guid", "guid-1"),
                MultipartFixture.file("upload_file_minidump", "crash.dmp",
                        "dump".getBytes(StandardCharsets.UTF_8)));
        MockMvc gzipMvc = MockMvcBuilders.standaloneSetup(
                        new CrashIngestController(crashIngestService, PROJECT_ID, PUBLIC_KEY, 1024))
                .addFilters(new CrashGzipMultipartFilter(1024 * 1024, 1024 * 1024))
                .build();

        gzipMvc.perform(post("/crash-ingest/api/1/minidump/")
                        .param("sentry_key", PUBLIC_KEY)
                        .contentType("multipart/form-data; boundary=" + boundary)
                        .header("Content-Encoding", "gzip")
                        .content(MultipartFixture.gzip(raw)))
                .andExpect(status().isOk());

        verify(crashIngestService).acceptMinidump(eq(PROJECT_ID), any(MultipartHttpServletRequest.class));
    }

    @Test
    void testAcceptEnvelope() throws Exception {
        byte[] body = "{\"event_id\":\"abc\"}\n{\"type\":\"event\"}\n".getBytes();

        mockMvc.perform(post("/crash-ingest/api/1/envelope/")
                        .param("sentry_key", PUBLIC_KEY)
                        .contentType("application/x-sentry-envelope")
                        .content(body))
                .andExpect(status().isOk());

        ArgumentCaptor<byte[]> bodyCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(crashIngestService).acceptEnvelope(eq(PROJECT_ID), bodyCaptor.capture());
        assertArrayEquals(body, bodyCaptor.getValue());
    }

    @Test
    void testEnvelopeTooLarge() throws Exception {
        mockMvc.perform(post("/crash-ingest/api/1/envelope/")
                        .param("sentry_key", PUBLIC_KEY)
                        .contentType("application/x-sentry-envelope")
                        .content(new byte[2048]))
                .andExpect(status().isPayloadTooLarge());

        verifyNoInteractions(crashIngestService);
    }

    @Test
    void testRejectEnvelopeWithWrongKey() throws Exception {
        mockMvc.perform(post("/crash-ingest/api/1/envelope/")
                        .param("sentry_key", "wrong")
                        .contentType("application/x-sentry-envelope")
                        .content("{}".getBytes()))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(crashIngestService);
    }

    private MockMultipartFile dump() {
        return new MockMultipartFile("upload_file_minidump", "crash.dmp",
                MediaType.APPLICATION_OCTET_STREAM_VALUE, "dump".getBytes());
    }
}
