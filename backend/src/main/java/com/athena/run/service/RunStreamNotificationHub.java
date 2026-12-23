package com.athena.run.service;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.stereotype.Component;

/**
 * 进程内 Run Stream 唤醒中心：按 runId 维护活跃 SSE 订阅者的合并唤醒信号。
 */
@Component
public class RunStreamNotificationHub {

    private final ConcurrentHashMap<String, Set<RunWakeupSignal>> subscribersByRunId =
            new ConcurrentHashMap<>();

    public Subscription register(String runId) {
        Objects.requireNonNull(runId, "runId must not be null");
        RunWakeupSignal signal = new RunWakeupSignal();
        subscribersByRunId.compute(
                runId,
                (key, set) -> {
                    Set<RunWakeupSignal> target =
                            set != null ? set : ConcurrentHashMap.newKeySet();
                    target.add(signal);
                    return target;
                });
        return new Subscription(runId, signal);
    }

    public void notifyRun(String runId) {
        notifyInternal(runId, false);
    }

    public void notifyRunEvent(String runId) {
        notifyInternal(runId, true);
    }

    private void notifyInternal(String runId, boolean hasEvent) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        Set<RunWakeupSignal> set = subscribersByRunId.get(runId);
        if (set == null || set.isEmpty()) {
            return;
        }
        for (RunWakeupSignal signal : set) {
            signal.wake(hasEvent);
        }
    }

    public void wakeAll() {
        for (Set<RunWakeupSignal> set : subscribersByRunId.values()) {
            for (RunWakeupSignal signal : set) {
                signal.wake(false);
            }
        }
    }

    public int activeSubscriberCount() {
        int total = 0;
        for (Set<RunWakeupSignal> set : subscribersByRunId.values()) {
            total += set.size();
        }
        return total;
    }

    private void unregister(String runId, RunWakeupSignal signal) {
        subscribersByRunId.computeIfPresent(
                runId,
                (key, set) -> {
                    set.remove(signal);
                    return set.isEmpty() ? null : set;
                });
    }

    private static final class RunWakeupSignal {
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition condition = lock.newCondition();
        private boolean signaled;
        private boolean eventPending;

        void wake(boolean hasEvent) {
            lock.lock();
            try {
                if (hasEvent) {
                    eventPending = true;
                }
                if (!signaled) {
                    signaled = true;
                    condition.signalAll();
                }
            } finally {
                lock.unlock();
            }
        }

        boolean consumeEventPending() {
            lock.lock();
            try {
                boolean pending = eventPending;
                eventPending = false;
                return pending;
            } finally {
                lock.unlock();
            }
        }

        boolean await(long timeoutMs) throws InterruptedException {
            lock.lock();
            try {
                if (signaled) {
                    signaled = false;
                    return true;
                }
                if (timeoutMs <= 0L) {
                    return false;
                }
                long remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
                while (!signaled) {
                    if (remainingNanos <= 0L) {
                        return false;
                    }
                    remainingNanos = condition.awaitNanos(remainingNanos);
                }
                signaled = false;
                return true;
            } finally {
                lock.unlock();
            }
        }
    }

    public final class Subscription implements AutoCloseable {
        private final String runId;
        private final RunWakeupSignal signal;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private Subscription(String runId, RunWakeupSignal signal) {
            this.runId = runId;
            this.signal = signal;
        }

        public boolean await(long timeoutMs) throws InterruptedException {
            if (closed.get()) {
                return true;
            }
            return signal.await(timeoutMs);
        }

        public boolean consumeEventPending() {
            return signal.consumeEventPending();
        }

        public void wake() {
            signal.wake(false);
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                unregister(runId, signal);
            }
        }
    }
}
