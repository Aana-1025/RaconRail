-- Rotate past a blocked case while retaining an exact cursor across retries.
ALTER TABLE rr.deletion_operation ADD COLUMN cleanup_case_cursor uuid;
ALTER TABLE rr.deletion_operation ADD CONSTRAINT account_cleanup_cursor_scope
    CHECK (cleanup_case_cursor IS NULL OR scope_kind='ACCOUNT');
GRANT UPDATE(cleanup_case_cursor) ON rr.deletion_operation TO rr_maintenance;
