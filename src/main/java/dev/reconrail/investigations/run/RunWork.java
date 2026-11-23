package dev.reconrail.investigations.run;

import java.util.UUID;

public record RunWork(int version,UUID workspaceId,UUID caseId,UUID runId,long accountGeneration,long caseGeneration) {
    public RunWork{if(version!=1||workspaceId==null||caseId==null||runId==null||accountGeneration<1||caseGeneration<1)throw new IllegalArgumentException("INVALID_RUN_WORK");}
}
