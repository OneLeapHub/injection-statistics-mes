package com.injection.statistics.mes.employee;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.injection.statistics.mes.archive.ArchiveRecord;
import com.injection.statistics.mes.archive.ArchiveRecordMapper;
import com.injection.statistics.mes.attendance.AttendanceCell;
import com.injection.statistics.mes.attendance.AttendanceCellMapper;
import com.injection.statistics.mes.attendance.AttendanceSetting;
import com.injection.statistics.mes.attendance.AttendanceSettingMapper;
import com.injection.statistics.mes.common.BusinessDate;
import com.injection.statistics.mes.order.WorkOrder;
import com.injection.statistics.mes.order.WorkOrderMapper;
import com.injection.statistics.mes.report.ProductionReport;
import com.injection.statistics.mes.report.ProductionReportMapper;
import com.injection.statistics.mes.report.ReportBuilderService;
import com.injection.statistics.mes.sync.SyncLog;
import com.injection.statistics.mes.sync.SyncLogMapper;
import com.injection.statistics.mes.system.SettingService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 注塑报工数据派生同步：
 * 1）注塑报工（仅已提交）按 操作人 + 工作日期 + 班次 SUM(work_hours) 汇总写入考勤；
 * 2）按 机台号 + 物料编码 校验匹配生产报表行，回填日期列、作业者、班次；
 * 3）报工修改/删除后，重新计算对应日期，自动清空失效的考勤与报表产量。
 */
@Service
@RequiredArgsConstructor
public class EmployeeReportSyncService {
    public static final String AUTO_REMARK = "注塑报工自动汇总";
    private static final Set<String> AUTO_REMARKS = Set.of(AUTO_REMARK, "飞书注塑报工导入生成");
    private static final DateTimeFormatter MINUTE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final EmployeeInjectionReportMapper reportMapper;
    private final AttendanceCellMapper attendanceCellMapper;
    private final AttendanceSettingMapper attendanceSettingMapper;
    private final ArchiveRecordMapper archiveRecordMapper;
    private final ProductionReportMapper productionReportMapper;
    private final ReportBuilderService reportBuilderService;
    private final SyncLogMapper syncLogMapper;
    private final SettingService settingService;
    private final ObjectMapper objectMapper;
    private final WorkOrderMapper workOrderMapper;

    /**
     * 按受影响的日期重新计算考勤和月度产量明细。
     */
    public Map<String, Object> syncDates(Collection<LocalDate> rawDates) {
        LocalDateTime now = LocalDateTime.now();
        List<LocalDate> dates = rawDates == null ? List.of() : rawDates.stream()
                .filter(Objects::nonNull).distinct().sorted().toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("dates", dates.stream().map(LocalDate::toString).toList());
        if (dates.isEmpty()) {
            Map<String, Object> emptyAtt = new LinkedHashMap<>();
            emptyAtt.put("total", 0);
            emptyAtt.put("created", 0);
            emptyAtt.put("updated", 0);
            emptyAtt.put("anomalies", 0);
            emptyAtt.put("unmatched", 0);
            emptyAtt.put("unmatchedNames", List.of());
            Map<String, Object> emptyRep = new LinkedHashMap<>();
            emptyRep.put("days", 0);
            emptyRep.put("rows", 0);
            emptyRep.put("unmatched", 0);
            emptyRep.put("noPlanDays", 0);
            emptyRep.put("createdReports", 0);
            result.put("attendance", emptyAtt);
            result.put("report", emptyRep);
            return result;
        }

        // 只有已提交（submitted）的报工参与派生，草稿不参与
        List<EmployeeInjectionReport> submitted = reportMapper.selectList(Wrappers.<EmployeeInjectionReport>lambdaQuery()
                .in(EmployeeInjectionReport::getWorkDate, dates)
                .eq(EmployeeInjectionReport::getStatus, "已提交")
                .orderByAsc(EmployeeInjectionReport::getId));
        enrichEmployeeMaterialCodes(submitted);

        RosterIndex roster = loadRoster();
        Map<String, Object> attendance = syncAttendance(dates, submitted, roster, now);
        Map<String, Object> report = syncProductionReports(dates, submitted, now);

        @SuppressWarnings("unchecked")
        List<String> unmatchedNames = (List<String>) attendance.getOrDefault("unmatchedNames", List.of());
        if (!unmatchedNames.isEmpty()) {
            try {
                SyncLog log = new SyncLog();
                log.setSource("EMPLOYEE_REPORT_SYNC");
                log.setDirection("push");
                log.setStatus("WARN");
                log.setTotalCount(submitted.size());
                log.setSuccessCount(submitted.size() - countUnmatchedRows(submitted, roster));
                log.setMessage("报工操作人未匹配人员档案：" + String.join("、", unmatchedNames));
                log.setStartedAt(now);
                log.setFinishedAt(LocalDateTime.now());
                syncLogMapper.insert(log);
            } catch (Exception ignored) { }
        }
        if (toInt(attendance.get("created")) + toInt(attendance.get("updated")) > 0) {
            try {
                settingService.put("attendanceSavedAt", now.format(MINUTE_FMT), "考勤最近保存时间");
            } catch (Exception ignored) { }
        }
        result.put("attendance", attendance);
        result.put("report", report);
        return result;
    }

    /**
     * 定时兜底：对最近若干天内仍为草稿且已有已提交注塑工作报工的生产报表，
     * 按 机台号 + 物料编码 自动回填（不重算考勤，避免覆盖人工考勤）。
     */
    @Transactional
    public Map<String, Object> backfillRecentDraftReports(int days) {
        LocalDate today = BusinessDate.todayDate();
        LocalDate from = today.minusDays(Math.max(1, days));
        List<ProductionReport> drafts = productionReportMapper.selectList(Wrappers.<ProductionReport>lambdaQuery()
                .eq(ProductionReport::getStatus, "草稿")
                .ge(ProductionReport::getReportDate, from)
                .le(ProductionReport::getReportDate, today)
                .orderByAsc(ProductionReport::getReportDate));
        Set<LocalDate> draftDates = new LinkedHashSet<>();
        if (drafts != null) {
            for (ProductionReport r : drafts) {
                if (r.getReportDate() != null) draftDates.add(r.getReportDate());
            }
        }
        Map<String, Object> empty = new LinkedHashMap<>();
        empty.put("days", 0);
        empty.put("rows", 0);
        empty.put("createdRows", 0);
        empty.put("unmatched", 0);
        empty.put("createdReports", 0);
        empty.put("dates", List.of());
        if (draftDates.isEmpty()) return empty;
        List<EmployeeInjectionReport> submitted = reportMapper.selectList(Wrappers.<EmployeeInjectionReport>lambdaQuery()
                .in(EmployeeInjectionReport::getWorkDate, draftDates)
                .eq(EmployeeInjectionReport::getStatus, "已提交")
                .orderByAsc(EmployeeInjectionReport::getId));
        if (submitted == null || submitted.isEmpty()) return empty;
        enrichEmployeeMaterialCodes(submitted);
        Set<LocalDate> datesWithRows = new LinkedHashSet<>();
        for (EmployeeInjectionReport r : submitted) {
            if (r.getWorkDate() != null) datesWithRows.add(r.getWorkDate());
        }
        if (datesWithRows.isEmpty()) return empty;
        Map<String, Object> result = syncProductionReports(new ArrayList<>(datesWithRows), submitted, LocalDateTime.now());
        result.put("dates", datesWithRows.stream().map(LocalDate::toString).toList());
        return result;
    }

    private int countUnmatchedRows(List<EmployeeInjectionReport> rows, RosterIndex roster) {
        int n = 0;
        for (EmployeeInjectionReport r : rows) if (findRoster(r, roster) == null) n++;
        return n;
    }

    // ---------- 考勤汇总 ----------
    private Map<String, Object> syncAttendance(List<LocalDate> dates, List<EmployeeInjectionReport> rows,
                                               RosterIndex roster, LocalDateTime now) {
        Map<String, AttendanceAgg> agg = new LinkedHashMap<>();
        Map<String, Set<String>> unmatchedDates = new LinkedHashMap<>();
        for (EmployeeInjectionReport r : rows) {
            RosterEmp emp = findRoster(r, roster);
            if (emp == null) {
                String name = firstNonBlank(r.getOperator(), r.getEmployeeName(), r.getEmployeeUsername(), "未知操作人");
                unmatchedDates.computeIfAbsent(name, k -> new LinkedHashSet<>())
                        .add(r.getWorkDate() == null ? "" : r.getWorkDate().toString());
                continue;
            }
            if (r.getWorkDate() == null) continue;
            String key = emp.id + "|" + r.getWorkDate();
            AttendanceAgg a = agg.computeIfAbsent(key, k -> new AttendanceAgg(emp, r.getWorkDate()));
            BigDecimal hours = r.getMachineHours() == null ? BigDecimal.ZERO : r.getMachineHours();
            if (hours.signum() < 0) hours = BigDecimal.ZERO;
            String shift = safe(r.getShift()).trim();
            if (shift.isEmpty()) shift = "未填班次";
            // 同一操作员 + 同一天 + 同一班次 SUM 累加（一人看双机/三机/四机时为多条报工记录）
            a.shiftHours.merge(shift, hours, BigDecimal::add);
            a.reportHours = a.reportHours.add(hours);
            a.rows.add(r);
        }

        // 删除受影响日期下由报工自动生成的旧考勤格（重新计算，避免报工删除后残留）
        if (!dates.isEmpty()) {
            attendanceCellMapper.delete(Wrappers.<AttendanceCell>lambdaQuery()
                    .in(AttendanceCell::getAttDate, dates)
                    .in(AttendanceCell::getRemark, AUTO_REMARKS)
                    .and(w -> w.eq(AttendanceCell::getManual, 0).or().isNull(AttendanceCell::getManual)));
        }

        Map<String, AttendanceCell> existingMap = new HashMap<>();
        if (!dates.isEmpty()) {
            for (AttendanceCell c : attendanceCellMapper.selectList(Wrappers.<AttendanceCell>lambdaQuery()
                    .in(AttendanceCell::getAttDate, dates))) {
                existingMap.put(c.getEmpId() + "|" + c.getAttDate(), c);
            }
        }

        int created = 0, updated = 0;
        for (AttendanceAgg a : agg.values()) {
            String month = a.date.format(DateTimeFormatter.ofPattern("yyyy-MM"));
            BigDecimal reportHours = a.reportHours.max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
            BigDecimal std = resolveStdHours(month, a.emp.id, a.emp.group);
            String ordersJson = buildOrdersJson(a.rows);
            AttendanceCell existing = existingMap.get(a.emp.id + "|" + a.date);
            if (existing == null) {
                AttendanceCell target = new AttendanceCell();
                target.setAttMonth(month);
                target.setEmpId(a.emp.id);
                target.setAttDate(a.date);
                target.setWorkerGroup(a.emp.group);
                target.setEmpName(a.emp.name);
                target.setStatus("present");
                target.setHours(std);
                target.setReportHours(reportHours);
                target.setRemark(AUTO_REMARK);
                target.setOrders(ordersJson);
                target.setManual(0);
                target.setUpdatedAt(now);
                attendanceCellMapper.insert(target);
                created++;
            } else {
                existing.setReportHours(reportHours);
                existing.setOrders(ordersJson);
                existing.setEmpName(a.emp.name);
                existing.setWorkerGroup(a.emp.group);
                boolean manual = existing.getManual() != null && existing.getManual() == 1;
                if (!manual) {
                    String st = existing.getStatus() == null ? "" : existing.getStatus().trim();
                    if (st.isEmpty() || "empty".equals(st) || "present".equals(st)) {
                        existing.setStatus("present");
                        existing.setHours(std);
                    }
                    existing.setRemark(AUTO_REMARK);
                }
                existing.setUpdatedAt(now);
                attendanceCellMapper.updateById(existing);
                updated++;
            }
        }

        int anomalies = countAnomalies(dates);
        List<String> unmatchedNames = new ArrayList<>(unmatchedDates.keySet());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", created + updated);
        result.put("created", created);
        result.put("updated", updated);
        result.put("anomalies", anomalies);
        result.put("unmatched", unmatchedNames.size());
        result.put("unmatchedNames", unmatchedNames.size() > 20 ? unmatchedNames.subList(0, 20) : unmatchedNames);
        result.put("unmatchedDates", unmatchedDates);
        return result;
    }

    private String buildOrdersJson(List<EmployeeInjectionReport> rows) {
        ArrayNode arr = objectMapper.createArrayNode();
        for (EmployeeInjectionReport r : rows) {
            ObjectNode o = objectMapper.createObjectNode();
            String no = firstNonBlank(r.getWorkOrderCode(), r.getMachine(), "");
            o.put("no", no);
            o.put("product", safe(r.getProductName()).trim());
            o.put("machine", safe(r.getMachine()).trim());
            o.put("shift", safe(r.getShift()).trim());
            o.put("hours", r.getMachineHours() == null ? 0 : r.getMachineHours().doubleValue());
            o.put("qty", r.getQualifiedQty() == null ? 0 : r.getQualifiedQty().doubleValue());
            arr.add(o);
        }
        try {
            return objectMapper.writeValueAsString(arr);
        } catch (Exception e) {
            return "[]";
        }
    }

    private int countAnomalies(List<LocalDate> dates) {
        if (dates.isEmpty()) return 0;
        List<AttendanceCell> cells = attendanceCellMapper.selectList(Wrappers.<AttendanceCell>lambdaQuery()
                .in(AttendanceCell::getAttDate, dates));
        Map<String, BigDecimal> stdMap = new HashMap<>();
        Set<String> months = new HashSet<>();
        for (LocalDate d : dates) months.add(d.format(DateTimeFormatter.ofPattern("yyyy-MM")));
        for (AttendanceSetting s : attendanceSettingMapper.selectList(Wrappers.<AttendanceSetting>lambdaQuery()
                .in(AttendanceSetting::getAttMonth, months))) {
            if (s.getEmpId() != null) stdMap.put(s.getAttMonth() + "|" + s.getEmpId(), s.getStdHours());
        }
        int count = 0;
        for (AttendanceCell c : cells) {
            if (!List.of("present", "late", "early", "off").contains(c.getStatus())) continue;
            String month = c.getAttDate().format(DateTimeFormatter.ofPattern("yyyy-MM"));
            BigDecimal std = stdMap.get(month + "|" + c.getEmpId());
            if (std == null) std = stdMap.get(month + "|" + (c.getWorkerGroup() == null ? "worker" : c.getWorkerGroup()));
            if (std == null) std = BigDecimal.valueOf(12);
            BigDecimal report = c.getReportHours() == null ? BigDecimal.ZERO : c.getReportHours();
            if (report.compareTo(std) != 0) count++;
        }
        return count;
    }

    private BigDecimal resolveStdHours(String month, String empId, String group) {
        AttendanceSetting byEmp = attendanceSettingMapper.selectOne(Wrappers.<AttendanceSetting>lambdaQuery()
                .eq(AttendanceSetting::getAttMonth, month).eq(AttendanceSetting::getEmpId, empId).last("LIMIT 1"));
        if (byEmp != null && byEmp.getStdHours() != null) return byEmp.getStdHours();
        AttendanceSetting byGroup = attendanceSettingMapper.selectOne(Wrappers.<AttendanceSetting>lambdaQuery()
                .eq(AttendanceSetting::getAttMonth, month).eq(AttendanceSetting::getEmpId, group).last("LIMIT 1"));
        if (byGroup != null && byGroup.getStdHours() != null) return byGroup.getStdHours();
        return new BigDecimal("12");
    }

    // ---------- 生产报表回填 ----------
    private Map<String, Object> syncProductionReports(List<LocalDate> dates, List<EmployeeInjectionReport> rows, LocalDateTime now) {
        Map<LocalDate, List<EmployeeInjectionReport>> byDate = new LinkedHashMap<>();
        for (LocalDate d : dates) byDate.put(d, new ArrayList<>());
        for (EmployeeInjectionReport r : rows) {
            if (r.getWorkDate() == null) continue;
            byDate.computeIfAbsent(r.getWorkDate(), k -> new ArrayList<>()).add(r);
        }
        int days = 0, updatedRows = 0, unmatched = 0, createdReports = 0, createdRows = 0;
        List<String> unmatchedDetails = new ArrayList<>();
        for (Map.Entry<LocalDate, List<EmployeeInjectionReport>> entry : byDate.entrySet()) {
            LocalDate date = entry.getKey();
            List<EmployeeInjectionReport> dayRows = entry.getValue();
            int dayNo = date.getDayOfMonth();
            String dayKey = String.valueOf(dayNo);

            // 按 机台号 + 产品名称 + 物料编码 汇总合格数量（同一机台同产品同物料编码归一行，多条报工/多班次合并到日单元格）
            Map<String, ReportGroup> groups = new LinkedHashMap<>();
            for (EmployeeInjectionReport r : dayRows) {
                String machine = safe(r.getMachine()).trim();
                String product = safe(r.getProductName()).trim();
                if (machine.isEmpty() || product.isEmpty()) continue;
                String material = safe(r.getMaterialCode()).trim();
                BigDecimal qty = r.getQualifiedQty() == null
                        ? (r.getProductionQty() == null ? BigDecimal.ZERO : r.getProductionQty())
                        : r.getQualifiedQty();
                String key = groupKey(machine, product, material);
                ReportGroup g = groups.computeIfAbsent(key, k -> new ReportGroup(machine, product, material));
                g.qty = g.qty.add(qty.max(BigDecimal.ZERO));
                if (!safe(r.getOperator()).isBlank()) g.operators.add(r.getOperator().trim());
                if (!safe(r.getShift()).isBlank()) g.shifts.add(r.getShift().trim());
                if (!safe(r.getWorkOrderCode()).isBlank()) g.woNos.add(r.getWorkOrderCode().trim());
            }

            ProductionReport latest = productionReportMapper.selectOne(Wrappers.<ProductionReport>lambdaQuery()
                    .eq(ProductionReport::getReportDate, date).orderByDesc(ProductionReport::getVersion).last("LIMIT 1"));
            ProductionReport report = null;
            boolean generatedNew = false;
            if (latest != null && "草稿".equals(latest.getStatus())) {
                report = latest;
            } else {
                // 无报表或已有已发布版本时，按生产计划生成新草稿（不直接改已发布版本）
                report = reportBuilderService.generateDraft(date);
                if (report != null) generatedNew = true;
            }
            if (report == null) {
                // 当日没有生产计划时，也根据报工数据生成草稿报表行，保证报工数据能进入月度产量明细
                report = createDraftFromReports(date, groups, latest);
                if (report != null) {
                    generatedNew = true;
                    createdReports++;
                }
            }
            if (report == null) {
                unmatched += groups.size();
                continue;
            }

            ArrayNode reportRows;
            try {
                JsonNode node = objectMapper.readTree(report.getReportRows() == null ? "[]" : report.getReportRows());
                reportRows = node != null && node.isArray() ? (ArrayNode) node : objectMapper.createArrayNode();
            } catch (Exception e) {
                reportRows = objectMapper.createArrayNode();
            }
            // 补齐生产报表隐藏的物料编码列，供 机台号 + 物料编码 校验使用
            reportBuilderService.enrichMaterialCodes(reportRows);

            // 先清空该日期列，随后按当前已提交报工重新填入（同时清理已删除报工对应的旧数据）
            boolean resetChanged = false;
            for (JsonNode rn : reportRows) {
                if (rn == null || !rn.isObject()) continue;
                ObjectNode row = (ObjectNode) rn;
                ObjectNode daily = row.has("daily") && row.get("daily").isObject()
                        ? (ObjectNode) row.get("daily") : objectMapper.createObjectNode();
                double oldDayVal = daily.path(dayKey).asDouble(0);
                double oldToday = row.path("today").asDouble(0);
                if (oldDayVal != 0 || oldToday != 0) resetChanged = true;
                daily.put(dayKey, 0);
                row.set("daily", daily);
                row.put("today", 0);
            }

            // 候选行：按 机台号 + 物料编码 校验匹配生产报表行
            Map<String, List<ObjectNode>> codeMap = new HashMap<>();
            for (JsonNode rn : reportRows) {
                if (rn == null || !rn.isObject()) continue;
                String rm = machineNorm(rn.path("machine").asText(""));
                String rcode = materialNorm(rn.path("materialCode").asText(""));
                if (rcode.isEmpty()) continue;
                ObjectNode row = (ObjectNode) rn;
                codeMap.computeIfAbsent(rm + "|" + rcode, k -> new ArrayList<>()).add(row);
            }

            Map<ObjectNode, RowFill> fills = new LinkedHashMap<>();
            int dayCreatedRows = 0;
            for (ReportGroup g : groups.values()) {
                String codeKey = materialNorm(g.material);
                ObjectNode target = null;
                if (!codeKey.isEmpty()) {
                    List<ObjectNode> candidates = codeMap.getOrDefault(machineNorm(g.machine) + "|" + codeKey, List.of());
                    if (!candidates.isEmpty()) target = candidates.get(0);
                }
                if (target == null) {
                    // 报表中不存在同机台+同物料编码的独立行时，按报工数据自动补建一行
                    target = buildRowFromGroup(date, g, reportRows.size());
                    reportRows.add(target);
                    dayCreatedRows++;
                    createdRows++;
                    if (!codeKey.isEmpty()) {
                        codeMap.computeIfAbsent(machineNorm(g.machine) + "|" + codeKey, k -> new ArrayList<>()).add(target);
                    }
                }
                fills.computeIfAbsent(target, k -> new RowFill()).add(g);
            }

            boolean changed = false;
            for (Map.Entry<ObjectNode, RowFill> fe : fills.entrySet()) {
                ObjectNode target = fe.getKey();
                RowFill fill = fe.getValue();
                double qty = fill.qty.setScale(4, RoundingMode.HALF_UP).doubleValue();
                ObjectNode daily = target.has("daily") && target.get("daily").isObject()
                        ? (ObjectNode) target.get("daily") : objectMapper.createObjectNode();
                daily.put(dayKey, qty);
                target.set("daily", daily);
                target.put("today", qty);
                if (!fill.operators.isEmpty()) target.put("operator", String.join("、", fill.operators));
                if (!fill.shifts.isEmpty()) target.put("shift", String.join("/", fill.shifts));
                changed = true;
                updatedRows++;
            }

            if (changed || generatedNew || resetChanged || dayCreatedRows > 0) {
                try {
                    reportBuilderService.enrichMaterialCodes(reportRows);
                    reportBuilderService.normalizeGrouping(reportRows);
                    reportBuilderService.rebalanceRows(date, reportRows);
                    report.setReportRows(objectMapper.writeValueAsString(reportRows));
                    productionReportMapper.updateById(report);
                    days++;
                } catch (Exception e) {
                    throw new IllegalStateException("回填生产报表失败（" + date + "）：" + e.getMessage(), e);
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("days", days);
        result.put("rows", updatedRows);
        result.put("createdRows", createdRows);
        result.put("unmatched", unmatched);
        result.put("createdReports", createdReports);
        result.put("noPlanDays", 0);
        result.put("unmatchedDetails", unmatchedDetails);
        return result;
    }

    /**
     * 注塑车间工作明细里若导入时没有物料编码（物料标签码），按产品名称从当前派工单补齐并回写，
     * 这样回填生产报表时才能按约定的「机台号 + 物料编码」校验匹配。
     */
    private void enrichEmployeeMaterialCodes(List<EmployeeInjectionReport> rows) {
        if (rows == null || rows.isEmpty()) return;
        boolean hasBlank = false;
        for (EmployeeInjectionReport r : rows) {
            if (r != null && safe(r.getMaterialCode()).trim().isEmpty()
                    && !safe(r.getProductName()).trim().isEmpty()) { hasBlank = true; break; }
        }
        if (!hasBlank) return;
        List<WorkOrder> orders = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                .orderByDesc(WorkOrder::getId));
        if (orders == null || orders.isEmpty()) return;
        Map<String, String> cache = new HashMap<>();
        for (EmployeeInjectionReport r : rows) {
            if (r == null || !safe(r.getMaterialCode()).trim().isEmpty()) continue;
            String product = safe(r.getProductName()).trim();
            if (product.isEmpty()) continue;
            if (!cache.containsKey(product)) {
                String found = "";
                for (WorkOrder w : orders) {
                    String code = safe(w.getMaterial()).trim();
                    String name = safe(w.getName()).trim();
                    if (code.isEmpty() || name.isEmpty()) continue;
                    if (product.equals(name)) { found = code; break; }
                    if ((product.startsWith(name + "-") || name.startsWith(product + "-")) && found.isEmpty()) found = code;
                }
                cache.put(product, found);
            }
            String code = cache.get(product);
            if (code != null && !code.isEmpty()) {
                r.setMaterialCode(code);
                try { reportMapper.updateById(r); } catch (Exception ignored) { }
            }
        }
    }

    private ObjectNode buildRowFromGroup(LocalDate date, ReportGroup g, int index) {
        int dayNo = date.getDayOfMonth();
        String dayKey = String.valueOf(dayNo);
        ObjectNode row = objectMapper.createObjectNode();
        row.put("id", "rep_" + date + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8));
        row.put("machine", g.machine);
        row.put("state", "生产");
        row.put("operator", String.join("、", g.operators));
        row.put("material", g.material);
        row.put("materialCode", g.material);
        row.put("product", g.product);
        row.put("shift", String.join("/", g.shifts));
        ObjectNode daily = objectMapper.createObjectNode();
        for (int i = 1; i <= 31; i++) {
            if (i == dayNo) daily.put(String.valueOf(i), g.qty.setScale(4, RoundingMode.HALF_UP).doubleValue());
            else daily.putNull(String.valueOf(i));
        }
        row.set("daily", daily);
        row.put("today", g.qty.setScale(4, RoundingMode.HALF_UP).doubleValue());
        ArrayNode orders = objectMapper.createArrayNode();
        Set<String> seen = new HashSet<>();
        double orderTotal = 0;
        List<String> orderDates = new ArrayList<>();
        String spec = "";
        WorkOrder matchedWo = null;
        for (String woNo : g.woNos) {
            if (woNo.isBlank() || !seen.add(woNo)) continue;
            WorkOrder wo = firstWorkOrder(woNo, g.product, g.material);
            if (wo == null) continue;
            if (matchedWo == null) matchedWo = wo;
            if (spec.isEmpty()) spec = safe(wo.getModel()).trim();
            double q = wo.getReqQty() == null ? 0 : wo.getReqQty().doubleValue();
            if (q <= 0) continue;
            LocalDate od = wo.getOrderDate() != null ? wo.getOrderDate() : date;
            ObjectNode o = objectMapper.createObjectNode();
            o.put("key", date + "|" + woNo + "|" + g.product + "|" + g.material + "|" + safe(wo.getHubPgNo()).trim());
            o.put("date", od.format(DateTimeFormatter.ofPattern("MM/dd")));
            o.put("sortDate", od.toString());
            o.put("qty", q);
            o.put("remain", q);
            o.put("woNo", woNo);
            o.put("hubPgNo", safe(wo.getHubPgNo()));
            o.put("name", g.product);
            o.put("material", g.material);
            o.put("planDate", date.toString());
            orders.add(o);
            orderTotal += q;
            String ds = od.format(DateTimeFormatter.ofPattern("MM/dd"));
            if (!orderDates.contains(ds)) orderDates.add(ds);
        }
        if (matchedWo == null && !g.material.isBlank()) {
            List<WorkOrder> candidates = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                    .eq(WorkOrder::getMaterial, g.material));
            if (candidates != null) {
                for (WorkOrder w : candidates) if (eq(w.getName(), g.product)) { matchedWo = w; break; }
                if (matchedWo == null && !candidates.isEmpty()) matchedWo = candidates.get(0);
            }
        }
        if (matchedWo != null) {
            if (spec.isEmpty()) spec = safe(matchedWo.getModel()).trim();
            String feed = safe(matchedWo.getFeedMaterial()).trim();
            if (!feed.isEmpty()) row.put("material", feed);
        }
        row.put("spec", spec);
        row.set("orders", orders);
        row.set("completedKeys", objectMapper.createArrayNode());
        row.put("completedQty", 0);
        row.put("orderDate", String.join("、", orderDates));
        row.put("orderQty", orderTotal);
        return row;
    }

    private WorkOrder firstWorkOrder(String woNo, String product, String material) {
        List<WorkOrder> list = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                .eq(WorkOrder::getOrderNo, woNo));
        if (list == null || list.isEmpty()) return null;
        for (WorkOrder w : list) {
            if (eq(w.getName(), product) && eq(w.getMaterial(), material)) return w;
        }
        for (WorkOrder w : list) if (eq(w.getName(), product)) return w;
        return list.get(0);
    }

    private boolean eq(String a, String b) {
        return safe(a).trim().equals(safe(b).trim());
    }

    private String groupKey(String machine, String product, String material) {
        return machineNorm(machine) + "|" + productNorm(product) + "|" + materialNorm(material);
    }

    private ProductionReport createDraftFromReports(LocalDate date, Map<String, ReportGroup> groups,
                                                    ProductionReport latest) {
        if (groups.isEmpty() && latest == null) return null;
        ArrayNode rows = objectMapper.createArrayNode();
        if (!groups.isEmpty()) {
            int i = 0;
            for (ReportGroup g : groups.values()) {
                rows.add(buildRowFromGroup(date, g, i++));
            }
        } else {
            try {
                JsonNode oldRows = objectMapper.readTree(latest.getReportRows() == null ? "[]" : latest.getReportRows());
                if (oldRows != null && oldRows.isArray()) {
                    for (JsonNode n : oldRows) {
                        if (n != null && n.isObject()) rows.add(n.deepCopy());
                    }
                }
            } catch (Exception ignored) { }
        }
        int version = latest == null ? 1 : latest.getVersion() + 1;
        ProductionReport report = new ProductionReport();
        report.setReportDate(date);
        report.setVersion(version);
        report.setStatus("草稿");
        try {
            report.setReportRows(objectMapper.writeValueAsString(rows));
        } catch (Exception e) {
            return null;
        }
        productionReportMapper.insert(report);
        return productionReportMapper.selectById(report.getId());
    }

    // ---------- 人员花名册匹配 ----------
    private RosterEmp findRoster(EmployeeInjectionReport r, RosterIndex roster) {
        if (r == null) return null;
        for (String candidate : new String[]{r.getOperator(), r.getEmployeeName(), r.getEmployeeUsername()}) {
            String c = safe(candidate).trim();
            if (c.isEmpty()) continue;
            RosterEmp e = roster.byName.get(nameNorm(c));
            if (e != null) return e;
            e = roster.byKey.get(c);
            if (e != null) return e;
        }
        return null;
    }

    private RosterIndex loadRoster() {
        RosterIndex index = new RosterIndex();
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
                e.group = isManagementPosition(e.position) ? "mgmt" : "worker";
                index.byName.putIfAbsent(nameNorm(e.name), e);
                index.byKey.putIfAbsent(id, e);
                for (String field : new String[]{"userId", "employeeNo", "identityKey", "openId", "id"}) {
                    String v = node.path(field).asText("").trim();
                    if (!v.isBlank()) index.byKey.putIfAbsent(v, e);
                }
                if (record.getBizId() != null && !record.getBizId().isBlank()) {
                    index.byKey.putIfAbsent(record.getBizId().trim(), e);
                }
            } catch (Exception ignored) { }
        }
        return index;
    }

    private boolean isManagementPosition(String position) {
        String p = position == null ? "" : position;
        return p.contains("主管") || p.contains("统计") || p.contains("机修") || p.contains("上下模");
    }

    // ---------- 工具方法 ----------
    private String machineNorm(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", "").replace("#", "号机");
        t = t.replace("一号机", "1号机").replace("二号机", "2号机").replace("三号机", "3号机")
                .replace("四号机", "4号机").replace("五号机", "5号机").replace("六号机", "6号机")
                .replace("七号机", "7号机").replace("八号机", "8号机").replace("九号机", "9号机");
        t = t.toLowerCase(Locale.ROOT);
        // 与前端机台展示口径一致：Z-69-R(注塑机) / Z-01-R / 1号机 / 1# 都归一为机台数字
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\d+").matcher(t);
        if (m.find()) {
            try { return String.valueOf(Long.parseLong(m.group())); }
            catch (Exception e) { return m.group(); }
        }
        if (t.endsWith("号机")) return t.substring(0, t.length() - 2);
        if (t.endsWith("号")) return t.substring(0, t.length() - 1);
        return t;
    }

    private String productNorm(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    private String materialNorm(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    private String shiftNorm(String s) {
        String t = s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
        if (t.contains("夜")) return "night";
        if (t.contains("白") || t.contains("日班")) return "day";
        return t;
    }

    private String nameNorm(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "").trim();
    }

    private String safe(String s) {
        return s == null ? "" : s;
    }

    private String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }

    private int toInt(Object o) {
        if (o instanceof Number n) return n.intValue();
        try { return Integer.parseInt(String.valueOf(o)); } catch (Exception e) { return 0; }
    }

    private static class RosterIndex {
        Map<String, RosterEmp> byName = new HashMap<>();
        Map<String, RosterEmp> byKey = new HashMap<>();
    }

    private static class RosterEmp {
        String id;
        String name;
        String position;
        String group;
    }

    private static class AttendanceAgg {
        final RosterEmp emp;
        final LocalDate date;
        BigDecimal reportHours = BigDecimal.ZERO;
        Map<String, BigDecimal> shiftHours = new LinkedHashMap<>();
        List<EmployeeInjectionReport> rows = new ArrayList<>();
        AttendanceAgg(RosterEmp emp, LocalDate date) {
            this.emp = emp;
            this.date = date;
        }
    }

    private static class ReportGroup {
        final String machine;
        final String product;
        final String material;
        BigDecimal qty = BigDecimal.ZERO;
        Set<String> operators = new LinkedHashSet<>();
        Set<String> shifts = new LinkedHashSet<>();
        Set<String> woNos = new LinkedHashSet<>();
        ReportGroup(String machine, String product, String material) {
            this.machine = machine;
            this.product = product;
            this.material = material == null ? "" : material;
        }
    }

    private static class RowFill {
        BigDecimal qty = BigDecimal.ZERO;
        Set<String> operators = new LinkedHashSet<>();
        Set<String> shifts = new LinkedHashSet<>();
        void add(ReportGroup g) {
            qty = qty.add(g.qty);
            operators.addAll(g.operators);
            shifts.addAll(g.shifts);
        }
    }
}