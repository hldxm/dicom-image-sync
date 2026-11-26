package com.ykys.dicomparser.hospital;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 默认医院适配器（代码设计 6.6，v6）。
 * 路径语义复刻现网（DicomParseTaskV3Async）：
 * - 本地绝对路径 = transportPath 根 + 绝对检查根（v6 前为 DWD SERIESPATH）字符串拼接；
 * - 数据库 document_path = 绝对路径从锚段（医院 code）indexOf 起截断，
 *   分隔符统一 “/”（现网在 POSIX 生产拼接正斜杠）；
 * - document_name 改名契约：replace(".pk","") → replace(".PK","") →
 *   replace(".dic",".dcm")，数字后缀补 “.dcm”（对全部类别生效的现网记录语义）。
 * 锚段缺失属契约违例——立即失败保持观察，不得截出残缺路径。
 */
@Component
public class DefaultHospitalAdapter implements HospitalAdapter {

    protected final PathSafetyPolicy pathSafetyPolicy;

    public DefaultHospitalAdapter(PathSafetyPolicy pathSafetyPolicy) {
        this.pathSafetyPolicy = pathSafetyPolicy;
    }

    @Override
    public String hospitalCode() {
        return "default";
    }

    @Override
    public Path resolveFinalAbsolutePath(HospitalProfile profile,
                                         String remoteStudyRoot,
                                         ParsedSeriesMetadata series,
                                         String remoteRelativeFile) {
        String finalRoot = profile == null ? null : profile.getFinalRoot();
        if (finalRoot == null || finalRoot.trim().isEmpty()) {
            throw new ContractViolationException("医院最终根目录未配置: " + hospitalCode());
        }
        return Paths.get(buildLocalPathString(finalRoot, remoteStudyRoot,
                remoteRelativeFile));
    }

    /**
     * 现网拼接语义（localDir = pathPrefix + seriesPath，文件 = localDir + "/" + 相对路径）：
     * 纯字符串拼接，不做路径规范化——现网 xxx4/xxx5/xxx11 根带尾斜杠且 SERIESPATH 带
     * 首斜杠时产物含双斜杠，此处原样保留（差异以生产契约样本在影子验证核实）。
     * 仅当两侧都不带分隔符时补一个 “/” 防粘连。
     */
    protected String buildLocalPathString(String finalRoot, String seriesPath,
                                          String remoteRelativeFile) {
        StringBuilder sb = new StringBuilder(finalRoot == null ? "" : finalRoot);
        if (seriesPath != null && !seriesPath.isEmpty()) {
            boolean joined = sb.length() == 0
                    || sb.charAt(sb.length() - 1) == '/'
                    || seriesPath.startsWith("/");
            if (!joined) {
                sb.append('/');
            }
            sb.append(seriesPath);
        }
        String relative = remoteRelativeFile == null ? "" : remoteRelativeFile.trim();
        if (!relative.isEmpty()) {
            sb.append('/');
            String rel = relative;
            while (rel.startsWith("/")) {
                rel = rel.substring(1);
            }
            sb.append(rel);
        }
        return sb.toString();
    }

    @Override
    public String toDatabasePath(HospitalProfile profile, Path finalAbsolutePath) {
        String anchor = databasePathAnchor(profile);
        String path = finalAbsolutePath.toString().replace('\\', '/');
        int index = path.indexOf(anchor);
        if (index < 0) {
            throw new ContractViolationException("最终路径缺少数据库锚段 [" + anchor + "]: " + path);
        }
        return path.substring(index);
    }

    @Override
    public String normalizeFinalFileName(String sourceFileName, FileCategory category) {
        // 现网 655-658 行对全部下载文件执行的记录语义（顺序一致）
        String name = sourceFileName.replace(".pk", "")
                .replace(".PK", "")
                .replace(".dic", ".dcm");
        if (category == FileCategory.DIGIT_SUFFIX_DICOM) {
            name = name + ".dcm";
        }
        return name;
    }

    /** 锚段：Profile 显式配置优先，缺省为医院 code（接口方法，写入截断与注册侧重建共用） */
    @Override
    public String databasePathAnchor(HospitalProfile profile) {
        if (profile != null && profile.getDatabasePathAnchor() != null
                && !profile.getDatabasePathAnchor().trim().isEmpty()) {
            return profile.getDatabasePathAnchor();
        }
        if (profile == null || profile.getHospitalCode() == null
                || profile.getHospitalCode().trim().isEmpty()) {
            throw new ContractViolationException("无法确定数据库路径锚段：Profile 缺少医院 code");
        }
        return profile.getHospitalCode();
    }
}
