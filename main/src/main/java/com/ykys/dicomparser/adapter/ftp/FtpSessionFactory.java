package com.ykys.dicomparser.adapter.ftp;

import com.ykys.dicomparser.common.InitialFtpException;
import com.ykys.dicomparser.domain.model.FtpEndpoint;

/**
 * FTP 会话工厂：open 返回已连接并登录的独占会话。
 * 连接/登录失败包装为 InitialFtpException（message 保留底层关键字供分类）。
 */
public interface FtpSessionFactory {

    FtpSession open(FtpEndpoint endpoint) throws InitialFtpException;
}
