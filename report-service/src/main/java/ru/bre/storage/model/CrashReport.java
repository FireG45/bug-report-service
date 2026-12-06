package ru.bre.storage.model;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "crash_reports")
public class CrashReport {

    @Id
    @Column(name = "report_id")
    private UUID reportId;

    @Column(name = "project_id", nullable = false, length = 64)
    private String projectId;

    @Column(name = "crashpad_guid", length = 64)
    private String crashpadGuid;

    @Column(name = "dump_sha256", length = 64)
    private String dumpSha256;

    @Column(name = "received_at", nullable = false)
    private Instant receivedAt;

    @Column(name = "build_id", length = 64)
    private String buildId;

    @Column(name = "session_id", length = 64)
    private String sessionId;

    @Column(name = "email_subject", nullable = false, length = 255)
    private String emailSubject;

    @Column(name = "email_sent_at")
    private Instant emailSentAt;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "attachments", nullable = false)
    private JsonNode attachments;
}
