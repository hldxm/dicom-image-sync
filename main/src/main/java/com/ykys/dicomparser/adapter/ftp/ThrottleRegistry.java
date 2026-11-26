package com.ykys.dicomparser.adapter.ftp;

import com.ykys.dicomparser.config.FTPConfig;
import com.ykys.dicomparser.config.HospitalProfileProperties;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.ThrottleThroughput;
import com.ykys.dicomparser.port.DownloadThrottleMetrics;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 下载限速注册表（2026-09 白天/夜间分档）：启动时从医院配置与
 * ftp-config.ftps 构建 host:port → 令牌桶。桶按端点而非医院码——
 * 同院多通道（xxx5 四码）共享同一台 FTP 服务器与出口链路，一桶管
 * 四通道；同端点重复配置同档 = 合并共享一桶（先到者归属事件院码），
 * 不同档 = 部署歧义启动即拦（两条流各限各的无法实现，医院侧看到的
 * 仍是两档之和）。未配置任何限速 = 空注册表，wrap 原样返回
 * （opt-in，缺省零行为变化）。
 *
 * <p>端点解析只取 host:port（ftp_code 唯一匹配；复用
 * FtpEndpointResolver 的唯一性口径但不引入 application 依赖），
 * 登录/根路径语义与本类无关。
 */
@Component
public class ThrottleRegistry implements DownloadThrottleMetrics {

    private final Map<String, ThrottleBucket> buckets;

    @Autowired
    public ThrottleRegistry(HospitalProfileProperties profileProperties, FTPConfig ftpConfig) {
        this(profileProperties, ftpConfig, System::currentTimeMillis);
    }

    ThrottleRegistry(HospitalProfileProperties profileProperties, FTPConfig ftpConfig,
                     LongSupplier clock) {
        Map<String, ThrottleBucket> built = new LinkedHashMap<String, ThrottleBucket>();
        List<HospitalProfile> sources = new ArrayList<>();
        for (HospitalProfile profile : profileProperties.buildProfiles().values()) {
            sources.add(profile);
            for (HospitalProfile.DiscoverySettings source : profile.getAdditionalSources())
                sources.add(profile.forSource(source.getSourceId()));
        }
        for (HospitalProfile profile : sources) {
            HospitalProfile.ThrottleSettings throttle = profile.getThrottle();
            if (throttle == null) {
                continue; // 未配置 = 不限速（缺省形态）
            }
            String key = endpointKey(ftpConfig, profile);
            ThrottleBucket existing = built.get(key);
            if (existing != null) {
                checkCompatible(key, existing, throttle, profile.getHospitalCode());
                continue; // 同端点同档：共享一桶（xxx5 四通道形态）
            }
            built.put(key, new ThrottleBucket(key, profile.getHospitalCode(),
                    throttle.getDayBytesPerSecond(), throttle.getNightBytesPerSecond(),
                    throttle.getNightWindow(), profile.getBusinessZone(), clock));
        }
        this.buckets = Collections.unmodifiableMap(built);
        if (!built.isEmpty()) {
            List<String> keys = new ArrayList<String>(built.keySet());
            org.slf4j.LoggerFactory.getLogger(ThrottleRegistry.class)
                    .info("FTP 下载限速已启用: {} 个端点桶 {}", built.size(), keys);
        }
    }

    /** 未配置限速的端点原样返回（缺省路径零行为变化） */
    public InputStream wrap(String endpointKey, InputStream stream) {
        if (endpointKey == null || buckets.isEmpty()) {
            return stream;
        }
        ThrottleBucket bucket = buckets.get(endpointKey);
        return bucket == null ? stream : new ThrottledInputStream(stream, bucket);
    }

    @Override
    public List<ThrottleThroughput> drainThroughput() {
        List<ThrottleThroughput> samples = new ArrayList<ThrottleThroughput>(buckets.size());
        for (ThrottleBucket bucket : buckets.values()) {
            samples.add(bucket.drain());
        }
        return samples;
    }

    /** ftp_code 唯一匹配 → host:port（歧义/缺失/缺地址启动即拦，不静默跳过） */
    private static String endpointKey(FTPConfig ftpConfig, HospitalProfile profile) {
        String ftpCode = profile.getDiscovery().getFtpCode();
        if (ftpConfig == null || ftpConfig.getFtps() == null || ftpConfig.getFtps().isEmpty()) {
            throw new IllegalStateException("ftp-config.ftps 未配置，无法解析限速端点: " + ftpCode);
        }
        List<FTPConfig.FTPItem> matches = ftpConfig.getListByFTPCode(ftpCode);
        if (matches.isEmpty()) {
            throw new IllegalStateException("下载限速端点未配置: ftpCode=" + ftpCode
                    + "（sync.hospitals." + profile.getHospitalCode() + ".discovery.ftp-code）");
        }
        if (matches.size() > 1) {
            throw new IllegalStateException("下载限速端点配置歧义（同 ftp_code 多条）: "
                    + ftpCode + " 共 " + matches.size() + " 条");
        }
        FTPConfig.FTPItem item = matches.get(0);
        if (item.getServer() == null || item.getServer().trim().isEmpty()) {
            throw new IllegalStateException("下载限速端点缺少服务器地址: ftpCode=" + ftpCode);
        }
        return item.getServer().trim() + ":" + (item.getPort() > 0 ? item.getPort() : 21);
    }

    /** 同端点多院配置必须同档，否则医院侧看到的是两档之和——部署歧义启动即拦 */
    private static void checkCompatible(String key, ThrottleBucket existing,
                                        HospitalProfile.ThrottleSettings throttle,
                                        String hospitalCode) {
        if (existing.getDayBytesPerSecond() != throttle.getDayBytesPerSecond()
                || existing.getNightBytesPerSecond() != throttle.getNightBytesPerSecond()
                || !existing.getNightWindow().equals(throttle.getNightWindow())) {
            throw new IllegalStateException("FTP 端点 " + key + " 被多家医院配置了不同的下载限速（"
                    + hospitalCode + " 与已有配置冲突）：同端点共享一桶，请统一 download.throttle 配置");
        }
    }
}
