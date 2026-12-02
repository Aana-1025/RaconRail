package dev.reconrail.access;

import dev.reconrail.evidence.codec.StrictJson;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("auth")
final class ClosureReauthentication {
    private final DefaultOAuth2AuthorizationRequestResolver resolver;
    private final BoundedAuthorizationRequests requests;

    ClosureReauthentication(DefaultOAuth2AuthorizationRequestResolver resolver, BoundedAuthorizationRequests requests) {
        this.resolver = resolver;
        this.requests = requests;
    }

    @PostMapping(value="/api/v1/account/closure-reauthentication", consumes="application/json")
    void start(Authentication authentication, @RequestHeader(value="Command-Key", required=false) String key,
            HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (authentication == null || !(authentication.getPrincipal() instanceof AppPrincipal principal)) {
            OidcConfiguration.writeProblem(response, 401, "unauthenticated", "Authentication required");
            return;
        }
        if (key == null || !key.matches("[A-Za-z0-9_-]{16,128}") || !confirmed(request)) {
            OidcConfiguration.writeProblem(response, 400, "invalid_request", "Explicit closure confirmation required");
            return;
        }
        var pending = requests.closureRequest(request, principal);
        if (pending == null || !key.equals(pending.getAttribute(BoundedAuthorizationRequests.CLOSURE_KEY))) {
            var authorization = resolver.resolve(request, "reconrail");
            if (authorization == null) {
                OidcConfiguration.writeProblem(response, 503, "dependency_unavailable", "Authentication unavailable");
                return;
            }
            pending = OAuth2AuthorizationRequest.from(authorization).attributes(attributes -> {
                attributes.put(BoundedAuthorizationRequests.CLOSURE_ID, UUID.randomUUID().toString());
                attributes.put(BoundedAuthorizationRequests.CLOSURE_ACCOUNT, principal.accountId().toString());
                attributes.put(BoundedAuthorizationRequests.CLOSURE_GENERATION, Long.toString(principal.generation()));
                attributes.put(BoundedAuthorizationRequests.CLOSURE_KEY, key);
            }).build();
            try {
                requests.saveAuthorizationRequest(pending, request, response);
            } catch (IllegalStateException cap) {
                OidcConfiguration.writeProblem(response, 429, "rate_limited", "Too many pending sign-ins");
                return;
            }
            request.getSession().removeAttribute(ClosureConfirmation.ATTRIBUTE);
        }
        redirect(response, pending.getAuthorizationRequestUri());
    }

    @GetMapping("/auth/closure-continue")
    void resume(Authentication authentication, HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (authentication != null && authentication.getPrincipal() instanceof AppPrincipal principal) {
            var pending = requests.closureRequest(request, principal);
            if (pending != null) {
                redirect(response, pending.getAuthorizationRequestUri());
                return;
            }
        }
        redirect(response, "/account?closure=expired");
    }

    static void finish(HttpServletRequest request, HttpServletResponse response, Clock clock) throws IOException {
        var session = request.getSession(false);
        if (session != null) {
            session.removeAttribute(SessionAttributeCodec.PENDING);
            session.removeAttribute(ClosureConfirmation.ATTRIBUTE);
        }
        if (!(request.getAttribute(BoundedAuthorizationRequests.CLOSURE_CALLBACK) instanceof PendingLogins.Entry pending)) {
            redirect(response, "/cases");
            return;
        }
        var current = SecurityContextHolder.getContext().getAuthentication();
        var now = clock.instant();
        if (session != null && current != null && current.getPrincipal() instanceof AppPrincipal principal
            && BoundedAuthorizationRequests.owned(pending.request(), principal)
            && principal.authTime() != null && principal.authTime().isAfter(now.minusSeconds(300))
            && !principal.authTime().isBefore(pending.createdAt().minusSeconds(60))
            && !principal.authTime().isAfter(now.plusSeconds(60))) {
            UUID id = UUID.fromString(pending.request().getAttribute(BoundedAuthorizationRequests.CLOSURE_ID));
            session.setAttribute(ClosureConfirmation.ATTRIBUTE, ClosureConfirmation.issue(id, principal, principal.authTime(), now));
            redirect(response, "/account");
            return;
        }
        redirect(response, "/account?closure=expired");
    }

    private static boolean confirmed(HttpServletRequest request) throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(257);
        if (bytes.length > 256) return false;
        try {
            return StrictJson.object(StrictJson.parse(bytes)).equals(Map.of("confirm", true));
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static void redirect(HttpServletResponse response, String location) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Location", location);
        response.setStatus(303);
    }
}
