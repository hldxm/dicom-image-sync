package com.ykys.dicomparser.adapter.ftp;

import com.ykys.dicomparser.domain.model.NightWindow;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 限速流包装：数据透传、字节计数走桶、close 只委托；含一条真睡节流小步 */
class ThrottledInputStreamTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final NightWindow WINDOW = NightWindow.parse("20:00-07:00");
    private static final long DAY_MILLIS = java.time.ZonedDateTime
            .of(2026, 9, 23, 12, 0, 0, 0, ZONE).toInstant().toEpochMilli();

    private static ThrottleBucket bigBucket() {
        // 速率远大于测试数据量：只验证透传与计数，不触发等待
        return new ThrottleBucket("h:21", "xxx3", 100_000_000, 100_000_000,
                WINDOW, ZONE, System::currentTimeMillis);
    }

    @Test
    void dataPassesThroughUnchanged() throws Exception {
        byte[] payload = new byte[300];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) i;
        }
        ThrottledInputStream stream = new ThrottledInputStream(
                new ByteArrayInputStream(payload), bigBucket());
        byte[] buffer = new byte[128];
        assertEquals(128, stream.read(buffer, 0, 128));
        for (int i = 0; i < 128; i++) {
            assertEquals(payload[i], buffer[i]);
        }
        int singles = 0;
        while (stream.read() >= 0) {
            singles++;
        }
        assertEquals(172, singles);
        assertEquals(-1, stream.read(buffer, 0, 128)); // EOF 透传
    }

    @Test
    void readBytesCountedThroughBucket() throws Exception {
        ThrottleBucket bucket = bigBucket();
        InputStream stream = new ThrottledInputStream(
                new ByteArrayInputStream(new byte[1200]), bucket);
        byte[] buffer = new byte[400];
        stream.read(buffer, 0, 400);
        stream.read(buffer, 0, 400);
        stream.read(buffer, 0, 400);
        stream.close();
        assertEquals(1200L, bucket.drain().getBytes()); // 单字节 read() 的 EOF 不计数
    }

    @Test
    void closeDelegatesWithoutTouchingBucket() throws Exception {
        RecordingStream delegate = new RecordingStream();
        ThrottleBucket bucket = bigBucket();
        ThrottledInputStream stream = new ThrottledInputStream(delegate, bucket);
        stream.close();
        assertTrue(delegate.closed);
        assertEquals(0L, bucket.drain().getBytes());
    }

    @Test
    void throttlesReadsAtConfiguredRate() throws Exception {
        // 100KB/s 桶容量 100KB：第一读 60KB 立得，第二读 60KB 只剩 40KB 令牌，
        // 缺口 20KB 需真睡 ~200ms——端到端节流证据
        ThrottleBucket bucket = new ThrottleBucket("h:21", "xxx3", 100_000, 100_000,
                WINDOW, ZONE, System::currentTimeMillis);
        InputStream stream = new ThrottledInputStream(
                new ByteArrayInputStream(new byte[120_000]), bucket);
        byte[] buffer = new byte[60_000];
        long start = System.nanoTime();
        assertEquals(60_000, stream.read(buffer, 0, 60_000));
        assertEquals(60_000, stream.read(buffer, 0, 60_000));
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMillis >= 150, "第二读应被节流 ~200ms（实测 " + elapsedMillis + "ms）");
        assertTrue(elapsedMillis < 3000, "不应等成超长睡眠（实测 " + elapsedMillis + "ms）");
    }

    private static final class RecordingStream extends InputStream {
        boolean closed;

        @Override
        public int read() throws IOException {
            return -1;
        }

        @Override
        public void close() throws IOException {
            closed = true;
        }
    }
}
