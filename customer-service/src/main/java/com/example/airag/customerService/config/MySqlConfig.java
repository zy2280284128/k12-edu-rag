package com.example.airag.customerService.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * 客服的第二个数据源：MySQL（客户 / 套餐 / 账单）。
 * <p>
 * 为什么不用多数据源框架（dynamic-datasource 之类）：
 * 这里只有两个库、而且职责完全不重叠——流程数据走 PG，业务档案走 MySQL。
 * 用一个显式的 JdbcTemplate Bean 就够，谁连哪个库在注入处一眼可见；
 * 换成"按注解切库"，排查"为什么查到了空数据"时要多看一层。
 * <p>
 * 连接池懒初始化：MySQL 连不上时服务仍然能起，接口报错、health 变红。
 * 反过来（启动即连数据库、连不上就退出）会让整个客服页连欢迎语都打不开。
 */
@Configuration
public class MySqlConfig {

    @Bean(name = "mysqlDataSource", destroyMethod = "close")
    public HikariDataSource mysqlDataSource(
            @Value("${app.mysql.url}") String url,
            @Value("${app.mysql.username}") String username,
            @Value("${app.mysql.password:}") String password,
            @Value("${app.mysql.maximum-pool-size:4}") int maxPool,
            @Value("${app.mysql.connection-timeout:8000}") long connectTimeout) {

        HikariConfig cfg = new HikariConfig();
        cfg.setPoolName("cs-mysql");
        cfg.setJdbcUrl(url);
        cfg.setUsername(username);
        cfg.setPassword(password);
        cfg.setDriverClassName("com.mysql.cj.jdbc.Driver");
        cfg.setMaximumPoolSize(maxPool);
        cfg.setMinimumIdle(1);
        cfg.setConnectionTimeout(connectTimeout);
        cfg.setInitializationFailTimeout(-1);   // 不在建池时探测连接
        return new HikariDataSource(cfg);
    }

    @Bean(name = "mysqlJdbc")
    public JdbcTemplate mysqlJdbc(@Qualifier("mysqlDataSource") DataSource dataSource) {
        JdbcTemplate t = new JdbcTemplate(dataSource);
        t.setQueryTimeout(5);                   // 业务库抖动时不要拖住客服线程
        return t;
    }
}