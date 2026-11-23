package dev.reconrail.investigations.run;

import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.task.Task;
import java.time.Instant;

public final class RunSchedulerProducer {
    private final SchedulerClient client;private final Task<RunWork> task;
    public RunSchedulerProducer(SchedulerClient client,Task<RunWork> task){this.client=client;this.task=task;}
    public void schedule(RunWork work,Instant at){if(!client.scheduleIfNotExists(task.instance(work.runId().toString(),work),at))throw new IllegalStateException("DUPLICATE_RUN_TASK");}
}
