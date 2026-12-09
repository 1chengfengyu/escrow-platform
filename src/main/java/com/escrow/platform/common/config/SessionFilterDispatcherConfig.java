package com.escrow.platform.common.config;

import jakarta.servlet.DispatcherType;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.DelegatingFilterProxyRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.session.web.http.SessionRepositoryFilter;

/**
 * 会话过滤器只在 REQUEST 分发时生效（队列 10 的配套）。
 *
 * <p>Boot 把 {@code springSessionRepositoryFilter} 注册成 {@code REQUEST} + {@code ERROR} 两种分发，
 * 目的是让错误页也能读会话。代价是：Redis 不可用时，容器把异常 forward 到 {@code /error}，
 * 过滤器在 {@code finally} 里调 {@code commitSession()} 又撞一次 Redis，再抛一次
 * （实测栈顶 {@code SessionRepositoryFilter.doFilterInternal:142}）。结果是错误页本身也失败，
 * Tomcat 只能吐原生 HTML 页——即使 {@code /error} 上有正确的控制器。</p>
 *
 * <p>去掉 {@code ERROR} 分发后，forward 不再经过会话过滤器，{@code ApiErrorController}
 * 才真正接管得到。代价是错误页里取不到会话——本项目没有这种用法，
 * {@code /error} 只读请求属性。</p>
 *
 * <p>同一处理要给 Spring Security 的 {@code springSecurityFilterChain} 做一遍：
 * 它的 {@code ExceptionTranslationFilter} 在 {@code doFilter} 里读 {@code SecurityContext}，
 * 而 {@code SecurityContextHolderFilter} 会顺带 {@code getSession(false)}——同样是撞 Redis。
 * 实测只改会话过滤器时，error page 异常从 2 次降到 1 次但仍是 HTML；两条一起改才落到 JSON。</p>
 *
 * <p>用 {@link BeanPostProcessor} 改属性而不是重新定义 {@code FilterRegistrationBean}：
 * Boot 的那个 bean 没有 {@code @ConditionalOnMissingBean}，同名重定义会撞 bean 覆盖检查。</p>
 *
 * @since 队列 10
 */
@Configuration
public class SessionFilterDispatcherConfig {

    @Bean
    static BeanPostProcessor sessionRepositoryFilterDispatcherTypes() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                // 本项目的 DelegatingFilterProxyRegistrationBean 只有安全链一个，
                // 所以按类型判断即可；要按名字判断得用 getTargetBeanName()，那个是 protected。
                if (bean instanceof DelegatingFilterProxyRegistrationBean registration) {
                    registration.setDispatcherTypes(DispatcherType.REQUEST);
                } else if (bean instanceof FilterRegistrationBean<?> registration
                        && registration.getFilter() instanceof SessionRepositoryFilter) {
                    registration.setDispatcherTypes(DispatcherType.REQUEST);
                }
                return bean;
            }
        };
    }
}
