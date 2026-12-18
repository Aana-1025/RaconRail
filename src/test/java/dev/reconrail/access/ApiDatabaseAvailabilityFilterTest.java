package dev.reconrail.access;

import static org.junit.jupiter.api.Assertions.*;

import jakarta.servlet.ServletException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.CannotCreateTransactionException;

class ApiDatabaseAvailabilityFilterTest {
    private final ApiDatabaseAvailabilityFilter filter = new ApiDatabaseAvailabilityFilter();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @Test
    void mapsWrappedConnectionFailureToSafeApiProblem() throws Exception {
        var failure = new CannotCreateTransactionException("private transaction detail",
                new SQLException("private database detail", "08006"));
        filter.doFilter(request("/api/v1/cases"), response, (req, res) -> { throw new ServletException(failure); });
        assertEquals(503, response.getStatus());
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertTrue(response.getContentType().startsWith("application/problem+json"));
        String body = response.getContentAsString();
        assertTrue(body.contains("\"code\":\"dependency_unavailable\""));
        assertFalse(body.contains("private"));
    }

    @Test
    void preservesUnrelatedTransactionFailure() {
        var failure = new CannotCreateTransactionException("unexpected failure",
                new SQLException("unexpected SQL error", "23505"));
        assertSame(failure, assertThrows(CannotCreateTransactionException.class,
                () -> filter.doFilter(request("/api/v1/cases"), response, (req, res) -> { throw failure; })));
    }

    @Test
    void preservesFailuresOutsideTheApi() {
        var failure = new ServletException(new SQLTransientConnectionException("database unreachable"));
        assertSame(failure, assertThrows(ServletException.class,
                () -> filter.doFilter(request("/guide"), response, (req, res) -> { throw failure; })));
    }

    @Test
    void doesNotRewriteACommittedResponse() throws Exception {
        response.getWriter().write("already sent");
        response.flushBuffer();
        var failure = new ServletException(new SQLTransientConnectionException("database unreachable"));
        assertSame(failure, assertThrows(ServletException.class,
                () -> filter.doFilter(request("/api/v1/cases"), response, (req, res) -> { throw failure; })));
        assertEquals("already sent", response.getContentAsString());
    }

    private static MockHttpServletRequest request(String path) {
        var request = new MockHttpServletRequest("GET", path);
        request.setServletPath(path);
        return request;
    }
}
