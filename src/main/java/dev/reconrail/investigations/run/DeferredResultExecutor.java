package dev.reconrail.investigations.run;

import org.springframework.context.annotation.Profile;import org.springframework.stereotype.Component;

/** RR-12 replaces this seam with bounded evaluation/output persistence. */
@Component @Profile("auth") final class DeferredResultExecutor implements RunAttemptExecutor {
    @Override public void execute(RunWorker.Claim claim){throw new ResultStageUnavailable();}
    static final class ResultStageUnavailable extends RuntimeException {ResultStageUnavailable(){super("RESULT_STAGE_NOT_AVAILABLE",null,false,false);}}
}
