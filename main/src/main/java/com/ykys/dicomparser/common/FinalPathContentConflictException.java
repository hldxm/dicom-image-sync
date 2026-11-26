package com.ykys.dicomparser.common;

/**
 * 最终路径内容冲突（DataConflictException 的可吸收子类，2026-09-24 换包批）：
 * 目标已存在、SHA-256 重算后确证与暂存成品不同——区别于"目标不可读无法证明
 * 相同"（仍抛父类）。计划期捕获本类型后按无主残骸吸收处理（image360 反查
 * 无成功行=路径空闲）；发布期撞同类型冲突不吸收——删除残骸后被并发重建的
 * 文件按真冲突停止，no-replace 原子性不受影响。
 */
public class FinalPathContentConflictException extends DataConflictException {

    private static final long serialVersionUID = 1L;

    public FinalPathContentConflictException(String message) {
        super(message);
    }
}
