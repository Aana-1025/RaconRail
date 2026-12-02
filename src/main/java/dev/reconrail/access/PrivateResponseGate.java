package dev.reconrail.access;

import dev.reconrail.lifecycle.AuthorityProbe;
import dev.reconrail.lifecycle.AuthorityScope;
import dev.reconrail.lifecycle.GatedServletOutputStream;
import dev.reconrail.lifecycle.IoGate;
import dev.reconrail.lifecycle.JdbcAuthorityProbe;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.util.List;
import java.util.UUID;
import org.springframework.http.server.PathContainer;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ServletRequestPathUtils;

/** Routes authenticated MVC output through the shared lifecycle gate on the writing thread. */
final class PrivateResponseGate extends OncePerRequestFilter {
    private final IoGate gate;
    private final JdbcAuthorityProbe authority;

    PrivateResponseGate(IoGate gate, JdbcAuthorityProbe authority) {
        this.gate = gate;
        this.authority = authority;
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if ("POST".equals(request.getMethod()) && switch (request.getRequestURI()) {
            // The receipt endpoint uses its own capability. An accepted closure revokes
            // the initiating session, so its command returns only scoped lifecycle facts.
            case "/api/v1/closure-status", "/api/v1/account/closures" -> true;
            default -> false;
        }) {
            chain.doFilter(request, response);
            return;
        }
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof AppPrincipal principal)) {
            chain.doFilter(request, response);
            return;
        }
        var segments = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication().elements().stream()
            .filter(PathContainer.PathSegment.class::isInstance).map(PathContainer.PathSegment.class::cast)
            .map(PathContainer.PathSegment::valueToMatch).toList();
        boolean session = segments.equals(List.of("api", "session"));
        if (!session && (segments.size() < 2 || !segments.subList(0, 2).equals(List.of("api", "v1")))) {
            chain.doFilter(request, response);
            return;
        }
        var account = AuthorityScope.account(principal.accountId(), principal.generation());
        // The exact delete command can acknowledge only minimal lifecycle facts after
        // its own case fence. The endpoint separately checks current ownership.
        boolean delete = "POST".equals(request.getMethod()) && segments.size() == 5
            && "cases".equals(segments.get(2)) && "deletions".equals(segments.get(4));
        if (delete) {
            gateAccountMetadata(request, response, chain, account);
            return;
        }
        boolean operation = "GET".equals(request.getMethod()) && (
            (segments.size() == 4 && "operations".equals(segments.get(2)))
            || (segments.size() == 5 && "commands".equals(segments.get(2)) && "DELETE_CASE".equals(segments.get(3))));
        boolean reauthentication = "POST".equals(request.getMethod())
            && segments.equals(List.of("api", "v1", "account", "closure-reauthentication"));
        boolean direct = segments.size() >= 4 && "cases".equals(segments.get(2));
        AuthorityScope scope;
        long snapshot;
        try {
            scope = direct ? authority.ownedCase(principal.accountId(), principal.generation(), principal.workspaceId(),
                UUID.fromString(segments.get(3))) : account;
            snapshot = direct || session || operation || reauthentication ? -1 : gate.aggregateRevision(account);
            gate.withShared(scope, () -> authority.requireCurrent(scope));
        } catch (IllegalArgumentException | JdbcAuthorityProbe.NotCurrent unavailable) {
            unavailable(response, direct ? 404 : 401);
            return;
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            unavailable(response, 503);
            return;
        }

        writeGated(request, response, chain, scope, current -> {
            if (snapshot >= 0) gate.requireAggregateRevision(account, snapshot);
            authority.requireCurrent(current);
        });
    }

    private void gateAccountMetadata(HttpServletRequest request, HttpServletResponse response, FilterChain chain,
            AuthorityScope scope) throws IOException, ServletException {
        try {
            gate.withShared(scope, () -> authority.requireCurrent(scope));
        } catch (JdbcAuthorityProbe.NotCurrent unavailable) {
            unavailable(response, 401);
            return;
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            unavailable(response, 503);
            return;
        }
        writeGated(request, response, chain, scope, authority);
    }

    private void writeGated(HttpServletRequest request, HttpServletResponse response, FilterChain chain,
            AuthorityScope scope, AuthorityProbe probe) throws IOException, ServletException {
        var gated = new GatedResponse(response, gate, scope, probe);
        try {
            chain.doFilter(new HttpServletRequestWrapper(request) {
                @Override public boolean isAsyncSupported() { return false; }
                @Override public jakarta.servlet.AsyncContext startAsync() { throw new IllegalStateException("PRIVATE_SYNC_REQUIRED"); }
                @Override public jakarta.servlet.AsyncContext startAsync(jakarta.servlet.ServletRequest req,
                        jakarta.servlet.ServletResponse res) { throw new IllegalStateException("PRIVATE_SYNC_REQUIRED"); }
            }, gated);
            if (!response.isCommitted()) gated.flushBuffer();
        } catch (IOException | ServletException failure) {
            if (gated.stream.failure() == null) throw failure;
        }
        if (gated.stream.failure() != null) {
            if (response.isCommitted()) throw gated.stream.failure();
            unavailable(response, 503);
        }
    }

    private static void unavailable(HttpServletResponse response, int status) throws IOException {
        if (response.isCommitted()) throw new IOException("PRIVATE_RESPONSE_COMMITTED");
        var safeHeaders = List.of("Content-Security-Policy", "X-Content-Type-Options", "X-Frame-Options",
            "Referrer-Policy", "Strict-Transport-Security");
        var values = safeHeaders.stream().map(response::getHeader).toList();
        response.reset();
        for (int index = 0; index < safeHeaders.size(); index++) {
            if (values.get(index) != null) response.setHeader(safeHeaders.get(index), values.get(index));
        }
        if (status == 401) response.setHeader("WWW-Authenticate", "Session");
        OidcConfiguration.writeProblem(response, status,
            status == 404 ? "not_found" : status == 401 ? "unauthenticated" : "dependency_unavailable",
            status == 404 ? "Resource unavailable" : status == 401 ? "Authentication required" : "Service unavailable");
    }

    private static final class GatedResponse extends HttpServletResponseWrapper {
        private final GatedServletOutputStream stream;
        private PrintWriter writer;
        private boolean binary;

        GatedResponse(HttpServletResponse response, IoGate gate, AuthorityScope scope, AuthorityProbe probe) throws IOException {
            super(response);
            stream = new GatedServletOutputStream(response.getOutputStream(), gate, scope, probe);
        }

        @Override public ServletOutputStream getOutputStream() {
            if (writer != null) throw new IllegalStateException("RESPONSE_WRITER_ALREADY_SELECTED");
            binary = true;
            return stream;
        }

        @Override public PrintWriter getWriter() throws IOException {
            if (binary) throw new IllegalStateException("RESPONSE_STREAM_ALREADY_SELECTED");
            if (writer == null) writer = new PrintWriter(new OutputStreamWriter(stream, getCharacterEncoding()));
            return writer;
        }

        @Override public void flushBuffer() throws IOException {
            if (writer != null) writer.flush();
            else stream.flush();
            if (stream.failure() != null) throw stream.failure();
        }
    }
}
