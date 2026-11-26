package com.ykys.dicomparser.testsupport;

import com.ykys.dicomparser.domain.model.BatchSnapshot;
import com.ykys.dicomparser.domain.model.StudyJobKey;
import com.ykys.dicomparser.domain.model.RemoteFileKey;
import com.ykys.dicomparser.domain.model.RemoteFileSnapshot;

import java.time.Instant;
import java.util.Comparator;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 快照测试脚手架：可变构建器生成不可变 BatchSnapshot。
 */
public final class TestSnapshots {

    private TestSnapshots() {
    }

    public static Builder builder(StudyJobKey jobKey, Instant observedAt) {
        return new Builder(jobKey, "st/a", observedAt);
    }

    public static Builder builder(StudyJobKey jobKey, String remoteStudyRoot, Instant observedAt) {
        return new Builder(jobKey, remoteStudyRoot, observedAt);
    }

    public static RemoteFileSnapshot file(String endpointId, String relativePath, long size,
                                          Instant modifiedTime, String remoteDigest) {
        return new RemoteFileSnapshot(
                new RemoteFileKey(endpointId, relativePath),
                new TreeSet<String>(),
                "/study-root",
                size,
                modifiedTime,
                remoteDigest,
                false);
    }

    public static RemoteFileSnapshot directory(String endpointId, String relativePath) {
        return new RemoteFileSnapshot(
                new RemoteFileKey(endpointId, relativePath),
                new TreeSet<String>(),
                "/study-root",
                0L,
                null,
                null,
                true);
    }

    public static final class Builder {

        private final StudyJobKey jobKey;
        private final String remoteStudyRoot;
        private final Instant observedAt;
        private final SortedMap<RemoteFileKey, RemoteFileSnapshot> files =
                new TreeMap<>(Comparator.comparing(RemoteFileKey::toString));

        private Builder(StudyJobKey jobKey, String remoteStudyRoot, Instant observedAt) {
            this.jobKey = jobKey;
            this.remoteStudyRoot = remoteStudyRoot;
            this.observedAt = observedAt;
        }

        public Builder add(RemoteFileSnapshot snapshot) {
            files.put(snapshot.getKey(), snapshot);
            return this;
        }

        public BatchSnapshot build() {
            return new BatchSnapshot(jobKey, remoteStudyRoot, files, observedAt);
        }
    }
}
