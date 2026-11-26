package com.ykys.dicomparser.domain.model;

import lombok.Value;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 最终文件发布结果（代码设计 4.3 冻结形状）：每项均为完整新文件
 * （createdThisAttempt=true）或哈希相同的复用文件（false）。
 * image360 发布只接受该结果之后的发生（不可交换顺序，6.9）。
 */
@Value
public class FilePublicationResult {

    List<PublishedFile> files;

    public Map<Path, PublishedFile> byFinalPath() {
        Map<Path, PublishedFile> map = new LinkedHashMap<Path, PublishedFile>();
        for (PublishedFile f : files) {
            map.put(f.getFinalPath(), f);
        }
        return map;
    }
}
