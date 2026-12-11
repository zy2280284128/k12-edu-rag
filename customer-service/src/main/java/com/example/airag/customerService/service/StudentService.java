package com.example.airag.customerService.service;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 学员档案查询（MySQL 的 edu_* 四张表）。
 * <p>
 * 这一层只做"把四张表拼成一张学员卡"，不做任何话术——
 * 话术在 CsService，数据在这里，改文案不用碰 SQL，改表结构不用碰文案。
 * <p>
 * 查不到就返回 found=false 并给出能自查的原因，不抛异常：
 * 访客输错号码是常态，不该让页面弹错误框。
 */
@Service
public class StudentService {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final JdbcTemplate mysql;

    public StudentService(@Qualifier("mysqlJdbc") JdbcTemplate mysql) {
        this.mysql = mysql;
    }

    /**
     * @param keyword 手机号或学员号
     */
    public Map<String, Object> find(String keyword) {
        Map<String, Object> body = new LinkedHashMap<>();
        String kw = keyword == null ? "" : keyword.replaceAll("\\s", "");
        if (kw.isEmpty()) {
            body.put("found", false);
            body.put("reason", "请输入学员号或手机号");
            return body;
        }

        List<Map<String, Object>> rows;
        try {
            rows = mysql.queryForList("""
                    SELECT student_no, phone, name, level, city,
                           member_until, joined_at
                      FROM edu_student
                     WHERE phone = ? OR student_no = ?
                     LIMIT 1
                    """, kw, kw);
        } catch (Exception e) {
            body.put("found", false);
            body.put("reason", "学员档案库暂时不可用，请稍后重试或转人工");
            return body;
        }

        if (rows.isEmpty()) {
            body.put("found", false);
            body.put("reason", "没有查到该学员，请确认学员号或报名手机号");
            return body;
        }

        Map<String, Object> s = rows.get(0);
        String studentNo = String.valueOf(s.get("student_no"));
        body.put("found", true);
        body.put("studentNo", studentNo);
        body.put("phone", mask(String.valueOf(s.get("phone"))));
        body.put("name", s.get("name"));
        body.put("level", s.get("level"));
        body.put("city", s.get("city"));
        body.put("memberUntil", s.get("member_until") == null ? null : String.valueOf(s.get("member_until")));
        body.put("joinedAt", s.get("joined_at") == null ? null : String.valueOf(s.get("joined_at")));

        List<Map<String, Object>> courses = courses(studentNo);
        body.put("courses", courses);
        body.put("remainingLessons", courses.stream()
                .mapToInt(c -> ((Number) c.getOrDefault("remaining", 0)).intValue())
                .sum());
        body.put("activeCount", courses.stream().filter(c -> "ACTIVE".equals(c.get("status"))).count());
        body.put("lastOrder", lastOrder(studentNo));
        body.put("insight", insight(courses));
        return body;
    }

    private List<Map<String, Object>> courses(String studentNo) {
        List<Map<String, Object>> rows = mysql.queryForList("""
                SELECT e.course_code, c.name AS course_name, c.category, c.stage,
                       e.class_name, e.teacher, e.lessons_total, e.lessons_used,
                       e.enrolled_at, e.status
                  FROM edu_enrollment e
                  LEFT JOIN edu_course c ON c.code = e.course_code
                 WHERE e.student_no = ?
                 ORDER BY (e.status = 'ACTIVE') DESC, e.enrolled_at DESC
                """, studentNo);

        List<Map<String, Object>> list = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            int total = num(r.get("lessons_total"));
            int used = num(r.get("lessons_used"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", r.get("course_code"));
            m.put("name", r.get("course_name"));
            m.put("category", r.get("category"));
            m.put("stage", r.get("stage"));
            m.put("className", r.get("class_name"));
            m.put("teacher", r.get("teacher"));
            m.put("lessonsTotal", total);
            m.put("lessonsUsed", used);
            m.put("remaining", Math.max(total - used, 0));
            m.put("progress", total == 0 ? 0 : Math.round(used * 100f / total));
            m.put("status", r.get("status"));
            list.add(m);
        }
        return list;
    }

    private Map<String, Object> lastOrder(String studentNo) {
        List<Map<String, Object>> rows = mysql.queryForList("""
                SELECT order_no, amount, paid_at, channel, status, invoice, course_code
                  FROM edu_order
                 WHERE student_no = ?
                 ORDER BY paid_at DESC
                 LIMIT 1
                """, studentNo);
        if (rows.isEmpty()) return null;
        Map<String, Object> r = rows.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("orderNo", r.get("order_no"));
        m.put("amount", r.get("amount"));
        m.put("paidAt", r.get("paid_at") == null ? null : String.valueOf(r.get("paid_at")));
        m.put("channel", r.get("channel"));
        m.put("status", r.get("status"));
        m.put("invoice", r.get("invoice"));
        m.put("courseCode", r.get("course_code"));
        return m;
    }

    /** 一句能直接读出来的结论：剩余课时最少的那门课才是真正会卡住学员的地方 */
    private String insight(List<Map<String, Object>> courses) {
        List<Map<String, Object>> active = courses.stream()
                .filter(c -> "ACTIVE".equals(c.get("status")))
                .toList();
        if (active.isEmpty()) {
            if (courses.isEmpty()) return "暂无在学课程，可以从试听开始了解课程安排。";
            return "当前没有在学课程，历史课程均已结课。";
        }
        Map<String, Object> min = active.get(0);
        for (Map<String, Object> c : active) {
            if (num(c.get("remaining")) < num(min.get("remaining"))) min = c;
        }
        int remaining = num(min.get("remaining"));
        String name = String.valueOf(min.get("name"));
        if (remaining == 0) {
            return name + " 的课时已用完，续费后才能继续约课。";
        }
        if (remaining <= 4) {
            return name + " 只剩 " + remaining + " 节，建议尽快续费，避免约不到合适的时段。";
        }
        return "在学 " + active.size() + " 门课，" + name + " 剩余 " + remaining + " 节；最近一次缴费见下方记录。";
    }

    private static int num(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    private static String mask(String phone) {
        if (phone == null || phone.length() < 7) return phone;
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 4);
    }

    /** 便于日志/调试：今天是哪天，前端提示"最近一次缴费"时可能要用 */
    public String today() {
        return LocalDate.now().format(DAY);
    }
}