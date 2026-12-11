package com.example.airag.authService.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.airag.authService.entity.SysAuditLog;
import com.example.airag.authService.entity.SysLoginLog;
import com.example.airag.authService.mapper.SysAuditLogMapper;
import com.example.airag.authService.mapper.SysLoginLogMapper;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 审计与登录日志查询（只读）。
 * <p>
 * 早期版本只有 {@code limit}，前端还写死 200 条，等于"能看，但查不了"：
 * 想知道"昨天谁改了角色"只能自己翻。现在统一成 page/size + 条件过滤，
 * 并给一条 {@code /export} 直接吐 CSV——审计场景要的不是分页器，是能落到本地存档的东西。
 * 旧调用只传 limit 也还能用（内部换算成 page=1&size=limit）。
 */
@RestController
@RequestMapping("/api/auth/admin")
public class AdminAuditController {

    private final SysAuditLogMapper auditMapper;
    private final SysLoginLogMapper loginMapper;

    public AdminAuditController(SysAuditLogMapper auditMapper, SysLoginLogMapper loginMapper) {
        this.auditMapper = auditMapper;
        this.loginMapper = loginMapper;
    }

    @GetMapping("/audit")
    public Map<String, Object> audit(@RequestParam(required = false) Integer page,
                                     @RequestParam(required = false) Integer size,
                                     @RequestParam(required = false) Integer limit,
                                     @RequestParam(required = false) String keyword,
                                     @RequestParam(required = false) String action,
                                     @RequestParam(required = false) String result,
                                     @RequestParam(required = false) String from,
                                     @RequestParam(required = false) String to) {
        int p = page == null || page < 1 ? 1 : page;
        int s = size != null ? size : (limit != null ? limit : 20);
        s = Math.min(Math.max(s, 1), 500);

        LambdaQueryWrapper<SysAuditLog> q = wrapAudit(keyword, action, result, from, to);
        long total = auditMapper.selectCount(q);
        // 不走 Page：auth-service 没装分页插件，selectPage 会把整表捞回来再在内存里切片
        List<SysAuditLog> rows = auditMapper.selectList(q.orderByDesc(SysAuditLog::getId)
                .last("limit " + s + " offset " + (long) (p - 1) * s));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("page", p);
        body.put("size", s);
        body.put("total", total);
        body.put("pages", (total + s - 1) / s);
        body.put("rows", rows);
        return body;
    }

    @GetMapping("/login-logs")
    public Map<String, Object> loginLogs(@RequestParam(required = false) Integer page,
                                         @RequestParam(required = false) Integer size,
                                         @RequestParam(required = false) Integer limit,
                                         @RequestParam(required = false) String keyword,
                                         @RequestParam(required = false) String result,
                                         @RequestParam(required = false) String from,
                                         @RequestParam(required = false) String to) {
        int p = page == null || page < 1 ? 1 : page;
        int s = size != null ? size : (limit != null ? limit : 20);
        s = Math.min(Math.max(s, 1), 500);

        LambdaQueryWrapper<SysLoginLog> q = wrapLogin(keyword, result, from, to);
        long total = loginMapper.selectCount(q);
        List<SysLoginLog> rows = loginMapper.selectList(q.orderByDesc(SysLoginLog::getId)
                .last("limit " + s + " offset " + (long) (p - 1) * s));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("page", p);
        body.put("size", s);
        body.put("total", total);
        body.put("pages", (total + s - 1) / s);
        body.put("rows", rows);
        return body;
    }

    /** 导出 CSV（UTF-8 BOM，Excel 直接双击不乱码） */
    @GetMapping("/audit/export")
    public ResponseEntity<byte[]> exportAudit(@RequestParam(defaultValue = "audit") String type,
                                              @RequestParam(required = false) String keyword,
                                              @RequestParam(required = false) String action,
                                              @RequestParam(required = false) String result,
                                              @RequestParam(required = false) String from,
                                              @RequestParam(required = false) String to) {
        List<List<String>> table = new ArrayList<>();
        String fileName;
        if ("login".equalsIgnoreCase(type)) {
            fileName = "login-logs.csv";
            table.add(List.of("时间", "用户名", "用户ID", "IP", "结果", "原因", "耗时ms", "UserAgent"));
            loginMapper.selectList(wrapLogin(keyword, result, from, to).last("limit 5000"))
                    .forEach(l -> table.add(List.of(
                            str(l.getCreatedAt()), nvl(l.getUsername()), str(l.getUserId()), nvl(l.getIp()),
                            l.getSuccess() != null && l.getSuccess() == 1 ? "成功" : "失败",
                            nvl(l.getReason()), str(l.getCostMs()), nvl(l.getUserAgent()))));
        } else {
            fileName = "audit-logs.csv";
            table.add(List.of("时间", "用户名", "用户ID", "动作", "对象类型", "对象ID", "结果", "IP", "详情"));
            auditMapper.selectList(wrapAudit(keyword, action, result, from, to).last("limit 5000"))
                    .forEach(a -> table.add(List.of(
                            str(a.getCreatedAt()), nvl(a.getUsername()), str(a.getUserId()), nvl(a.getAction()),
                            nvl(a.getTargetType()), nvl(a.getTargetId()), nvl(a.getResult()), nvl(a.getIp()),
                            nvl(a.getDetail()))));
        }

        StringBuilder sb = new StringBuilder("\uFEFF");
        for (List<String> row : table) {
            List<String> cells = new ArrayList<>(row.size());
            for (String c : row) {
                String v = c == null ? "" : c;
                // CSV 里的引号要成对转义，否则 Excel 会把列错位
                cells.add('"' + v.replace("\"", "\"\"") + '"');
            }
            sb.append(String.join(",", cells)).append("\r\n");
        }
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fileName + "\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(bytes);
    }

    // ---------------------------------------------------------------- 条件拼装

    private LambdaQueryWrapper<SysAuditLog> wrapAudit(String keyword, String action, String result,
                                                      String from, String to) {
        LambdaQueryWrapper<SysAuditLog> q = new LambdaQueryWrapper<>();
        if (keyword != null && !keyword.isBlank()) {
            String k = keyword.trim();
            q.and(w -> w.like(SysAuditLog::getUsername, k)
                    .or().like(SysAuditLog::getDetail, k)
                    .or().like(SysAuditLog::getTargetId, k)
                    .or().like(SysAuditLog::getIp, k));
        }
        if (action != null && !action.isBlank()) {
            q.likeRight(SysAuditLog::getAction, action.trim());
        }
        if (result != null && !result.isBlank()) {
            q.eq(SysAuditLog::getResult, result.trim());
        }
        LocalDateTime f = parse(from, false);
        if (f != null) q.ge(SysAuditLog::getCreatedAt, f);
        LocalDateTime t = parse(to, true);
        if (t != null) q.le(SysAuditLog::getCreatedAt, t);
        return q;
    }

    private LambdaQueryWrapper<SysLoginLog> wrapLogin(String keyword, String result, String from, String to) {
        LambdaQueryWrapper<SysLoginLog> q = new LambdaQueryWrapper<>();
        if (keyword != null && !keyword.isBlank()) {
            String k = keyword.trim();
            q.and(w -> w.like(SysLoginLog::getUsername, k)
                    .or().like(SysLoginLog::getIp, k)
                    .or().like(SysLoginLog::getReason, k));
        }
        if ("1".equals(result) || "success".equalsIgnoreCase(result)) {
            q.eq(SysLoginLog::getSuccess, 1);
        } else if ("0".equals(result) || "fail".equalsIgnoreCase(result)) {
            q.eq(SysLoginLog::getSuccess, 0);
        }
        LocalDateTime f = parse(from, false);
        if (f != null) q.ge(SysLoginLog::getCreatedAt, f);
        LocalDateTime t = parse(to, true);
        if (t != null) q.le(SysLoginLog::getCreatedAt, t);
        return q;
    }

    /** from/to 支持 yyyy-MM-dd（含当天）或 yyyy-MM-dd HH:mm:ss */
    private static LocalDateTime parse(String raw, boolean endOfDay) {
        if (raw == null || raw.isBlank()) return null;
        String v = raw.trim().replace('T', ' ');
        try {
            if (v.length() <= 10) {
                LocalDate d = LocalDate.parse(v);
                return endOfDay ? d.atTime(23, 59, 59) : d.atStartOfDay();
            }
            if (v.length() == 16) v = v + ":00";
            return LocalDateTime.parse(v.replace(' ', 'T'));
        } catch (Exception e) {
            return null; // 时间写错就当没筛，别让一个坏参数把整页打回 400
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }
}