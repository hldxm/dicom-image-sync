package com.ykys.dicomparser.application.support;

import com.ykys.dicomparser.config.FTPConfig;
import com.ykys.dicomparser.contract.ContractViolationException;
import com.ykys.dicomparser.domain.model.FtpEndpoint;
import com.ykys.dicomparser.domain.policy.PathSafetyPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FTP 端点解析（代码设计 6.4 / 待确认 #3）：唯一性、缺省、规范化 */
class FtpEndpointResolverTest {

    private FTPConfig config;
    private FtpEndpointResolver resolver;

    @BeforeEach
    void setUp() {
        config = new FTPConfig();
        resolver = new FtpEndpointResolver(config, new PathSafetyPolicy());
    }

    @Test
    void resolvesSingleMatchAndNormalizesRoot() {
        config.setFtps(list(item("XXX3FTP", "xxx3", "10.0.0.1", 21, "u", "p", "/remote-root", false)));
        FtpEndpoint endpoint = resolver.resolve("xxx3");
        assertEquals("xxx3", endpoint.getEndpointId());
        assertEquals("10.0.0.1", endpoint.getHost());
        assertEquals(21, endpoint.getPort());
        assertEquals("u", endpoint.getUsername());
        assertEquals("/remote-root", endpoint.getRemoteRoot());
    }

    @Test
    void blankRemotePathDefaultsToServerRoot() {
        config.setFtps(list(item("XXX3FTP", "xxx3", "10.0.0.1", 0, "u", "p", null, false)));
        FtpEndpoint endpoint = resolver.resolve("xxx3");
        assertEquals("/", endpoint.getRemoteRoot());
        assertEquals(21, endpoint.getPort());
    }

    @Test
    void ambiguousFtpCodeFailsFast() {
        config.setFtps(list(
                item("A", "xxx3", "10.0.0.1", 21, "u", "p", "/", false),
                item("B", "xxx3", "10.0.0.2", 21, "u", "p", "/", false)));
        ContractViolationException e = assertThrows(ContractViolationException.class,
                () -> resolver.resolve("xxx3"));
        assertTrue(e.getMessage().contains("歧义") || e.getMessage().contains("多条"),
                e.getMessage());
    }

    @Test
    void missingFtpCodeFailsFast() {
        config.setFtps(list(item("A", "xxx3", "10.0.0.1", 21, "u", "p", "/", false)));
        assertThrows(ContractViolationException.class, () -> resolver.resolve("nope"));
    }

    @Test
    void blankFtpCodeRejected() {
        assertThrows(ContractViolationException.class, () -> resolver.resolve(" "));
    }

    @Test
    void noLoginEndpointUsesAnonymousFallback() {
        config.setFtps(list(item("A", "xxx3", "10.0.0.1", 21, null, null, "/", false)));
        FtpEndpoint endpoint = resolver.resolve("xxx3");
        assertEquals("anonymous", endpoint.getUsername());
    }

    @Test
    void ignoreLoginForcesAnonymousDespiteConfiguredCredentials() {
        // 旧包语义（反编译实证）：ignoreLogin=true 即强制匿名，所配账号密码被忽略。
        // 生产 xxx4 活配置即此形态（配了实账仍走匿名——真值见 enc/凭据速查，
        // 不入测试代码），照字面登录必 530。
        config.setFtps(list(item("XXX4FTP", "xxx4", "10.0.0.1", 2323,
                "configured-user", "configured-pass", "/", true)));
        FtpEndpoint endpoint = resolver.resolve("xxx4");
        assertEquals("anonymous", endpoint.getUsername());
        assertEquals("", endpoint.getPassword());
    }

    @Test
    void ignoreLoginWithBlankUsernameAlsoAnonymous() {
        // 双兜底交叠：用户名空 + ignoreLogin=true 也必须落匿名
        // （旧实现此形态会拿空用户名登录，直接 501/530）
        config.setFtps(list(item("XXX4FTP", "xxx4", "10.0.0.1", 21, null, null, "/", true)));
        FtpEndpoint endpoint = resolver.resolve("xxx4");
        assertEquals("anonymous", endpoint.getUsername());
        assertEquals("", endpoint.getPassword());
    }

    private List<FTPConfig.FTPItem> list(FTPConfig.FTPItem... items) {
        List<FTPConfig.FTPItem> out = new ArrayList<FTPConfig.FTPItem>();
        for (FTPConfig.FTPItem item : items) {
            out.add(item);
        }
        return out;
    }

    private FTPConfig.FTPItem item(String name, String code, String server, int port,
                                   String username, String password, String remotePath,
                                   boolean ignoreLogin) {
        FTPConfig.FTPItem item = new FTPConfig.FTPItem();
        item.setName(name);
        item.setCode(code);
        item.setServer(server);
        item.setPort(port);
        item.setUsername(username);
        item.setPassword(password);
        item.setRemotePath(remotePath);
        item.setIgnoreLogin(ignoreLogin);
        return item;
    }
}
