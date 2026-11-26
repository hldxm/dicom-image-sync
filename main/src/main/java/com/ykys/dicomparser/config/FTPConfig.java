package com.ykys.dicomparser.config;

import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

/**
 * @author zzx
 * @date 2024/11/21 14:12
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "ftp-config")
@Slf4j
public class FTPConfig {
    private List<FTPItem> ftps;

    public FTPItem getByHospitalCode(String hospitalCode) {
        for (FTPItem ftp : ftps) {
            if (hospitalCode.equals(ftp.getName())) {
                return ftp;
            }
        }
        return null;
    }

    public List<FTPItem> getListByFTPCode(String ftpCode) {
        List<FTPItem> list = new ArrayList<>();
        for (FTPItem ftp : ftps) {
            if (ftpCode.equals(ftp.getCode())) {
                list.add(ftp);
            }
        }
        return list;
    }

    @Data
    public static class FTPItem {
        /** 院区名 */
        private String name;
        /** ftp code */
        private String code;
        /** FTP url */
        private String server;
        /** 端口 */
        private int port;
        /** 用户名 */
        private String username;
        /** 密码 */
        private String password;
        /**ftp上的指定目录*/
        private String remotePath;
        //是否需要登录标志 true需要登录 false不需要登录
        private boolean ignoreLogin;
    }
}
