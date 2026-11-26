package com.ykys.dicomparser.application.support;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** traceId 只用于日志关联：格式固定、进程内唯一（代码设计 3.2 / 13.1） */
class ProcessingTraceFactoryTest {

    @Test
    void traceIdUsesDlPrefixAndIsUnique() {
        ProcessingTraceFactory factory = new ProcessingTraceFactory();
        Set<String> seen = new HashSet<String>();
        for (int i = 0; i < 1000; i++) {
            String traceId = factory.create("dom/1");
            assertTrue(traceId.startsWith("dl-"), traceId);
            assertTrue(seen.add(traceId), "重复 traceId: " + traceId);
        }
    }

    @Test
    void sameKeyGetsDistinctTraceIdsPerAttempt() {
        ProcessingTraceFactory factory = new ProcessingTraceFactory();
        String key = "dom/42";
        String first = factory.create(key);
        String second = factory.create(key);
        assertTrue(!first.equals(second));
        String[] parts = first.split("-");
        assertEquals(3, parts.length); // dl-<bootTag>-<seq> 三段
        assertEquals("dl", parts[0]);
    }
}
