package com.ykys.dicomparser.testsupport;

import com.ykys.dicomparser.domain.model.HospitalProfile;

/** 策略/仓储测试的医院 Profile 样本工厂（窗口均按代码缺省值，Asia/Shanghai） */
public final class TestProfiles {

    private TestProfiles() {
    }

    /** 默认医院 Profile：窗口均按代码缺省值（quiet-window 10min、empty 24h） */
    public static HospitalProfile profile() {
        return HospitalProfile.builder()
                .hospitalCode("xxx2")
                .domainId("1.3.6.1.4.1.10000.001.001.1.2")
                .build();
    }
}
