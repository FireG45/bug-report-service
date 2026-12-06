package ru.bre.storage.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import ru.bre.storage.exception.CrashArtifactTooLargeException;
import ru.bre.storage.exception.CrashIngestRejectedException;
import ru.bre.storage.service.CrashIngestService;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@RestController
public class CrashIngestController {

    private static final Pattern SENTRY_KEY_PATTERN =
            Pattern.compile("(?i)sentry_key\\s*=\\s*\"?([^,;\\s\"]+)");
    private static final String SENTRY_AUTH_HEADER = "X-Sentry-Auth";

    private final CrashIngestService crashIngestService;
    private final String configuredProjectId;
    private final String publicKey;
    private final long maxEnvelopeBytes;

    public CrashIngestController(CrashIngestService crashIngestService,
                                 @Value("${crash-ingest.project-id:1}") String configuredProjectId,
                                 @Value("${crash-ingest.public-key:}") String publicKey,
                                 @Value("${crash-ingest.max-envelope-bytes:10485760}") long maxEnvelopeBytes) {
        this.crashIngestService = crashIngestService;
        this.configuredProjectId = configuredProjectId;
        this.publicKey = publicKey;
        this.maxEnvelopeBytes = maxEnvelopeBytes;
    }

    @PostMapping(value = {"/crash-ingest/api/{projectId}/minidump", "/crash-ingest/api/{projectId}/minidump/"},
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> minidump(@PathVariable("projectId") String projectId,
                                           MultipartHttpServletRequest request) {
        ResponseEntity<String> rejection = authorize(projectId, request);
        if (rejection != null) {
            return rejection;
        }
        crashIngestService.acceptMinidump(projectId, request);
        return ResponseEntity.ok("OK");
    }

    @PostMapping({"/crash-ingest/api/{projectId}/envelope", "/crash-ingest/api/{projectId}/envelope/"})
    public ResponseEntity<String> envelope(@PathVariable("projectId") String projectId,
                                           HttpServletRequest request) throws IOException {
        ResponseEntity<String> rejection = authorize(projectId, request);
        if (rejection != null) {
            return rejection;
        }
        if (request.getContentLengthLong() > maxEnvelopeBytes) {
            throw new CrashArtifactTooLargeException("Envelope exceeds " + maxEnvelopeBytes + " bytes");
        }
        byte[] body;
        try (InputStream in = request.getInputStream()) {
            body = readAtMost(in, maxEnvelopeBytes);
        }
        crashIngestService.acceptEnvelope(projectId, body);
        return ResponseEntity.ok("OK");
    }

    @ExceptionHandler(CrashIngestRejectedException.class)
    public ResponseEntity<String> handleRejected(CrashIngestRejectedException e) {
        return ResponseEntity.badRequest().body(e.getMessage());
    }

    @ExceptionHandler(CrashArtifactTooLargeException.class)
    public ResponseEntity<String> handleTooLarge(CrashArtifactTooLargeException e) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(e.getMessage());
    }

    private ResponseEntity<String> authorize(String projectId, HttpServletRequest request) {
        if (publicKey.isBlank()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body("Crash ingest is not configured.");
        }
        if (!configuredProjectId.equals(projectId)) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body("Unknown project.");
        }
        String key = request.getParameter("sentry_key");
        if (key == null || key.isBlank()) {
            key = resolveKeyFromHeader(request);
        }
        if (key == null || !key.equals(publicKey)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .header("WWW-Authenticate", SENTRY_AUTH_HEADER)
                    .body("Invalid DSN key.");
        }
        return null;
    }

    private String resolveKeyFromHeader(HttpServletRequest request) {
        String header = request.getHeader(SENTRY_AUTH_HEADER);
        if (header == null) {
            return null;
        }
        Matcher matcher = SENTRY_KEY_PATTERN.matcher(header);
        return matcher.find() ? matcher.group(1) : null;
    }

    static byte[] readAtMost(InputStream in, long limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > limit) {
                throw new CrashArtifactTooLargeException("Envelope exceeds " + limit + " bytes");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }
}
