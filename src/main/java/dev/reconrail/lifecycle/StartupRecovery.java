package dev.reconrail.lifecycle;

import java.io.IOException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** Protected startup runs here before the scheduler and authenticated HTTP chain can start. */
public final class StartupRecovery {
    /** In-process proof issued after exact independent recovery admission. */
    public static final class VerifiedExit {
        private final UUID predecessor;
        private final Plan plan;

        private VerifiedExit(UUID predecessor, Plan plan) {
            this.predecessor = predecessor;
            this.plan = plan;
        }

        boolean matches(UUID candidate) { return predecessor.equals(candidate); }
        UUID predecessor() { return predecessor; }

        boolean removeStaged(UUID incarnation, UUID handle) {
            if (!matches(incarnation)) return false;
            try {
                return plan.reconcileStagedHandle(predecessor, handle);
            } catch (IOException unavailable) {
                return false;
            }
        }
    }

    public interface Plan extends RecoveryAdmission.PriorExitVerifier, RecoveryAdmission.IndependentBarrierReader {
        LocalIntentJournal openLocalJournal() throws IOException;
        void reconcile(UUID runtime, IntentJournal.LocalBarrier head) throws IOException;

        /**
         * Confirms that this exact handle is absent from the verified predecessor's original staging
         * footprint, after removal if necessary, or that the entire footprint is verified retired.
         * Use bounded local I/O and recovery evidence established independently of the successor's
         * staging path. Calls are outside DB transactions and must be safe to repeat.
         */
        default boolean reconcileStagedHandle(UUID predecessor, UUID handle) throws IOException { return false; }
    }

    private final JdbcSuppressionReplay store;
    private final StartupStaging staging;
    private final Plan plan;
    private final boolean ordinaryLoopback;

    public StartupRecovery(JdbcTemplate jdbc, PlatformTransactionManager manager, Clock clock,
            Plan plan, boolean ordinaryLoopback) {
        this.store = new JdbcSuppressionReplay(jdbc,manager,clock);
        this.staging = new StartupStaging(jdbc,manager);
        this.plan = plan;
        this.ordinaryLoopback = ordinaryLoopback;
    }

    public void requirePlan() {
        if (plan == null && (!ordinaryLoopback || store.position() != null))
            throw new IllegalStateException("RECOVERY_PROOF_ADAPTER_REQUIRED");
    }

    public VerifiedExit beforeReady(UUID runtime, UUID predecessor) {
        requirePlan();
        if (plan == null) return null;
        if (predecessor == null) throw new IllegalStateException("RECOVERY_PREDECESSOR_REQUIRED");
        var admission = new RecoveryAdmission();
        var exit = new VerifiedExit(predecessor, plan);
        try (var journal = plan.openLocalJournal()) {
            var head = journal.readLocalBarrier();
            journal.requireReplayable(head);
            admission.restoreEpoch(predecessor,head,plan,plan,verified -> {
                apply(runtime,journal,verified);
                plan.reconcile(runtime,verified);
                staging.reconcile(runtime,exit);
                journal.requireReplayable(verified);
            });
            return exit;
        } catch (IOException error) {
            throw new IllegalStateException("RECOVERY_AUTHORITY_UNAVAILABLE",error);
        }
    }

    private void apply(UUID runtime, LocalIntentJournal journal, IntentJournal.LocalBarrier head) throws IOException {
        var cursor=store.position();
        long sequence=cursor==null?0:cursor.sequence();
        byte[] digest=journal.digestAt(head,sequence);
        if (cursor!=null && (!cursor.journal().equals(head.journalId())
                || !MessageDigest.isEqual(cursor.digest(),digest))) throw new IOException("RECOVERY_CURSOR_MISMATCH");
        while (sequence<head.sequence()) {
            var page=journal.readReplayPage(head,sequence);
            if(page.isEmpty())throw new IOException("RECOVERY_PAGE_MISSING");
            for(var record:page) {
                if(record.receipt().sequence()!=sequence+1)throw new IOException("RECOVERY_CHAIN_GAP");
                store.apply(runtime,record,digest);
                sequence=record.receipt().sequence();
                digest=record.receipt().recordDigest();
            }
        }
        if(cursor==null && sequence==0)store.initializeEmpty(runtime,head);
    }

    @Configuration(proxyBeanMethods=false)
    @Profile("auth")
    static class Beans {
        @Bean StartupRecovery startupRecovery(@Qualifier("maintenanceJdbc") JdbcTemplate jdbc,
                @Qualifier("maintenanceTransactions") PlatformTransactionManager manager,
                Clock clock, Environment env, ObjectProvider<Plan> plans) {
            boolean loopback=env.getProperty("rr.auth.development",Boolean.class,false)
                && !env.getProperty("rr.recovery.required",Boolean.class,false);
            return new StartupRecovery(jdbc,manager,clock,plans.getIfAvailable(),loopback);
        }
    }
}
