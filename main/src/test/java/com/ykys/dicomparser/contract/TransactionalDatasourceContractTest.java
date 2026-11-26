package com.ykys.dicomparser.contract;

import com.baomidou.dynamic.datasource.annotation.DS;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 事务-数据源路由契约：任何 @Transactional 方法（含类级）必须在方法或
 * 类层级上声明 @DS 路由。
 *
 * <p>为什么需要它：dynamic-datasource 的 @Transactional 在开启事务时就绑定了
 * 默认数据源（master/Oracle）的连接，事务内 mapper 层的 @DS 无法再切换数据源。
 * 2026-08-26 新链路全链路实测即栽在这里——Image360PublishService 的发布事务
 * 无 @DS("360")，image360 查询打到 Oracle 报 ORA-00942。这类缺陷单测与启动
 * 校验都测不出来（不连真实多数据源），只能用架构规则守住：
 * 事务边界必须自带数据源声明（范式：OracleRegistrationTransaction @DS("master")、
 * Image360PublishService @DS("360")）。
 */
class TransactionalDatasourceContractTest {

    /** 已知的事务承载类：扫描必须覆盖到它们，防止扫描落空导致的空洞绿（见类注释） */
    private static final Set<String> KNOWN_TRANSACTION_BEANS = new HashSet<String>(Arrays.asList(
            "com.ykys.dicomparser.application.registration.OracleRegistrationTransaction",
            "com.ykys.dicomparser.application.registration.VerifiedRegistrationCompletion",
            "com.ykys.dicomparser.application.Image360PublishService"));

    @Test
    void everyTransactionalMethodDeclaresDatasourceRouting() throws Exception {
        Set<BeanDefinition> candidates = scanComponentBeans();
        assertKnownBeansCovered(candidates);

        List<String> violations = new ArrayList<String>();
        int transactionalBeans = 0;
        for (BeanDefinition candidate : candidates) {
            Class<?> beanClass = Class.forName(candidate.getBeanClassName());
            transactionalBeans += collectViolations(beanClass, violations);
        }
        assertTrue(violations.isEmpty(),
                "发现事务边界缺少 @DS 数据源声明（事务会绑定默认数据源连接，"
                        + "事务内 mapper 层 @DS 无法切换，运行期将以错库报错）：\n  "
                        + String.join("\n  ", violations));
        assertTrue(transactionalBeans >= KNOWN_TRANSACTION_BEANS.size(),
                "事务承载类数量异常偏少（" + transactionalBeans + "），检查扫描范围是否漂移");
    }

    /** @return 该类层级中声明了 @Transactional 的方法数（含类级计 1） */
    private int collectViolations(Class<?> beanClass, List<String> violations) {
        boolean classHasDs = false;
        boolean classLevelTransactional = false;
        int transactionalMethods = 0;
        for (Class<?> c = beanClass; c != null && c != Object.class; c = c.getSuperclass()) {
            classHasDs = classHasDs || c.isAnnotationPresent(DS.class);
            classLevelTransactional = classLevelTransactional || c.isAnnotationPresent(Transactional.class);
            for (Method method : c.getDeclaredMethods()) {
                if (!method.isAnnotationPresent(Transactional.class)) {
                    continue;
                }
                transactionalMethods++;
                if (!classHasDs && !method.isAnnotationPresent(DS.class)) {
                    violations.add(c.getName() + "#" + method.getName());
                }
            }
        }
        if (classLevelTransactional) {
            transactionalMethods++;
            if (!classHasDs) {
                violations.add(beanClass.getName() + "（类级 @Transactional 无类级 @DS）");
            }
        }
        return transactionalMethods > 0 ? 1 : 0;
    }

    private Set<BeanDefinition> scanComponentBeans() {
        ClassPathScanningCandidateComponentProvider provider =
                new ClassPathScanningCandidateComponentProvider(false);
        provider.addIncludeFilter(new AnnotationTypeFilter(Component.class));
        return provider.findCandidateComponents("com.ykys.dicomparser");
    }

    private void assertKnownBeansCovered(Set<BeanDefinition> candidates) {
        Set<String> names = new HashSet<String>();
        for (BeanDefinition candidate : candidates) {
            names.add(candidate.getBeanClassName());
        }
        for (String known : KNOWN_TRANSACTION_BEANS) {
            assertTrue(names.contains(known),
                    "契约扫描未覆盖已知事务承载类 " + known + "——组件扫描范围可能漂移");
        }
    }
}
