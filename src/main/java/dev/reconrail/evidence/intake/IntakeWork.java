package dev.reconrail.evidence.intake;

import java.util.UUID;

record IntakeWork(int version,UUID workspaceId,UUID caseId,UUID intakeId,long accountGeneration,long caseGeneration) {
    IntakeWork {if(version!=1||workspaceId==null||caseId==null||intakeId==null||accountGeneration<1||caseGeneration<1)throw new IllegalArgumentException();}
}
