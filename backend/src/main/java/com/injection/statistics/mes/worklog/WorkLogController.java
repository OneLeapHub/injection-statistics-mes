package com.injection.statistics.mes.worklog;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.injection.statistics.mes.common.ApiResponse;
import com.injection.statistics.mes.common.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.injection.statistics.mes.employee.EmployeeReportSyncService;
import com.injection.statistics.mes.order.WorkOrder;
import com.injection.statistics.mes.order.WorkOrderMapper;
import com.injection.statistics.mes.plan.PlanWorkOrderSyncService;
import com.injection.statistics.mes.report.ProductionReport;
import com.injection.statistics.mes.report.ProductionReportMapper;
import com.injection.statistics.mes.report.ReportBuilderService;
import com.injection.statistics.mes.report.WorkLogReportSyncService;
import com.injection.statistics.mes.system.SettingService;
import com.injection.statistics.mes.sync.SyncLog;
import com.injection.statistics.mes.sync.SyncLogMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

@RestController
@RequestMapping("/api/v1/work-logs")
@RequiredArgsConstructor
@PreAuthorize("hasAnyRole('STAT','ADMIN')")
public class WorkLogController {
    private final WorkLogMapper mapper;
    private final WorkOrderMapper workOrderMapper;
    private final SyncLogMapper syncLogMapper;
    private final SettingService settingService;
    private final ReportBuilderService reportBuilderService;
    private final WorkLogReportSyncService workLogReportSyncService;
    private final PlanWorkOrderSyncService planWorkOrderSyncService;
    private final ProductionReportMapper reportMapper;
    private final EmployeeReportSyncService employeeReportSyncService;
    private final ObjectMapper objectMapper;

    @GetMapping
    public ApiResponse<List<WorkLog>> list(@RequestParam String date) {
        LocalDate d = LocalDate.parse(date);
        List<WorkLog> rows = mapper.selectList(Wrappers.<WorkLog>lambdaQuery()
                .eq(WorkLog::getLogDate, d).orderByAsc(WorkLog::getSortOrder).orderByAsc(WorkLog::getId));
        fillHubPgNo(rows);
        return ApiResponse.ok(rows);
    }

    /**
     * 报工记录「派工单号」下拉选项：返回全部派工单（不再限制前一日下达），并带出工单号、产品名称。
     */
    @GetMapping("/work-order-options")
    public ApiResponse<List<Map<String, Object>>> workOrderOptions(@RequestParam(required = false) String date) {
        List<WorkOrder> orders = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                .orderByDesc(WorkOrder::getOrderDate)
                .orderByDesc(WorkOrder::getId));
        List<Map<String, Object>> result = new ArrayList<>();
        for (WorkOrder wo : orders) {
            if (wo.getOrderNo() == null || wo.getOrderNo().isBlank()) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("orderNo", wo.getOrderNo());
            item.put("hubPgNo", wo.getHubPgNo() == null ? "" : wo.getHubPgNo());
            item.put("name", wo.getName() == null ? "" : wo.getName());
            item.put("model", wo.getModel() == null ? "" : wo.getModel());
            item.put("orderDate", wo.getOrderDate() == null ? "" : wo.getOrderDate().toString());
            item.put("status", wo.getStatus() == null ? "" : wo.getStatus());
            result.add(item);
        }
        return ApiResponse.ok(result);
    }

    private void fillHubPgNo(List<WorkLog> rows) {
        if (rows == null || rows.isEmpty()) return;
        Set<String> woNos = new LinkedHashSet<>();
        Set<String> hubPgNos = new LinkedHashSet<>();
        for (WorkLog row : rows) {
            if (row.getWoNo() != null && !row.getWoNo().isBlank()) woNos.add(row.getWoNo().trim());
            for (Map<String, Object> order : readOrders(row.getExtraOrders())) {
                String wo = str(order.get("woNo"));
                if (!wo.isBlank()) woNos.add(wo.trim());
                String pg = str(order.get("hubPgNo"));
                if (!pg.isBlank()) hubPgNos.add(pg.trim());
            }
        }
        Map<String, WorkOrder> orderByWoNo = new HashMap<>();
        Map<String, WorkOrder> orderByHubPgNo = new HashMap<>();
        if (!woNos.isEmpty() || !hubPgNos.isEmpty()) {
            List<WorkOrder> orders = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                    .and(w -> {
                        if (!woNos.isEmpty()) w.in(WorkOrder::getOrderNo, woNos);
                        if (!hubPgNos.isEmpty()) {
                            if (!woNos.isEmpty()) w.or();
                            w.in(WorkOrder::getHubPgNo, hubPgNos);
                        }
                    }));
            for (WorkOrder wo : orders) {
                if (wo.getOrderNo() != null) orderByWoNo.putIfAbsent(wo.getOrderNo().trim(), wo);
                if (wo.getHubPgNo() != null && !wo.getHubPgNo().isBlank()) orderByHubPgNo.putIfAbsent(wo.getHubPgNo().trim(), wo);
            }
        }
        for (WorkLog row : rows) {
            List<Map<String, Object>> orders = readOrders(row.getExtraOrders());
            if (orders.isEmpty() && row.getWoNo() != null && !row.getWoNo().isBlank()) {
                Map<String, Object> legacy = new LinkedHashMap<>();
                legacy.put("woNo", row.getWoNo().trim());
                orders.add(legacy);
            }
            for (Map<String, Object> o : orders) {
                String woNo = str(o.get("woNo")).trim();
                String pg = str(o.get("hubPgNo")).trim();
                WorkOrder wo = !woNo.isEmpty() ? orderByWoNo.get(woNo) : null;
                if (wo == null && !pg.isEmpty()) wo = orderByHubPgNo.get(pg);
                if (wo != null) {
                    if (woNo.isEmpty()) woNo = safe(wo.getOrderNo());
                    if (pg.isEmpty()) pg = safe(wo.getHubPgNo());
                    if (str(o.get("productName")).isBlank()) o.put("productName", safe(wo.getName()));
                }
                o.put("woNo", woNo);
                o.put("hubPgNo", pg);
                if (!o.containsKey("productName")) o.put("productName", "");
            }
            row.setOrders(orders);
            if (!orders.isEmpty()) {
                row.setHubPgNo(str(orders.get(0).get("hubPgNo")));
                row.setProductName(str(orders.get(0).get("productName")));
                if (row.getWoNo() == null || row.getWoNo().isBlank()) row.setWoNo(str(orders.get(0).get("woNo")));
            } else {
                row.setHubPgNo("");
                row.setProductName("");
            }
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> readOrders(String json) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (json == null || json.isBlank()) return result;
        try {
            Object parsed = objectMapper.readValue(json, Object.class);
            if (parsed instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) {
                        Map<String, Object> one = new LinkedHashMap<>();
                        one.put("woNo", str(m.get("woNo") == null ? m.get("orderNo") : m.get("woNo")));
                        one.put("hubPgNo", str(m.get("hubPgNo")));
                        one.put("productName", str(m.get("productName") == null ? m.get("name") : m.get("productName")));
                        result.add(one);
                    }
                }
            }
        } catch (Exception ignored) { }
        return result;
    }

    private List<Map<String, Object>> normalizeOrders(Object ordersObj, String fallbackWoNo,
                                                      String fallbackHubPgNo, String fallbackProduct) {
        List<Map<String, Object>> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (ordersObj instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> m)) continue;
                String woNo = str(m.get("woNo") == null ? m.get("orderNo") : m.get("woNo")).trim();
                String pg = str(m.get("hubPgNo")).trim();
                String product = str(m.get("productName") == null ? m.get("name") : m.get("productName")).trim();
                if (woNo.isEmpty() && pg.isEmpty()) continue;
                if (woNo.isEmpty() && !pg.isEmpty()) {
                    WorkOrder wo = findWorkOrder(null, pg);
                    if (wo != null) {
                        woNo = safe(wo.getOrderNo());
                        if (product.isEmpty()) product = safe(wo.getName());
                    }
                }
                String key = woNo.isEmpty() ? "pg:" + pg : "wo:" + woNo + "|pg:" + pg;
                if (!seen.add(key)) continue;
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("woNo", woNo);
                one.put("hubPgNo", pg);
                one.put("productName", product);
                result.add(one);
            }
        }
        String woNo = safe(fallbackWoNo).trim();
        String pg = safe(fallbackHubPgNo).trim();
        if (result.isEmpty() && (!woNo.isEmpty() || !pg.isEmpty())) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("woNo", woNo);
            one.put("hubPgNo", pg);
            one.put("productName", safe(fallbackProduct).trim());
            result.add(one);
        }
        return result;
    }

    private WorkOrder findWorkOrder(String woNo, String hubPgNo) {
        if (woNo != null && !woNo.isBlank()) {
            List<WorkOrder> list = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                    .eq(WorkOrder::getOrderNo, woNo.trim()).last("LIMIT 1"));
            if (list != null && !list.isEmpty()) return list.get(0);
        }
        if (hubPgNo != null && !hubPgNo.isBlank()) {
            List<WorkOrder> list = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                    .eq(WorkOrder::getHubPgNo, hubPgNo.trim()).last("LIMIT 1"));
            if (list != null && !list.isEmpty()) return list.get(0);
        }
        return null;
    }

    private String writeOrders(List<Map<String, Object>> orders) {
        try {
            return objectMapper.writeValueAsString(orders == null ? List.of() : orders);
        } catch (Exception e) {
            return "[]";
        }
    }

    private String safe(String s) {
        return s == null ? "" : s;
    }

    private String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    @PutMapping
    @PreAuthorize("hasAnyRole('STAT','ADMIN')")
    @Transactional
    public ApiResponse<Map<String, Object>> save(@RequestParam String date, @RequestBody Map<String, Object> body) {
        LocalDate d = LocalDate.parse(date);
        Object rowsObj = body.get("rows");
        if (!(rowsObj instanceof List<?> list)) throw new BusinessException("rows 必须为数组");
        mapper.delete(Wrappers.<WorkLog>lambdaQuery().eq(WorkLog::getLogDate, d));
        int order = 0;
        List<WorkLog> saved = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) continue;
            WorkLog row = new WorkLog();
            row.setLogDate(d);
            row.setRowKey(text(m.get("id"), "wl_" + UUID.randomUUID().toString().substring(0, 8)));
            row.setMachine(text(m.get("machine"), ""));
            row.setState(text(m.get("state"), ""));
            row.setOperator(text(m.get("operator"), ""));
            List<Map<String, Object>> orders = normalizeOrders(m.get("orders"), text(m.get("woNo"), ""),
                    text(m.get("hubPgNo"), ""), text(m.get("productName"), ""));
            String primaryWoNo = orders.isEmpty() ? text(m.get("woNo"), "") : str(orders.get(0).get("woNo"));
            row.setWoNo(primaryWoNo);
            row.setExtraOrders(writeOrders(orders));
            row.setStarted(Boolean.TRUE.equals(m.get("started")) ? 1 : 0);
            row.setStartTime(text(m.get("startTime"), ""));
            row.setSortOrder(order++);
            mapper.insert(row);
            saved.add(row);
        }
        // 读取开工记录中的“已开工”工单号，自动将对应待开工工单流转为生产中
        Set<String> startedWoNos = new LinkedHashSet<>();
        for (WorkLog row : saved) {
            if (!Integer.valueOf(1).equals(row.getStarted())) continue;
            if (row.getWoNo() != null && !row.getWoNo().isBlank()) startedWoNos.add(row.getWoNo().trim());
            for (Map<String, Object> od : readOrders(row.getExtraOrders())) {
                String wo = str(od.get("woNo")).trim();
                if (!wo.isEmpty()) startedWoNos.add(wo);
            }
        }
        List<String> startedOrders = new ArrayList<>();
        if (!startedWoNos.isEmpty()) {
            List<WorkOrder> orders = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                    .in(WorkOrder::getOrderNo, startedWoNos)
                    .ne(WorkOrder::getStatus, "已完工"));
            for (WorkOrder wo : orders) {
                // 报工记录已开工后，无论原状态是待开工、待生产还是其他未完工状态，PC/移动端统一流转为生产中
                if (!"生产中".equals(wo.getStatus())) wo.setStatus("生产中");
                if (wo.getStartDate() == null) wo.setStartDate(d);
                workOrderMapper.updateById(wo);
                planWorkOrderSyncService.syncOne(wo);
                startedOrders.add(wo.getOrderNo());
            }
        }
        // 报工记录保存后按当天日期（机台号+派工单号）生成/更新当日生产报表
        if (workLogReportSyncService.syncDate(d) == null) reportBuilderService.generateDraft(d);
        settingService.put("worklogsSavedAt", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")), "报工记录保存时间");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rows", saved);
        result.put("startedOrders", startedOrders);
        return ApiResponse.ok(result);
    }

    @PostMapping("/sync")
    @PreAuthorize("hasAnyRole('STAT','ADMIN')")
    @Transactional
    public ApiResponse<Map<String, Object>> sync(@RequestBody(required = false) Map<String, Object> body) {
        String date = body == null ? null : text(body.get("date"), null);
        LocalDate d = date == null || date.isBlank() ? com.injection.statistics.mes.common.BusinessDate.todayDate() : LocalDate.parse(date);
        long workLogCount = mapper.selectCount(Wrappers.<WorkLog>lambdaQuery().eq(WorkLog::getLogDate, d));
        // 严格按所选日期的报工记录（机台号+派工单号）生成/更新报表；无报工时再走原计划/注塑报工兜底
        ProductionReport synced = workLogReportSyncService.syncDate(d);
        if (synced == null) {
            reportBuilderService.generateDraft(d);
            employeeReportSyncService.syncDates(List.of(d));
        }
        ProductionReport report = reportMapper.selectOne(Wrappers.<ProductionReport>lambdaQuery()
                .eq(ProductionReport::getReportDate, d).orderByDesc(ProductionReport::getVersion).last("LIMIT 1"));
        if (report == null) {
            throw new BusinessException("当日暂无已提交的注塑报工记录或已发布生产计划，无法生成生产报表");
        }
        int reportRowCount = reportBuilderService.countRows(report);
        LocalDateTime now = LocalDateTime.now();
        SyncLog log = new SyncLog();
        log.setSource("WORK_LOG_REPORT");
        log.setDirection("push");
        log.setStatus("SUCCESS");
        log.setTotalCount((int) workLogCount);
        log.setSuccessCount(reportRowCount);
        log.setMessage("报工记录已同步至生产报表，日期 " + d + "，生成报表行 " + reportRowCount + " 条");
        log.setStartedAt(now);
        log.setFinishedAt(now);
        syncLogMapper.insert(log);
        settingService.put("worklogsSyncedAt", now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")), "报工最近同步时间");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", log.getId());
        result.put("syncLogId", log.getId());
        result.put("syncedCount", reportRowCount);
        result.put("workLogCount", workLogCount);
        result.put("reportId", report.getId());
        result.put("reportVersion", report.getVersion());
        result.put("reportSync", Map.of("days", 1, "rows", reportRowCount));
        result.put("attendanceSync", null);
        result.put("syncedAt", now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
        return ApiResponse.ok(result);
    }

    private String text(Object o, String defaultValue) {
        return o == null ? defaultValue : String.valueOf(o);
    }
}