package com.example.airag.customerService.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * 客服的主数据源：PostgreSQL（工单 / 满意度 / 问答日志）。
 * <p>
 * 为什么必须显式声明、不能只靠 application.yml 的 spring.datasource：
 * Spring Boot 的 DataSourceAutoConfiguration 带 @ConditionalOnMissingBean(DataSource)，
 * 只要容器里已经有任何一个 DataSource Bean，它就整体退让——本来配在 yml 里的 PG 数据源根本不会被创建，
 * 于是 MyBatis-Plus 和不带 @Qualifier 的 JdbcTemplate 全部落到 MySqlConfig 那个 MySQL 池上，
 * 表现就是 PG 的建表语句被发到 MySQL 上执行（"You have an error in your SQL syntax ... "customerService_tickets""）。
 * 所以这里自己建 PG 池并标 @Primary：默认走 PG，MySQL 只按 @Qualifier("mysqlJdbc") 点名使用。
 */
@Configuration
public class DataSourceConfig {

    @Bean(name = "dataSource", destroyMethod = "close")
    @Primary
    public HikariDataSource dataSource(
            @Value("${spring.datasource.url}") String url,
            @Value("${spring.datasource.username}") String username,
            @Value("${spring.datasource.password:}") String password,
            @Value("${spring.datasource.driver-class-name:org.postgresql.Driver}") String driver) {

        HikariConfig cfg = new HikariConfig();
        cfg.setPoolName("cs-pg");
        cfg.setJdbcUrl(url);
        cfg.setUsername(username);
        cfg.setPassword(password);
        cfg.setDriverClassName(driver);
        cfg.setMaximumPoolSize(6);
        cfg.setMinimumIdle(2);
        cfg.setConnectionTimeout(8000);
        // 主库连不上时宁可起不来：工单和日志都在这，半死的客服进程没意义
        cfg.setInitializationFailTimeout(1);
        return new HikariDataSource(cfg);
    }

    /**
     * 显式给 PG 一个具名 JdbcTemplate，别依赖 Spring Boot 自动装配出来的那个。
     * 容器里有两个 DataSource 时，"按类型注入 JdbcTemplate"到底拿到哪一个取决于自动装配是否生效，
     * 结果就是 PG 的 SQL 被发到 MySQL 上跑（`?::int` 这种写法在 MySQL 直接语法错误）。
     * 具名注入后，谁连哪个库在构造函数上一眼可见，不靠猜。
     */
    @Bean(name = "pgJdbc")
    public JdbcTemplate pgJdbc(@Qualifier("dataSource") DataSource dataSource) {
        JdbcTemplate t = new JdbcTemplate(dataSource);
        t.setQueryTimeout(10);
        return t;
    }
}