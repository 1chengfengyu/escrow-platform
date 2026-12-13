package com.escrow.platform;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.Arrays;
import java.util.List;

/**
 * 测试档的库名白名单守卫（队列 #21）。
 *
 * <p>测试连接串是 {@code .../${TEST_DB_NAME:escrow_test}}，打错一个字就会连到别的库。
 * 2026-12-08 实测：把 {@code TEST_DB_NAME} 写成 {@code escrow_it}（一个已存在的 V23 库），
 * Flyway 直接把它升到 V24，测试仍然 {@code BUILD SUCCESS}、退出码 0。
 * 挡不住的原因是两个配置项叠出来的——{@code baseline-on-migrate: true} 让空库也能「迁移成功」，
 * 而库名本身没人校验。</p>
 *
 * <p>修法是把校验放在 {@code migrate()} 之前：先 {@code SELECT DATABASE()} 比对白名单，
 * 不在名单里直接抛，异常消息打出实际库名、白名单与环境变量原值。放在 Flyway 之前而不是
 * {@code @PostConstruct}，是因为后者在迁移之后才跑——那时候库已经被改过了。</p>
 *
 * <p>白名单默认只有 {@code escrow_test}。需要多库时走 {@code escrow.test.allowed-databases}
 * 配置追加，不走环境变量——环境变量正是这次出错的入口。</p>
 *
 * @since 队列 21
 */
@Slf4j
@Configuration
@Profile("test")
public class TestDatabaseGuardConfig {

    /** 白名单默认值。与 {@code application-test.yml} 里的库名默认值保持一致。 */
    private static final String DEFAULT_ALLOWED = "escrow_test";

    @Bean
    public FlywayMigrationStrategy testDatabaseGuard(
            DataSource dataSource,
            @Value("${escrow.test.allowed-databases:" + DEFAULT_ALLOWED + "}") String allowed) {
        List<String> whitelist = Arrays.stream(allowed.split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .toList();
        return flyway -> {
            String actual = new JdbcTemplate(dataSource)
                    .queryForObject("SELECT DATABASE()", String.class);
            if (actual == null || !whitelist.contains(actual)) {
                throw new IllegalStateException(
                        "测试库名不在白名单，拒绝启动。actual=" + actual
                                + " allowed=" + whitelist
                                + " TEST_DB_NAME=" + System.getenv("TEST_DB_NAME"));
            }
            log.info("测试库名校验通过 database={}", actual);
            flyway.migrate();
        };
    }
}
