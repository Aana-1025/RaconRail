package dev.reconrail.access;

import static org.junit.jupiter.api.Assertions.*;
import dev.reconrail.lifecycle.IoGate;
import dev.reconrail.lifecycle.JdbcAuthorityProbe;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

@EnabledIfEnvironmentVariable(named="RR_LIFECYCLE_TESTS", matches="1")
class PrivateResponseJdbcIT {
    @Test void productionFilterDiscardsPrefetchedResponseAfterCaseDenial() throws Exception {
        var database=new PGSimpleDataSource();
        database.setURL(System.getenv("RR_TEST_JDBC_URL"));
        database.setUser(System.getenv("RR_TEST_JDBC_USER"));
        database.setPassword(System.getenv("RR_TEST_JDBC_PASSWORD"));
        var authority=new JdbcAuthorityProbe(new JdbcTemplate(database),new DataSourceTransactionManager(database));
        var accountId=UUID.fromString(System.getenv("RR_TEST_ACCOUNT_ID"));
        var workspace=UUID.fromString(System.getenv("RR_TEST_WORKSPACE_ID"));
        var caseId=UUID.fromString(System.getenv("RR_TEST_CASE_ID"));
        var scope=authority.ownedCase(accountId,7,workspace,caseId);
        var principal=new AppPrincipal(accountId,workspace,7,Instant.EPOCH,Instant.EPOCH,Instant.EPOCH);
        SecurityContextHolder.getContext().setAuthentication(
            UsernamePasswordAuthenticationToken.authenticated(principal,null,List.of()));
        try {
            for(String path:List.of("/api/v1/cases", "/api/v1/%63ases/"+caseId)) {
                var gate=new IoGate();
                var output=new MockHttpServletResponse();
                var filter=new PrivateResponseGate(gate,authority);
                filter.doFilter(new MockHttpServletRequest("GET",path),output,(request,response)->{
                    var http=(HttpServletResponse)response;
                    http.setHeader("ETag","private-validator");
                    try {
                        assertEquals(IoGate.DrainResult.DRAINED,gate.prepareDeny(scope));
                        assertTrue(gate.fence(scope,Duration.ofSeconds(1),()->{}));
                    }catch(Exception failure){throw new AssertionError(failure);}
                    http.getWriter().write("private-case-buffer");
                });
                assertEquals(503,output.getStatus());
                assertNull(output.getHeader("ETag"));
                assertEquals("no-store",output.getHeader("Cache-Control"));
                assertFalse(output.getContentAsString().contains("private-case-buffer"));
            }
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
