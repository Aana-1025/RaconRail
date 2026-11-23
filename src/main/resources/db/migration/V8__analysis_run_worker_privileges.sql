-- RR-11: scheduler task insertion shares the control transaction. Runtime
-- incarnation creation is maintenance-owned; workers only inspect identity.
GRANT SELECT ON rr.account TO rr_worker;
GRANT SELECT ON rr.run_attempt TO rr_control;
GRANT INSERT ON rr.runtime_incarnation TO rr_maintenance;
