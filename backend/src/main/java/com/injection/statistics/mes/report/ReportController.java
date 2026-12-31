package com.injection.statistics.mes.report;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.injection.statistics.mes.common.ApiResponse;
import com.injection.statistics.mes.common.BusinessDate;
import com.injection.statistics.mes.common.BusinessException;
import com.injection.statistics.mes.employee.EmployeeReportSyncService;
import com.injection.statistics.mes.order.WorkOrder;
import com.injection.statistics.mes.order.WorkOrderMapper;
import com.injection.statistics.mes.worklog.WorkLog;
import com.injection.statistics.mes.worklog.WorkLogMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

@RestController
@RequestMapping("/api/v1/reports")
@RequiredArgsConstructor
public class ReportController {
    private final ProductionReportMapper mapper;
    private final ObjectMapper objectMapper;
    private final ReportBuilderService reportBuilderService;
    private final WorkLogReportSyncService workLogReportSyncService;
    private final EmployeeReportSyncService employeeReportSyncService;
    private final WorkOrderMapper workOrderMapper;
    private final WorkLogMapper workLogMapper;
    private final ReportBackfillService reportBackfillService;

    @Value("${app.business-date:2026-12-22}")
    private String businessDate;

    @GetMapping("/current")
    public ApiResponse<Map<String, Object>> current(@RequestParam(required = false) String date) {
        LocalDate d = parseDate(date);
        ProductionReport report = latest(d);
        // 草稿报表按当天报工记录（机台号+派工单号）实时生成/更新；已发布报表保持只读
        if (report == null || "草稿".equals(report.getStatus())) {
            ProductionReport synced = workLogReportSyncService.syncDate(d);
            if (synced != null) report = synced;
        }
        if (report == null) {
            report = reportBuilderService.generateDraft(d);
        }
        // 没有当天报工记录时，按已提交的注塑报工记录自动生成报表兜底
        if (report == null) {
            try {
                employeeReportSyncService.syncDates(List.of(d));
            } catch (Exception ignored) { }
            report = latest(d);
        }
        if (report == null) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("reportDate", d.toString());
            empty.put("date", d.toString());
            empty.put("version", 0);
            empty.put("status", "未发布");
            empty.put("rows", List.of());
            empty.put("dirty", false);
            return ApiResponse.ok(empty);
        }
        return ApiResponse.ok(toView(report));
    }

    @GetMapping("/history")
    public ApiResponse<List<Map<String, Object>>> history() {
        List<ProductionReport> list = mapper.selectList(Wrappers.<ProductionReport>lambdaQuery()
                .orderByDesc(ProductionReport::getReportDate).orderByDesc(ProductionReport::getVersion));
        List<Map<String, Object>> result = new ArrayList<>();
        for (ProductionReport r : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.getId());
            m.put("date", r.getReportDate().toString());
            m.put("version", r.getVersion());
            m.put("status", r.getStatus());
            m.put("publishedAt", r.getPublishedAt());
            m.put("publishedBy", r.getPublishedBy());
            m.put("label", r.getReportDate().getYear() + "年" + r.getReportDate().getMonthValue() + "月" + r.getReportDate().getDayOfMonth() + "日 注塑生产报表");
            result.add(m);
        }
        return ApiResponse.ok(result);
    }

    @PutMapping("/draft")
    @PreAuthorize("hasAnyRole('STAT','SUPERVISOR','ADMIN')")
    @Transactional
    public ApiResponse<Map<String, Object>> saveDraft(@RequestBody Map<String, Object> body) {
        LocalDate d = parseDate(str(body.get("date")));
        JsonNode rows = objectMapper.valueToTree(body.getOrDefault("rows", List.of()));
        ProductionReport report = saveDraftInternal(d, rows);
        return ApiResponse.ok(toView(report));
    }

    @PostMapping("/publish")
    @PreAuthorize("hasAnyRole('STAT','ADMIN')")
    @Transactional
    public ApiResponse<Map<String, Object>> publish(@RequestBody Map<String, Object> body) {
        LocalDate d = parseDate(str(body.get("date")));
        ProductionReport report;
        if (body.get("rows") != null) {
            report = saveDraftInternal(d, objectMapper.valueToTree(body.get("rows")));
        } else {
            report = latest(d);
            if (report == null) throw new BusinessException("请先保存报表草稿");
        }
        List<ProductionReport> oldPublished = mapper.selectList(Wrappers.<ProductionReport>lambdaQuery()
                .eq(ProductionReport::getReportDate, d).eq(ProductionReport::getStatus, "已发布"));
        for (ProductionReport old : oldPublished) {
            if (!Objects.equals(old.getId(), report.getId())) {
                old.setStatus("已归档");
                mapper.updateById(old);
            }
        }
        report.setStatus("已发布");
        report.setPublishedAt(LocalDateTime.now());
        report.setPublishedBy(currentUser());
        mapper.updateById(report);
        return ApiResponse.ok(toView(report));
    }

    @PostMapping("/refresh")
    @PreAuthorize("hasAnyRole('STAT','SUPERVISOR','ADMIN')")
    public ApiResponse<Map<String, Object>> refresh(@RequestBody(required = false) Map<String, Object> body) {
        String date = body == null ? null : str(body.get("date"));
        LocalDate d = parseDate(date);
        ProductionReport report = latest(d);
        if (report == null || "草稿".equals(report.getStatus())) {
            ProductionReport synced = workLogReportSyncService.syncDate(d);
            if (synced != null) report = synced;
        }
        if (report == null || "草稿".equals(report.getStatus())) {
            ProductionReport generated = reportBuilderService.generateDraft(d);
            if (generated != null) report = generated;
            else {
                try {
                    employeeReportSyncService.syncDates(List.of(d));
                } catch (Exception ignored) { }
                ProductionReport fromReports = latest(d);
                if (fromReports != null && fromReports.getId() != null
                        && (report == null || !Objects.equals(report.getId(), fromReports.getId()))) {
                    report = fromReports;
                }
            }
        }
        if (report == null) throw new BusinessException("当前日期暂无已发布生产计划或已提交报工记录，无法生成报表");
        return ApiResponse.ok(toView(report));
    }

    /**
     * 根据所选日期已提交的注塑报工记录生成/更新月度产量明细（无生产计划时自动建行，有报表时补行/刷新日产量）。
     */
    @PostMapping("/sync-from-reports")
    @PreAuthorize("hasAnyRole('STAT','ADMIN')")
    public ApiResponse<Map<String, Object>> syncFromReports(@RequestBody(required = false) Map<String, Object> body) {
        String date = body == null ? null : str(body.get("date"));
        LocalDate d = parseDate(date);
        ProductionReport synced = workLogReportSyncService.syncDate(d);
        Map<String, Object> sync = new LinkedHashMap<>();
        sync.put("report", Map.of("days", synced == null ? 0 : 1, "rows", synced == null ? 0 : reportBuilderService.countRows(synced)));
        if (synced == null) {
            Map<String, Object> fallback = employeeReportSyncService.syncDates(List.of(d));
            sync.put("report", fallback.get("report"));
            sync.put("attendance", fallback.get("attendance"));
        }
        ProductionReport report = latest(d);
        if (report == null) {
            report = reportBuilderService.generateDraft(d);
            if (report != null) {
                employeeReportSyncService.syncDates(List.of(d));
                report = latest(d);
            }
        }
        if (report == null) throw new BusinessException("该日期暂无已提交的注塑报工记录或已发布生产计划，无法生成生产报表");
        Map<String, Object> view = toView(report);
        view.put("sync", sync);
        return ApiResponse.ok(view);
    }

    /**
     * 生产报表回填：默认回填当天（或传入 date 指定日期）的生产报表，按注塑工作报工管理（已提交记录）的工作日期，
     * 以 机台号 + 物料编码 校验，回填作业者、班次与合格生产数量（按不同班次汇总）。
     */
    @PostMapping("/backfill")
    @PreAuthorize("hasAnyRole('STAT','ADMIN')")
    public ApiResponse<Map<String, Object>> backfill(@RequestBody(required = false) Map<String, Object> body) {
        String date = body == null ? null : str(body.get("date"));
        LocalDate target = date == null || date.isBlank()
                ? BusinessDate.todayDate() : parseDate(date);
        return ApiResponse.ok(reportBackfillService.backfill(target));
    }

    private ProductionReport saveDraftInternal(LocalDate date, JsonNode rows) {
        try {
            if (rows != null && rows.isArray()) {
                reportBuilderService.normalizeGrouping((ArrayNode) rows);
                reportBuilderService.rebalanceRows(date, (ArrayNode) rows);
            }
            String json = objectMapper.writeValueAsString(rows);
            ProductionReport latest = latest(date);
            if (latest != null && "草稿".equals(latest.getStatus())) {
                latest.setReportRows(json);
                mapper.updateById(latest);
                return latest;
            }
            int version = latest == null ? 1 : latest.getVersion() + 1;
            ProductionReport report = new ProductionReport();
            report.setReportDate(date);
            report.setVersion(version);
            report.setStatus("草稿");
            report.setReportRows(json);
            mapper.insert(report);
            return report;
        } catch (Exception e) {
            throw new BusinessException("保存报表失败：" + e.getMessage());
        }
    }

    private ProductionReport latest(LocalDate date) {
        return mapper.selectOne(Wrappers.<ProductionReport>lambdaQuery()
                .eq(ProductionReport::getReportDate, date).orderByDesc(ProductionReport::getVersion).last("LIMIT 1"));
    }

    private Map<String, Object> toView(ProductionReport r) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", r.getId());
        view.put("reportDate", r.getReportDate().toString());
        view.put("date", r.getReportDate().toString());
        view.put("version", r.getVersion());
        view.put("status", r.getStatus());
        view.put("publishedAt", r.getPublishedAt());
        view.put("publishedBy", r.getPublishedBy());
        view.put("updatedAt", r.getUpdatedAt());
        try {
            JsonNode rows = objectMapper.readTree(r.getReportRows());
            // 报表行没有下单/派工单时，默认带出同产品同用料的派工单计划数量
            if (rows != null && rows.isArray()) {
                fillPlanOrdersFromWorkOrders((ArrayNode) rows, r.getReportDate());
                // 隐藏的物料编码列：仅用于注塑车间工作明细回写生产报表时校验，不展示在前端
                reportBuilderService.enrichMaterialCodes((ArrayNode) rows);
            }
            view.put("rows", rows);
        } catch (Exception e) {
            view.put("rows", List.of());
        }
        view.put("dirty", "草稿".equals(r.getStatus()));
        return view;
    }

    private void fillPlanOrdersFromWorkOrders(ArrayNode rows, LocalDate reportDate) {
        List<WorkOrder> allOrders = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                .orderByAsc(WorkOrder::getOrderDate).orderByAsc(WorkOrder::getId));
        if (allOrders == null || allOrders.isEmpty()) return;
        Map<String, WorkOrder> byPg = new HashMap<>();
        Map<String, WorkOrder> byWoNo = new HashMap<>();
        for (WorkOrder wo : allOrders) {
            if (wo.getHubPgNo() != null && !wo.getHubPgNo().isBlank()) byPg.putIfAbsent(wo.getHubPgNo().trim(), wo);
            if (wo.getOrderNo() != null && !wo.getOrderNo().isBlank()) byWoNo.putIfAbsent(wo.getOrderNo().trim(), wo);
        }
        LocalDate monthStart = reportDate == null ? null : reportDate.withDayOfMonth(1);
        // 日期一一对应：只读取与报表日期同一天的报工记录，避免30号报工记录串到28号报表
        List<WorkLog> logs = reportDate == null ? List.of() : workLogMapper.selectList(Wrappers.<WorkLog>lambdaQuery()
                .eq(WorkLog::getLogDate, reportDate)
                .orderByDesc(WorkLog::getId));
        for (JsonNode node : rows) {
            if (!(node instanceof ObjectNode)) continue;
            ObjectNode row = (ObjectNode) node;
            String product = safe(row.path("product").asText(""));
            String material = safe(row.path("material").asText(""));
            String machine = safe(row.path("machine").asText(""));
            String feed = "";
            String rowSpec = "";
            // 优先按报工记录里的派工单号匹配：报工记录用哪张派工单，生产报表就带出哪张派工单及其计划数量
            List<WorkOrder> reportedOrders = findReportedOrders(logs, byPg, byWoNo, machine, product, material);
            if (!reportedOrders.isEmpty()) {
                for (WorkOrder wo : reportedOrders) {
                    if (feed.isEmpty() && wo.getFeedMaterial() != null && !wo.getFeedMaterial().isBlank()) {
                        feed = wo.getFeedMaterial().trim();
                    }
                    if (rowSpec.isEmpty() && wo.getModel() != null && !wo.getModel().isBlank()) {
                        rowSpec = wo.getModel().trim();
                    }
                    if (!feed.isEmpty() && !rowSpec.isEmpty()) break;
                }
                if (!feed.isEmpty()) { row.put("material", feed); material = feed; }
                if (!rowSpec.isEmpty()) row.put("spec", rowSpec);
                ArrayNode list = objectMapper.createArrayNode();
                Set<String> dates = new LinkedHashSet<>();
                BigDecimal total = BigDecimal.ZERO;
                for (WorkOrder wo : reportedOrders) {
                    BigDecimal qty = wo.getReqQty() == null ? BigDecimal.ZERO : wo.getReqQty();
                    LocalDate od = wo.getOrderDate();
                    String mmdd = od == null ? "" : od.format(DateTimeFormatter.ofPattern("MM/dd"));
                    String woNo = safe(wo.getOrderNo());
                    String pgNo = safe(wo.getHubPgNo());
                    ObjectNode o = objectMapper.createObjectNode();
                    o.put("key", (od == null ? "" : od.toString()) + "|" + woNo + "|" + product + "|" + material + "|" + pgNo);
                    o.put("date", mmdd);
                    o.put("sortDate", od == null ? "9999-12-31" : od.toString());
                    o.put("qty", qty.doubleValue());
                    o.put("remain", qty.doubleValue());
                    o.put("woNo", woNo);
                    o.put("hubPgNo", pgNo);
                    o.put("name", product);
                    o.put("material", material);
                    list.add(o);
                    if (!mmdd.isEmpty()) dates.add(mmdd);
                    total = total.add(qty);
                }
                row.set("orders", list);
                row.put("orderQty", total.doubleValue());
                row.put("planQty", total.doubleValue());
                row.put("orderDate", String.join("、", dates));
                continue;
            }
            JsonNode existing = row.get("orders");
            if (existing != null && existing.isArray()) {
                for (JsonNode o : existing) {
                    String pg = safe(o.path("hubPgNo").asText(""));
                    String woNo = safe(o.path("woNo").asText(""));
                    WorkOrder wo = !pg.isEmpty() ? byPg.get(pg) : null;
                    if (wo == null && !woNo.isEmpty()) wo = byWoNo.get(woNo);
                    if (wo == null) continue;
                    if (feed.isEmpty() && wo.getFeedMaterial() != null && !wo.getFeedMaterial().isBlank()) {
                        feed = wo.getFeedMaterial().trim();
                    }
                    if (rowSpec.isEmpty() && wo.getModel() != null && !wo.getModel().isBlank()) {
                        rowSpec = wo.getModel().trim();
                    }
                    if (!feed.isEmpty() && !rowSpec.isEmpty()) break;
                }
            }
            if ((feed.isEmpty() || rowSpec.isEmpty()) && !product.isEmpty()) {
                for (WorkOrder wo : allOrders) {
                    if (!matchesRow(wo, product, material)) continue;
                    if (feed.isEmpty() && wo.getFeedMaterial() != null && !wo.getFeedMaterial().isBlank()) {
                        feed = wo.getFeedMaterial().trim();
                    }
                    if (rowSpec.isEmpty() && wo.getModel() != null && !wo.getModel().isBlank()) {
                        rowSpec = wo.getModel().trim();
                    }
                    if (!feed.isEmpty() && !rowSpec.isEmpty()) break;
                }
            }
            if (!rowSpec.isEmpty()) row.put("spec", rowSpec);
            if (!feed.isEmpty() && !feed.equals(material)) {
                row.put("material", feed);
                material = feed;
            }
            if (existing != null && existing.isArray() && existing.size() > 0) continue;
            if (product.isEmpty()) continue;
            ArrayNode list = objectMapper.createArrayNode();
            Set<String> dates = new LinkedHashSet<>();
            BigDecimal total = BigDecimal.ZERO;
            for (WorkOrder wo : allOrders) {
                if ("已完工".equals(wo.getStatus())) continue;
                if (!matchesRow(wo, product, material)) continue;
                BigDecimal qty = wo.getReqQty() == null ? BigDecimal.ZERO : wo.getReqQty();
                if (qty.compareTo(BigDecimal.ZERO) <= 0) continue;
                LocalDate od = wo.getOrderDate();
                String mmdd = od == null ? "" : od.format(DateTimeFormatter.ofPattern("MM/dd"));
                String sortDate = od == null ? "9999-12-31" : od.toString();
                ObjectNode o = objectMapper.createObjectNode();
                String woNo = safe(wo.getOrderNo());
                String pgNo = safe(wo.getHubPgNo());
                o.put("key", (od == null ? "" : od.toString()) + "|" + woNo + "|" + product + "|" + material + "|" + pgNo);
                o.put("date", mmdd);
                o.put("sortDate", sortDate);
                o.put("qty", qty.doubleValue());
                o.put("remain", qty.doubleValue());
                o.put("woNo", woNo);
                o.put("hubPgNo", pgNo);
                o.put("name", product);
                o.put("material", material);
                list.add(o);
                if (!mmdd.isEmpty()) dates.add(mmdd);
                total = total.add(qty);
            }
            if (list.size() > 0) {
                row.set("orders", list);
                row.put("orderQty", total.doubleValue());
                row.put("planQty", total.doubleValue());
                row.put("orderDate", String.join("、", dates));
            }
        }
    }

    /** 从当天报工记录里汇总该机台、该产品所有记录所用的派工单/工单（同一机台同产品多个派工单合并） */
    private List<WorkOrder> findReportedOrders(List<WorkLog> logs, Map<String, WorkOrder> byPg,
                                               Map<String, WorkOrder> byWoNo, String machine, String product, String rowMaterial) {
        if (logs == null || logs.isEmpty()) return List.of();
        List<WorkOrder> matched = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (WorkLog log : logs) {
            if (!sameMachine(log.getMachine(), machine)) continue;
            List<String[]> refs = new ArrayList<>();
            String json = log.getExtraOrders();
            if (json != null && !json.isBlank()) {
                try {
                    JsonNode arr = objectMapper.readTree(json);
                    if (arr != null && arr.isArray()) {
                        for (JsonNode n : arr) refs.add(new String[]{safe(n.path("woNo").asText("")), safe(n.path("hubPgNo").asText(""))});
                    }
                } catch (Exception ignored) { }
            }
            if (refs.isEmpty() && log.getWoNo() != null && !log.getWoNo().isBlank()) {
                refs.add(new String[]{safe(log.getWoNo()), ""});
            }
            for (String[] ref : refs) {
                WorkOrder wo = !ref[1].isEmpty() ? byPg.get(ref[1]) : null;
                if (wo == null && !ref[0].isEmpty()) wo = byWoNo.get(ref[0]);
                if (wo == null || !productMatches(wo, product)) continue;
                if (!rowMaterial.isEmpty()) {
                    String feed = safe(wo.getFeedMaterial());
                    String code = safe(wo.getMaterial());
                    if (!rowMaterial.equals(feed) && !rowMaterial.equals(code)) continue;
                }
                String key = safe(wo.getHubPgNo()).isEmpty() ? safe(wo.getOrderNo()) : safe(wo.getHubPgNo());
                if (seen.add(key)) matched.add(wo);
            }
        }
        return matched;
    }

    private boolean sameMachine(String a, String b) {
        String ma = safe(a), mb = safe(b);
        if (ma.isEmpty() || mb.isEmpty()) return false;
        String da = ma.replaceAll("\\D+", ""), db = mb.replaceAll("\\D+", "");
        if (!da.isEmpty() && !db.isEmpty()) return da.equals(db) || Integer.parseInt(da) == Integer.parseInt(db);
        return ma.replace("流水线", "生产线").equals(mb.replace("流水线", "生产线"));
    }

    private boolean productMatches(WorkOrder wo, String product) {
        String name = safe(wo.getName());
        String p = safe(product);
        if (name.isEmpty() || p.isEmpty()) return false;
        return p.equals(name) || p.startsWith(name + "-");
    }

    /**
     * 报表行的产品名可能带规格后缀（如「美的大平层-堵盖-/」「安吉尔W3连接座上盖-白色」），
     * 工单名为「美的大平层-堵盖」。优先按物料编码精确匹配；用料已切换成用料明细时按名称前缀+用料匹配。
     */
    private boolean matchesRow(WorkOrder wo, String product, String material) {
        if (wo == null) return false;
        String code = safe(wo.getMaterial());
        String feed = safe(wo.getFeedMaterial());
        String name = safe(wo.getName());
        if (!material.isEmpty() && !code.isEmpty() && material.equals(code)) return true;
        boolean matMatch = !material.isEmpty() && !feed.isEmpty() && material.equals(feed);
        if (!matMatch) return false;
        if (product.isEmpty() || name.isEmpty()) return true;
        return product.equals(name) || product.startsWith(name + "-");
    }

    private String safe(String s) {
        return s == null ? "" : s.trim();
    }

    private LocalDate parseDate(String date) {
        return date == null || date.isBlank() ? com.injection.statistics.mes.common.BusinessDate.todayDate() : LocalDate.parse(date);
    }

    private String currentUser() {
        try {
            return SecurityContextHolder.getContext().getAuthentication().getName();
        } catch (Exception e) {
            return "system";
        }
    }

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}