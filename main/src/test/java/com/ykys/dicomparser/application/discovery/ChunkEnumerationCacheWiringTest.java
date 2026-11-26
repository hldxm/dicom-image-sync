package com.ykys.dicomparser.application.discovery;

import com.ykys.dicomparser.config.SyncSupportConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 生产装配面回归：缓存类补了包可见的小容量测试构造器之后，组件扫描面对
 * 的是两个都无标注的构造器——Spring 会回落无参实例化，主工程启动即
 * NoSuchMethodException。这里只注册时钟配置与缓存类（不连库不连 FTP），
 * 钉住 Spring 能用生产构造器把 Bean 建出来（时钟来自 syncClock 配置）。
 */
class ChunkEnumerationCacheWiringTest {

    private AnnotationConfigApplicationContext context;

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    @Test
    void cacheBeanIsCreatableWithProductionConfiguration() {
        context = new AnnotationConfigApplicationContext();
        context.register(SyncSupportConfiguration.class, ChunkEnumerationCache.class);
        context.refresh(); // 构造器未被标注时这里直接 BeanCreationException

        assertNotNull(context.getBean(ChunkEnumerationCache.class));
        assertNotNull(context.getBean(Clock.class));
    }
}
