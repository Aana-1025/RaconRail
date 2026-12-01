package dev.reconrail.lifecycle;

import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/** Minimal opaque deletion intent. It deliberately contains no user or evidence payload. */
public record JournalIntent(
        UUID commandId,
        AuthorityScope scope,
        Instant requestedAt,
        Instant deadlineBase,
        byte[] fingerprint,
        String commandKey,
        String fingerprintVersion,
        byte[] receiptSha256) {
    /** Original local-only fixture shape. It cannot authorize startup replay. */
    public JournalIntent(UUID commandId, AuthorityScope scope, Instant requestedAt, Instant deadlineBase, byte[] fingerprint) {
        this(commandId, scope, requestedAt, deadlineBase, fingerprint, null, null, null);
    }

    public JournalIntent {
        Objects.requireNonNull(commandId, "commandId");
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(requestedAt, "requestedAt");
        Objects.requireNonNull(deadlineBase, "deadlineBase");
        Objects.requireNonNull(fingerprint, "fingerprint");
        if (fingerprint.length != 32) throw new IllegalArgumentException("FINGERPRINT_LENGTH");
        if (deadlineBase.isAfter(requestedAt)) throw new IllegalArgumentException("DEADLINE_BASE_AFTER_REQUEST");
        if (commandKey == null) {
            if (fingerprintVersion != null || receiptSha256 != null) throw new IllegalArgumentException("INCOMPLETE_INTENT");
        } else {
            if (!commandKey.matches("[A-Za-z0-9_-]{16,128}") || !"FingerprintV1".equals(fingerprintVersion)
                    || requestedAt.getNano() % 1000 != 0 || deadlineBase.getNano() % 1000 != 0)
                throw new IllegalArgumentException("INVALID_EXACT_INTENT");
            if (receiptSha256 != null && (receiptSha256.length != 32 || scope.kind() != AuthorityScope.Kind.ACCOUNT))
                throw new IllegalArgumentException("INVALID_RECEIPT_DIGEST");
        }
        fingerprint = fingerprint.clone();
        if (receiptSha256 != null) receiptSha256 = receiptSha256.clone();
    }

    @Override public byte[] fingerprint() { return fingerprint.clone(); }
    @Override public byte[] receiptSha256() { return receiptSha256 == null ? null : receiptSha256.clone(); }
    public boolean replayable() { return commandKey != null; }

    boolean sameBody(JournalIntent other) {
        return commandId.equals(other.commandId)
                && scope.equals(other.scope)
                && requestedAt.equals(other.requestedAt)
                && deadlineBase.equals(other.deadlineBase)
                && Arrays.equals(fingerprint, other.fingerprint)
                && Objects.equals(commandKey, other.commandKey)
                && Objects.equals(fingerprintVersion, other.fingerprintVersion)
                && Arrays.equals(receiptSha256, other.receiptSha256);
    }
}
