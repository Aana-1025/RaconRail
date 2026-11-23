-- RR-12: workers may reclaim only unsealed attempt-private output.
-- The approved finding contract stores an ordered array of source references.
-- V2 accidentally applied the object-only JSONB domain to this column.
ALTER TABLE rr.finding ALTER COLUMN source_refs TYPE jsonb USING source_refs::jsonb;
ALTER TABLE rr.finding ADD CONSTRAINT finding_source_refs_array CHECK (jsonb_typeof(source_refs)='array');

GRANT DELETE ON rr.finding,rr.output_manifest TO rr_worker;

CREATE FUNCTION rr.guard_manifest_delete() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,rr AS $$
BEGIN
 IF OLD.sealed THEN RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='sealed output is immutable'; END IF;
 RETURN OLD;
END $$;

CREATE TRIGGER manifest_delete BEFORE DELETE ON rr.output_manifest FOR EACH ROW EXECUTE FUNCTION rr.guard_manifest_delete();

CREATE FUNCTION rr.guard_finding_change() RETURNS trigger LANGUAGE plpgsql SET search_path=pg_catalog,rr AS $$
DECLARE is_sealed boolean;
BEGIN
 SELECT sealed INTO is_sealed FROM rr.output_manifest WHERE workspace_id=OLD.workspace_id AND case_id=OLD.case_id AND run_id=OLD.run_id AND attempt_no=OLD.attempt_no FOR UPDATE;
 IF is_sealed THEN RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='sealed output is immutable'; END IF;
 RETURN OLD;
END $$;

CREATE TRIGGER finding_change BEFORE UPDATE OR DELETE ON rr.finding FOR EACH ROW EXECUTE FUNCTION rr.guard_finding_change();

REVOKE ALL ON FUNCTION rr.guard_manifest_delete(),rr.guard_finding_change() FROM PUBLIC;
