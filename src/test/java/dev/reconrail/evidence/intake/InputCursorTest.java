package dev.reconrail.evidence.intake;

import static org.junit.jupiter.api.Assertions.*;
import dev.reconrail.access.AppPrincipal;
import java.time.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class InputCursorTest {
    private final UUID account=UUID.randomUUID(),workspace=UUID.randomUUID(),caseId=UUID.randomUUID(),input=UUID.randomUUID();
    private final AppPrincipal principal=new AppPrincipal(account,workspace,7,Instant.EPOCH,Instant.EPOCH,Instant.EPOCH);
    @Test void bindsInputPositionToCurrentAuthorityAndPage(){var cursor=new InputCursor(Clock.fixed(Instant.parse("2026-11-22T05:00:00Z"),ZoneOffset.UTC));String token=cursor.inputs(principal,caseId,20,9);assertEquals(9,cursor.inputPosition(token,principal,caseId,20));assertThrows(IntakeProblem.class,()->cursor.inputPosition(token,principal,caseId,10));assertThrows(IntakeProblem.class,()->cursor.inputPosition(token,new AppPrincipal(account,workspace,8,Instant.EPOCH,Instant.EPOCH,Instant.EPOCH),caseId,20));String tampered=token.substring(0,token.length()-1)+(token.endsWith("A")?"B":"A");assertThrows(IntakeProblem.class,()->cursor.inputPosition(tampered,principal,caseId,20));}
    @Test void bindsRecordPositionToInputAndExactId(){var cursor=new InputCursor(Clock.fixed(Instant.parse("2026-11-22T05:00:00Z"),ZoneOffset.UTC));var expected=new InputCursor.RecordPosition(2,11,"ch_éxact");String token=cursor.records(principal,caseId,input,50,expected);assertEquals(expected,cursor.recordPosition(token,principal,caseId,input,50));assertThrows(IntakeProblem.class,()->cursor.recordPosition(token,principal,caseId,UUID.randomUUID(),50));}
}
