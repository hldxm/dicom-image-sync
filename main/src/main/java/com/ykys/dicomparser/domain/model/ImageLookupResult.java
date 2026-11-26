package com.ykys.dicomparser.domain.model;

import lombok.Value;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 两套作用域查询的合并结果（代码设计 5.5 findScoped 返回值）：
 * byUidRows = domain+series+sop 作用域行集；byPathRows = domain+path+name 作用域行集。
 * 判定规则见 Image360PublishService.upsertWithoutDelete：两套皆空=可插入；
 * 两套命中同一行且身份一致=跳过/受限修复；多条或命中不同行=冲突。
 */
@Value
public class ImageLookupResult {

    List<Image360Record> byUidRows;

    List<Image360Record> byPathRows;

    public boolean bothEmpty() {
        return byUidRows.isEmpty() && byPathRows.isEmpty();
    }

    /** 按业务身份去重后的合并行集（common_image_id 不同才算不同行需 DB 侧区分，这里按身份） */
    public List<Image360Record> distinctRows() {
        Map<String, Image360Record> byKey = new LinkedHashMap<String, Image360Record>();
        for (Image360Record r : byUidRows) {
            byKey.put(rowKey(r), r);
        }
        for (Image360Record r : byPathRows) {
            byKey.put(rowKey(r), r);
        }
        return new ArrayList<Image360Record>(byKey.values());
    }

    private String rowKey(Image360Record r) {
        return r.getDomainId() + '|' + r.getSeriesInstanceUid() + '|' + r.getSopInstanceUid()
                + '|' + r.getDocumentPath() + '|' + r.getDocumentName();
    }
}
