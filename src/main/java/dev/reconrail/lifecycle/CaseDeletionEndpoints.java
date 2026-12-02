package dev.reconrail.lifecycle;

import dev.reconrail.access.AppPrincipal;
import dev.reconrail.evidence.codec.StrictJson;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import static dev.reconrail.lifecycle.CaseDeletionCommands.problem;

@RestController
@Profile("auth")
@RequestMapping("/api/v1")
final class CaseDeletionEndpoints {
    private static final int MAX_COMMAND_BYTES = 1024;
    private final CaseDeletionCommands commands;

    CaseDeletionEndpoints(CaseDeletionCommands commands) { this.commands = commands; }

    @PostMapping(value="/cases/{caseId}/deletions", consumes=MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<CaseDeletionCommands.Operation> delete(Authentication authentication, @PathVariable String caseId,
            @RequestHeader(value="Command-Key", required=false) String key, HttpServletRequest request) throws IOException {
        var owner = principal(authentication);
        var id = canonicalId(caseId);
        var body = request.getInputStream().readNBytes(MAX_COMMAND_BYTES + 1);
        if (body.length > MAX_COMMAND_BYTES) throw problem(413, "invalid_request");
        long generation = confirmedGeneration(body);
        var result = commands.delete(owner, id, key, generation, Collections.list(request.getHeaders(HttpHeaders.IF_MATCH)));
        return ResponseEntity.status(result.replay() ? 200 : 202).cacheControl(CacheControl.noStore())
            .location(URI.create("/api/v1/operations/" + result.operation().id())).body(result.operation());
    }

    @GetMapping("/operations/{operationId}")
    ResponseEntity<CaseDeletionCommands.Operation> operation(Authentication authentication, @PathVariable String operationId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(commands.operation(principal(authentication), canonicalId(operationId)));
    }

    @GetMapping("/commands/DELETE_CASE/{key}")
    ResponseEntity<CaseDeletionCommands.CommandEffect> command(Authentication authentication, @PathVariable String key) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(commands.command(principal(authentication), key));
    }

    @ExceptionHandler(CaseDeletionCommands.Problem.class)
    ResponseEntity<Map<String, Object>> failure(CaseDeletionCommands.Problem failure) {
        return problemResponse(failure);
    }

    static ResponseEntity<Map<String, Object>> problemResponse(CaseDeletionCommands.Problem failure) {
        String id = UUID.randomUUID().toString();
        String title = switch (failure.code) {
            case "command_pending" -> "Deletion outcome pending";
            case "not_found" -> "Resource unavailable";
            case "precondition_required", "stale_resource" -> "Reload the case to confirm its current revision";
            case "dependency_unavailable" -> "Deletion service unavailable";
            case "reauthentication_required" -> "Fresh closure confirmation required";
            case "rate_limited" -> "Too many status requests";
            case "idempotency_conflict" -> "Deletion command conflict";
            default -> "Invalid request";
        };
        var response = ResponseEntity.status(failure.status).cacheControl(CacheControl.noStore());
        if (failure.status == 429) response.header("Retry-After", "6");
        return response
            .contentType(MediaType.APPLICATION_PROBLEM_JSON).body(Map.of("type", "urn:reconrail:problem:" + failure.code,
                "title", title, "status", failure.status, "detail", title + ".", "instance", "urn:uuid:" + id,
                "code", failure.code, "requestId", id));
    }

    private static AppPrincipal principal(Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof AppPrincipal owner)) {
            throw problem(401, "unauthenticated");
        }
        return owner;
    }

    private static UUID canonicalId(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (id.toString().equals(value)) return id;
        } catch (IllegalArgumentException invalid) {
            // Every invalid or unknown resource has the same scoped response.
        }
        throw problem(404, "not_found");
    }

    private static long confirmedGeneration(byte[] body) {
        final Map<String, Object> payload;
        try {
            payload = StrictJson.object(StrictJson.parse(body));
        } catch (RuntimeException invalid) {
            throw problem(400, "invalid_request");
        }
        if (!payload.keySet().equals(Set.of("expectedGeneration", "confirm")) || !Boolean.TRUE.equals(payload.get("confirm"))
            || !(payload.get("expectedGeneration") instanceof String generation) || !generation.matches("[1-9][0-9]{0,18}")) {
            throw problem(422, "invalid_request");
        }
        try {
            return Long.parseLong(generation);
        } catch (NumberFormatException invalid) {
            throw problem(422, "invalid_request");
        }
    }
}
