package com.ykys.dicomparser.application.registration;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import com.ykys.dicomparser.entity.Image;
import com.ykys.dicomparser.hospital.HospitalAdapter;
import com.ykys.dicomparser.hospital.HospitalAdapterRegistry;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 文件定位器（代码设计 7.2 注册门禁 / 12 章可见性验证）：
 * 由 image360 或 Oracle 实际保留行重建本地绝对路径并检查可读性。
 *
 * <p>重建与写入侧（DefaultHospitalAdapter.toDatabasePath：绝对路径自锚段
 * 首现处截断）严格互逆，锚段判定共用 HospitalAdapter.databasePathAnchor：
 * <ul>
 * <li>布局 A——锚段出现在 finalRoot 路径内（finalRoot 自含医院 code 段，
 *     如本地 xxx3 配置 test/download/xxx3/ImageData）：document_path 从
 *     finalRoot 中部的锚段起算，重建须回接锚段之前的前缀，
 *     绝对路径 = finalRoot 锚段前缀 + documentPath + documentName；</li>
 * <li>布局 B——锚段在 finalRoot 之下（共享根 + code 子目录）：
 *     绝对路径 = finalRoot + documentPath + documentName。</li>
 * </ul>
 * 写入侧取全路径锚段首现位置，而全路径以 finalRoot 开头，故“锚段是否出现在
 * finalRoot 内”即两种布局的唯一判据，互斥且完备，不会产生重复段。
 * 布局推导失败（锚段无法确定时抛契约违例）或路径实际不存在，
 * 本门禁只会保守地保持 2 并告警，不会误注册缺文件的行。
 *
 * <p>finalRoot 相对路径是本地/测试环境的支持形态（按进程 CWD 解析，
 * 有用例钉死）；生产部署必须配置绝对路径，否则验证按 CWD 找不到文件、
 * 保守保持 2 告警（静态分析 F-12 曾建议断言拒绝，因相对路径系合法
 * 场景而改为口径澄清）。
 */
@Component
public class RegisteredFileLocator {

    private final HospitalAdapterRegistry adapterRegistry;
    private final PathSafetyPolicy pathSafety = new PathSafetyPolicy();

    public RegisteredFileLocator(HospitalAdapterRegistry adapterRegistry) {
        this.adapterRegistry = adapterRegistry;
    }

    /**
     * 重建本地绝对路径。
     *
     * @return null = 身份字段不完整（documentPath/documentName/finalRoot 缺失），按冲突处理
     * @throws com.ykys.dicomparser.contract.ContractViolationException 锚段无法确定
     *         （Profile 缺医院 code 且未显式配置锚段）——部署契约错误，上抛告警
     */
    public Path locate(HospitalProfile profile, Image360Record record) {
        return record == null ? null
                : rebuildPath(profile, record.getDocumentPath(), record.getDocumentName());
    }

    /**
     * Oracle 实际保留资产的定位：仅已知同存储且满足锚段往返/根内契约时借用 finalRoot。
     * 返回 null 表示本地映射未验证，不表示文件缺失；映射阶段不检查文件是否存在。
     */
    public Path locateOracle(HospitalProfile profile, Image image) {
        if (profile == null || image == null || profile.getStorageId() == null
                || !profile.getStorageId().equals(image.getStorageId())
                || image.getDocumentPath() == null || image.getDocumentName() == null) {
            return null;
        }
        try {
            String documentPath = normalizeOracleDirectory(image.getDocumentPath());
            String documentName = image.getDocumentName().trim();
            if (documentName.indexOf('/') >= 0 || documentName.indexOf('\\') >= 0) {
                return null;
            }
            documentName = pathSafety.normalizeRemoteRelativePath(documentName);
            Path candidate = rebuildPath(profile, documentPath, documentName);
            if (candidate == null) {
                return null;
            }
            HospitalAdapter adapter = adapterRegistry.forHospitalCode(profile.getHospitalCode());
            String roundTrip = normalizeOracleDirectory(
                    adapter.toDatabasePath(profile, candidate.getParent()));
            if (!documentPath.equals(roundTrip)) {
                return null;
            }
            return pathSafety.requireWithinRoot(
                    Paths.get(profile.getFinalRoot().replace('\\', '/').trim()), candidate);
        } catch (ContractViolationException | IllegalArgumentException e) {
            return null;
        }
    }

    private String normalizeOracleDirectory(String raw) {
        String directory = raw.replace('\\', '/').trim();
        if (directory.startsWith("//")) {
            throw new IllegalArgumentException("Oracle 路径不是数据库锚段相对目录");
        }
        if (directory.startsWith("/")) {
            directory = directory.substring(1);
        }
        return pathSafety.normalizeRemoteRelativePath(directory);
    }

    private Path rebuildPath(HospitalProfile profile, String rawDocumentPath, String rawDocumentName) {
        if (profile == null || profile.getFinalRoot() == null
                || profile.getFinalRoot().trim().isEmpty()) {
            return null;
        }
        if (rawDocumentPath == null || rawDocumentPath.trim().isEmpty()
                || rawDocumentName == null || rawDocumentName.trim().isEmpty()) {
            return null;
        }
        String documentPath = rawDocumentPath.replace('\\', '/').trim();
        while (documentPath.startsWith("/")) {
            documentPath = documentPath.substring(1);
        }
        while (documentPath.endsWith("/")) {
            documentPath = documentPath.substring(0, documentPath.length() - 1);
        }
        if (documentPath.isEmpty()) {
            return null;
        }
        String finalRoot = profile.getFinalRoot().replace('\\', '/').trim();
        while (finalRoot.endsWith("/")) {
            finalRoot = finalRoot.substring(0, finalRoot.length() - 1);
        }
        if (finalRoot.isEmpty()) {
            return null;
        }
        String documentName = rawDocumentName.trim();
        HospitalAdapter adapter = adapterRegistry.forHospitalCode(profile.getHospitalCode());
        String anchor = adapter.databasePathAnchor(profile);
        int anchorIndex = finalRoot.indexOf(anchor);
        if (anchorIndex > 0) {
            // 布局 A：回接 finalRoot 中锚段之前的前缀（与写入侧 substring(index) 互逆）
            return Paths.get(finalRoot.substring(0, anchorIndex), documentPath, documentName);
        }
        if (anchorIndex == 0) {
            return Paths.get(documentPath, documentName);
        }
        // 布局 B：锚段在 finalRoot 之下，documentPath 即 finalRoot 相对路径
        return Paths.get(finalRoot, documentPath, documentName);
    }

    /** 路径存在且可读（普通文件） */
    public boolean isReadableFile(Path path) {
        return path != null && Files.isRegularFile(path) && Files.isReadable(path);
    }
}
