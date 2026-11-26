package com.ykys.dicomparser.adapter.ftp;

import org.apache.commons.net.ftp.FTPClientConfig;
import org.apache.commons.net.ftp.FTPFile;
import org.apache.commons.net.ftp.FTPFileEntryParser;
import org.apache.commons.net.ftp.parser.DefaultFTPFileEntryParserFactory;
import org.apache.commons.net.ftp.parser.FTPFileEntryParserFactory;
import org.apache.commons.net.ftp.parser.ParserInitializationException;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.List;

/**
 * F9：长 LIST 心跳接进列举数据读取——commons-net 的 listFiles 是黑盒阻塞
 * 调用，LIST 数据在 FTPListParseEngine.read() 里逐行经 parser.readNextEntry
 * 读出后整体返回。R10 心跳只在 listFiles 返回后触碰：单目录巨量条目
 * （xxx10 日块 111k~183k 条）的 LIST 总时长可超看门狗停滞窗而数据持续
 * 到达——socket soTimeout 只约束单次无数据读取，约束不了整个 LIST 总耗时，
 * 看门狗在「读完前」无从区分慢而正常与真停滞。
 *
 * <p>本工厂包装默认解析器工厂，给每个解析器挂「读一行＝触碰一次进展
 * 心跳」：行读取完成＝网络仍在送达数据＝明确推进事实（半开/死连接读不到
 * 行，触碰自然缺席）。触碰经 ScanProgress 的 ThreadLocal 通道（构造方
 * 传入 scanProgress::touch）：扫描线程上有绑定才生效，下载/无绑定线程
 * 为空操作——心跳缺席时看门狗回落纯完成超时旧语义，与未接入前兼容。
 * 解析行为全委托原解析器，零语义变化。
 */
final class ProgressReportingParserFactory implements FTPFileEntryParserFactory {

    private final FTPFileEntryParserFactory delegate;
    private final Runnable progressTick;

    ProgressReportingParserFactory(Runnable progressTick) {
        this(new DefaultFTPFileEntryParserFactory(), progressTick);
    }

    ProgressReportingParserFactory(FTPFileEntryParserFactory delegate, Runnable progressTick) {
        this.delegate = delegate;
        this.progressTick = progressTick;
    }

    @Override
    public FTPFileEntryParser createFileEntryParser(FTPClientConfig config)
            throws ParserInitializationException {
        return new TouchingParser(delegate.createFileEntryParser(config), progressTick);
    }

    @Override
    public FTPFileEntryParser createFileEntryParser(String parserKey)
            throws ParserInitializationException {
        return new TouchingParser(delegate.createFileEntryParser(parserKey), progressTick);
    }

    /** 读一行触碰一次心跳；解析/预解析全委托 */
    private static final class TouchingParser implements FTPFileEntryParser {

        private final FTPFileEntryParser delegate;
        private final Runnable progressTick;

        TouchingParser(FTPFileEntryParser delegate, Runnable progressTick) {
            this.delegate = delegate;
            this.progressTick = progressTick;
        }

        @Override
        public String readNextEntry(BufferedReader reader) throws IOException {
            String entry = delegate.readNextEntry(reader);
            if (entry != null) {
                progressTick.run();
            }
            return entry;
        }

        @Override
        public FTPFile parseFTPEntry(String entry) {
            return delegate.parseFTPEntry(entry);
        }

        @Override
        public List<String> preParse(List<String> original) {
            return delegate.preParse(original);
        }
    }
}
