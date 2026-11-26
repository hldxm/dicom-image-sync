package com.ykys.syncmonitor.collect;

import com.ykys.syncmonitor.collect.model.StorageData;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;

/** 按真实采样时间拟合最近七天趋势；缺测、过期、容量改变时不外推。 */
final class CapacityProjection {
    private static final long HOUR = 3_600_000L;

    static final class Sample {
        final long at;
        final double totalGb;
        final double usedGb;
        Sample(long at, double totalGb, double usedGb) {
            this.at = at;
            this.totalGb = totalGb;
            this.usedGb = usedGb;
        }
    }

    static StorageData.Projection unavailable(String note) {
        StorageData.Projection p = new StorageData.Projection();
        p.status = "unavailable";
        p.note = note;
        return p;
    }

    static StorageData.Projection calculate(StorageData.FsUsage fs, List<Sample> input, long now) {
        StorageData.Projection p = unavailable("至少需要覆盖 24 小时的连续有效采样");
        if (fs == null || !Double.isFinite(fs.totalGb) || fs.totalGb <= 0) return p;
        p.usedPercent = fs.percent;
        List<Sample> samples = new ArrayList<>(input);
        samples.sort(Comparator.comparingLong(sample -> sample.at));
        p.sampleCount = samples.size();
        if (samples.isEmpty()) return p;
        Sample first = samples.get(0), last = samples.get(samples.size() - 1);
        p.sampledFrom = format(first.at);
        p.sampledTo = format(last.at);
        p.observedHours = (last.at - first.at) / (double) HOUR;
        if (last.at > now || now - last.at > 2 * HOUR) {
            p.note = "最新趋势样本已过期或时间异常，暂停预测";
            return p;
        }
        for (int i = 0; i < samples.size(); i++) {
            Sample s = samples.get(i);
            if (!Double.isFinite(s.usedGb) || s.usedGb < 0 || s.usedGb > s.totalGb
                    || !Double.isFinite(s.totalGb) || Math.abs(s.totalGb - fs.totalGb) > fs.totalGb * 0.001) {
                p.note = "容量发生变化或采样异常，等待新的稳定样本";
                return p;
            }
            if (i > 0 && (s.at <= samples.get(i - 1).at || s.at - samples.get(i - 1).at > 3 * HOUR)) {
                p.note = "趋势采样重复或存在超过 3 小时的缺口，暂停预测";
                return p;
            }
        }
        if (samples.size() < 8 || p.observedHours < 24) return p;
        double xMean = 0, yMean = 0;
        for (Sample s : samples) {
            xMean += (s.at - first.at) / (24.0 * HOUR);
            yMean += s.usedGb;
        }
        xMean /= samples.size();
        yMean /= samples.size();
        double numerator = 0, denominator = 0;
        for (Sample s : samples) {
            double x = (s.at - first.at) / (24.0 * HOUR) - xMean;
            numerator += x * (s.usedGb - yMean);
            denominator += x * x;
        }
        double growth = numerator / denominator;
        if (!Double.isFinite(growth)) return p;
        p.growthGbPerDay7d = growth;
        if (growth <= 0) {
            p.status = "stable";
            p.note = "观测期间占用持平或下降，不推算耗尽时间";
        } else {
            p.status = "ready";
            p.daysLeft = Math.max(0, fs.freeGb) / growth;
            p.note = "基于当前挂载端报告值与实测趋势线性外推，不代表物理磁盘剩余寿命";
        }
        return p;
    }

    private static String format(long timestamp) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(timestamp));
    }
}
