package com.ykys.dicomparser.mapper;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.ykys.dicomparser.domain.model.Image360Record;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 新主链路 image360 作用域 Mapper（代码设计 8.4）。
 * 本接口是新链路对 image360 的唯一读写口径（旧 Image360Mapper 随旧任务
 * 删除已一并清理，2026-09-03）。
 * 本接口没有 DELETE 方法——deleteDocumentNamesBySOPInstanceUid 不进入新主链路。
 */
@DS("360")
@Mapper
public interface Image360ScopedMapper {
    List<Image360Record> selectByDomainAndSop(@Param("domainId") String domainId,
                                            @Param("sopUid") String sopUid);


    List<Image360Record> selectByDomainSeriesAndSop(@Param("domainId") String domainId,
                                                    @Param("seriesInstanceUid") String seriesInstanceUid,
                                                    @Param("sopInstanceUid") String sopInstanceUid);

    List<Image360Record> selectByDomainPathAndName(@Param("domainId") String domainId,
                                                   @Param("documentPath") String documentPath,
                                                   @Param("documentName") String documentName);

    List<Image360Record> selectByDomainAndSeries(@Param("domainId") String domainId,
                                                 @Param("seriesInstanceUid") String seriesInstanceUid);

    /**
     * 存量接管预判（2026-09-20 xxx5 切换批 + 二期，设计 v3.20）：
     * 检查目录前缀（'/' + 端点根口径检查根 + '/'，已转义 LIKE 通配符）+
     * ftp_code 双作用域下 transport=1 的完整证据行（全列——二期台账重建
     * 需要 Series UID/modality/文件定位三件套）。ftp_code 收窄到本批端点——
     * 跨端点同相对路径不构成接管证据（F2）。parse=-1 的失败边界行原样回传，
     * 由编排侧按文件类别判定剔除——transport=1 单独不是完成证明（解析失败
     * 行同为 transport=1）。
     */
    List<Image360Record> selectTransportedRecordsUnderPrefix(@Param("pathPrefix") String pathPrefix,
                                                             @Param("ftpCode") String ftpCode);

    int insert(Image360Record record);

    /** 受限修复：完整业务键作用域 + 失败标志为旧值，影响行数不为 1 即冲突 */
    int repairFlagsAndMetadataByScopedKey(Image360Record record);

    /** 旧链失败残骸吸收（2026-09-24 换包批 B#2）：路径作用域 + sop 空 + 非成功行，整行按 expected 覆写 */
    int absorbLegacyFailureRowByPath(Image360Record record);

    /**
     * 附件失败行吸收（2026-09-29 族⑥代码批）：旧吸收作用域再补 ftp_code/
     * storage_id/file_type 三列等值＋明确失败态（transport=-1 或 parse=-1），
     * 只认老链附件标记/失败行。影响行数不为 1 由调用方重读分类收敛。
     */
    int absorbAttachmentRowByPath(Image360Record record);
}
