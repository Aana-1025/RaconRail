package dev.reconrail.access;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

/** Session-bound proof of a dedicated, verified closure reauthentication. */
public record ClosureConfirmation(UUID id, UUID account, long generation, Instant issuedAt, String secret) {
    static final String ATTRIBUTE = "rr.closure.confirmation";
    private static final SecureRandom RANDOM = new SecureRandom();

    public ClosureConfirmation {
        if (id == null || account == null || generation < 1 || issuedAt == null
            || secret == null || !secret.matches("[A-Za-z0-9_-]{43}")) throw new IllegalArgumentException("INVALID_CLOSURE_PROOF");
    }

    static ClosureConfirmation issue(UUID id, AppPrincipal principal, Instant authenticatedAt, Instant now) {
        return new ClosureConfirmation(id, principal.accountId(), principal.generation(),
            authenticatedAt.isBefore(now) ? authenticatedAt : now, randomSecret());
    }

    public static String randomSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static ClosureConfirmation from(HttpServletRequest request) {
        var session = request.getSession(false);
        return session != null && session.getAttribute(ATTRIBUTE) instanceof ClosureConfirmation proof ? proof : null;
    }

    public boolean belongsTo(AppPrincipal principal) {
        return account.equals(principal.accountId()) && generation == principal.generation();
    }

    public boolean current(AppPrincipal principal, Instant now) {
        return belongsTo(principal) && !now.isBefore(issuedAt) && now.isBefore(issuedAt.plusSeconds(300));
    }

    public boolean matches(String candidate) {
        return candidate != null && candidate.matches("[A-Za-z0-9_-]{43}") && MessageDigest.isEqual(
            secret.getBytes(StandardCharsets.US_ASCII), candidate.getBytes(StandardCharsets.US_ASCII));
    }

    @Override public String toString() { return "ClosureConfirmation"; }
}
