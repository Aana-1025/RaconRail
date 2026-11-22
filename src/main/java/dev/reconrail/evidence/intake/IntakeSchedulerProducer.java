package dev.reconrail.evidence.intake;

import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.task.Task;
import java.time.Instant;

final class IntakeSchedulerProducer {
    private final SchedulerClient client;private final Task<IntakeWork> task;
    IntakeSchedulerProducer(SchedulerClient client,Task<IntakeWork> task){this.client=client;this.task=task;}
    void schedule(IntakeWork work,Instant now){if(!client.scheduleIfNotExists(task.instance(work.intakeId().toString(),work),now))throw new IllegalStateException("DUPLICATE_VALIDATION_TASK");}
}
