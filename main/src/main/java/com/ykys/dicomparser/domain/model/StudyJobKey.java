package com.ykys.dicomparser.domain.model;

import lombok.Value;

/**
 * 台账作业键（代码设计 4.x）：医院 + 检查目录 + 台账 id。
 * 进程内防重（ExamExecutionGuard）、退避登记（RetryBackoffRegistry）、
 * 观察登记（SourceObservationRegistry）的作业粒度键。
 */
@Value
public class StudyJobKey {

    String hospitalCode;

    String remoteStudyRoot;

    Long jobId;

    /** 日志/指标用脱敏描述（不含患者数据） */
    public String scoped() {
        return hospitalCode + "/" + jobId;
    }
}
