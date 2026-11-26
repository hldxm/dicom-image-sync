package com.ykys.dicomparser.adapter.ftp;

import org.apache.commons.net.ftp.FTPClientConfig;
import org.apache.commons.net.ftp.FTPFile;
import org.apache.commons.net.ftp.FTPFileEntryParser;
import org.apache.commons.net.ftp.parser.FTPFileEntryParserFactory;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F9：长 LIST 心跳接线——读一行触碰一次进展心跳、行耗尽不触碰、解析与
 * 预解析全委托不改变语义。
 */
class ProgressReportingParserFactoryTest {

    /** 假解析器：readNextEntry 逐行吐出构造时给的行 */
    private static final class FixedParser implements FTPFileEntryParser {
        private final BufferedReader reader;

        FixedParser(String lines) {
            this.reader = new BufferedReader(new StringReader(lines));
        }

        @Override
        public String readNextEntry(BufferedReader ignored) throws IOException {
            // 测试不依赖入参 reader——直接吐 FixedParser 自带行（工厂包装面
            // 只关心 readNextEntry 的调用转发与触碰）
            return reader.readLine();
        }

        @Override
        public FTPFile parseFTPEntry(String entry) {
            FTPFile file = new FTPFile();
            file.setName(entry);
            return file;
        }

        @Override
        public List<String> preParse(List<String> original) {
            return original;
        }
    }

    /** 假工厂：两个重载都返回同一解析器（包装面不关心选型逻辑） */
    private static FTPFileEntryParserFactory fakeFactory(String lines) {
        return new FTPFileEntryParserFactory() {
            @Override
            public FTPFileEntryParser createFileEntryParser(FTPClientConfig config) {
                return new FixedParser(lines);
            }

            @Override
            public FTPFileEntryParser createFileEntryParser(String parserKey) {
                return new FixedParser(lines);
            }
        };
    }

    @Test
    void touchingFiresOncePerLineReadAndStopsAtEndOfStream() throws Exception {
        AtomicInteger ticks = new AtomicInteger();
        ProgressReportingParserFactory factory =
                new ProgressReportingParserFactory(fakeFactory("a\nb\nc"), ticks::incrementAndGet);
        FTPFileEntryParser parser = factory.createFileEntryParser("UNIX");

        BufferedReader reader = new BufferedReader(new StringReader(""));
        assertThat(parser.readNextEntry(reader)).isEqualTo("a");
        assertThat(parser.readNextEntry(reader)).isEqualTo("b");
        assertThat(parser.readNextEntry(reader)).isEqualTo("c");
        assertThat(parser.readNextEntry(reader)).isNull(); // 行耗尽
        assertThat(ticks.get()).isEqualTo(3); // 逐行触碰、EOF 不触碰
    }

    @Test
    void parsingAndPreParseDelegateWithoutTouching() {
        AtomicInteger ticks = new AtomicInteger();
        ProgressReportingParserFactory factory =
                new ProgressReportingParserFactory(fakeFactory(""), ticks::incrementAndGet);
        FTPFileEntryParser parser = factory.createFileEntryParser((FTPClientConfig) null);

        FTPFile parsed = parser.parseFTPEntry("entry");
        assertThat(parsed.getName()).isEqualTo("entry");

        List<String> lines = new ArrayList<>();
        lines.add("x");
        assertThat(parser.preParse(lines)).isSameAs(lines);

        assertThat(ticks.get()).isZero(); // 解析/预解析不触碰（只有行读取是推进事实）
    }

    @Test
    void emptyListingNeverTouches() throws Exception {
        AtomicInteger ticks = new AtomicInteger();
        ProgressReportingParserFactory factory =
                new ProgressReportingParserFactory(fakeFactory(""), ticks::incrementAndGet);
        FTPFileEntryParser parser = factory.createFileEntryParser("UNIX");

        assertThat(parser.readNextEntry(new BufferedReader(new StringReader("")))).isNull();
        assertThat(ticks.get()).isZero(); // 空目录＝零行零触碰（无数据到达）
    }
}
