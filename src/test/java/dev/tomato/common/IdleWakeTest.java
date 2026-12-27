package dev.tomato.common;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;

class IdleWakeTest {
    @Test void startupProbesAndConcurrentSignalCannotBeLostByEmptyResult() {
        var w=new IdleWake(true);
        for (var lane:IdleWake.Lane.values()) assertFalse(w.idle(lane));
        long before=w.generation();
        w.signal(); // a commit occurs just before the empty result is installed
        w.markIdle(IdleWake.Lane.JOBS,before);
        assertFalse(w.idle(IdleWake.Lane.JOBS));
        w.markIdle(IdleWake.Lane.JOBS,w.generation());
        assertTrue(w.idle(IdleWake.Lane.JOBS));
        w.signal();
        assertFalse(w.idle(IdleWake.Lane.JOBS));
    }

    @Test void commitWakesButRollbackDoesNot() {
        var w=new IdleWake(true);
        long before=w.generation();
        TransactionSynchronizationManager.initSynchronization();
        try {
            w.afterCommit();
            assertEquals(before,w.generation());
            TransactionSynchronizationManager.getSynchronizations().forEach(s->s.afterCommit());
            assertEquals(before+1,w.generation());
        } finally { TransactionSynchronizationManager.clearSynchronization(); }
        long committed=w.generation();
        TransactionSynchronizationManager.initSynchronization();
        try {
            w.afterCommit();
            TransactionSynchronizationManager.getSynchronizations().forEach(s->s.afterCompletion(1));
        } finally { TransactionSynchronizationManager.clearSynchronization(); }
        assertEquals(committed,w.generation());
        TransactionSynchronizationManager.initSynchronization();
        try {
            w.afterCommit();
            TransactionSynchronizationManager.getSynchronizations().forEach(s->s.afterCompletion(2));
        } finally { TransactionSynchronizationManager.clearSynchronization(); }
        assertEquals(committed+1,w.generation(),"unknown commit outcome must reconcile");
    }

    @Test void offPreservesContinuousSchedulerBehavior() {
        var w=new IdleWake(false);
        var before=w.generation();
        w.markIdle(IdleWake.Lane.JOBS,before);
        w.signal();
        assertEquals(before,w.generation());
        assertFalse(w.idle(IdleWake.Lane.JOBS));
    }
}
