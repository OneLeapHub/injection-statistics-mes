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
import com.injection.statistics.mes.common.BusinessException;
import com.injection.statistics.mes.feishu.FeishuBitableRecord;
import com.injection.statistics.mes.feishu.FeishuBitableRecordMapper;
import com.injection.statistics.mes.feishu.FeishuBitableService;
import com.injection.statistics.mes.report.ProductionReport;
import com.injection.statistics.mes.report.ProductionReportMapper;
import com.injection.statistics.mes.report.ReportBuilderService;
import com.injection.statistics.mes.sync.SyncLog;
import com.injection.statistics.mes.sync.SyncLogMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 飞书「注塑报工表」导入：
 * 1）读取飞书多维表格并写入注塑车间工作明细（employee_injection_report）；
 * 2）按人员档案匹配员工，按工作日期汇总机时生成考勤记录；
 * 3）按日期+机台+产品汇总合格数量，回填当日生产报表的 daily/today 并重算下单抵扣。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FeishuInjectionReportImportService {
    private static final ZoneId CN_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter MINUTE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final Map<String, List<String>> FIELD_ALIASES = buildAliases();

    private final FeishuBitableService feishuBitableService;
    private final FeishuBitableRecordMapper feishuRecordMapper;
    private final EmployeeInjectionReportMapper reportMapper;
    private final ArchiveRecordMapper archiveRecordMapper;
    private final AttendanceCellMapper attendanceCellMapper;
    private final AttendanceSettingMapper attendanceSettingMapper;
    private final ProductionReportMapper productionReportMapper;
    private final ReportBuilderService reportBuilderService;
    private final EmployeeReportSyncService reportSyncService;
    private final SyncLogMapper syncLogMapper;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    public Map<String, Object> importFromFeishu(Map<String, Object> body) {
        String appId = feishuBitableService.appId();
        String appSecret = feishuBitableService.appSecret();
        String appToken = feishuBitableService.appToken();
        if (appId.isBlank() || appSecret.isBlank() || appToken.isBlank()) {
            throw new BusinessException("请先在「系统管理 → 飞书集成」中配置飞书应用和多维表格链接");
        }
        String tableId = str(body.get("tableId")).trim();
        String tableName = str(body.get("tableName")).trim();
        if (tableId.isEmpty()) tableId = str(feishuBitableService.tableId()).trim();
        if (tableName.isEmpty()) tableName = str(feishuBitableService.tableName()).trim();
        if (tableId.isEmpty()) {
            try {
                List<Map<String, Object>> tables = feishuBitableService.listTables(appId, appSecret, appToken);
                Map<String, Object> matched = pickTable(tables, tableName);
                if (matched != null) {
                    tableId = str(matched.get("tableId"));
                    tableName = str(matched.get("name"));
                }
            } catch (BusinessException e) {
                throw e;
            } catch (Exception e) {
                throw new BusinessException("读取飞书数据表列表失败：" + message(e));
            }
        }
        if (tableId.isEmpty()) {
            throw new BusinessException("未找到飞书「注塑报工表」，请在系统管理员 → 飞书集成中选择数据表");
        }
        if (tableName.isEmpty()) tableName = "注塑报工表";

        Map<String, Object> syncResult = feishuBitableService.sync(appId, appSecret, appToken, tableId, tableName);
        String syncedTableId = str(syncResult.get("tableId")).trim();
        if (!syncedTableId.isEmpty()) tableId = syncedTableId;

        List<FeishuBitableRecord> feishuRecords = feishuRecordMapper.selectList(Wrappers.<FeishuBitableRecord>lambdaQuery()
                .eq(FeishuBitableRecord::getAppToken, appToken)
                .eq(FeishuBitableRecord::getTableId, tableId)
                .orderByAsc(FeishuBitableRecord::getId));
        if (feishuRecords.isEmpty()) {
            throw new BusinessException("飞书「" + tableName + "」中没有读取到报工记录");
        }

        List<Map<String, Object>> parsed = new ArrayList<>();
        for (FeishuBitableRecord r : feishuRecords) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> fields = objectMapper.readValue(r.getFieldsJson(), LinkedHashMap.class);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("recordId", r.getRecordId());
                item.put("fields", fields);
                parsed.add(item);
            } catch (Exception ignored) {
                parsed.add(Map.of("recordId", r.getRecordId(), "fields", Map.of()));
            }
        }

        final String finalTableId = tableId;
        final String finalTableName = tableName;
        Map<String, Object> result = transactionTemplate.execute(status -> persistAndDerive(parsed, finalTableId, finalTableName));
        return result == null ? Map.of("message", "飞书报工导入完成") : result;
    }

    private Map<String, Object> persistAndDerive(List<Map<String, Object>> records, String tableId, String tableName) {
        LocalDateTime now = LocalDateTime.now();
        List<RosterEmp> roster = loadRoster();
        Map<String, RosterEmp> rosterById = new LinkedHashMap<>();
        Map<String, RosterEmp> rosterByKey = new LinkedHashMap<>();
        Map<String, RosterEmp> rosterByName = new LinkedHashMap<>();
        for (RosterEmp e : roster) {
            rosterById.putIfAbsent(e.id, e);
            rosterByKey.putIfAbsent(e.id, e);
            for (String key : e.matchKeys) if (!key.isBlank()) rosterByKey.putIfAbsent(key, e);
            rosterByName.putIfAbsent(e.name, e);
        }

        Map<String, EmployeeInjectionReport> existingByRecord = new HashMap<>();
        List<EmployeeInjectionReport> existingFeishu = reportMapper.selectList(Wrappers.<EmployeeInjectionReport>lambdaQuery()
                .isNotNull(EmployeeInjectionReport::getSourceRecordId));
        for (EmployeeInjectionReport e : existingFeishu) {
            if (e.getSourceRecordId() != null && !e.getSourceRecordId().isBlank()) {
                existingByRecord.put(e.getSourceRecordId(), e);
            }
        }

        int created = 0, updated = 0, skipped = 0;
        List<String> errors = new ArrayList<>();
        List<EmployeeInjectionReport> validRows = new ArrayList<>();
        List<RosterEmp> validRoster = new ArrayList<>();

        for (Map<String, Object> item : records) {
            String recordId = str(item.get("recordId")).trim();
            @SuppressWarnings("unchecked")
            Map<String, Object> rawFields = item.get("fields") instanceof Map<?, ?> m
                    ? (Map<String, Object>) m : Map.of();
            Map<String, Object> f = canonicalFields(rawFields);
            try {
                EmployeeInjectionReport entity = parseRecord(recordId, f, rawFields, rosterById, rosterByKey, rosterByName, now);
                RosterEmp matched = resolveRoster(f, rawFields, rosterById, rosterByKey, rosterByName);

                EmployeeInjectionReport existing = recordId.isEmpty() ? null : existingByRecord.get(recordId);
                if (existing == null && recordId.isEmpty()) {
                    // 没有 recordId 的历史数据按自然键避免重复插入
                    existing = reportMapper.selectOne(Wrappers.<EmployeeInjectionReport>lambdaQuery()
                            .eq(EmployeeInjectionReport::getWorkDate, entity.getWorkDate())
                            .eq(EmployeeInjectionReport::getOperator, entity.getOperator())
                            .eq(EmployeeInjectionReport::getMachine, entity.getMachine())
                            .eq(EmployeeInjectionReport::getShift, entity.getShift())
                            .eq(EmployeeInjectionReport::getProductName, entity.getProductName())
                            .eq(EmployeeInjectionReport::getProductionQty, entity.getProductionQty())
                            .eq(EmployeeInjectionReport::getDefectQty, entity.getDefectQty())
                            .last("LIMIT 1"));
                }
                boolean isNew = existing == null;
                EmployeeInjectionReport target = isNew ? entity : existing;
                if (!isNew) {
                    copyFields(entity, target);
                    target.setUpdatedAt(now);
                    reportMapper.updateById(target);
                    updated++;
                } else {
                    entity.setCreatedAt(now);
                    entity.setUpdatedAt(now);
                    reportMapper.insert(entity);
                    target = entity;
                    created++;
                }
                if (!recordId.isEmpty()) existingByRecord.put(recordId, target);
                validRows.add(target);
                validRoster.add(matched);
            } catch (BusinessException e) {
                skipped++;
                if (errors.size() < 20) errors.add("第 " + (records.indexOf(item) + 1) + " 行：" + e.getMessage());
            } catch (Exception e) {
                skipped++;
                if (errors.size() < 20) errors.add("第 " + (records.indexOf(item) + 1) + " 行：" + message(e));
            }
        }

        if (validRows.isEmpty()) {
            String first = errors.isEmpty() ? "请检查飞书表头是否包含工作日期、机台、生产数量等字段" : errors.get(0);
            throw new BusinessException("没有可导入的有效报工记录：" + first);
        }

        Set<LocalDate> syncDates = new LinkedHashSet<>();
        for (EmployeeInjectionReport r : validRows) {
            if (r.getWorkDate() != null && "已提交".equals(r.getStatus())) syncDates.add(r.getWorkDate());
        }
        Map<String, Object> sync = reportSyncService.syncDates(syncDates);
        @SuppressWarnings("unchecked")
        Map<String, Object> attendance = sync.get("attendance") instanceof Map<?, ?> am
                ? (Map<String, Object>) am : Map.of("total", 0, "unmatched", 0);
        @SuppressWarnings("unchecked")
        Map<String, Object> report = sync.get("report") instanceof Map<?, ?> rm
                ? (Map<String, Object>) rm : Map.of("rows", 0, "days", 0, "unmatched", 0, "noPlanDays", 0);

        String msg = "飞书「" + tableName + "」读取 " + records.size() + " 条，导入 " + (created + updated)
                + " 条（新增 " + created + "，更新 " + updated + "）"
                + (skipped > 0 ? "，跳过无效 " + skipped + " 条" : "")
                + "；生成考勤 " + attendance.get("total") + " 人次"
                + (toInt(attendance.get("unmatched")) > 0 ? "（" + attendance.get("unmatched") + " 人未匹配人员档案）" : "")
                + "；回填生产报表 " + report.get("rows") + " 行/" + report.get("days") + " 天"
                + (toInt(report.get("unmatched")) > 0 ? "（" + report.get("unmatched") + " 条未匹配生产报表行）" : "")
                + (toInt(report.get("noPlanDays")) > 0 ? "（" + report.get("noPlanDays") + " 天无生产计划）" : "");
        try {
            SyncLog log = new SyncLog();
            log.setSource("FEISHU_REPORT_IMPORT");
            log.setDirection("pull");
            log.setStatus("SUCCESS");
            log.setTotalCount(records.size());
            log.setSuccessCount(created + updated);
            log.setMessage(msg);
            log.setStartedAt(now);
            log.setFinishedAt(LocalDateTime.now());
            syncLogMapper.insert(log);
        } catch (Exception ignored) { }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tableId", tableId);
        result.put("tableName", tableName);
        result.put("total", records.size());
        result.put("imported", created + updated);
        result.put("created", created);
        result.put("updated", updated);
        result.put("skipped", skipped);
        result.put("attendance", attendance);
        result.put("report", report);
        result.put("errors", errors);
        result.put("message", msg);
        return result;
    }

    private EmployeeInjectionReport parseRecord(String recordId, Map<String, Object> f, Map<String, Object> rawFields,
                                                 Map<String, RosterEmp> rosterById, Map<String, RosterEmp> rosterByKey,
                                                 Map<String, RosterEmp> rosterByName, LocalDateTime now) {
        LocalDate workDate = parseDate(f.get("workDate"));
        if (workDate == null) {
            throw new BusinessException("工作日期为空或格式无法识别：" + flattenText(f.get("workDate")));
        }
        List<String> errs = new ArrayList<>();
        String operator = str(f.get("operator")).trim();
        String employeeName = str(f.get("employeeName")).trim();
        if (employeeName.isEmpty()) employeeName = operator;
        if (operator.isEmpty()) operator = employeeName;
        String machine = str(f.get("machine")).trim();
        if (machine.isEmpty()) machine = str(f.get("machineCode")).trim();
        if (machine.isEmpty()) errs.add("设备机台号为空");
        if (employeeName.isEmpty()) errs.add("员工/操作人员为空");

        BigDecimal productionQty = parseDecimal(f.get("productionQty"), "生产数量", errs);
        BigDecimal defectDec = parseDecimal(f.get("defectQty"), "次品数量", errs);
        BigDecimal machineHours = parseDecimal(f.get("machineHours"), "总机时", errs);
        BigDecimal qualifiedQty = parseDecimal(f.get("qualifiedQty"), "合格数量", errs);
        if (productionQty == null) productionQty = BigDecimal.ZERO;
        if (defectDec == null) defectDec = BigDecimal.ZERO;
        if (machineHours == null) machineHours = BigDecimal.ZERO;
        if (productionQty.signum() < 0) errs.add("生产数量不能小于 0");
        if (defectDec.signum() < 0) errs.add("次品数量不能小于 0");
        if (machineHours.signum() < 0) errs.add("总机时不能小于 0");
        if (machineHours.compareTo(new BigDecimal("24")) > 0) errs.add("总机时不能超过 24 小时");
        if (productionQty.compareTo(BigDecimal.ZERO) > 0 && defectDec.compareTo(productionQty) > 0) {
            errs.add("次品数量不能大于生产数量");
        }
        if (qualifiedQty != null && qualifiedQty.signum() < 0) errs.add("合格数量不能小于 0");
        if (qualifiedQty != null && productionQty.compareTo(BigDecimal.ZERO) > 0 && qualifiedQty.compareTo(productionQty) > 0) {
            errs.add("合格数量不能大于生产数量");
        }
        if (qualifiedQty == null) {
            qualifiedQty = productionQty.subtract(defectDec).max(BigDecimal.ZERO);
        }
        int defectQty = defectDec.setScale(0, RoundingMode.DOWN).intValue();
        LocalDateTime abnormalStart = parseDateTime(f.get("abnormalStart"));
        LocalDateTime abnormalEnd = parseDateTime(f.get("abnormalEnd"));
        if (abnormalStart != null && abnormalEnd != null && abnormalEnd.isBefore(abnormalStart)) {
            errs.add("异常时间止不能早于异常时间起");
        }
        if (!errs.isEmpty()) throw new BusinessException(errs.get(0));

        String machineType = str(f.get("machineType")).trim();
        String rawStatus = str(f.get("status")).trim();
        String status = rawStatus.contains("草稿") || "draft".equalsIgnoreCase(rawStatus) ? "草稿" : "已提交";
        String shop = str(f.get("workshop")).trim();
        String shift = str(f.get("shift")).trim();

        RosterEmp matched = resolveRoster(f, rawFields, rosterById, rosterByKey, rosterByName);
        String username = str(f.get("employeeUsername")).trim();
        if (matched != null) {
            employeeName = matched.name;
            username = matched.id;
        } else if (username.isEmpty()) {
            username = employeeName;
        }

        EmployeeInjectionReport e = new EmployeeInjectionReport();
        e.setWorkDate(workDate);
        e.setEmployeeUsername(username);
        e.setEmployeeName(employeeName);
        e.setOperator(operator);
        e.setMachine(machine);
        e.setMachineCode(str(f.get("machineCode")).trim());
        e.setProductionLine(str(f.get("productionLine")).trim());
        e.setWorkshop(shop.isEmpty() ? "注塑车间" : shop);
        e.setOperationMethod(str(f.get("operationMethod")).trim());
        e.setMachineType(machineType);
        e.setProductName(str(f.get("productName")).trim());
        e.setSpecification(str(f.get("specification")).trim());
        e.setProductionQty(productionQty);
        e.setQualifiedQty(qualifiedQty);
        e.setDefectQty(defectQty);
        e.setDefectDesc(str(f.get("defectDesc")).trim());
        e.setShift(shift);
        e.setMachineHours(machineHours);
        e.setRemark(str(f.get("remark")).trim());
        e.setItemDesc(str(f.get("itemDesc")).trim());
        e.setAbnormality(str(f.get("abnormality")).trim());
        e.setMaterialCode(str(f.get("materialCode")).trim());
        e.setProductCodeStart(str(f.get("productCodeStart")).trim());
        e.setProductCodeEnd(str(f.get("productCodeEnd")).trim());
        e.setCavityCount(parseIntOrDefault(f.get("cavityCount"), calcMoldCount(machineType)));
        e.setCavityBlockedCount(parseIntOrDefault(f.get("cavityBlockedCount"), 0));
        e.setMoldMaterialTypes(parseIntOrDefault(f.get("moldMaterialTypes"), calcMoldCount(machineType)));
        e.setMoldBlockedProducts(parseIntOrDefault(f.get("moldBlockedProducts"), 0));
        String robotArm = str(f.get("robotArm")).trim();
        e.setRobotArm(robotArm.isEmpty() ? "否" : robotArm);
        e.setAbnormalStart(abnormalStart);
        e.setAbnormalEnd(abnormalEnd);
        e.setTotalMoldShots(parseIntOrDefault(f.get("totalMoldShots"), 0));
        e.setWorkOrderCode(str(f.get("workOrderCode")).trim());
        e.setStatus(status);
        e.setSource("FEISHU_REPORT");
        e.setSourceRecordId(recordId == null ? null : recordId.trim());
        e.setSubmittedAt("已提交".equals(status) ? (parseDateTime(f.get("submittedAt")) == null ? now : parseDateTime(f.get("submittedAt"))) : null);
        return e;
    }

    private void copyFields(EmployeeInjectionReport from, EmployeeInjectionReport to) {
        to.setWorkDate(from.getWorkDate());
        to.setEmployeeUsername(from.getEmployeeUsername());
        to.setEmployeeName(from.getEmployeeName());
        to.setOperator(from.getOperator());
        to.setMachine(from.getMachine());
        to.setMachineCode(from.getMachineCode());
        to.setProductionLine(from.getProductionLine());
        to.setWorkshop(from.getWorkshop());
        to.setOperationMethod(from.getOperationMethod());
        to.setMachineType(from.getMachineType());
        to.setProductName(from.getProductName());
        to.setSpecification(from.getSpecification());
        to.setProductionQty(from.getProductionQty());
        to.setQualifiedQty(from.getQualifiedQty());
        to.setDefectQty(from.getDefectQty());
        to.setDefectDesc(from.getDefectDesc());
        to.setShift(from.getShift());
        to.setMachineHours(from.getMachineHours());
        to.setRemark(from.getRemark());
        to.setItemDesc(from.getItemDesc());
        to.setAbnormality(from.getAbnormality());
        to.setMaterialCode(from.getMaterialCode());
        to.setProductCodeStart(from.getProductCodeStart());
        to.setProductCodeEnd(from.getProductCodeEnd());
        to.setCavityCount(from.getCavityCount());
        to.setCavityBlockedCount(from.getCavityBlockedCount());
        to.setMoldMaterialTypes(from.getMoldMaterialTypes());
        to.setMoldBlockedProducts(from.getMoldBlockedProducts());
        to.setRobotArm(from.getRobotArm());
        to.setAbnormalStart(from.getAbnormalStart());
        to.setAbnormalEnd(from.getAbnormalEnd());
        to.setTotalMoldShots(from.getTotalMoldShots());
        to.setWorkOrderCode(from.getWorkOrderCode());
        to.setStatus(from.getStatus());
        to.setSubmittedAt(from.getSubmittedAt());
        to.setSource(from.getSource());
    }

    // ---------- 考勤生成 ----------
    private Map<String, Object> generateAttendance(List<EmployeeInjectionReport> rows, List<RosterEmp> rosters, LocalDateTime now) {
        Map<String, AttendanceAgg> agg = new LinkedHashMap<>();
        Set<String> unmatchedNames = new LinkedHashSet<>();
        for (int i = 0; i < rows.size(); i++) {
            EmployeeInjectionReport r = rows.get(i);
            RosterEmp emp = rosters.get(i);
            if (emp == null) {
                unmatchedNames.add(r.getEmployeeName() == null || r.getEmployeeName().isBlank() ? r.getEmployeeUsername() : r.getEmployeeName());
                continue;
            }
            String key = emp.id + "|" + r.getWorkDate();
            AttendanceAgg a = agg.computeIfAbsent(key, k -> new AttendanceAgg(emp, r.getWorkDate()));
            BigDecimal hours = r.getMachineHours() == null ? BigDecimal.ZERO : r.getMachineHours();
            a.reportHours = a.reportHours.add(hours);
        }
        Map<String, AttendanceCell> existingMap = new HashMap<>();
        for (AttendanceAgg a : agg.values()) {
            String month = a.date.format(DateTimeFormatter.ofPattern("yyyy-MM"));
            AttendanceCell existing = attendanceCellMapper.selectOne(Wrappers.<AttendanceCell>lambdaQuery()
                    .eq(AttendanceCell::getAttMonth, month)
                    .eq(AttendanceCell::getEmpId, a.emp.id)
                    .eq(AttendanceCell::getAttDate, a.date)
                    .last("LIMIT 1"));
            if (existing != null) existingMap.put(a.emp.id + "|" + a.date, existing);
        }
        Map<String, BigDecimal> stdCache = new HashMap<>();
        int created = 0, updated = 0, manualSkipped = 0;
        for (AttendanceAgg a : agg.values()) {
            String month = a.date.format(DateTimeFormatter.ofPattern("yyyy-MM"));
            AttendanceCell existing = existingMap.get(a.emp.id + "|" + a.date);
            if (existing != null && existing.getManual() != null && existing.getManual() == 1) {
                manualSkipped++;
                continue;
            }
            BigDecimal std = stdCache.computeIfAbsent(a.emp.id + "|" + month, k -> resolveStdHours(month, a.emp.id, a.emp.group));
            BigDecimal reportHours = a.reportHours.max(BigDecimal.ZERO).min(new BigDecimal("24"))
                    .setScale(2, RoundingMode.HALF_UP);
            AttendanceCell target = existing == null ? new AttendanceCell() : existing;
            if (existing == null) {
                target.setAttMonth(month);
                target.setEmpId(a.emp.id);
                target.setAttDate(a.date);
            }
            target.setWorkerGroup(a.emp.group);
            target.setEmpName(a.emp.name);
            target.setStatus("present");
            target.setHours(std);
            target.setReportHours(reportHours);
            target.setRemark("飞书注塑报工导入生成");
            target.setOrders("[]");
            target.setManual(0);
            target.setUpdatedAt(now);
            if (existing == null) {
                attendanceCellMapper.insert(target);
                created++;
            } else {
                attendanceCellMapper.updateById(target);
                updated++;
            }
        }
        if (created + updated > 0) {
            String savedAt = now.format(MINUTE_FMT);
            try {
                // 复用考勤页的最近保存时间字段
                attendanceSavedMarker(savedAt);
            } catch (Exception ignored) { }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", created + updated);
        result.put("created", created);
        result.put("updated", updated);
        result.put("manualSkipped", manualSkipped);
        result.put("unmatched", unmatchedNames.size());
        result.put("unmatchedNames", unmatchedNames.size() > 10 ? new ArrayList<>(unmatchedNames).subList(0, 10) : new ArrayList<>(unmatchedNames));
        return result;
    }

    private final com.injection.statistics.mes.system.SettingService settingService;

    private void attendanceSavedMarker(String savedAt) {
        settingService.put("attendanceSavedAt", savedAt, "考勤最近保存时间");
    }

    private BigDecimal resolveStdHours(String month, String empId, String group) {
        AttendanceSetting byEmp = attendanceSettingMapper.selectOne(Wrappers.<AttendanceSetting>lambdaQuery()
                .eq(AttendanceSetting::getAttMonth, month)
                .eq(AttendanceSetting::getEmpId, empId)
                .last("LIMIT 1"));
        if (byEmp != null && byEmp.getStdHours() != null) return byEmp.getStdHours();
        AttendanceSetting byGroup = attendanceSettingMapper.selectOne(Wrappers.<AttendanceSetting>lambdaQuery()
                .eq(AttendanceSetting::getAttMonth, month)
                .eq(AttendanceSetting::getEmpId, group)
                .last("LIMIT 1"));
        if (byGroup != null && byGroup.getStdHours() != null) return byGroup.getStdHours();
        return new BigDecimal("12");
    }

    // ---------- 生产报表回填 ----------
    private Map<String, Object> backfillProductionReports(List<EmployeeInjectionReport> rows, LocalDateTime now) {
        Map<LocalDate, Map<String, ReportQty>> byDate = new LinkedHashMap<>();
        for (EmployeeInjectionReport r : rows) {
            if (r.getWorkDate() == null) continue;
            String machine = str(r.getMachine()).trim();
            String product = str(r.getProductName()).trim();
            if (machine.isEmpty() || product.isEmpty()) continue;
            BigDecimal qty = r.getQualifiedQty() == null
                    ? (r.getProductionQty() == null ? BigDecimal.ZERO : r.getProductionQty())
                    : r.getQualifiedQty();
            String key = machineNorm(machine) + "|" + productNorm(product);
            Map<String, ReportQty> dayMap = byDate.computeIfAbsent(r.getWorkDate(), k -> new LinkedHashMap<>());
            ReportQty rq = dayMap.computeIfAbsent(key, k -> new ReportQty(machineNorm(machine), productNorm(product), machine, product));
            rq.qty = rq.qty.add(qty);
            if (rq.operator.isBlank() && r.getOperator() != null) rq.operator = r.getOperator();
        }
        int days = 0, updatedRows = 0, unmatched = 0, noPlanDays = 0;
        Set<String> noPlanDates = new LinkedHashSet<>();
        for (Map.Entry<LocalDate, Map<String, ReportQty>> de : byDate.entrySet()) {
            LocalDate date = de.getKey();
            ProductionReport latest = productionReportMapper.selectOne(Wrappers.<ProductionReport>lambdaQuery()
                    .eq(ProductionReport::getReportDate, date).orderByDesc(ProductionReport::getVersion).last("LIMIT 1"));
            ProductionReport report = null;
            if (latest == null || "草稿".equals(latest.getStatus())) {
                report = reportBuilderService.generateDraft(date);
            } else {
                // 已发布报表不直接改动，生成新版本草稿再回填
                report = reportBuilderService.generateDraft(date);
            }
            if (report == null) {
                noPlanDays++;
                noPlanDates.add(date.toString());
                unmatched += de.getValue().size();
                continue;
            }
            ArrayNode reportRows;
            try {
                JsonNode node = objectMapper.readTree(report.getReportRows() == null ? "[]" : report.getReportRows());
                reportRows = node != null && node.isArray() ? (ArrayNode) node : objectMapper.createArrayNode();
            } catch (Exception e) {
                reportRows = objectMapper.createArrayNode();
            }
            boolean dayChanged = false;
            int dayNo = date.getDayOfMonth();
            for (ReportQty rq : de.getValue().values()) {
                ObjectNode matched = null;
                for (JsonNode rn : reportRows) {
                    if (rn == null || !rn.isObject()) continue;
                    String rm = str(rn.path("machine").asText(""));
                    String rp = str(rn.path("product").asText(""));
                    if (machineNorm(rm).equals(rq.machineKey) && productNorm(rp).equals(rq.productKey)) {
                        matched = (ObjectNode) rn;
                        break;
                    }
                }
                if (matched == null) {
                    unmatched++;
                    continue;
                }
                ObjectNode daily;
                if (matched.has("daily") && matched.get("daily").isObject()) {
                    daily = (ObjectNode) matched.get("daily");
                } else {
                    daily = objectMapper.createObjectNode();
                    matched.set("daily", daily);
                }
                double qty = rq.qty.setScale(4, RoundingMode.HALF_UP).doubleValue();
                daily.put(String.valueOf(dayNo), qty);
                matched.put("today", qty);
                if (matched.path("operator").asText("").isBlank() && !rq.operator.isBlank()) {
                    matched.put("operator", rq.operator);
                }
                updatedRows++;
                dayChanged = true;
            }
            if (dayChanged) {
                try {
                    reportBuilderService.rebalanceRows(date, reportRows);
                    report.setReportRows(objectMapper.writeValueAsString(reportRows));
                    productionReportMapper.updateById(report);
                    days++;
                } catch (Exception e) {
                    throw new BusinessException("回填生产报表失败（" + date + "）：" + message(e));
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("days", days);
        result.put("rows", updatedRows);
        result.put("unmatched", unmatched);
        result.put("noPlanDays", noPlanDays);
        result.put("noPlanDates", noPlanDates.size() > 10 ? new ArrayList<>(noPlanDates).subList(0, 10) : new ArrayList<>(noPlanDates));
        return result;
    }

    // ---------- 人员档案解析 ----------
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
                for (String field : new String[]{"userId", "employeeNo", "identityKey", "openId", "id"}) {
                    String v = node.path(field).asText("").trim();
                    if (!v.isBlank()) e.matchKeys.add(v);
                }
                String biz = record.getBizId();
                if (biz != null && !biz.isBlank()) e.matchKeys.add(biz.trim());
                unique.putIfAbsent(id, e);
            } catch (Exception ignored) { }
        }
        return new ArrayList<>(unique.values());
    }

    private RosterEmp resolveRoster(Map<String, Object> f, Map<String, Object> rawFields,
                                    Map<String, RosterEmp> byId, Map<String, RosterEmp> byKey,
                                    Map<String, RosterEmp> byName) {
        String username = str(f.get("employeeUsername")).trim();
        if (!username.isEmpty()) {
            RosterEmp e = byId.get(username);
            if (e == null) e = byKey.get(username);
            if (e != null) return e;
        }
        // 只从员工/操作人员字段里的 id / open_id / user_id 匹配，避免误用“创建人”等其他人员字段
        for (Object raw : new Object[]{f.get("employeeName"), f.get("operator"), f.get("employeeUsername")}) {
            for (String id : extractIds(raw)) {
                RosterEmp e = byId.get(id);
                if (e == null) e = byKey.get(id);
                if (e != null) return e;
            }
        }
        for (String token : splitNames(str(f.get("employeeName")))) {
            RosterEmp e = byName.get(token);
            if (e == null) e = byKey.get(token);
            if (e != null) return e;
        }
        for (String token : splitNames(str(f.get("operator")))) {
            RosterEmp e = byName.get(token);
            if (e == null) e = byKey.get(token);
            if (e != null) return e;
        }
        return null;
    }

    private Set<String> extractIds(Object raw) {
        Set<String> ids = new LinkedHashSet<>();
        collectIds(raw, ids);
        return ids;
    }

    private void collectIds(Object raw, Set<String> out) {
        if (raw == null) return;
        if (raw instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                String k = String.valueOf(e.getKey());
                if (k.equals("id") || k.equals("open_id") || k.equals("user_id") || k.equals("employee_no") || k.equals("openId") || k.equals("userId")) {
                    String v = flattenText(e.getValue()).trim();
                    if (!v.isEmpty()) out.add(v);
                } else if (e.getValue() instanceof Map || e.getValue() instanceof List) {
                    collectIds(e.getValue(), out);
                }
            }
        } else if (raw instanceof List<?> list) {
            for (Object item : list) collectIds(item, out);
        }
    }

    private List<String> splitNames(String raw) {
        List<String> names = new ArrayList<>();
        if (raw == null) return names;
        for (String s : raw.split("[、,，;；/\\s]+")) {
            if (!s.isBlank()) names.add(s.trim());
        }
        return names;
    }

    private boolean isManagementPosition(String position) {
        String p = position == null ? "" : position;
        return p.contains("主管") || p.contains("统计") || p.contains("机修") || p.contains("上下模");
    }

    // ---------- 飞书字段解析 ----------
    private Map<String, Object> canonicalFields(Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        Set<String> used = new HashSet<>();
        // 先做精确匹配，避免“合格数量”被“数量”之类的别名抢先匹配
        for (Map.Entry<String, List<String>> entry : FIELD_ALIASES.entrySet()) {
            String canonical = entry.getKey();
            for (Map.Entry<String, Object> f : raw.entrySet()) {
                if (used.contains(f.getKey())) continue;
                String nf = normColumn(f.getKey());
                for (String alias : entry.getValue()) {
                    if (nf.equals(normColumn(alias))) {
                        out.put(canonical, f.getValue());
                        used.add(f.getKey());
                        break;
                    }
                }
                if (out.containsKey(canonical)) break;
            }
        }
        // 再做包含匹配
        for (Map.Entry<String, List<String>> entry : FIELD_ALIASES.entrySet()) {
            String canonical = entry.getKey();
            if (out.containsKey(canonical)) continue;
            String bestField = null;
            int bestScore = 0;
            Object bestVal = null;
            for (Map.Entry<String, Object> f : raw.entrySet()) {
                if (used.contains(f.getKey())) continue;
                String nf = normColumn(f.getKey());
                for (String alias : entry.getValue()) {
                    String na = normColumn(alias);
                    if (na.length() < 2 || !nf.contains(na)) continue;
                    if ("abnormality".equals(canonical) && nf.contains("时间")) continue;
                    if ("productName".equals(canonical) && nf.contains("规格")) continue;
                    if (na.length() > bestScore) {
                        bestScore = na.length();
                        bestField = f.getKey();
                        bestVal = f.getValue();
                    }
                }
            }
            if (bestField != null) {
                out.put(canonical, bestVal);
                used.add(bestField);
            }
        }
        return out;
    }

    private static Map<String, List<String>> buildAliases() {
        Map<String, List<String>> m = new LinkedHashMap<>();
        m.put("workDate", List.of("工作日期", "报工日期", "生产日期", "日期", "上班日期", "班次日期", "统计日期"));
        m.put("employeeName", List.of("员工姓名", "人员姓名", "姓名", "员工", "报工人", "填报人"));
        m.put("employeeUsername", List.of("员工工号", "人员工号", "员工编号", "工号", "员工账号", "账号", "用户ID"));
        m.put("operator", List.of("操作人员", "作业者", "操作工", "机手", "操作者", "操作员"));
        m.put("machine", List.of("设备机台号", "机台编号", "机台名称", "机台号", "设备机台", "机器编号", "机台"));
        m.put("machineCode", List.of("机台编码", "设备编码", "机器编码"));
        m.put("productionLine", List.of("生产线", "线体", "线别"));
        m.put("workshop", List.of("生产车间", "车间", "部门"));
        m.put("operationMethod", List.of("操作方式", "作业方式", "方式"));
        m.put("machineType", List.of("机台类型", "模穴数", "穴数", "机台型号"));
        m.put("productName", List.of("产品名称", "制品名称", "品名", "产品名", "产品"));
        m.put("specification", List.of("物料规格", "名称规格", "产品规格", "规格", "型号"));
        m.put("materialCode", List.of("物料标签码", "物料编码", "物料编号", "用料编码", "原料编码", "料号"));
        m.put("qualifiedQty", List.of("生产数量（合格）", "生产数量(合格)", "合格数量", "良品数量", "合格品数", "合格数", "良品数"));
        m.put("productionQty", List.of("生产数量", "总产量", "产出数量", "报工数量", "实际产量", "生产总数", "产量", "生产数"));
        m.put("defectQty", List.of("不良数量", "次品数量", "不良品数量", "次品数", "不良数"));
        m.put("defectDesc", List.of("次品描述", "不良描述", "不良原因", "次品原因", "次品说明"));
        m.put("shift", List.of("班次", "班别", "班制", "上班班次"));
        m.put("machineHours", List.of("总机时(h)", "总机时(H)", "总机时", "生产工时", "开机工时", "总工时", "机时", "工时"));
        m.put("itemDesc", List.of("事项说明", "事项描述", "工作事项", "说明事项"));
        m.put("remark", List.of("备注", "说明", "其他说明"));
        m.put("abnormalStart", List.of("异常时间起", "异常开始时间", "异常起始时间", "异常开始"));
        m.put("abnormalEnd", List.of("异常时间止", "异常结束时间", "异常结束"));
        m.put("abnormality", List.of("异常情况", "异常描述", "异常类型", "异常项", "异常"));
        m.put("productCodeStart", List.of("产品编码开始", "产品码开始", "产品起始码", "起始编码"));
        m.put("productCodeEnd", List.of("产品编码结束", "产品码结束", "产品结束码", "结束编码"));
        m.put("cavityCount", List.of("本物料型腔数", "型腔数", "本模穴数"));
        m.put("cavityBlockedCount", List.of("本物料型腔堵孔数", "型腔堵孔数", "堵孔数"));
        m.put("moldMaterialTypes", List.of("模具型物料种类数量", "模具型物料种类数", "模具型腔数"));
        m.put("moldBlockedProducts", List.of("模具型堵孔几种产品", "堵孔几种产品", "模具型堵孔产品数"));
        m.put("robotArm", List.of("是否使用机械臂", "机械手", "机械臂"));
        m.put("totalMoldShots", List.of("出模总次数", "出模次数"));
        m.put("workOrderCode", List.of("生产工单号", "工单码", "工单号", "派工单号"));
        m.put("status", List.of("报工状态", "状态"));
        m.put("submittedAt", List.of("提交时间", "报工时间", "创建时间"));
        return m;
    }

    private String normColumn(String s) {
        if (s == null) return "";
        String t = s.trim().toLowerCase()
                .replace('（', '(').replace('）', ')')
                .replace('：', ':').replace('　', ' ');
        return t.replaceAll("\\s+", "");
    }

    private String flattenText(Object v) {
        if (v == null) return "";
        if (v instanceof String s) return s.trim();
        if (v instanceof Number n) {
            try {
                BigDecimal b = new BigDecimal(String.valueOf(n));
                return b.stripTrailingZeros().toPlainString();
            } catch (Exception e) {
                return String.valueOf(n);
            }
        }
        if (v instanceof Boolean b) return b.toString();
        if (v instanceof List<?> list) {
            List<String> parts = new ArrayList<>();
            for (Object item : list) {
                String t = flattenText(item);
                if (!t.isBlank() && !parts.contains(t)) parts.add(t);
            }
            return String.join("、", parts);
        }
        if (v instanceof Map<?, ?> map) {
            for (String key : new String[]{"text", "name", "value", "link", "title", "label"}) {
                if (map.containsKey(key)) {
                    String t = flattenText(map.get(key));
                    if (!t.isBlank()) return t;
                }
            }
            if (map.containsKey("values") || map.containsKey("value")) {
                return flattenText(map.get("values"));
            }
        }
        return String.valueOf(v).trim();
    }

    private String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private int toInt(Object o) {
        if (o instanceof Number n) return n.intValue();
        try { return Integer.parseInt(String.valueOf(o)); } catch (Exception e) { return 0; }
    }

    private LocalDate parseDate(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number n) return epochToDate(n.longValue());
        String s = flattenText(raw);
        if (s.isBlank()) return null;
        String t = s.trim();
        if (t.matches("\\d{10,13}")) return epochToDate(Long.parseLong(t));
        String normalized = t.replace("年", "-").replace("月", "-").replace("日", "")
                .replace("/", "-").replace(".", "-").replace("T", " ");
        int space = normalized.indexOf(' ');
        if (space > 0) normalized = normalized.substring(0, space);
        try {
            if (normalized.matches("\\d{4}-\\d{1,2}-\\d{1,2}")) return LocalDate.parse(normalized);
            if (normalized.matches("\\d{4}-\\d{2}-\\d{2}")) return LocalDate.parse(normalized);
        } catch (Exception ignored) { }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d{4})\\D+(\\d{1,2})\\D+(\\d{1,2})").matcher(t);
        if (m.find()) {
            try { return LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))); }
            catch (Exception ignored) { }
        }
        // 兼容飞书只显示月日（如 12月22日）
        java.util.regex.Matcher md = java.util.regex.Pattern.compile("(\\d{1,2})\\D+(\\d{1,2})").matcher(t);
        if (md.find()) {
            try {
                int month = Integer.parseInt(md.group(1));
                int day = Integer.parseInt(md.group(2));
                int year = BusinessDate.todayDate().getYear();
                LocalDate d = LocalDate.of(year, month, day);
                if (d.isAfter(BusinessDate.todayDate().plusDays(180))) d = d.minusYears(1);
                return d;
            } catch (Exception ignored) { }
        }
        return null;
    }

    private LocalDate epochToDate(long value) {
        long ms = value > 1_000_000_000_000L ? value : value * 1000L;
        return Instant.ofEpochMilli(ms).atZone(CN_ZONE).toLocalDate();
    }

    private LocalDateTime parseDateTime(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number n) {
            long ms = n.longValue() > 1_000_000_000_000L ? n.longValue() : n.longValue() * 1000L;
            return Instant.ofEpochMilli(ms).atZone(CN_ZONE).toLocalDateTime();
        }
        String s = flattenText(raw);
        if (s.isBlank()) return null;
        String t = s.trim();
        if (t.matches("\\d{10,13}")) {
            long v = Long.parseLong(t);
            long ms = v > 1_000_000_000_000L ? v : v * 1000L;
            return Instant.ofEpochMilli(ms).atZone(CN_ZONE).toLocalDateTime();
        }
        for (String pattern : new String[]{"yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy/MM/dd HH:mm:ss", "yyyy/MM/dd HH:mm", "yyyy-MM-dd'T'HH:mm:ss"}) {
            try { return LocalDateTime.parse(t, DateTimeFormatter.ofPattern(pattern)); } catch (Exception ignored) { }
        }
        LocalDate d = parseDate(t);
        return d == null ? null : d.atStartOfDay();
    }

    private BigDecimal parseDecimal(Object raw, String label, List<String> errs) {
        if (raw == null) return null;
        String s = flattenText(raw);
        if (s.isBlank() || "—".equals(s) || "-".equals(s)) return null;
        String cleaned = s.replace(",", "").replace("，", "")
                .replace("个", "").replace("件", "").replace("只", "").replace("pcs", "").replace("PCS", "")
                .replace("小时", "").replace("h", "").replace("H", "").trim();
        try {
            return new BigDecimal(cleaned);
        } catch (Exception e) {
            errs.add(label + "格式不正确：" + s);
            return null;
        }
    }

    private int parseIntOrDefault(Object raw, int def) {
        if (raw == null) return def;
        String s = flattenText(raw);
        if (s.isBlank()) return def;
        try {
            return new BigDecimal(s.replace(",", "").trim()).intValue();
        } catch (Exception e) {
            return def;
        }
    }

    private int calcMoldCount(String machineType) {
        if (machineType == null) return 0;
        String t = machineType.replace(" ", "").replace("×", "*").replace("＋", "+");
        if ("1+1+1".equals(t)) return 3;
        if (Set.of("1+1", "2+2", "4+4", "8+8").contains(t)) return 2;
        if (Set.of("1*1", "1*2", "1*4", "1*8").contains(t)) return 1;
        return 0;
    }

    private String machineNorm(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", "").replace("#", "号机");
        t = t.replace("一号机", "1号机").replace("二号机", "2号机").replace("三号机", "3号机")
                .replace("四号机", "4号机").replace("五号机", "5号机").replace("六号机", "6号机")
                .replace("七号机", "7号机").replace("八号机", "8号机").replace("九号机", "9号机");
        return t.replace("号机", "").replace("机", "");
    }

    private String productNorm(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "").toLowerCase();
    }

    private Map<String, Object> pickTable(List<Map<String, Object>> tables, String preferredName) {
        if (tables == null || tables.isEmpty()) return null;
        List<String> candidates = new ArrayList<>();
        if (preferredName != null && !preferredName.isBlank()) candidates.add(preferredName.trim());
        candidates.addAll(List.of("注塑报工表", "注塑报工明细", "注塑工作明细", "注塑车间工作明细"));
        for (String c : candidates) {
            for (Map<String, Object> t : tables) {
                if (c.equals(str(t.get("name")).trim())) return t;
            }
        }
        for (Map<String, Object> t : tables) {
            String n = str(t.get("name"));
            if (n.contains("报工")) return t;
        }
        return null;
    }

    private String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }

    private String message(Throwable e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private static class RosterEmp {
        String id;
        String name;
        String position;
        String team;
        String group;
        Set<String> matchKeys = new LinkedHashSet<>();
    }

    private static class AttendanceAgg {
        RosterEmp emp;
        LocalDate date;
        BigDecimal reportHours = BigDecimal.ZERO;

        AttendanceAgg(RosterEmp emp, LocalDate date) {
            this.emp = emp;
            this.date = date;
        }
    }

    private static class ReportQty {
        String machineKey;
        String productKey;
        String machine;
        String product;
        BigDecimal qty = BigDecimal.ZERO;
        String operator = "";

        ReportQty(String machineKey, String productKey, String machine, String product) {
            this.machineKey = machineKey;
            this.productKey = productKey;
            this.machine = machine;
            this.product = product;
        }
    }
}