package dev.reconrail.investigations.run;

interface RunAttemptExecutor {
    void execute(RunWorker.Claim claim);
    default boolean cleanup(RunWorker.Claim claim){return true;}
    final class StaleAttempt extends RuntimeException{StaleAttempt(){super("STALE_ATTEMPT",null,false,false);}}
}
