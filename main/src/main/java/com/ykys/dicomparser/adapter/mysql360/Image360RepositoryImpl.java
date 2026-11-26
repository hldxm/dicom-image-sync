package com.ykys.dicomparser.adapter.mysql360;

import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.Image360Record;
import com.ykys.dicomparser.domain.model.ImageBusinessKey;
import com.ykys.dicomparser.domain.model.ImageLookupResult;
import com.ykys.dicomparser.mapper.Image360ScopedMapper;
import com.ykys.dicomparser.port.Image360Repository;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Image360Repository 的 360 数据源实现。事务外调用由 Image360ScopedMapper
 * 上的 @DS("360") 路由；事务内调用的路由由 Image360PublishService 类级
 * @DS("360") 在事务边界声明（事务连接一旦绑定，mapper 层 @DS 不再生效）。
 * 本类不含任何 DELETE 调用（代码设计 8.4）。
 */
@Component
public class Image360RepositoryImpl implements Image360Repository {

    private final Image360ScopedMapper mapper;

    public Image360RepositoryImpl(Image360ScopedMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public List<Image360Record> findByDomainAndSop(String domainId, String sopUid) {
        if (domainId == null || sopUid == null || sopUid.trim().isEmpty())
            throw new ContractViolationException("Multi-source SOP lookup requires domain and UID");
        return mapper.selectByDomainAndSop(domainId, sopUid);
    }

    @Override
    public ImageLookupResult findScoped(ImageBusinessKey key) {
        List<Image360Record> byUid = key.getSopInstanceUid() == null
                ? java.util.Collections.<Image360Record>emptyList()
                : mapper.selectByDomainSeriesAndSop(key.getDomainId(),
                        key.getSeriesInstanceUid(), key.getSopInstanceUid());
        List<Image360Record> byPath = mapper.selectByDomainPathAndName(
                key.getDomainId(), key.getDocumentPath(), key.getDocumentName());
        return new ImageLookupResult(byUid, byPath);
    }

    @Override
    public List<Image360Record> findByDomainAndSeries(String domainId, String seriesUid) {
        return mapper.selectByDomainAndSeries(domainId, seriesUid);
    }

    @Override
    public List<Image360Record> findByDomainPathAndName(String domainId, String documentPath,
                                                        String documentName) {
        return mapper.selectByDomainPathAndName(domainId, documentPath, documentName);
    }

    @Override
    public List<Image360Record> findTransportedRecordsUnder(String pathPrefix, String ftpCode) {
        return mapper.selectTransportedRecordsUnderPrefix(escapeLikePrefix(pathPrefix), ftpCode);
    }

    /** LIKE 前缀转义（配合 mapper 侧 escape '\\'，SyncJobRepositoryImpl 同款）：检查根含 '_' 字面量（如 xxx3 日期目录 20260815_4）不误扩 */
    private static String escapeLikePrefix(String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return prefix;
        }
        StringBuilder sb = new StringBuilder(prefix.length() + 8);
        for (int i = 0; i < prefix.length(); i++) {
            char c = prefix.charAt(i);
            if (c == '%' || c == '_' || c == '\\') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    @Override
    public void insert(Image360Record record) {
        int rows = mapper.insert(record);
        if (rows != 1) {
            throw new ContractViolationException("image360 插入影响行数异常: " + rows);
        }
    }

    @Override
    public int repairExisting(ImageBusinessKey key, Image360Record expected) {
        return mapper.repairFlagsAndMetadataByScopedKey(expected);
    }

    @Override
    public int absorbLegacyFailureRowByPath(Image360Record expected) {
        return mapper.absorbLegacyFailureRowByPath(expected);
    }

    @Override
    public int absorbAttachmentRowByPath(Image360Record expected) {
        return mapper.absorbAttachmentRowByPath(expected);
    }
}
