package com.ykys.dicomparser.hospital;

import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 医院2适配器（代码设计 6.6 / 2.2 迁移项，v6）。
 * 现网行为：远端序列路径含 /image1 或 /image2 段，本地落盘时这两段被剥除
 * （拼接结果 replace("/image1","").replace("/image2","")）。v6 检查根
 * （绝对规范化路径）延续同一拼接基准，剥除规则不变。
 */
@Component
public class Xxx2HospitalAdapter extends DefaultHospitalAdapter {

    public Xxx2HospitalAdapter(PathSafetyPolicy pathSafetyPolicy) {
        super(pathSafetyPolicy);
    }

    @Override
    public String hospitalCode() {
        return "xxx2";
    }

    @Override
    public Path resolveFinalAbsolutePath(HospitalProfile profile,
                                         String remoteStudyRoot,
                                         ParsedSeriesMetadata series,
                                         String remoteRelativeFile) {
        String finalRoot = profile == null ? null : profile.getFinalRoot();
        if (finalRoot == null || finalRoot.trim().isEmpty()) {
            throw new com.ykys.dicomparser.contract.ContractViolationException(
                    "医院最终根目录未配置: xxx2");
        }
        // 与现网一致：先按通用规则拼接，再对拼接结果剥除 image1/image2 段
        return Paths.get(buildLocalPathString(finalRoot, remoteStudyRoot,
                remoteRelativeFile)
                .replace("/image1", "")
                .replace("/image2", ""));
    }
}
