package ru.bre.storage.config;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import ru.bre.storage.util.MessagePackFixture;
import ru.bre.storage.util.MultipartFixture;
import ru.bre.storage.util.TempFileMultipartFile;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class CrashGzipMultipartFilterTest {

    private static final String BOUNDARY = "----crashpadboundary";
    private static final String MINIDUMP_PATH = "/crash-ingest/api/1/minidump/";

    @Test
    void testParsesGzipMultipart() throws Exception {
        CrashGzipMultipartFilter filter = new CrashGzipMultipartFilter(1024 * 1024, 1024 * 1024);
        byte[] raw = MultipartFixture.multipart(BOUNDARY,
                MultipartFixture.field("guid", "guid-1"),
                MultipartFixture.file("upload_file_minidump", "crash.dmp", "dump-bytes".getBytes(StandardCharsets.UTF_8)),
                new MultipartFixture.Part("__sentry-event", "__sentry-event", "application/octet-stream",
                        MessagePackFixture.eventWithTags(Map.of("build_id", "b"))));
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<TempFileMultipartFile> dumpRef = new AtomicReference<>();

        filter.doFilter(gzipRequest(raw), response, (req, res) -> {
            MultipartHttpServletRequest multipart = (MultipartHttpServletRequest) req;
            assertEquals("guid-1", multipart.getParameter("guid"));
            MultipartFile dump = multipart.getFile("upload_file_minidump");
            assertNotNull(dump);
            assertArrayEquals("dump-bytes".getBytes(StandardCharsets.UTF_8), dump.getBytes());
            assertNotNull(multipart.getFile("__sentry-event"));
            dumpRef.set((TempFileMultipartFile) dump);
        });

        assertEquals(200, response.getStatus());
        assertFalse(dumpRef.get().tempFile().exists());
    }

    @Test
    void testPreservesQueryParameters() throws Exception {
        CrashGzipMultipartFilter filter = new CrashGzipMultipartFilter(1024 * 1024, 1024 * 1024);
        MockHttpServletRequest request = gzipRequest(MultipartFixture.multipart(BOUNDARY,
                MultipartFixture.file("upload_file_minidump", "crash.dmp", "dump".getBytes(StandardCharsets.UTF_8))));
        request.setQueryString("sentry_key=abc");
        request.addParameter("sentry_key", "abc");

        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            MultipartHttpServletRequest multipart = (MultipartHttpServletRequest) req;
            assertEquals("abc", multipart.getParameter("sentry_key"));
        });
    }

    @Test
    void testRejectsDecompressedBodyOverLimit() throws Exception {
        CrashGzipMultipartFilter filter = new CrashGzipMultipartFilter(500, 1024 * 1024);
        byte[] raw = MultipartFixture.multipart(BOUNDARY,
                MultipartFixture.file("upload_file_minidump", "crash.dmp", new byte[2000]));
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chainCalled = new AtomicBoolean();

        filter.doFilter(gzipRequest(raw), response, (req, res) -> chainCalled.set(true));

        assertEquals(413, response.getStatus());
        assertFalse(chainCalled.get());
    }

    @Test
    void testRejectsOversizedPart() throws Exception {
        CrashGzipMultipartFilter filter = new CrashGzipMultipartFilter(1024 * 1024, 100);
        byte[] raw = MultipartFixture.multipart(BOUNDARY,
                MultipartFixture.file("upload_file_minidump", "crash.dmp", new byte[200]));
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chainCalled = new AtomicBoolean();

        filter.doFilter(gzipRequest(raw), response, (req, res) -> chainCalled.set(true));

        assertEquals(413, response.getStatus());
        assertFalse(chainCalled.get());
    }

    @Test
    void testRejectsBrokenGzip() throws Exception {
        CrashGzipMultipartFilter filter = new CrashGzipMultipartFilter(1024 * 1024, 1024 * 1024);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", MINIDUMP_PATH);
        request.setContentType("multipart/form-data; boundary=" + BOUNDARY);
        request.addHeader("Content-Encoding", "gzip");
        request.setContent("not-a-gzip-stream".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chainCalled = new AtomicBoolean();

        filter.doFilter(request, response, (req, res) -> chainCalled.set(true));

        assertEquals(400, response.getStatus());
        assertFalse(chainCalled.get());
    }

    @Test
    void testIgnoresRequestsWithoutGzip() throws Exception {
        CrashGzipMultipartFilter filter = new CrashGzipMultipartFilter(1024 * 1024, 1024 * 1024);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", MINIDUMP_PATH);
        request.setContentType("multipart/form-data; boundary=" + BOUNDARY);
        request.setContent(new byte[]{1, 2, 3});
        AtomicReference<HttpServletRequest> forwarded = new AtomicReference<>();

        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> forwarded.set((HttpServletRequest) req));

        assertSame(request, forwarded.get());
    }

    private MockHttpServletRequest gzipRequest(byte[] raw) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", MINIDUMP_PATH);
        request.setContentType("multipart/form-data; boundary=" + BOUNDARY);
        request.addHeader("Content-Encoding", "gzip");
        request.setContent(MultipartFixture.gzip(raw));
        return request;
    }
}
