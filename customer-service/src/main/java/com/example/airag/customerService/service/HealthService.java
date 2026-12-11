package com.example.airag.customerService.service;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 三库连通性：页面右下角那三个小圆点就是它。
 * <p>
 * 为什么值得单独做个接口：客服最常见的线上问题是"某一类数据突然空了"——
 * 会话列表空（Redis 挂了）、套餐卡不显示（MySQL 连不上）、工单提交失败（PG 拒连）。
 * 三个库分开探一次，一眼就能定位是哪一层，不用逐个翻日志。
 * <p>
 * 每个探测都独立超时、独立失败，不做"一个挂全红"的短路。
 */
@Service
public class HealthService {

    private final JdbcTemplate pg;
    private final JdbcTemplate mysql;
    private final SessionStore sessions;

    public HealthService(@Qualifier("pgJdbc") JdbcTemplate pg,
                         @Qualifier("mysqlJdbc") JdbcTemplate mysql,
                         SessionStore sessions) {
        this.pg = pg;
        this.mysql = mysql;
        this.sessions = sessions;
    }

    public Map<String, Object> check() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("postgres", probePg());
        body.put("mysql", probeMysql());
        body.put("redis", sessions.ping() ? "UP" : "DOWN");   // 三个字段统一成 UP/DOWN，前端只按一种字面量判断
        return body;
    }

    private String probePg() {
        try {
            pg.queryForObject("SELECT 1", Integer.class);
            return "UP";
        } catch (Exception e) {
            return "DOWN";
        }
    }

    private String probeMysql() {
        try {
            mysql.queryForObject("SELECT 1", Integer.class);
            return "UP";
        } catch (Exception e) {
            return "DOWN";
        }
    }
}