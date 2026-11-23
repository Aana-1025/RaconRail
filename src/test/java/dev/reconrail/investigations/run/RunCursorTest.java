package dev.reconrail.investigations.run;

import static org.junit.jupiter.api.Assertions.*;import dev.reconrail.access.AppPrincipal;import java.time.*;import java.util.UUID;import org.junit.jupiter.api.Test;

class RunCursorTest {
    @Test void cursorIsCanonicalAndBoundToAuthorityCaseAndPage(){Clock clock=Clock.fixed(Instant.parse("2026-11-23T00:00:00Z"),ZoneOffset.UTC);var cursor=new RunCursor(clock);UUID account=UUID.randomUUID(),workspace=UUID.randomUUID(),caseId=UUID.randomUUID(),run=UUID.randomUUID();var p=new AppPrincipal(account,workspace,1,Instant.EPOCH,Instant.EPOCH,Instant.EPOCH);var expected=new RunCursor.Position(Instant.parse("2026-11-23T00:00:00.123456Z"),run);String token=cursor.encode(p,caseId,20,expected);assertEquals(expected,cursor.decode(token,p,caseId,20));assertThrows(RunProblem.class,()->cursor.decode(token,p,caseId,10));assertThrows(RunProblem.class,()->cursor.decode(token,p,UUID.randomUUID(),20));String tampered=token.substring(0,token.length()-1)+(token.endsWith("A")?"B":"A");assertThrows(RunProblem.class,()->cursor.decode(tampered,p,caseId,20));}
}
