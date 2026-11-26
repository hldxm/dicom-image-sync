package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.config.FTPConfig;
import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.FtpEndpoint;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import org.springframework.stereotype.Component;

/**
 * FTP 端点解析器（代码设计 6.4 / 待确认 #3）：DWD 行的 FTPCODE → 连接端点。
 * 端点配置沿用现网 ftp-config.ftps（零迁移）；同一 ftp_code 出现多条配置
 * 属部署歧义——立即失败保持 0，不得任取其一。endpointId = ftpCode，
 * 参与 RemoteFileKey 键空间。凭据来自现有配置注入，本类不新增落盘。
 */
@Component
public class FtpEndpointResolver {

    private final FTPConfig ftpConfig;

    private final PathSafetyPolicy pathSafetyPolicy;

    public FtpEndpointResolver(FTPConfig ftpConfig, PathSafetyPolicy pathSafetyPolicy) {
        this.ftpConfig = ftpConfig;
        this.pathSafetyPolicy = pathSafetyPolicy;
    }

    public FtpEndpoint resolve(String ftpCode) {
        if (ftpCode == null || ftpCode.trim().isEmpty()) {
            throw new ContractViolationException("DWD 行缺少 FTPCODE");
        }
        if (ftpConfig == null || ftpConfig.getFtps() == null || ftpConfig.getFtps().isEmpty()) {
            throw new ContractViolationException("ftp-config.ftps 未配置，无法解析端点: " + ftpCode);
        }
        java.util.List<FTPConfig.FTPItem> matches = ftpConfig.getListByFTPCode(ftpCode.trim());
        if (matches.isEmpty()) {
            throw new ContractViolationException("FTP 端点未配置: ftpCode=" + ftpCode);
        }
        if (matches.size() > 1) {
            throw new ContractViolationException("FTP 端点配置歧义（同 ftp_code 多条，待确认#3）: "
                    + ftpCode + " 共 " + matches.size() + " 条");
        }
        return toEndpoint(ftpCode.trim(), matches.get(0));
    }

    private FtpEndpoint toEndpoint(String ftpCode, FTPConfig.FTPItem item) {
        if (item.getServer() == null || item.getServer().trim().isEmpty()) {
            throw new ContractViolationException("FTP 端点缺少服务器地址: " + ftpCode);
        }
        String username = item.getUsername();
        String password = item.getPassword();
        if (item.isIgnoreLogin()) {
            // 旧包语义（dicom-parser.jar 反编译实证）：ignoreLogin=true 即无条件
            // login("anonymous","")，所配账号密码整个被忽略——生产 xxx4 活配置即
            // 此形态（配 administrator 仍走匿名）。影子对照要求登录行为与旧包
            // 逐字一致，按配置字面登录会把"当年切匿名的端点"打出 530。
            username = "anonymous";
            password = "";
        } else if (username == null || username.trim().isEmpty()) {
            // 缺用户名而未声明免登录：回退匿名由服务端 530 暴露（FtpFailurePolicy
            // 分类观察、计数兜底），不在解析层抛错——单端点配置缺陷不炸整轮解析
            username = "anonymous";
            password = password == null ? "" : password;
        }
        return FtpEndpoint.builder()
                .endpointId(ftpCode)
                .host(item.getServer().trim())
                .port(item.getPort() > 0 ? item.getPort() : 21)
                .username(username)
                .password(password)
                .remoteRoot(normalizeRoot(item.getRemotePath()))
                .build();
    }

    /** 端点根规范化：空或纯斜杠 → "/"；否则折叠为单个前导斜杠、无尾斜杠 */
    private String normalizeRoot(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "/";
        }
        String slashesOnly = raw.replace('\\', '/').trim().replaceFirst("^/+", "");
        if (slashesOnly.isEmpty()) {
            return "/"; // 仅斜杠（含 "/" 本身）就是服务器根
        }
        try {
            return "/" + pathSafetyPolicy.normalizeRemoteDirectory(slashesOnly);
        } catch (IllegalArgumentException e) {
            throw new ContractViolationException("FTP 端点根目录非法: " + raw);
        }
    }
}
