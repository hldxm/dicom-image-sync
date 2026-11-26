package com.ykys.dicomparser.common;

/**
 * 数据冲突（代码设计 5.3 / 6.7）：同路径不同哈希、归属冲突、多条 image360 等。
 * 抛出后整批在发布前停止，检查保持原状态（0 或 2），绝不覆盖既有内容。
 */
public class DataConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public DataConflictException(String message) {
        super(message);
    }
}
