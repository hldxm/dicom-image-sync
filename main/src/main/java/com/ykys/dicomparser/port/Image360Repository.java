package com.ykys.dicomparser.port;

import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.model.ImageBusinessKey;
import com.ykys.dicomparser.domain.model.ImageLookupResult;

import java.util.List;

/**
 * image360 端口（代码设计 5.5 冻结形状）。
 * 所有查询都带作用域（domain/series/path），禁止全局 SOP UID 查询与删除；
 * 主链路没有 DELETE 能力——历史重复由交付先只读核对再走审批后专项修复。
 */
public interface Image360Repository {

    /** Multi-source adoption lookup; still domain-scoped, followed by local header and SHA verification. */
    default List<Image360Record> findByDomainAndSop(String domainId, String sopUid) {
        throw new UnsupportedOperationException("Domain-scoped SOP lookup required");
    }

    /** 按 domain+series+sop 与 domain+path+name 两套作用域合并查询 */
    ImageLookupResult findScoped(ImageBusinessKey key);

    List<Image360Record> findByDomainAndSeries(String domainId, String seriesUid);

    /**
     * 最终路径作用域只读查询（2026-09-24 换包批 B#3）：domain+document_path+
     * document_name 下全部行——最终路径残骸吸收前反查有无成功行认领
     * （有成功行=真冲突不吸收；无行/失败行=无主残骸视同路径空闲）。
     */
    List<Image360Record> findByDomainPathAndName(String domainId, String documentPath,
                                                 String documentName);

    /**
     * 存量接管预判（2026-09-20 xxx5 切换批 + 二期，设计 v3.20）：
     * 检查目录前缀（'/' + 端点根口径检查根 + '/'，形如
     * '/xxx5-new/20260821/8929287/'）+ ftp_code 双作用域下已传输
     * （transport=1）的完整证据行集——二期台账重建需要全列（Series UID/
     * modality/文件定位三件套），不再只回路径+parse 两列。前缀在实现侧
     * 转义 LIKE 通配符；parse 按文件类别的完成判定在编排侧。
     */
    List<Image360Record> findTransportedRecordsUnder(String pathPrefix, String ftpCode);

    void insert(Image360Record record);

    /**
     * 受限修复：按完整业务键作用域把失败标志修复为成功并刷新元数据。
     * 影响行数不为 1 视为冲突，由调用方回滚整批。
     */
    int repairExisting(ImageBusinessKey key, Image360Record expected);

    /**
     * 旧链失败残骸吸收（2026-09-24 换包批 B#2）：路径作用域（domain+path+
     * name+source_document_path）+ sop 为空 + 非成功行，series/sop/标志/
     * 元数据整行按 expected 覆写（行 UID 权威=文件真值归属），身份列与
     * receive_time 不动。影响行数不为 1 视为冲突，由调用方回滚整批。
     */
    int absorbLegacyFailureRowByPath(Image360Record expected);

    /**
     * 附件失败行吸收（2026-09-29 族⑥代码批）：与 absorbLegacyFailureRowByPath
     * 的差别——expected 为附件计划行（sop 恒空、series 已按旧链写侧口径写
     * 变换字面），WHERE 在旧吸收路径作用域上补 ftp_code/storage_id/file_type
     * 三列等值守卫，且只认明确失败态（transport=-1 或 parse=-1；0/0、1/NULL
     * 等未识别状态不命中）。影响行数不为 1 由调用方重读分类收敛或回滚。
     */
    int absorbAttachmentRowByPath(Image360Record expected);
}
