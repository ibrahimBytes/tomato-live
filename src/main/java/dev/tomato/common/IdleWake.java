package dev.tomato.common;

import java.util.EnumMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Opt-in single-process idle gates. The database remains authoritative.
 * Startup always probes; only a successful empty query may close a gate.
 * An after-commit generation change invalidates every previously closed gate.
 */
@Component
public final class IdleWake {
    public enum Lane { JOBS, OUTBOX, OFFERS }
    private final boolean enabled;
    private final AtomicLong generation = new AtomicLong();
    private final EnumMap<Lane,AtomicLong> idleAt = new EnumMap<>(Lane.class);

    public IdleWake(@Value("${tomato.idle-aware-enabled:false}") boolean enabled) {
        this.enabled=enabled;
        for (Lane lane : Lane.values()) idleAt.put(lane,new AtomicLong(-1));
    }
    public boolean enabled() { return enabled; }
    public long generation() { return generation.get(); }
    public boolean idle(Lane lane) {
        return enabled && idleAt.get(lane).get()==generation.get();
    }
    /** Record only the generation observed before the durable-empty query. */
    public void markIdle(Lane lane,long observedGeneration) {
        if (enabled) idleAt.get(lane).set(observedGeneration);
    }
    public void signal() {
        if (enabled) generation.incrementAndGet();
    }
    /** No DB, Redis, or dispatch work runs on the committing HTTP thread. */
    public void afterCommit() {
        if (!enabled) return;
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { signal(); }
                @Override public void afterCompletion(int status) {
                    // If DB commit happened but its network acknowledgement was lost,
                    // reconcile instead of assuming the durable job does not exist.
                    if (status==STATUS_UNKNOWN) signal();
                }
            });
        } else {
            // A direct nontransactional caller has already completed its write.
            signal();
        }
    }
}
