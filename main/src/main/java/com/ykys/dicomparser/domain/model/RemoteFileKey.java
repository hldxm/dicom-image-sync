package com.ykys.dicomparser.domain.model;

import lombok.Value;

/**
 * 远端文件唯一键：FTP 端点 + 相对端点根目录的规范化远程路径（代码设计 4.2）。
 * remoteRelativePath 必须已经过 PathSafetyPolicy 规范化（分隔符统一、无 ..、无重复斜杠）。
 */
@Value
public class RemoteFileKey {

    String ftpEndpointId;

    /** 相对 endpoint 根目录的规范化路径，分隔符固定为 '/'，无前后斜杠 */
    String remoteRelativePath;

    @Override
    public String toString() {
        return ftpEndpointId + ":" + remoteRelativePath;
    }
}
