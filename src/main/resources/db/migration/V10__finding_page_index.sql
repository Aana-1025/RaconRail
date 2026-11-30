CREATE INDEX finding_published_page ON rr.finding
    (workspace_id,case_id,run_id,attempt_no,classification COLLATE "C",finding_id);
