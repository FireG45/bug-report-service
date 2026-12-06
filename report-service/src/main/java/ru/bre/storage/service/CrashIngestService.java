package ru.bre.storage.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import ru.bre.storage.exception.CrashArtifactTooLargeException;
import ru.bre.storage.exception.CrashIngestRejectedException;
import ru.bre.storage.exception.ReportException;
import ru.bre.storage.model.CrashReport;
import ru.bre.storage.repository.CrashReportRepository;
import ru.bre.storage.util.MessagePackTagsExtractor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

@Service
public class CrashIngestService {

    public static final String MINIDUMP_PART = "upload_file_minidump";

    static final String SENTRY_EVENT_PART = "__sentry-event";
    static final int MAX_TAG_LENGTH = 64;
    static final int MAX_FIELD_VALUE_LENGTH = 4096;
    static final int MAX_METADATA_FIELD_CHARS = 1024 * 1024;
    static final int MAX_SENTRY_JSON_LENGTH = 256 * 1024;
    static final int MAX_SENTRY_EVENT_BYTES = 2 * 1024 * 1024;
    static final int MAX_SUBJECT_LENGTH = 255;
    static final int MAX_FILE_NAME_LENGTH = 100;

    public enum IngestResult {
        STORED,
        REDELIVERED,
        DUPLICATE
    }

    private final CrashReportRepository repository;
    private final ReportService reportService;
    private final ObjectMapper objectMapper;
    private final long maxMinidumpBytes;
    private final long maxAttachmentBytes;
    private final long maxTotalBytes;

    public CrashIngestService(CrashReportRepository repository,
                              ReportService reportService,
                              ObjectMapper objectMapper,
                              @Value("${crash-ingest.max-minidump-bytes:20971520}") long maxMinidumpBytes,
                              @Value("${crash-ingest.max-attachment-bytes:20971520}") long maxAttachmentBytes,
                              @Value("${crash-ingest.max-total-bytes:31457280}") long maxTotalBytes) {
        this.repository = repository;
        this.reportService = reportService;
        this.objectMapper = objectMapper;
        this.maxMinidumpBytes = maxMinidumpBytes;
        this.maxAttachmentBytes = maxAttachmentBytes;
        this.maxTotalBytes = maxTotalBytes;
    }

    public IngestResult acceptMinidump(String projectId, MultipartHttpServletRequest request) {
        Map<String, MultipartFile> files = request.getFileMap();
        MultipartFile dump = files.get(MINIDUMP_PART);
        if (dump == null || dump.isEmpty()) {
            throw new CrashIngestRejectedException("Multipart part " + MINIDUMP_PART + " is required");
        }
        if (dump.getSize() > maxMinidumpBytes) {
            throw new CrashArtifactTooLargeException("Minidump exceeds " + maxMinidumpBytes + " bytes");
        }
        long totalBytes = files.values().stream().mapToLong(MultipartFile::getSize).sum();
        if (totalBytes > maxTotalBytes) {
            throw new CrashArtifactTooLargeException("Attachments exceed " + maxTotalBytes + " bytes");
        }

        Map<String, String[]> parameters = request.getParameterMap();
        String guid = extractGuid(parameters);
        String buildId = extractTag(parameters, "build_id");
        String sessionId = extractTag(parameters, "session_id");

        UUID reportId = UUID.randomUUID();
        List<File> tempFiles = new ArrayList<>();
        try {
            List<StoredAttachment> attachments = new ArrayList<>();
            String dumpName = safeName(guid != null ? guid : reportId.toString()) + ".dmp";
            Set<String> usedNames = new HashSet<>();
            usedNames.add(dumpName);
            StoredAttachment dumpAttachment = store(dump, dumpName, tempFiles);
            attachments.add(dumpAttachment);

            String dumpSha256 = dumpAttachment.sha256();
            boolean delivered = repository.findByProjectIdAndDumpSha256(projectId, dumpSha256)
                    .map(report -> report.getEmailSentAt() != null)
                    .orElse(false);
            if (delivered) {
                return IngestResult.DUPLICATE;
            }

            if (buildId == null || sessionId == null) {
                Map<String, String> eventTags = sentryEventTags(files);
                if (buildId == null) {
                    buildId = sanitizeTag(eventTags.get("build_id"));
                }
                if (sessionId == null) {
                    sessionId = sanitizeTag(eventTags.get("session_id"));
                }
            }

            for (Map.Entry<String, MultipartFile> entry : files.entrySet()) {
                if (MINIDUMP_PART.equals(entry.getKey()) || entry.getValue().isEmpty()) {
                    continue;
                }
                MultipartFile file = entry.getValue();
                if (file.getSize() > maxAttachmentBytes) {
                    throw new CrashArtifactTooLargeException("Attachment exceeds " + maxAttachmentBytes + " bytes");
                }
                String name = uniqueName(sanitizeFileName(file.getOriginalFilename(), entry.getKey()), usedNames);
                attachments.add(store(file, name, tempFiles));
            }
            attachments.add(store(new ByteArrayInputStream(
                            metadataBytes(projectId, guid, parameters, files)),
                    uniqueName("crash-metadata.json", usedNames), tempFiles));

            String subject = buildSubject(reportId, buildId, sessionId);
            int inserted = repository.insertIfAbsent(reportId.toString(), projectId, guid, dumpSha256,
                    buildId, sessionId, subject, attachmentDescriptorsJson(attachments));

            IngestResult result = IngestResult.STORED;
            if (inserted == 0) {
                Optional<CrashReport> pending = repository.findByProjectIdAndDumpSha256(projectId, dumpSha256);
                if (pending.isEmpty() || pending.get().getEmailSentAt() != null) {
                    return IngestResult.DUPLICATE;
                }
                reportId = pending.get().getReportId();
                subject = pending.get().getEmailSubject();
                result = IngestResult.REDELIVERED;
            }

            reportService.sendEmail(subject,
                    buildText(reportId, projectId, guid, buildId, sessionId, attachments),
                    toEmailAttachments(attachments));
            repository.markEmailSent(reportId.toString());
            return result;
        } finally {
            tempFiles.forEach(File::delete);
        }
    }

    public void acceptEnvelope(String projectId, byte[] body) {
        if (isSessionOnlyEnvelope(body)) {
            return;
        }
        Instant receivedAt = Instant.now();
        String eventId = envelopeEventId(body);
        String suffix = eventId != null ? eventId : String.valueOf(receivedAt.toEpochMilli());
        String subject = "[crash-envelope] !mrak event=" + suffix;
        String text = "Sentry envelope for project " + projectId + " received at " + receivedAt + ".\n"
                + "The raw body is attached; the server keeps no copies.";
        String fileName = "envelope-" + safeName(suffix) + ".txt";

        List<File> tempFiles = new ArrayList<>();
        try {
            File envelopeFile = createTempFile();
            try {
                Files.write(envelopeFile.toPath(), body);
            } catch (IOException e) {
                envelopeFile.delete();
                throw new ReportException(e);
            }
            tempFiles.add(envelopeFile);
            reportService.sendEmail(subject, text,
                    List.of(new ReportService.EmailAttachment(fileName, envelopeFile)));
        } finally {
            tempFiles.forEach(File::delete);
        }
    }

    private String envelopeEventId(byte[] body) {
        int end = lineEnd(body, 0);
        if (end <= 0 || end > 4096) {
            return null;
        }
        try {
            JsonNode header = objectMapper.readTree(new String(body, 0, end, StandardCharsets.UTF_8));
            JsonNode eventId = header.path("event_id");
            return eventId.isValueNode() ? sanitizeTag(eventId.asText()) : null;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private boolean isSessionOnlyEnvelope(byte[] body) {
        int envelopeHeaderEnd = lineEnd(body, 0);
        if (envelopeHeaderEnd < 0) {
            return false;
        }
        int itemHeaderStart = envelopeHeaderEnd + 1;
        int itemHeaderEnd = lineEnd(body, itemHeaderStart);
        if (itemHeaderEnd < 0 || itemHeaderEnd - itemHeaderStart > 4096) {
            return false;
        }
        try {
            JsonNode itemHeader = objectMapper.readTree(
                    new String(body, itemHeaderStart, itemHeaderEnd - itemHeaderStart, StandardCharsets.UTF_8));
            return "session".equals(itemHeader.path("type").asText());
        } catch (JsonProcessingException e) {
            return false;
        }
    }

    private int lineEnd(byte[] body, int start) {
        for (int i = start; i < body.length; i++) {
            if (body[i] == '\n') {
                return i;
            }
        }
        return -1;
    }

    private StoredAttachment store(MultipartFile file, String name, List<File> tempFiles) {
        try (InputStream in = file.getInputStream()) {
            return store(in, name, tempFiles);
        } catch (IOException e) {
            throw new ReportException(e);
        }
    }

    private StoredAttachment store(InputStream in, String name, List<File> tempFiles) {
        File tempFile = createTempFile();
        MessageDigest digest = newSha256();
        long bytes = 0;
        try (InputStream source = in; OutputStream out = Files.newOutputStream(tempFile.toPath())) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = source.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
                out.write(buffer, 0, read);
                bytes += read;
            }
        } catch (IOException e) {
            tempFile.delete();
            throw new ReportException(e);
        }
        tempFiles.add(tempFile);
        return new StoredAttachment(name, bytes, toHex(digest.digest()), tempFile);
    }

    private byte[] metadataBytes(String projectId, String guid, Map<String, String[]> parameters,
                                 Map<String, MultipartFile> files) {
        ObjectNode metadata = objectMapper.createObjectNode();
        metadata.put("project_id", projectId);
        if (guid != null) {
            metadata.put("crashpad_guid", guid);
        }
        metadata.put("received_at", Instant.now().toString());

        ObjectNode fields = metadata.putObject("fields");
        int addedChars = 0;
        boolean truncated = false;
        for (Map.Entry<String, String[]> entry : new TreeMap<>(parameters).entrySet()) {
            String value = truncate(String.join(", ", entry.getValue()), MAX_FIELD_VALUE_LENGTH);
            if (addedChars + value.length() > MAX_METADATA_FIELD_CHARS) {
                truncated = true;
                break;
            }
            fields.put(entry.getKey(), value);
            addedChars += value.length();
        }
        if (truncated) {
            metadata.put("fields_truncated", true);
        }

        ArrayNode fileList = metadata.putArray("files");
        files.forEach((partName, file) -> {
            ObjectNode node = fileList.addObject();
            node.put("part", partName);
            node.put("filename", file.getOriginalFilename());
            node.put("bytes", file.getSize());
        });

        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(metadata);
        } catch (JsonProcessingException e) {
            throw new ReportException(e);
        }
    }

    private String attachmentDescriptorsJson(List<StoredAttachment> attachments) {
        ArrayNode array = objectMapper.createArrayNode();
        for (StoredAttachment attachment : attachments) {
            ObjectNode node = array.addObject();
            node.put("name", attachment.name());
            node.put("bytes", attachment.bytes());
            node.put("sha256", attachment.sha256());
        }
        try {
            return objectMapper.writeValueAsString(array);
        } catch (JsonProcessingException e) {
            throw new ReportException(e);
        }
    }

    private String buildSubject(UUID reportId, String buildId, String sessionId) {
        StringBuilder subject = new StringBuilder("[crash] !mrak report=").append(reportId);
        if (buildId != null) {
            subject.append(" build=").append(buildId);
        }
        if (sessionId != null) {
            subject.append(" session=").append(sessionId);
        }
        return subject.length() > MAX_SUBJECT_LENGTH ? subject.substring(0, MAX_SUBJECT_LENGTH) : subject.toString();
    }

    private String buildText(UUID reportId, String projectId, String guid, String buildId,
                             String sessionId, List<StoredAttachment> attachments) {
        StringBuilder text = new StringBuilder();
        text.append("Crash report ").append(reportId).append('\n')
                .append("Project: ").append(projectId).append('\n')
                .append("Crashpad GUID: ").append(guid == null ? "-" : guid).append('\n')
                .append("Build ID: ").append(buildId == null ? "-" : buildId).append('\n')
                .append("Session ID: ").append(sessionId == null ? "-" : sessionId).append('\n')
                .append('\n')
                .append("Files are attached to this email; the server keeps no copies.")
                .append("\n\nAttachments:\n");
        for (StoredAttachment attachment : attachments) {
            text.append("- ").append(attachment.name())
                    .append(" (").append(attachment.bytes()).append(" bytes, sha256 ")
                    .append(attachment.sha256()).append(")\n");
        }
        return text.toString();
    }

    private List<ReportService.EmailAttachment> toEmailAttachments(List<StoredAttachment> attachments) {
        List<ReportService.EmailAttachment> result = new ArrayList<>(attachments.size());
        for (StoredAttachment attachment : attachments) {
            result.add(new ReportService.EmailAttachment(attachment.name(), attachment.file()));
        }
        return result;
    }

    private String extractGuid(Map<String, String[]> parameters) {
        String guid = firstValue(parameters, "guid");
        return guid == null ? null : sanitizeTag(guid);
    }

    private String extractTag(Map<String, String[]> parameters, String tag) {
        String value = firstValue(parameters, tag);
        if (value == null) {
            value = firstValue(parameters, "sentry[tags][" + tag + "]");
        }
        if (value != null) {
            return sanitizeTag(value);
        }
        JsonNode sentry = parseSentry(parameters);
        if (sentry != null) {
            JsonNode tagValue = sentry.path("tags").path(tag);
            if (tagValue.isValueNode() && !tagValue.isNull()) {
                return sanitizeTag(tagValue.asText());
            }
        }
        return null;
    }

    private JsonNode parseSentry(Map<String, String[]> parameters) {
        String value = firstValue(parameters, "sentry");
        if (value == null || value.length() > MAX_SENTRY_JSON_LENGTH) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(value);
            return node != null && node.isObject() ? node : null;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private String firstValue(Map<String, String[]> parameters, String name) {
        String[] values = parameters.get(name);
        if (values == null || values.length == 0 || values[0] == null || values[0].isBlank()) {
            return null;
        }
        return values[0];
    }

    private Map<String, String> sentryEventTags(Map<String, MultipartFile> files) {
        for (Map.Entry<String, MultipartFile> entry : files.entrySet()) {
            MultipartFile file = entry.getValue();
            if (!isSentryEventPart(entry.getKey(), file.getOriginalFilename())) {
                continue;
            }
            try (InputStream in = file.getInputStream()) {
                return MessagePackTagsExtractor.extractTags(readAtMost(in, MAX_SENTRY_EVENT_BYTES));
            } catch (IOException e) {
                return Map.of();
            }
        }
        return Map.of();
    }

    private boolean isSentryEventPart(String partName, String filename) {
        return SENTRY_EVENT_PART.equals(filename)
                || SENTRY_EVENT_PART.equals(partName)
                || ("upload_file_" + SENTRY_EVENT_PART).equals(partName);
    }

    private byte[] readAtMost(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while (total < limit && (read = in.read(buffer, 0, Math.min(buffer.length, limit - total))) != -1) {
            out.write(buffer, 0, read);
            total += read;
        }
        return out.toByteArray();
    }

    private String sanitizeTag(String value) {
        if (value == null) {
            return null;
        }
        String sanitized = value.replaceAll("\\p{Cntrl}", "").trim();
        if (sanitized.isEmpty()) {
            return null;
        }
        return truncate(sanitized, MAX_TAG_LENGTH);
    }

    private String sanitizeFileName(String filename, String fallback) {
        String candidate = filename;
        if (candidate == null || candidate.isBlank()) {
            candidate = fallback;
        }
        candidate = candidate.replaceAll(".*[\\\\/]", "");
        candidate = candidate.replaceAll("[^A-Za-z0-9._-]", "_");
        if (candidate.isBlank() || candidate.equals(".") || candidate.equals("..")) {
            candidate = "attachment";
        }
        if (candidate.length() > MAX_FILE_NAME_LENGTH) {
            candidate = candidate.substring(candidate.length() - MAX_FILE_NAME_LENGTH);
        }
        return candidate;
    }

    private String safeName(String value) {
        String candidate = value.replaceAll("[^A-Za-z0-9._-]", "_");
        return candidate.isBlank() ? "crash" : candidate;
    }

    private String uniqueName(String name, Set<String> usedNames) {
        if (usedNames.add(name)) {
            return name;
        }
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String extension = dot > 0 ? name.substring(dot) : "";
        int counter = 2;
        String candidate;
        do {
            candidate = base + "-" + counter++ + extension;
        } while (!usedNames.add(candidate));
        return candidate;
    }

    private String truncate(String value, int limit) {
        return value.length() > limit ? value.substring(0, limit) : value;
    }

    private File createTempFile() {
        try {
            return Files.createTempFile("crash_", ".tmp").toFile();
        } catch (IOException e) {
            throw new ReportException(e);
        }
    }

    private MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private String toHex(byte[] bytes) {
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            hex.append(Character.forDigit((b >> 4) & 0x0F, 16));
            hex.append(Character.forDigit(b & 0x0F, 16));
        }
        return hex.toString();
    }

    private record StoredAttachment(String name, long bytes, String sha256, File file) {
    }
}
