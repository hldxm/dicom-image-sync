package com.ykys.dicomparser.application.support;

import org.junit.jupiter.api.Test;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class StudyPublicationGuardTest {
    @Test void sameStudyCannotPublishAndRegisterConcurrentlyAndReleaseAllowsRetry() throws Exception {
        StudyPublicationGuard guard = new StudyPublicationGuard();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            try (StudyPublicationGuard.Lease first = guard.tryAcquire("xxx1", "study")) {
                assertNotNull(first);
                assertFalse(worker.submit(() -> {
                    StudyPublicationGuard.Lease second = guard.tryAcquire("xxx1", "study");
                    if (second == null) return false;
                    second.close(); return true;
                }).get(5, TimeUnit.SECONDS));
            }
            assertTrue(worker.submit(() -> {
                try (StudyPublicationGuard.Lease retry = guard.tryAcquire("xxx1", "study")) { return retry != null; }
            }).get(5, TimeUnit.SECONDS));
        } finally { worker.shutdownNow(); }
    }
}
