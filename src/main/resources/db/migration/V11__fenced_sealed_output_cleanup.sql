-- Sealing prevents ordinary mutations. Lifecycle cleanup may remove sealed
-- output only after a confirmed fence and release of the case's durable work.
CREATE FUNCTION rr.sealed_cleanup_allowed(target_workspace uuid, target_case uuid, target_operation uuid DEFAULT NULL)
RETURNS boolean LANGUAGE sql STABLE SECURITY INVOKER SET search_path=pg_catalog,rr AS $$
    SELECT EXISTS (
        SELECT 1
        FROM rr.case_record c
        JOIN rr.workspace w ON w.workspace_id = c.workspace_id
        JOIN rr.account a ON a.account_id = w.account_id
        JOIN rr.suppression s ON s.account_id = a.account_id
        JOIN rr.deletion_operation d ON d.operation_id = s.operation_id
        WHERE c.workspace_id = target_workspace AND c.case_id = target_case
            AND (target_operation IS NULL OR d.operation_id = target_operation)
            AND d.phase IN ('FENCED','CLEANING')
            AND d.fenced_commit_known AND d.journal_sequence > 0
            AND (
                (s.scope_kind = 'CASE' AND a.state = 'ACTIVE' AND a.generation = s.account_generation
                    AND d.workspace_id = c.workspace_id AND d.case_id = c.case_id
                    AND s.resource_id = c.case_id AND c.state = 'DELETING'
                    AND c.generation - 1 = s.resource_generation)
                OR
                (s.scope_kind = 'ACCOUNT' AND a.state = 'CLOSING'
                    AND a.generation - 1 = s.account_generation
                    AND s.resource_id = a.account_id AND s.resource_generation = s.account_generation)
            )
    )
    AND NOT EXISTS (
        SELECT 1 FROM rr.case_execution_slot
        WHERE workspace_id = target_workspace AND case_id = target_case AND owner_run_id IS NOT NULL
    )
    AND NOT EXISTS (
        SELECT 1 FROM rr.analysis_run
        WHERE workspace_id = target_workspace AND case_id = target_case AND terminal_at IS NULL
    )
    AND NOT EXISTS (
        SELECT 1 FROM rr.intake
        WHERE workspace_id = target_workspace AND case_id = target_case
            AND (slot_held OR state IN ('RECEIVING','VALIDATION_PENDING','VALIDATING','VALIDATED'))
    );
$$;

REVOKE ALL ON FUNCTION rr.sealed_cleanup_allowed(uuid,uuid,uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION rr.sealed_cleanup_allowed(uuid,uuid,uuid) TO rr_maintenance;

CREATE FUNCTION rr.guard_publication_delete()
RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,rr AS $$
BEGIN
    IF pg_has_role(current_user, 'rr_maintenance', 'USAGE') THEN
        IF rr.sealed_cleanup_allowed(OLD.workspace_id, OLD.case_id) THEN RETURN OLD; END IF;
    END IF;
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='publication requires fenced cleanup';
END $$;
REVOKE ALL ON FUNCTION rr.guard_publication_delete() FROM PUBLIC;
CREATE TRIGGER publication_delete BEFORE DELETE ON rr.publication
    FOR EACH ROW EXECUTE FUNCTION rr.guard_publication_delete();

CREATE OR REPLACE FUNCTION rr.guard_manifest_delete()
RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,rr AS $$
BEGIN
    IF NOT OLD.sealed THEN RETURN OLD; END IF;
    IF pg_has_role(current_user, 'rr_maintenance', 'USAGE') THEN
        IF rr.sealed_cleanup_allowed(OLD.workspace_id, OLD.case_id) THEN RETURN OLD; END IF;
    END IF;
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='sealed output is immutable';
END $$;

CREATE OR REPLACE FUNCTION rr.guard_finding_change()
RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,rr AS $$
DECLARE is_sealed boolean;
BEGIN
    -- Maintenance has no manifest UPDATE privilege and cannot lock it for
    -- update. Its deletion path is limited to an already fenced, idle scope.
    IF TG_OP = 'DELETE' AND pg_has_role(current_user, 'rr_maintenance', 'USAGE') THEN
        IF rr.sealed_cleanup_allowed(OLD.workspace_id, OLD.case_id) AND NOT EXISTS (
            SELECT 1 FROM rr.publication
            WHERE workspace_id=OLD.workspace_id AND case_id=OLD.case_id
                AND run_id=OLD.run_id AND attempt_no=OLD.attempt_no
        ) THEN RETURN OLD; END IF;
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='finding requires fenced cleanup';
    END IF;
    SELECT sealed INTO is_sealed
    FROM rr.output_manifest
    WHERE workspace_id=OLD.workspace_id AND case_id=OLD.case_id
        AND run_id=OLD.run_id AND attempt_no=OLD.attempt_no
    FOR UPDATE;
    IF is_sealed IS FALSE THEN
        IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
        RETURN NEW;
    END IF;
    RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='sealed output is immutable';
END $$;
