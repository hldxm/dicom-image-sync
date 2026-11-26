package com.ykys.dicomparser.adapter.ftp;

import com.ykys.dicomparser.common.InitialFtpException;
import com.ykys.dicomparser.domain.model.FtpEndpoint;
import org.springframework.stereotype.Component;

/**
 * commons-net 会话工厂（生产实现）。
 * 20260927 提速方案二：物理连接经 FtpSessionPool 借还——open 借（池空新建
 * 并登录）、FtpSession.close 归还（脏连接真关）。上层扫描/批快照/批下载
 * 调用面零改动；连接/登录失败的消息关键字（Login incorrect / refused 等）
 * 保持原样供 FtpFailurePolicy 分类。
 */
@Component
public class CommonsNetFtpSessionFactory implements FtpSessionFactory {

    private final FtpSessionPool pool;

    public CommonsNetFtpSessionFactory(FtpSessionPool pool) {
        this.pool = pool;
    }

    @Override
    public FtpSession open(FtpEndpoint endpoint) throws InitialFtpException {
        FtpOperations operations;
        try {
            operations = pool.acquire(endpoint);
        } catch (Exception e) {
            throw new InitialFtpException(
                    "FTP connect/login failed: " + endpoint.getHost() + ":" + endpoint.getPort()
                            + " -> " + e, e);
        }
        return new FtpSession(operations, endpoint);
    }
}
