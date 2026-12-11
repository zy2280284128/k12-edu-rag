package com.example.airag.customerService.service;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 客户业务档案：客户 → 套餐 → 账单，全部来自 MySQL（远端 127.0.0.1/cs）。
 * <p>
 * 为什么这块数据必须来自业务库、不能靠知识库回答：
 * "我这个月为什么多了 38 块" 是查数，不是查政策。知识库能答"套餐外流量 3 元/GB"，
 * 但答不了"你超了 6.4GB"。两者拼起来才是完整答案，所以这里只返回事实，
 * 讲解仍然交给问答链路。
 * <p>
 * 查不到人时返回 found=false 而不是抛异常：客服页要能正常显示"换个手机号试试"，
 * 不能让一次查无此人把整页打成错误态。
 */
@Service
public class ProfileService {

    private static final int BILL_MONTHS = 3;

    private final JdbcTemplate mysql;

    public ProfileService(@Qualifier("mysqlJdbc") JdbcTemplate mysql) {
        this.mysql = mysql;
    }

    /** 手机号规范：只允许数字，长度 11 位；不接受空 */
    public String normalize(String phone) {
        if (phone == null) return null;
        String p = phone.replaceAll("[^0-9]", "");
        return p.length() == 11 ? p : null;
    }

    public Map<String, Object> profile(String rawPhone) {
        Map<String, Object> body = new LinkedHashMap<>();
        String phone = normalize(rawPhone);
        if (phone == null) {
            body.put("found", false);
            body.put("reason", "手机号格式不正确，请输入 11 位手机号");
            return body;
        }

        List<Map<String, Object>> rows = mysql.queryForList("""
                SELECT c.phone, c.name, c.level, c.city, c.contract_end,
                       p.code AS plan_code, p.name AS plan_name, p.monthly_fee,
                       p.data_gb, p.voice_min, p.contract_months, p.penalty_note
                  FROM cs_customer c
                  JOIN cs_plan p ON p.code = c.plan_code
                 WHERE c.phone = ?
                """, phone);

        if (rows.isEmpty()) {
            body.put("found", false);
            body.put("phone", mask(phone));
            body.put("reason", "没有查到该手机号的客户档案");
            return body;
        }

        Map<String, Object> r = rows.get(0);
        body.put("found", true);
        body.put("phone", mask(phone));
        body.put("name", r.get("name"));
        body.put("level", r.get("level"));
        body.put("city", r.get("city"));

        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("code", r.get("plan_code"));
        plan.put("name", r.get("plan_name"));
        plan.put("monthlyFee", r.get("monthly_fee"));
        plan.put("dataGb", r.get("data_gb"));
        plan.put("voiceMin", r.get("voice_min"));
        plan.put("penaltyNote", r.get("penalty_note"));
        body.put("plan", plan);

        Object contractEnd = r.get("contract_end");
        body.put("contractEnd", contractEnd == null ? null : contractEnd.toString());
        body.put("contractLeftMonths", leftMonths(contractEnd));

        List<Map<String, Object>> bills = bills(phone);
        body.put("bills", bills);
        body.put("currentBill", bills.isEmpty() ? null : bills.get(0));
        body.put("insight", insight(bills, r));
        return body;
    }

    private List<Map<String, Object>> bills(String phone) {
        List<Map<String, Object>> raw = mysql.queryForList("""
                SELECT period, amount, data_used_gb, voice_used_min, extra_fee, status
                  FROM cs_bill
                 WHERE phone = ?
                 ORDER BY period DESC
                 LIMIT ?
                """, phone, BILL_MONTHS);

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> b : raw) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("period", b.get("period"));
            m.put("amount", b.get("amount"));
            m.put("dataUsedGb", b.get("data_used_gb"));
            m.put("voiceUsedMin", b.get("voice_used_min"));
            m.put("extraFee", b.get("extra_fee"));
            m.put("status", b.get("status"));
            out.add(m);
        }
        return out;
    }

    /**
     * 一句人话解释"这个月为什么变多"。没有多余费用时返回 null，
     * 前端据此不展示这张卡——没有结论的卡片只会占地方。
     */
    private String insight(List<Map<String, Object>> bills, Map<String, Object> customer) {
        if (bills.isEmpty()) return null;
        Map<String, Object> cur = bills.get(0);
        BigDecimal extra = toDecimal(cur.get("extraFee"));
        if (extra == null || extra.signum() <= 0) return null;

        StringBuilder sb = new StringBuilder();
        sb.append("本期账单 ").append(money(cur.get("amount")))
          .append(" 元，其中套餐外 ").append(money(extra)).append(" 元：");

        int dataGb = toInt(customer.get("data_gb"));
        BigDecimal used = toDecimal(cur.get("dataUsedGb"));
        if (dataGb > 0 && used != null && used.compareTo(BigDecimal.valueOf(dataGb)) > 0) {
            sb.append("流量已用 ").append(used.stripTrailingZeros().toPlainString())
              .append("GB，超出套餐 ").append(dataGb).append("GB 共 ")
              .append(used.subtract(BigDecimal.valueOf(dataGb)).stripTrailingZeros().toPlainString())
              .append("GB");
        } else {
            sb.append("含套餐外通话或增值业务费用");
        }
        sb.append("。可考虑升级套餐或叠加流量包。");
        return sb.toString();
    }

    private Integer leftMonths(Object contractEnd) {
        if (contractEnd == null) return null;
        try {
            LocalDate end = LocalDate.parse(contractEnd.toString().substring(0, 10));
            long m = ChronoUnit.MONTHS.between(LocalDate.now(), end);
            return (int) Math.max(m, 0);
        } catch (Exception e) {
            return null;
        }
    }

    private static String mask(String phone) {
        return phone.substring(0, 3) + "****" + phone.substring(7);
    }

    private static BigDecimal toDecimal(Object o) {
        if (o == null) return null;
        if (o instanceof BigDecimal b) return b;
        return new BigDecimal(o.toString());
    }

    private static int toInt(Object o) {
        return o == null ? 0 : Integer.parseInt(o.toString());
    }

    private static String money(Object o) {
        BigDecimal d = toDecimal(o);
        return d == null ? "-" : d.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }
}