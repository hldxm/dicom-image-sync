package com.ykys.dicomparser.hospital;

import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import org.springframework.stereotype.Component;

/**
 * 医院11系适配器（xxx6/xxx7/xxx8，代码设计 6.6）。
 * 现网行为：三家共用 .../xxx11/ 传输根，image360.document_path 从 "xxx11" 段
 * 起截断（而非各自 code——code 不出现在共享根路径中）；压缩文件改名
 * （重写为解压 DICOM）由 Profile.rewriteDicomOutput 承载（三院均为 true）。
 * 本适配器在 Profile 未显式配置锚段时钉死 "xxx11"，防止配置漂移破坏现网口径。
 */
@Component
public class Xxx11HospitalAdapter extends DefaultHospitalAdapter {

    public Xxx11HospitalAdapter(PathSafetyPolicy pathSafetyPolicy) {
        super(pathSafetyPolicy);
    }

    @Override
    public String hospitalCode() {
        return "xxx11";
    }

    @Override
    public String databasePathAnchor(HospitalProfile profile) {
        if (profile != null && profile.getDatabasePathAnchor() != null
                && !profile.getDatabasePathAnchor().trim().isEmpty()) {
            return profile.getDatabasePathAnchor();
        }
        return "xxx11";
    }
}
