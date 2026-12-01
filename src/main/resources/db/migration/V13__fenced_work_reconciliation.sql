-- Older intakes lack an exact physical owner and may have ambiguous retained charges.
-- NULL preserves that state for trusted startup reconciliation.
ALTER TABLE rr.intake ADD COLUMN staging_incarnation uuid;
ALTER TABLE rr.intake ADD COLUMN staged_charge_bytes bigint
    CHECK(staged_charge_bytes BETWEEN 0 AND 20971520);
ALTER TABLE rr.intake ADD CONSTRAINT staging_charge_incarnation_pair
    CHECK((staging_incarnation IS NULL) = (staged_charge_bytes IS NULL));

GRANT UPDATE(staged_charge_bytes) ON rr.intake TO rr_control,rr_worker;
GRANT UPDATE(state,slot_held,staged_charge_bytes,last_error_code,updated_at,row_version) ON rr.intake TO rr_maintenance;
GRANT UPDATE(operational_phase,terminal_at,updated_at,row_version) ON rr.analysis_run TO rr_maintenance;
GRANT UPDATE(state,stopped_at,failure_code,updated_at,row_version) ON rr.run_attempt TO rr_maintenance;
