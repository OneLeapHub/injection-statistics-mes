package com.injection.statistics.mes.attendance;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.injection.statistics.mes.archive.ArchiveRecord;
import com.injection.statistics.mes.archive.ArchiveRecordMapper;
import com.injection.statistics.mes.common.ApiResponse;
import com.injection.statistics.mes.common.BusinessException;
import com.injection.statistics.mes.employee.EmployeeInjectionReport;
import com.injection.statistics.mes.employee.EmployeeInjectionReportMapper;
import com.injection.statistics.mes.employee.EmployeeReportSyncService;
import com.injection.statistics.mes.system.SettingService;
import com.injection.statistics.mes.sync.SyncLog;
import com.injection.statistics.mes.sync.SyncLogMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.*;

@RestController
@RequestMapping("/api/v1/attendance")
@RequiredArgsConstructor
@PreAuthorize("hasAnyRole('STAT','ADMIN')")
public class AttendanceController {
    private final AttendanceCellMapper cellMapper;
    private final AttendanceSettingMapper settingMapper;
    private final SyncLogMapper syncLogMapper;
    private final SettingService settingService;
    private final ObjectMapper objectMapper;
    private final ArchiveRecordMapper archiveRecordMapper;
    private final EmployeeInjectionReportMapper employeeReportMapper;
    private final EmployeeReportSyncService employeeReportSyncService;
    private static final Set<String> ALLOWED_STATUS = Set.of("present", "rest", "away", "official", "personal", "sick", "late", "early", "off", "absent", "empty");

    @Value("${app.attendance-month:2026-12}")
    private String defaultMonth;

    @GetMapping
    public ApiResponse<Map<String, Object>> month(@RequestParam(required = false) String month) {
        String m = month == null || month.isBlank() ? defaultMonth : month;
        List<RosterEmp> roster = loadRoster();
        Map<String, RosterEmp> rosterById = new LinkedHashMap<>();
        for (RosterEmp e : roster) rosterById.put(e.id, e);
        List<AttendanceCell> cells = cellMapper.selectList(Wrappers.<AttendanceCell>lambdaQuery()
                .eq(AttendanceCell::getAttMonth, m).orderByAsc(AttendanceCell::getEmpId).orderByAsc(AttendanceCell::getAttDate));
        Map<String, Map<String, Map<String, Object>>> data = new LinkedHashMap<>();
        Map<String, String> names = new LinkedHashMap<>();
        Map<String, String> positions = new LinkedHashMap<>();
        Map<String, String> teams = new LinkedHashMap<>();
        Map<String, String> groups = new LinkedHashMap<>();
        // 考勤名单直接取基础档案（人员档案）里的真实在册员工，不再显示虚拟人员
        for (RosterEmp e : roster) {
            data.computeIfAbsent(e.group, k -> new LinkedHashMap<>()).put(e.id, new LinkedHashMap<>());
            names.put(e.id, e.name);
            positions.put(e.id, e.position);
            teams.put(e.id, e.team);
            groups.put(e.id, e.group);
        }
        for (AttendanceCell c : cells) {
            String empId = c.getEmpId();
            if (!roster.isEmpty() && !rosterById.containsKey(empId)) continue;
            RosterEmp re = rosterById.get(empId);
            String group = re != null ? re.group : (c.getWorkerGroup() == null ? "worker" : c.getWorkerGroup());
            data.computeIfAbsent(group, k -> new LinkedHashMap<>())
                    .computeIfAbsent(empId, k -> new LinkedHashMap<>())
                    .put(c.getAttDate().toString(), toCellMap(c));
            names.putIfAbsent(empId, c.getEmpName() == null ? empId : c.getEmpName());
            if (re != null) {
                positions.put(empId, re.position);
                teams.put(empId, re.team);
                groups.put(empId, group);
            }
        }
        Map<String, Object> std = new LinkedHashMap<>();
        List<AttendanceSetting> settings = settingMapper.selectList(Wrappers.<AttendanceSetting>lambdaQuery()
                .eq(AttendanceSetting::getAttMonth, m));
        for (AttendanceSetting s : settings) std.put(s.getEmpId(), s.getStdHours());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("month", m);
        result.put("data", data);
        result.put("names", names);
        result.put("positions", positions);
        result.put("teams", teams);
        result.put("groups", groups);
        result.put("std", std);
        result.put("savedAt", settingService.get("attendanceSavedAt", ""));
        result.put("feishuLastSync", settingService.get("attendanceFeishuLastSync", ""));
        result.put("importLastSync", settingService.get("attendanceImportLastSync", ""));
        result.put("importLastMessage", settingService.get("attendanceImportLastMessage", ""));
        result.put("importFileName", settingService.get("attendanceImportFileName", ""));
        return ApiResponse.ok(result);
    }

    /**
     * 手动按当前月份已提交报工重算考勤与生产报表，用于升级前已导入的历史报工补生成。
     */
    @PostMapping("/sync-reports")
    @Transactional
    public ApiResponse<Map<String, Object>> syncReports(@RequestBody(required = false) Map<String, Object> body) {
        String m = body != null && body.get("month") != null ? String.valueOf(body.get("month")).trim() : defaultMonth;
        YearMonth ym;
        try {
            ym = YearMonth.parse(m);
        } catch (Exception e) {
            throw new BusinessException("月份格式应为 YYYY-MM");
        }
        LocalDate start = ym.atDay(1);
        LocalDate end = ym.atEndOfMonth();
        List<EmployeeInjectionReport> rows = employeeReportMapper.selectList(Wrappers.<EmployeeInjectionReport>lambdaQuery()
                .ge(EmployeeInjectionReport::getWorkDate, start)
                .le(EmployeeInjectionReport::getWorkDate, end)
                .eq(EmployeeInjectionReport::getStatus, "已提交")
                .orderByAsc(EmployeeInjectionReport::getWorkDate));
        List<LocalDate> dates = rows.stream()
                .map(EmployeeInjectionReport::getWorkDate)
                .filter(Objects::nonNull)
                .distinct().sorted().toList();
        Map<String, Object> sync = employeeReportSyncService.syncDates(dates);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("month", m);
        result.put("reportRows", rows.size());
        result.put("reportDays", dates.size());
        result.put("sync", sync);
        result.put("message", dates.isEmpty()
                ? "本月没有已提交的注塑报工记录，未生成考勤"
                : "已按已提交报工重算本月考勤与生产报表（" + dates.size() + " 天）");
        return ApiResponse.ok(result);
    }

    @PutMapping("/cells")
    @PreAuthorize("hasAnyRole('STAT','ADMIN')")
    @Transactional
    public ApiResponse<Map<String, Object>> saveCells(@RequestBody Map<String, Object> body) {
        String m = body.get("month") == null ? defaultMonth : String.valueOf(body.get("month"));
        Object cellsObj = body.get("cells");
        if (!(cellsObj instanceof List<?> cells)) throw new BusinessException("cells 必须为数组");
        int count = 0;
        for (Object o : cells) {
            if (!(o instanceof Map<?, ?> cell)) continue;
            String empId = text(cell.get("empId"), null);
            String dateStr = text(cell.get("date"), null);
            if (empId == null || dateStr == null) continue;
            LocalDate d = LocalDate.parse(dateStr);
            AttendanceCell existing = cellMapper.selectOne(Wrappers.<AttendanceCell>lambdaQuery()
                    .eq(AttendanceCell::getAttMonth, m).eq(AttendanceCell::getEmpId, empId).eq(AttendanceCell::getAttDate, d).last("LIMIT 1"));
            AttendanceCell target = existing == null ? new AttendanceCell() : existing;
            target.setAttMonth(m);
            target.setWorkerGroup(text(cell.get("workerGroup"), "worker"));
            target.setEmpId(empId);
            target.setEmpName(text(cell.get("empName"), empId));
            target.setAttDate(d);
            target.setStatus(text(cell.get("status"), "empty"));
            target.setHours(decimal(cell.get("hours")));
            target.setReportHours(decimal(cell.get("report")));
            target.setRemark(text(cell.get("remark"), ""));
            target.setOrders(writeJson(cell.get("orders"), "[]"));
            target.setManual(Boolean.TRUE.equals(cell.get("manual")) ? 1 : 0);
            if (existing == null) cellMapper.insert(target);
            else cellMapper.updateById(target);
            count++;
        }
        String now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        settingService.put("attendanceSavedAt", now, "考勤最近保存时间");
        return ApiResponse.ok(Map.of("month", m, "savedCount", count, "savedAt", now));
    }

    @PutMapping("/std")
    @PreAuthorize("hasAnyRole('STAT','ADMIN')")
    @Transactional
    public ApiResponse<Map<String, Object>> saveStd(@RequestBody Map<String, Object> body) {
        String m = body.get("month") == null ? defaultMonth : String.valueOf(body.get("month"));
        String empId = text(body.get("empId"), null);
        if (empId == null) throw new BusinessException("empId 不能为空");
        BigDecimal std = decimal(body.get("stdHours"));
        AttendanceSetting existing = settingMapper.selectOne(Wrappers.<AttendanceSetting>lambdaQuery()
                .eq(AttendanceSetting::getAttMonth, m).eq(AttendanceSetting::getEmpId, empId).last("LIMIT 1"));
        AttendanceSetting target = existing == null ? new AttendanceSetting() : existing;
        target.setAttMonth(m);
        target.setEmpId(empId);
        target.setWorkerGroup(text(body.get("workerGroup"), "worker"));
        target.setStdHours(std);
        if (existing == null) settingMapper.insert(target);
        else settingMapper.updateById(target);
        return ApiResponse.ok(Map.of("empId", empId, "stdHours", std));
    }

    @PostMapping("/import-excel")
    @PreAuthorize("hasAnyRole('STAT','ADMIN')")
    @Transactional
    public ApiResponse<Map<String, Object>> importExcel(@RequestBody Map<String, Object> body) {
        String m = body.get("month") == null ? defaultMonth : String.valueOf(body.get("month")).trim();
        if (!m.matches("\\d{4}-\\d{2}")) throw new BusinessException("月份格式必须是 YYYY-MM");
        String fileName = text(body.get("fileName"), "").trim();
        Object cellsObj = body.get("cells");
        if (!(cellsObj instanceof List<?> cells)) throw new BusinessException("cells 必须为数组");
        LocalDateTime now = LocalDateTime.now();
        List<AttendanceCell> existingList = cellMapper.selectList(Wrappers.<AttendanceCell>lambdaQuery()
                .eq(AttendanceCell::getAttMonth, m));
        Map<String, AttendanceCell> existingMap = new HashMap<>();
        for (AttendanceCell c : existingList) existingMap.put(c.getEmpId() + "|" + c.getAttDate(), c);
        int created = 0, updated = 0, invalid = 0;
        List<String> errors = new ArrayList<>();
        Set<String> empSet = new HashSet<>();
        Set<String> dateSet = new HashSet<>();
        for (Object o : cells) {
            if (!(o instanceof Map<?, ?> cell)) continue;
            String empId = text(cell.get("empId"), "").trim();
            String dateStr = text(cell.get("date"), "").trim();
            String empName = text(cell.get("empName"), empId).trim();
            if (empId.isBlank() || dateStr.isBlank()) {
                invalid++;
                errors.add("存在工号或日期为空的行");
                continue;
            }
            LocalDate d;
            try {
                d = LocalDate.parse(dateStr);
            } catch (Exception e) {
                invalid++;
                errors.add(dateStr + " 日期格式无效（应为 YYYY-MM-DD）");
                continue;
            }
            if (!d.toString().startsWith(m)) {
                invalid++;
                errors.add(dateStr + " " + empId + " 不在 " + m + " 月内");
                continue;
            }
            String rawStatus = text(cell.get("status"), "empty").trim();
            String status = normalizeAttendanceStatus(rawStatus);
            if (status == null) {
                invalid++;
                errors.add(dateStr + " " + empId + " 考勤状态无法识别：" + rawStatus);
                continue;
            }
            BigDecimal hours;
            BigDecimal report;
            try {
                hours = parseAttendanceNumber(cell.get("hours"), "出勤工时");
                report = parseAttendanceNumber(cell.get("report"), "报工工时");
            } catch (IllegalArgumentException e) {
                invalid++;
                errors.add(dateStr + " " + empId + " " + e.getMessage());
                continue;
            }
            String group = text(cell.get("workerGroup"), "worker").trim();
            if (!"mgmt".equals(group) && !"worker".equals(group)) group = "worker";
            String key = empId + "|" + d;
            AttendanceCell target = existingMap.get(key);
            boolean isNew = target == null;
            if (isNew) {
                target = new AttendanceCell();
                target.setAttMonth(m);
                target.setEmpId(empId);
                target.setAttDate(d);
            }
            target.setWorkerGroup(group);
            target.setEmpName(empName.isBlank() ? empId : empName);
            target.setStatus(status);
            target.setHours(hours);
            target.setReportHours(report);
            target.setRemark(text(cell.get("remark"), ""));
            target.setOrders(writeJson(cell.get("orders"), "[]"));
            target.setManual(0);
            target.setUpdatedAt(now);
            if (isNew) {
                cellMapper.insert(target);
                created++;
                existingMap.put(key, target);
            } else {
                cellMapper.updateById(target);
                updated++;
            }
            empSet.add(empId);
            dateSet.add(d.toString());
        }
        if (created + updated == 0) {
            throw new BusinessException("没有可导入的有效数据" + (errors.isEmpty() ? "，请检查Excel格式" : "：" + errors.get(0)));
        }
        int anomalies = countAnomalies(m);
        String syncAt = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        String msg = "已导入考勤Excel：" + (fileName.isBlank() ? "未命名文件" : fileName)
                + "，有效 " + (created + updated) + " 人次，新增 " + created + "，更新 " + updated
                + (invalid > 0 ? "，跳过无效 " + invalid : "") + "，校验异常 " + anomalies + " 人次";
        SyncLog log = new SyncLog();
        log.setSource("EXCEL_ATTENDANCE");
        log.setDirection("pull");
        log.setStatus("SUCCESS");
        log.setTotalCount(cells.size());
        log.setSuccessCount(created + updated);
        log.setMessage(msg);
        log.setStartedAt(now);
        log.setFinishedAt(now);
        syncLogMapper.insert(log);
        settingService.put("attendanceImportLastSync", syncAt, "考勤Excel最近导入时间");
        settingService.put("attendanceImportLastMessage", msg, "考勤Excel最近导入结果");
        settingService.put("attendanceImportFileName", fileName, "考勤Excel最近导入文件名");
        settingService.put("attendanceSavedAt", syncAt, "考勤最近保存时间");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", log.getId());
        result.put("syncLogId", log.getId());
        result.put("imported", created + updated);
        result.put("created", created);
        result.put("updated", updated);
        result.put("invalid", invalid);
        result.put("employees", empSet.size());
        result.put("dates", dateSet.size());
        result.put("anomalies", anomalies);
        result.put("importedAt", syncAt);
        result.put("message", msg);
        result.put("errors", errors.size() > 10 ? errors.subList(0, 10) : errors);
        return ApiResponse.ok(result);
    }

    private String normalizeAttendanceStatus(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return "empty";
        String lower = s.toLowerCase();
        if (ALLOWED_STATUS.contains(lower)) return lower;
        return switch (s) {
            case "出勤", "正常", "√", "✓", "✔", "已出勤" -> "present";
            case "休息", "休", "休班" -> "rest";
            case "外出", "外" -> "away";
            case "公出", "市", "出差" -> "official";
            case "事假", "事" -> "personal";
            case "病假", "病" -> "sick";
            case "迟到", "迟" -> "late";
            case "早退", "早" -> "early";
            case "脱岗", "脱", "未报工" -> "off";
            case "旷工", "旷" -> "absent";
            case "未填", "空", "—", "-" -> "empty";
            default -> null;
        };
    }

    private BigDecimal parseAttendanceNumber(Object raw, String label) {
        if (raw == null) return BigDecimal.ZERO;
        String s = String.valueOf(raw).trim();
        if (s.isEmpty() || "—".equals(s) || "-".equals(s)) return BigDecimal.ZERO;
        s = s.replace("小时", "").replace("h", "").replace("H", "").trim();
        if (s.isEmpty()) return BigDecimal.ZERO;
        try {
            BigDecimal v = new BigDecimal(s);
            if (v.compareTo(BigDecimal.ZERO) < 0 || v.compareTo(BigDecimal.valueOf(24)) > 0) {
                throw new IllegalArgumentException(label + "必须在 0~24 之间");
            }
            return v;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(label + "不是有效数字：" + raw);
        }
    }

    private int countAnomalies(String m) {
        List<AttendanceCell> cells = cellMapper.selectList(Wrappers.<AttendanceCell>lambdaQuery().eq(AttendanceCell::getAttMonth, m));
        Map<String, BigDecimal> stdMap = new HashMap<>();
        for (AttendanceSetting s : settingMapper.selectList(Wrappers.<AttendanceSetting>lambdaQuery().eq(AttendanceSetting::getAttMonth, m))) {
            stdMap.put(s.getEmpId(), s.getStdHours());
        }
        int count = 0;
        for (AttendanceCell c : cells) {
            if (c.getManual() != null && c.getManual() == 1) continue;
            if (!List.of("present", "late", "early", "off").contains(c.getStatus())) continue;
            BigDecimal std = stdMap.get(c.getEmpId());
            if (std == null) std = stdMap.getOrDefault(c.getWorkerGroup() == null ? "worker" : c.getWorkerGroup(), BigDecimal.valueOf(12));
            BigDecimal report = c.getReportHours() == null ? BigDecimal.ZERO : c.getReportHours();
            if (report.compareTo(BigDecimal.ZERO) <= 0 || report.compareTo(std) != 0) count++;
        }
        return count;
    }
    @GetMapping("/anomalies")
    public ApiResponse<List<Map<String, Object>>> anomalies(@RequestParam(required = false) String month,
                                                            @RequestParam(required = false) String date) {
        String m = month == null || month.isBlank() ? defaultMonth : month;
        var query = Wrappers.<AttendanceCell>lambdaQuery().eq(AttendanceCell::getAttMonth, m);
        if (date != null && !date.isBlank()) query.eq(AttendanceCell::getAttDate, LocalDate.parse(date));
        List<AttendanceCell> cells = cellMapper.selectList(query);
        Map<String, BigDecimal> stdMap = new HashMap<>();
        for (AttendanceSetting s : settingMapper.selectList(Wrappers.<AttendanceSetting>lambdaQuery().eq(AttendanceSetting::getAttMonth, m))) {
            stdMap.put(s.getEmpId(), s.getStdHours());
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (AttendanceCell c : cells) {
            if (c.getManual() != null && c.getManual() == 1) continue;
            if (!List.of("present", "late", "early", "off").contains(c.getStatus())) continue;
            BigDecimal std = stdMap.getOrDefault(c.getEmpId(), BigDecimal.valueOf(12));
            BigDecimal report = c.getReportHours() == null ? BigDecimal.ZERO : c.getReportHours();
            String type = null;
            if (report.compareTo(BigDecimal.ZERO) <= 0) type = "应报未报";
            else if (report.compareTo(std) < 0) type = "工时不足";
            else if (report.compareTo(std) > 0) type = "超额报工";
            if (type != null) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("empId", c.getEmpId());
                row.put("empName", c.getEmpName());
                row.put("date", c.getAttDate().toString());
                row.put("status", c.getStatus());
                row.put("type", type);
                row.put("stdHours", std);
                row.put("reportHours", report);
                result.add(row);
            }
        }
        return ApiResponse.ok(result);
    }

    private static class RosterEmp {
        String id;
        String name;
        String position;
        String team;
        String group;
    }

    /**
     * 考勤名单来自基础档案 → 人员档案（飞书通讯录注塑车间在册员工）。
     * 分组规则：岗位含“主管、统计、机修、上下模”归管理岗，其余归注塑打击工。
     */
    private List<RosterEmp> loadRoster() {
        Map<String, RosterEmp> unique = new LinkedHashMap<>();
        List<ArchiveRecord> records = archiveRecordMapper.selectList(Wrappers.<ArchiveRecord>lambdaQuery()
                .eq(ArchiveRecord::getSeg, "person").orderByAsc(ArchiveRecord::getId));
        for (ArchiveRecord record : records) {
            if (record.getPayload() == null || record.getPayload().isBlank()) continue;
            try {
                JsonNode node = objectMapper.readTree(record.getPayload());
                String source = node.path("dataSource").asText("");
                if (!"FEISHU_CONTACT".equals(source) && !"FEISHU_HUB".equals(source)) continue;
                String dept = node.path("workshop").asText(node.path("department").asText(""));
                if (!dept.contains("注塑")) continue;
                String archiveStatus = node.path("status").asText("");
                if (archiveStatus.contains("离职") || archiveStatus.contains("停用") || archiveStatus.equalsIgnoreCase("inactive")) continue;
                String id = firstNonBlank(node.path("userId").asText(""), node.path("employeeNo").asText(""),
                        node.path("identityKey").asText(""), node.path("openId").asText(""),
                        node.path("id").asText(""), record.getBizId());
                if (id.isBlank()) continue;
                RosterEmp e = new RosterEmp();
                e.id = id;
                String nm = node.path("name").asText("").trim();
                e.name = nm.isEmpty() ? id : nm;
                e.position = node.path("position").asText("").trim();
                e.team = node.path("team").asText("").trim();
                e.group = isManagementPosition(e.position) ? "mgmt" : "worker";
                unique.putIfAbsent(id, e);
            } catch (Exception ignored) {
            }
        }
        return new ArrayList<>(unique.values());
    }

    private boolean isManagementPosition(String position) {
        String p = position == null ? "" : position;
        return p.contains("主管") || p.contains("统计") || p.contains("机修") || p.contains("上下模");
    }

    private String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }

    private Map<String, Object> toCellMap(AttendanceCell c) {
        Map<String, Object> cell = new LinkedHashMap<>();
        cell.put("status", c.getStatus());
        cell.put("hours", c.getHours());
        cell.put("report", c.getReportHours());
        cell.put("remark", c.getRemark());
        try {
            cell.put("orders", c.getOrders() == null ? List.of() : objectMapper.readTree(c.getOrders()));
        } catch (Exception e) {
            cell.put("orders", List.of());
        }
        cell.put("manual", c.getManual() != null && c.getManual() == 1);
        return cell;
    }

    private String writeJson(Object value, String fallback) {
        try {
            JsonNode node = objectMapper.valueToTree(value == null ? List.of() : value);
            return objectMapper.writeValueAsString(node);
        } catch (Exception e) {
            return fallback;
        }
    }

    private String text(Object o, String def) {
        return o == null ? def : String.valueOf(o);
    }

    private BigDecimal decimal(Object o) {
        if (o == null) return BigDecimal.ZERO;
        try {
            return new BigDecimal(String.valueOf(o));
        } catch (Exception e) {
            return BigDecimal.ZERO;
        }
    }
}