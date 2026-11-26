package com.ykys.dicomparser.adapter.fs;

import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 两进程竞争测试的子进程入口（代码设计 16.1 AtomicNoReplacePublisherTest）。
 * 退出码：0 = createLink 成功创建；3 = 目标已存在（FileAlreadyExistsException）；
 * 其他 = 错误。只做 Files.createLink，与生产同一 JDK 原语。
 */
public final class CreateLinkMain {

    public static void main(String[] args) {
        if (args.length != 2) {
            System.err.println("usage: CreateLinkMain <ready> <target>");
            System.exit(4);
        }
        Path ready = Paths.get(args[0]);
        Path target = Paths.get(args[1]);
        try {
            Files.createLink(target, ready);
            System.exit(0);
        } catch (FileAlreadyExistsException e) {
            System.exit(3);
        } catch (Exception e) {
            System.err.println(e);
            System.exit(5);
        }
    }

    private CreateLinkMain() {
    }
}
