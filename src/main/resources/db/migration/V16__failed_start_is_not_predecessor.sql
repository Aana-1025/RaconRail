ALTER TABLE rr.runtime_incarnation DROP CONSTRAINT runtime_incarnation_state_check;
ALTER TABLE rr.runtime_incarnation ADD CONSTRAINT runtime_incarnation_state_check
    CHECK(state IN ('STARTING','READY','DRAINING','EXITED','LOCKED_RECOVERY','START_FAILED'));
