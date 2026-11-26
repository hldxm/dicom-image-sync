package com.ykys.dicomparser.contract;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 契约自完整性：四表、医院目录（纯代码，CI 必跑；v6 介质表退役后无状态码契约） */
class FrozenContractTest {

    @Test
    void fourTablesFrozenWithDatasourceTopology() {
        FrozenContract.assertIntegrity();
        assertEquals(4, FrozenContract.tables().size(), "v6 冻结表 = image360 + Oracle 三表");
        assertEquals("360", FrozenContract.byName("image360").datasource());
        assertEquals("master", FrozenContract.byName("GENERALSTUDY").datasource());
        assertEquals("master", FrozenContract.byName("GENERALSERIES").datasource());
        assertEquals("master", FrozenContract.byName("GENERALIMAGE").datasource());
        // image360 必须携带发布/解析契约列
        assertTrue(FrozenContract.byName("image360").columns().contains("transport_status"));
        assertTrue(FrozenContract.byName("image360").columns().contains("parse_status"));
        assertTrue(FrozenContract.byName("image360").columns().contains("ftp_code"));
    }

    @Test
    void retiredMediumTablesAreRejected() {
        // v6 铁律：介质表（hsd_exam/DWD 两表）不得回流运行时契约
        assertThrows(ContractViolationException.class,
                () -> FrozenContract.byName("hdsd00_05_02"));
        assertThrows(ContractViolationException.class,
                () -> FrozenContract.byName("ZS_DWD_PACS_GENERALSTUDY"));
        assertThrows(ContractViolationException.class,
                () -> FrozenContract.byName("ZS_DWD_PACS_GENERALSERIES"));
    }

    @Test
    void unknownTableIsRejected() {
        assertThrows(ContractViolationException.class,
                () -> FrozenContract.byName("SYNC_JOB"), "未冻结的表必须拒绝，防悄悄扩表");
    }

    @Test
    void hospitalCatalogHasTenHospitalsPlusXxx5ChannelCodes() {
        FrozenHospitalCatalog.assertIntegrity();
        // 14 码 = 10 院 + xxx5 四通道拆码（CT/DR/MRI/PET 各绑一 Serv-U 账号，同数据域 .1.5）
        assertEquals(14, FrozenHospitalCatalog.codeToDomain().size());
        assertEquals(10, FrozenHospitalCatalog.domainToName().size());
        String xxx5Domain = "1.3.6.1.4.1.10000.001.001.1.5";
        assertEquals(xxx5Domain, FrozenHospitalCatalog.codeToDomain().get("xxx5"));
        assertEquals(xxx5Domain, FrozenHospitalCatalog.codeToDomain().get("xxx5_ct"));
        assertEquals(xxx5Domain, FrozenHospitalCatalog.codeToDomain().get("xxx5_dr"));
        assertEquals(xxx5Domain, FrozenHospitalCatalog.codeToDomain().get("xxx5_mri"));
        assertEquals(xxx5Domain, FrozenHospitalCatalog.codeToDomain().get("xxx5_pet"));
        assertEquals("1.3.6.1.4.1.10000.001.001.1.9",
                FrozenHospitalCatalog.codeToDomain().get("xxx9"));
        assertTrue(FrozenHospitalCatalog.isKnownDomain("1.3.6.1.4.1.10000.001.001.1.10"));
        assertFalse(FrozenHospitalCatalog.isKnownDomain("LOCALTEST"));
    }

    @Test
    void testDomainIsLocaltestOnly() {
        assertTrue(FrozenHospitalCatalog.isTestDomainAllowed("LOCALTEST"));
        assertFalse(FrozenHospitalCatalog.isTestDomainAllowed("1.3.6.1.4.1.10000.001.001.1.1"),
                "E2E 不允许打真实医院域");
    }

    @Test
    void channelCodesCanonicalizeToParentHospital() {
        // 医院级互斥边界（注册串行/写者重叠）的归并依据：通道拆码 → 医院本体
        assertEquals("xxx5", FrozenHospitalCatalog.canonicalCode("xxx5_ct"));
        assertEquals("xxx5", FrozenHospitalCatalog.canonicalCode("xxx5_dr"));
        assertEquals("xxx5", FrozenHospitalCatalog.canonicalCode("xxx5_mri"));
        assertEquals("xxx5", FrozenHospitalCatalog.canonicalCode("xxx5_pet"));
        assertEquals("xxx5", FrozenHospitalCatalog.canonicalCode("xxx5"), "本体归并到自身");
        assertEquals("xxx2", FrozenHospitalCatalog.canonicalCode("xxx2"), "无拆码医院原样");
        assertEquals("legacy-jar", FrozenHospitalCatalog.canonicalCode("legacy-jar"),
                "非医院码（进程身份等）原样返回，不误伤 manifest 进程语义");
    }
}
