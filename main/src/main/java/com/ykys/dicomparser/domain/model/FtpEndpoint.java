package com.ykys.dicomparser.domain.model;

import lombok.Builder;
import lombok.Value;

/**
 * FTP 端点连接参数（值来自医院 Profile 配置；凭据只经环境变量/密钥系统注入，不得写死）。
 * endpointId 参与 RemoteFileKey，同一医院多端点时天然隔离键空间。
 */
@Value
@Builder
public class FtpEndpoint {

    String endpointId;

    String host;

    int port;

    String username;

    String password;

    /** 端点根目录（绝对远端路径）：RemoteFileKey 的相对路径基准与下载绝对路径基准 */
    @Builder.Default
    String remoteRoot = "/";

    @Builder.Default
    String controlEncoding = "UTF-8";

    @Builder.Default
    boolean passiveMode = true;

    @Builder.Default
    int connectTimeoutMs = 10_000;

    @Builder.Default
    int dataTimeoutMs = 60_000;

    @Builder.Default
    int socketTimeoutMs = 60_000;
}
