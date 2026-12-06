CREATE TABLE crash_reports
(
    report_id     UUID PRIMARY KEY,
    project_id    VARCHAR(64)  NOT NULL,
    crashpad_guid VARCHAR(64),
    received_at   TIMESTAMPTZ  NOT NULL,
    build_id      VARCHAR(64),
    session_id    VARCHAR(64),
    email_subject VARCHAR(255) NOT NULL,
    email_sent_at TIMESTAMPTZ,
    attachments   JSONB        NOT NULL DEFAULT '[]'::jsonb
);

CREATE UNIQUE INDEX crash_reports_project_guid_uq ON crash_reports (project_id, crashpad_guid);
CREATE INDEX crash_reports_session_idx ON crash_reports (session_id);
CREATE INDEX crash_reports_received_idx ON crash_reports (received_at);
