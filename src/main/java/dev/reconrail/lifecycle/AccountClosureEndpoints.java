package dev.reconrail.lifecycle;

import dev.reconrail.access.AppPrincipal;
import dev.reconrail.access.ClosureConfirmation;
import dev.reconrail.evidence.codec.StrictJson;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import static dev.reconrail.lifecycle.CaseDeletionCommands.problem;

@RestController
@Profile("auth")
@RequestMapping("/api/v1")
final class AccountClosureEndpoints {
    private final AccountClosureCommands commands;
    private final ReceiptRateLimit receiptLimit = new ReceiptRateLimit(System::nanoTime);

    AccountClosureEndpoints(AccountClosureCommands commands) { this.commands = commands; }

    @PostMapping(value="/account/closures", consumes="application/json")
    ResponseEntity<AccountClosureCommands.Accepted> close(Authentication authentication,
            @RequestHeader(value="Command-Key", required=false) String key, HttpServletRequest request) throws IOException {
        var owner = principal(authentication);
        var body = body(request);
        if (!body.keySet().equals(Set.of("closureConfirmation","expectedGeneration","confirm"))
            || !Boolean.TRUE.equals(body.get("confirm"))
            || !(body.get("closureConfirmation") instanceof String proof)
            || !(body.get("expectedGeneration") instanceof String generation) || !generation.matches("[1-9][0-9]{0,18}")) {
            throw problem(422, "invalid_request");
        }
        long expected;
        try { expected = Long.parseLong(generation); }
        catch (NumberFormatException invalid) { throw problem(422, "invalid_request"); }
        try {
            var result = commands.close(owner, ClosureConfirmation.from(request), proof, expected, key);
            invalidate(request);
            return ResponseEntity.status(result.replay() ? 200 : 202).cacheControl(CacheControl.noStore()).body(result.accepted());
        } catch (CaseDeletionCommands.Problem failure) {
            if ("command_pending".equals(failure.code)) invalidate(request);
            throw failure;
        }
    }

    @GetMapping("/commands/CLOSE_ACCOUNT/{key}")
    ResponseEntity<CaseDeletionCommands.CommandEffect> command(Authentication authentication, @PathVariable String key) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(commands.command(principal(authentication), key));
    }

    @PostMapping(value="/closure-status", consumes="application/json")
    ResponseEntity<CaseDeletionCommands.Operation> status(HttpServletRequest request) throws IOException {
        byte[] digest = null;
        try {
            var body = body(request);
            if (body.keySet().equals(Set.of("receipt")) && body.get("receipt") instanceof String receipt) {
                digest = AccountClosureCommands.digest(receipt);
            }
        } catch (CaseDeletionCommands.Problem invalid) {
            // Apply identical source admission and errors to malformed and unknown receipts.
        }
        if (!receiptLimit.admit(request.getRemoteAddr(), digest)) throw problem(429, "rate_limited");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(commands.status(digest));
    }

    @ExceptionHandler(CaseDeletionCommands.Problem.class)
    ResponseEntity<Map<String,Object>> error(CaseDeletionCommands.Problem problem) {
        return CaseDeletionEndpoints.problemResponse(problem);
    }

    private static void invalidate(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session != null) session.invalidate();
    }

    private static AppPrincipal principal(Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof AppPrincipal owner)) {
            throw problem(401, "unauthenticated");
        }
        return owner;
    }

    private static Map<String, Object> body(HttpServletRequest request) throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(1025);
        if (bytes.length > 1024) throw problem(413, "invalid_request");
        try { return StrictJson.object(StrictJson.parse(bytes)); }
        catch (RuntimeException invalid) { throw problem(400, "invalid_request"); }
    }
}
