ALTER TABLE crash_reports
    ADD COLUMN dump_sha256 VARCHAR(64);

DROP INDEX crash_reports_project_guid_uq;
CREATE UNIQUE INDEX crash_reports_project_dump_uq ON crash_reports (project_id, dump_sha256);
