-- Atomic receipt producer uses the control transaction; polling/removal stays maintenance-only.
GRANT SELECT,INSERT ON rr_internal.scheduled_tasks TO rr_control;

-- Provision the global admission row during serialized migration so concurrent
-- first-login transactions never race to create it under the 250 ms lock cap.
INSERT INTO rr.service_admission(singleton,queued_runs,nonterminal_runs,staged_pairs,staged_bytes)
VALUES(1,0,0,0,0)
ON CONFLICT(singleton) DO NOTHING;

-- Validation workers recheck tenant authority and atomically accept immutable input evidence.
ALTER TABLE rr.intake ADD COLUMN receipt_account_generation bigint CHECK(receipt_account_generation>0);
ALTER TABLE rr.intake ADD COLUMN receipt_case_generation bigint CHECK(receipt_case_generation>0);
ALTER TABLE rr.intake ADD COLUMN provider_sha256 rr.digest;
ALTER TABLE rr.intake ADD COLUMN application_sha256 rr.digest;

GRANT SELECT ON rr.intake TO rr_worker;
GRANT UPDATE(state,received_bytes,slot_held,last_error_code,updated_at,row_version) ON rr.intake TO rr_worker;
GRANT INSERT ON rr.input_version,rr.artifact,rr.provider_payment,rr.provider_charge,rr.application_order,rr.quota_allocation TO rr_worker;
-- PostgreSQL requires some UPDATE privilege for SELECT ... FOR UPDATE. This
-- metadata-only grant permits authority row locks without exposing state,
-- generation, identity or product-field mutation.
GRANT UPDATE(updated_at) ON rr.account,rr.case_record TO rr_worker;
