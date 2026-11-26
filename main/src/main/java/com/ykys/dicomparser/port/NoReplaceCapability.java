package com.ykys.dicomparser.port;

import lombok.Value;

/**
 * no-replace 能力探测结论（代码设计 5.3 / 6.7.2）：
 * 绑定 OS + JDK Provider + FileStore 类型 + 部署期冻结策略；
 * 能力不可证明时 supported=false，该 FileStore 的下载角色不得启用。
 */
@Value
public class NoReplaceCapability {

    boolean supported;

    Strategy strategy;

    String os;

    String jdkProvider;

    String fileStoreType;

    String reason;

    public enum Strategy {
        HARD_LINK,
        NATIVE_RENAME,
        NONE
    }

    public static NoReplaceCapability blocked(String reason) {
        return new NoReplaceCapability(false, Strategy.NONE,
                System.getProperty("os.name", "unknown"),
                System.getProperty("java.vendor", "unknown"),
                "", reason);
    }
}
