package dev.reconrail.lifecycle;

import java.util.UUID;

/** Removes a confirmed unowned staging handle and reports whether it is absent. */
@FunctionalInterface
public interface StagingDeletion {
    boolean remove(UUID handle);
}
