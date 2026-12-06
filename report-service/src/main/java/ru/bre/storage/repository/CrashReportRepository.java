package ru.bre.storage.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import ru.bre.storage.model.CrashReport;

import java.util.Optional;
import java.util.UUID;

public interface CrashReportRepository extends JpaRepository<CrashReport, UUID> {

    String INSERT_IF_ABSENT_QUERY = """
            INSERT INTO crash_reports (report_id, project_id, crashpad_guid, dump_sha256, received_at,
                build_id, session_id, email_subject, attachments)
            VALUES (CAST(:reportId AS uuid), :projectId, :crashpadGuid, :dumpSha256, now(),
                :buildId, :sessionId, :emailSubject, CAST(:attachments AS jsonb))
            ON CONFLICT (project_id, dump_sha256) DO NOTHING
            """;

    String MARK_EMAIL_SENT_QUERY = """
            UPDATE crash_reports
            SET email_sent_at = now()
            WHERE report_id = CAST(:reportId AS uuid)
            """;

    @Transactional
    @Modifying
    @Query(value = INSERT_IF_ABSENT_QUERY, nativeQuery = true)
    int insertIfAbsent(@Param("reportId") String reportId,
                       @Param("projectId") String projectId,
                       @Param("crashpadGuid") String crashpadGuid,
                       @Param("dumpSha256") String dumpSha256,
                       @Param("buildId") String buildId,
                       @Param("sessionId") String sessionId,
                       @Param("emailSubject") String emailSubject,
                       @Param("attachments") String attachments);

    Optional<CrashReport> findByProjectIdAndDumpSha256(String projectId, String dumpSha256);

    @Transactional
    @Modifying
    @Query(value = MARK_EMAIL_SENT_QUERY, nativeQuery = true)
    int markEmailSent(@Param("reportId") String reportId);
}
