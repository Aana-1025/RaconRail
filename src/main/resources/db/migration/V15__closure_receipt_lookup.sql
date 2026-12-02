CREATE INDEX account_closure_receipt_digest
    ON rr.deletion_operation(receipt_sha256)
    WHERE scope_kind='ACCOUNT' AND receipt_sha256 IS NOT NULL;
