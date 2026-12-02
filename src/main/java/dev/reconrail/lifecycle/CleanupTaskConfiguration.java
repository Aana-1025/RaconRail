package dev.reconrail.lifecycle;

import com.github.kagkarlsson.scheduler.task.CompletionHandler.OnCompleteRemove;
import com.github.kagkarlsson.scheduler.task.CompletionHandler.OnCompleteReschedule;
import com.github.kagkarlsson.scheduler.task.Task;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.FixedDelay;
import dev.reconrail.investigations.run.RunRuntime;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

@Configuration
@Profile("auth")
class CleanupTaskConfiguration {
    @Bean
    Task<CleanupSchedule.Work> deletionCleanupTask(@Qualifier("maintenanceJdbc") JdbcTemplate maintenance,
            @Qualifier("maintenanceTransactions") DataSourceTransactionManager manager, IoGate gate,
            RunRuntime runtime, StagingDeletion staging) {
        return task(new DeletionCleanup(maintenance, manager, gate, runtime::id, runtime::verifiedExit, staging));
    }

    static Task<CleanupSchedule.Work> task(DeletionCleanup cleanup) {
        var waiting = FixedDelay.ofSeconds(15);
        return Tasks.custom(CleanupSchedule.TASK).onFailureReschedule(waiting).onDeadExecutionRevive()
            .execute((task, context) -> {
                var work = task.getData();
                if (!task.getId().equals(work.operationId().toString())) {
                    throw new IllegalStateException("CLEANUP_TASK_IDENTITY_CONFLICT");
                }
                return switch (cleanup.step(work)) {
                    case ADVANCED -> new OnCompleteReschedule<>(FixedDelay.ofSeconds(1));
                    case WAITING -> new OnCompleteReschedule<>(waiting);
                    case COMPLETE -> new OnCompleteRemove<>();
                };
            });
    }
}
