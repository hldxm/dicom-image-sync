package com.ykys.dicomparser.adapter.ftp;

import com.ykys.dicomparser.domain.model.NightWindow;
import com.ykys.dicomparser.domain.model.ThrottleThroughput;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.time.ZoneId;
import java.util.function.LongSupplier;

/**
 * 下载限速令牌桶（2026-09 白天/夜间分档，桶键=端点 host:port）。
 * 同端点多条流共享一桶（xxx5 四通道共享一条医院出口链路），限速对象
 * 是医院侧带宽而非单条流——四流合计不超过档位速率。
 *
 * <p>档位懒切换：桶不存档位状态、无定时器线程，每次补账看钟按夜间窗
 * 现算档位（峰谷电价式：电表不切模式，20:00 后每度按夜间价计）。
 * 跨界那一拍按新档位补整段间隔，误差被桶容量（1 秒速率）钳在秒级内，
 * 不值得分段精算。看钟成本=补账路径一次时钟读取加两个整数比较
 * （vDSO 时钟），全网数百万次/天合计 CPU 不足 0.1 秒，低于同路径
 * 一次 64KB 拷贝。档位切换打一条 INFO。
 *
 * <p>桶容量 = 当前档位 1 秒速率：整平亚秒突发，长闲置不攒令牌洪水。
 * 补账/扣减在锁内（纯算术），等待在锁外睡眠，锁不阻塞其他流补账。
 */
@Slf4j
public final class ThrottleBucket {

    /** 单次最长等待：到点重评估（低速率防算出超长睡眠，也防测试时钟忘走） */
    private static final long MAX_SLEEP_MILLIS = 60_000L;

    private final String endpointKey;
    private final String hospitalCode;
    private final long dayBytesPerSecond;
    private final long nightBytesPerSecond;
    private final NightWindow nightWindow;
    private final ZoneId zone;
    private final LongSupplier clock;

    private double tokens;
    private long lastRefillMillis;
    private boolean nightTier;
    private long bytesSinceLastDrain;
    private long lastDrainMillis;

    public ThrottleBucket(String endpointKey, String hospitalCode,
                          long dayBytesPerSecond, long nightBytesPerSecond,
                          NightWindow nightWindow, ZoneId zone, LongSupplier clock) {
        if (dayBytesPerSecond <= 0 || nightBytesPerSecond <= 0) {
            throw new IllegalArgumentException("限速速率必须为正（字节/秒）: "
                    + dayBytesPerSecond + "/" + nightBytesPerSecond);
        }
        this.endpointKey = endpointKey;
        this.hospitalCode = hospitalCode;
        this.dayBytesPerSecond = dayBytesPerSecond;
        this.nightBytesPerSecond = nightBytesPerSecond;
        this.nightWindow = nightWindow;
        this.zone = zone;
        this.clock = clock;
        this.lastRefillMillis = clock.getAsLong();
        this.lastDrainMillis = clock.getAsLong();
        this.nightTier = nightWindow.isNight(this.lastRefillMillis, zone);
        // 冷启动预存 1 秒容量：进程刚起/桶刚建时不必让首个读空睡一拍
        this.tokens = currentRatePerSecond();
    }

    public String getEndpointKey() {
        return endpointKey;
    }

    public String getHospitalCode() {
        return hospitalCode;
    }

    public long getDayBytesPerSecond() {
        return dayBytesPerSecond;
    }

    public long getNightBytesPerSecond() {
        return nightBytesPerSecond;
    }

    public NightWindow getNightWindow() {
        return nightWindow;
    }

    /**
     * 放行 n 字节：锁内补账扣减（短给），锁外按剩余所需睡眠等待后重试。
     * 读路径在实读之后按实读字节数调用（64KB 粒度），本端停读时 TCP
     * 接收窗口回缩，发送端随之降速——整形落在医院出口链路上。
     */
    public void acquire(int n) throws IOException {
        int need = n;
        while (need > 0) {
            need -= grant(need);
            if (need == 0) {
                return;
            }
            // 至少睡 1ms：等待算 0 只可能因并发竞态（他流刚清空桶），
            // 不睡会空转重试；只按"下一段可整块放行"计睡（waitMillisForNextChunk）
            long sleepMillis = Math.max(1L,
                    Math.min(waitMillisForNextChunk(need), MAX_SLEEP_MILLIS));
            try {
                Thread.sleep(sleepMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("下载限速等待被中断: " + endpointKey);
            }
        }
    }

    /** 补账并放行至多 n 字节；返回实得（短给，0=桶空）；包内可见供单测断言补账数学 */
    synchronized int grant(int n) {
        refill();
        int granted = (int) Math.min(n, (long) tokens);
        if (granted > 0) {
            tokens -= granted;
            bytesSinceLastDrain += granted;
        }
        return granted;
    }

    /** 凑齐 n 字节还需等待的毫秒（按当前档位速率，含桶内零头令牌）；
     *  仅单测断言补账数学用——acquire 不按全量计睡（见 waitMillisForNextChunk） */
    synchronized long waitMillisFor(int n) {
        refill();
        double remaining = n - tokens;
        if (remaining <= 0) {
            return 0L;
        }
        return (long) Math.ceil(remaining * 1000.0 / currentRatePerSecond());
    }

    /**
     * 下一段可整块放行的等待毫秒（外审 R4，2026-09-24）：只等"再攒满
     * min(need, 速率) 个字节"即桶容量上限，而非凑齐整个 need。桶容量恒为
     * 1 秒速率，need 超过容量时按全量计睡的睡眠期间超出容量的令牌被补账
     * 钳制丢弃——醒来只有 1 桶令牌可取，吞吐被压到远低于档位（1KiB/s 档
     * 取 64KB 块实测需 ~2010s 而非 ~63s）。分块等待每拍至多睡 1 秒，
     * 醒来即有满桶令牌，总等待收敛到理论值 need/rate。
     */
    synchronized long waitMillisForNextChunk(int need) {
        refill();
        long rate = currentRatePerSecond();
        double remaining = Math.min((long) need, rate) - tokens;
        if (remaining <= 0) {
            return 0L;
        }
        return (long) Math.ceil(remaining * 1000.0 / rate);
    }

    /** 清零式取数：自上次取数以来的放行字节（小时事件口径） */
    public synchronized ThrottleThroughput drain() {
        long now = clock.getAsLong();
        ThrottleThroughput sample = new ThrottleThroughput(
                endpointKey, hospitalCode, bytesSinceLastDrain,
                Math.max(0L, now - lastDrainMillis), nightTier);
        bytesSinceLastDrain = 0;
        lastDrainMillis = now;
        return sample;
    }

    /** 看钟补账 + 懒切换档位（锁内调用；elapsed<=0 不动令牌，档位判读照常） */
    private void refill() {
        long now = clock.getAsLong();
        boolean night = nightWindow.isNight(now, zone);
        if (night != nightTier) {
            long previousRate = currentRatePerSecond();
            nightTier = night;
            log.info("FTP 下载限速档位切换: {} ({}) {} -> {} MB/s", endpointKey, hospitalCode,
                    String.format("%.1f", previousRate / 1048576.0),
                    String.format("%.1f", currentRatePerSecond() / 1048576.0));
        }
        long elapsed = now - lastRefillMillis;
        if (elapsed > 0) {
            double rate = currentRatePerSecond();
            tokens = Math.min(rate, tokens + rate * elapsed / 1000.0);
            lastRefillMillis = now;
        }
    }

    private long currentRatePerSecond() {
        return nightTier ? nightBytesPerSecond : dayBytesPerSecond;
    }
}
