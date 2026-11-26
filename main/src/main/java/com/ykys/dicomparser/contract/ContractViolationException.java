package com.ykys.dicomparser.contract;

/** 契约违背：冻结的表/状态/医院目录被代码或配置意外改动时抛出。 */
public class ContractViolationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ContractViolationException(String message) {
        super(message);
    }
}
