-- Session cleanup needs indexed opaque owner and row identity only.
GRANT SELECT (principal_name,primary_id) ON rr_internal.spring_session TO rr_maintenance;
