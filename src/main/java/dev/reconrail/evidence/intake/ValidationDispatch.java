package dev.reconrail.evidence.intake;

import java.util.concurrent.atomic.AtomicBoolean;

final class ValidationDispatch {
    private final ValidationWorker worker;
    private final AtomicBoolean active = new AtomicBoolean();

    ValidationDispatch(ValidationWorker worker) {
        this.worker = worker;
    }

    void execute(IntakeWork work) {
        if (!active.compareAndSet(false, true)) {
            throw new ValidationBusy();
        }
        try {
            worker.execute(work);
        } finally {
            active.set(false);
        }
    }

    static final class ValidationBusy extends RuntimeException {
        ValidationBusy() {
            super("VALIDATION_BUSY", null, false, false);
        }
    }
}
