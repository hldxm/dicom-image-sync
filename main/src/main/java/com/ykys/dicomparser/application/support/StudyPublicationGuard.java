package com.ykys.dicomparser.application.support;

import org.springframework.stereotype.Component;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Serializes publication and registration of one Study across source jobs.
 * Like ExamExecutionGuard, this relies on the existing single-writer deployment contract.
 * Fixed stripes bound memory; tryLock avoids blocking workers behind a busy Study.
 */
@Component
public class StudyPublicationGuard {
    private final ReentrantLock[] locks = new ReentrantLock[1024];

    public StudyPublicationGuard() {
        for (int i = 0; i < locks.length; i++) locks[i] = new ReentrantLock();
    }

    public Lease tryAcquire(String hospital, String studyUid) {
        ReentrantLock lock = locks[Math.floorMod((hospital + "/" + studyUid).hashCode(), locks.length)];
        return lock.tryLock() ? new Lease(lock) : null;
    }

    public static final class Lease implements AutoCloseable {
        private final ReentrantLock lock;
        private Lease(ReentrantLock lock) { this.lock = lock; }
        @Override public void close() { lock.unlock(); }
    }
}
