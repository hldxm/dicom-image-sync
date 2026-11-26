package com.ykys.dicomparser.hospital;

import com.ykys.dicomparser.domain.model.FileCategory;
import com.ykys.dicomparser.domain.model.HospitalProfile;
import com.ykys.dicomparser.domain.model.ParsedSeriesMetadata;

import java.nio.file.Path;

/**
 * 医院适配器（代码设计 6.6 路径契约，v6）。三种路径表示的转换必须由本适配器完成，
 * 禁止在大 Task 中 substring/indexOf/replace 临时拼接：
 * FTP 远程路径（相对端点根的规范化路径）/ 本地绝对路径（.part、解析、最终验证）/
 * 数据库存储路径（document_path/document_name 现有约定）。
 * 适配器不得连接数据库、更新台账状态或绕过文件门禁。
 *
 * <p>v6 变化：归属不再走适配器（SeriesCandidateIndex 同目录已解析内容判定，
 * 6.3）；远端序列根随 DWD 退场——检查目录（remoteStudyRoot）成为唯一扫描与
 * 路径基准。本地布局逐院复刻旧规则：旧链路 localDir = finalRoot + SERIESPATH，
 * v6 入参 remoteStudyRoot 即等价的绝对规范化检查根（含端点根前缀，
 * 调用方负责拼接），适配器拼接语义不变。
 */
public interface HospitalAdapter {

    /** 该适配器服务的医院 code（注册与路由用） */
    String hospitalCode();

    /**
     * 最终本地绝对路径。
     *
     * @param remoteStudyRoot 绝对规范化检查根（端点根 + 台账 remote_study_root，
     *                        与旧 DWD SERIESPATH 同形，本地布局复刻的拼接基准）
     * @param series          v6 归属行（归属判定已完成；路径不依赖它，签名按 6.6 冻结保留）
     * @param remoteRelativeFile 文件相对检查根的路径（可含子目录段）
     */
    Path resolveFinalAbsolutePath(HospitalProfile profile,
                                  String remoteStudyRoot,
                                  ParsedSeriesMetadata series,
                                  String remoteRelativeFile);

    /** 数据库 document_path（从锚段起算的现有约定相对路径，分隔符统一 “/”） */
    String toDatabasePath(HospitalProfile profile, Path finalAbsolutePath);

    /**
     * 数据库路径锚段（Profile 显式配置优先，缺省为医院 code；xxx11 系钉死 "xxx11"）。
     * 写入侧 toDatabasePath 自锚段首现处截断，注册侧重建（RegisteredFileLocator）
     * 以同一锚段判定布局。写入与重建必须共用本方法，两侧口径才严格互逆。
     */
    String databasePathAnchor(HospitalProfile profile);

    /** 数据库 document_name（现网改名契约：.pk 剥离、.dic→.dcm、数字后缀补 .dcm） */
    String normalizeFinalFileName(String sourceFileName, FileCategory category);
}
