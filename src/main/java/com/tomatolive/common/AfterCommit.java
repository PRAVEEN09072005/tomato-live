package com.tomatolive.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Runs side effects (Redis dispatch enqueue, SSE fan-out) only after the surrounding
 * database transaction commits. This prevents workers or clients observing uncommitted state.
 */
public final class AfterCommit {

    private static final Logger log = LoggerFactory.getLogger(AfterCommit.class);

    private AfterCommit() {
    }

    public static void run(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    safeRun(action);
                }
            });
        } else {
            safeRun(action);
        }
    }

    private static void safeRun(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ex) {
            // The database commit already succeeded; a downstream side-effect failure must not
            // turn a committed state transition into an HTTP 500. Periodic scanners recover dispatch.
            log.error("Post-commit side effect failed", ex);
        }
    }
}
