package dev.reconrail.lifecycle;

/**
 * Adapter contract for live destructive commands. An append may be acknowledged only after
 * independent durability is confirmed. Implementations also supply the trusted recovery plan.
 */
public interface IndependentDeletionJournal extends IntentJournal, StartupRecovery.Plan { }
