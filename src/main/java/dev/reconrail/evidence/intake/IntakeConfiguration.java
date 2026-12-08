package dev.reconrail.evidence.intake;

import com.github.kagkarlsson.scheduler.*;
import com.github.kagkarlsson.scheduler.serializer.Serializer;
import com.github.kagkarlsson.scheduler.task.FailureHandler;
import com.github.kagkarlsson.scheduler.task.Task;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.zaxxer.hikari.*;
import dev.reconrail.investigations.run.*;
import dev.reconrail.lifecycle.IoGate;
import dev.reconrail.lifecycle.JdbcAuthorityProbe;
import dev.reconrail.lifecycle.StagingDeletion;
import java.nio.file.Path;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;

@Configuration
@Profile("auth")
class IntakeConfiguration {
    private static final Duration POLL_INTERVAL = Duration.ofSeconds(1);
    @Bean StagingStore stagingStore(Environment e,IoGate gate,JdbcAuthorityProbe authority){long floor=Long.parseLong(required(e,"rr.intake.free-space-floor-bytes"));if(floor<0)throw new IllegalStateException("INVALID_INTAKE_CONFIGURATION");return new StagingStore(Path.of(required(e,"rr.intake.staging-root")),floor,gate,authority);}
    @Bean StagingDeletion stagingDeletion(StagingStore staging){return staging::delete;}
    @Bean(name="workerDataSource",destroyMethod="close") HikariDataSource workerDataSource(Environment e){return pool(e,"rr.worker",4,"rr-worker");}
    @Bean(name="maintenanceDataSource",destroyMethod="close") HikariDataSource maintenanceDataSource(Environment e){return pool(e,"rr.maintenance",2,"rr-maintenance");}
    @Bean JdbcTemplate workerJdbc(@Qualifier("workerDataSource")DataSource source){return new JdbcTemplate(source);}
    @Bean JdbcTemplate maintenanceJdbc(@Qualifier("maintenanceDataSource")DataSource source){return new JdbcTemplate(source);}
    @Bean DataSourceTransactionManager workerTransactions(@Qualifier("workerDataSource")DataSource source){return new DataSourceTransactionManager(source);}
    @Bean DataSourceTransactionManager maintenanceTransactions(@Qualifier("maintenanceDataSource")DataSource source){return new DataSourceTransactionManager(source);}
    @Bean Serializer validationSerializer(){return new ValidationTaskSerializer();}
    @Bean ValidationDispatch validationDispatch(ValidationWorker worker){return new ValidationDispatch(worker);}
    @Bean Task<IntakeWork> validationTask(ValidationDispatch dispatch) {
        var whenBusy = new FailureHandler.OnFailureRetryLater<IntakeWork>(POLL_INTERVAL);
        var onFailure = new FailureHandler.OnFailureRetryLater<IntakeWork>(Duration.ofMinutes(5));
        return Tasks.oneTime("rr-validate-intake-v1", IntakeWork.class)
            .onFailure((completed, operations) -> {
                var handler = completed.getCause().orElse(null) instanceof ValidationDispatch.ValidationBusy
                    ? whenBusy : onFailure;
                handler.onFailure(completed, operations);
            })
            .onDeadExecutionRevive()
            .execute((instance, context) -> dispatch.execute(instance.getData()));
    }
    @Bean Task<RunWork> analysisTask(RunWorker worker){return Tasks.oneTime("rr-analysis-run-v1",RunWork.class).onFailureRetryLater().execute((instance,context)->worker.execute(instance.getData()));}
    @Bean IntakeSchedulerProducer intakeSchedulerProducer(@Qualifier("controlDataSource")DataSource control,Task<IntakeWork> task,Serializer serializer){DataSource aware=new TransactionAwareDataSourceProxy(control);SchedulerClient client=SchedulerClient.Builder.create(aware,task).tableName("rr_internal.scheduled_tasks").serializer(serializer).build();return new IntakeSchedulerProducer(client,task);}
    @Bean(initMethod="start",destroyMethod="stop") Scheduler validationScheduler(@Qualifier("maintenanceDataSource")DataSource maintenance,Task<IntakeWork> task,Task<RunWork> analysisTask,@Qualifier("deletionCleanupTask")Task<?> cleanupTask,Serializer serializer){return Scheduler.create(maintenance,task,analysisTask,cleanupTask).threads(3).pollingInterval(POLL_INTERVAL).heartbeatInterval(Duration.ofSeconds(10)).missedHeartbeatsLimit(6).tableName("rr_internal.scheduled_tasks").serializer(serializer).shutdownMaxWait(Duration.ofSeconds(15)).build();}
    @Bean RunSchedulerProducer runSchedulerProducer(@Qualifier("controlDataSource")DataSource control,Task<RunWork> analysisTask,Serializer serializer){DataSource aware=new TransactionAwareDataSourceProxy(control);SchedulerClient client=SchedulerClient.Builder.create(aware,analysisTask).tableName("rr_internal.scheduled_tasks").serializer(serializer).build();return new RunSchedulerProducer(client,analysisTask);}
    private static HikariDataSource pool(Environment e,String prefix,int max,String name){var c=new HikariConfig();c.setJdbcUrl(required(e,prefix+".jdbc-url"));c.setUsername(required(e,prefix+".jdbc-user"));c.setPassword(required(e,prefix+".jdbc-password"));c.setMaximumPoolSize(max);c.setMinimumIdle(0);c.setConnectionTimeout(1000);c.setPoolName(name);c.setConnectionInitSql("SET TIME ZONE 'UTC'");return new HikariDataSource(c);}
    private static String required(Environment e,String name){String value=e.getProperty(name);if(value==null||value.isBlank())throw new IllegalStateException("MISSING_INTAKE_CONFIGURATION");return value;}
}
