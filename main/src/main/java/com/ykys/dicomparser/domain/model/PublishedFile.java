package com.ykys.dicomparser.domain.model;

import lombok.Value;

import java.nio.file.Path;

/**
 * 已发布的最终文件（代码设计 4.3 FilePublicationResult 的元素）：
 * 每项均为完整新文件（createdThisAttempt=true）或哈希相同的复用文件（false）。
 */
@Value
public class PublishedFile {

    Path finalPath;

    String sha256;

    boolean createdThisAttempt;
}
