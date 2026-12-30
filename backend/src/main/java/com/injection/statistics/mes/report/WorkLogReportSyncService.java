package com.injection.statistics.mes.report;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.injection.statistics.mes.employee.EmployeeInjectionReport;
import com.injection.statistics.mes.employee.EmployeeInjectionReportMapper;
import com.injection.statistics.mes.order.WorkOrder;
import com.injection.statistics.mes.order.WorkOrderMapper;
import com.injection.statistics.mes.worklog.WorkLog;
import com.injection.statistics.mes.worklog.WorkLogMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 生产报表按报工记录生成/更新：
 * 1）只读取指定日期当天的报工记录（日期一一对应）；
 * 2）按报工记录里的 机台号 + 派工单号 定位，派工单号关联工单带出产品、用料、固定计划数量和下单日期；
 * 3）同一机台 + 同一产品 + 同一用料归纳为一行（可包含多个派工单），不同产品或不同用料分行；
 * 4）当日产量优先取同日已提交注塑报工的数量，没有时保留报表原有当日值。
 */
@Service
@RequiredArgsConstructor
public class WorkLogReportSyncService {
    private final WorkLogMapper workLogMapper;
    private final WorkOrderMapper workOrderMapper;
    private final EmployeeInjectionReportMapper employeeReportMapper;
    private final ProductionReportMapper reportMapper;
    private final ReportBuilderService reportBuilderService;
    private final ObjectMapper objectMapper;

    @Transactional
    public ProductionReport syncDate(LocalDate date) {
        if (date == null) return null;
        List<WorkLog> logs = workLogMapper.selectList(Wrappers.<WorkLog>lambdaQuery()
                .eq(WorkLog::getLogDate, date)
                .orderByAsc(WorkLog::getSortOrder).orderByAsc(WorkLog::getId));
        if (logs == null || logs.isEmpty()) return null;

        List<WorkOrder> allOrders = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                .orderByAsc(WorkOrder::getOrderDate).orderByAsc(WorkOrder::getId));
        Map<String, WorkOrder> byPg = new HashMap<>();
        Map<String, WorkOrder> byWo = new HashMap<>();
        for (WorkOrder wo : allOrders) {
            String pg = safe(wo.getHubPgNo()).trim();
            String no = safe(wo.getOrderNo()).trim();
            if (!pg.isEmpty()) byPg.putIfAbsent(pg, wo);
            if (!no.isEmpty()) byWo.putIfAbsent(no, wo);
        }

        // 同日报工数量：按 机台 + 产品 汇总已提交的注塑报工
        List<EmployeeInjectionReport> empReports = employeeReportMapper.selectList(
                Wrappers.<EmployeeInjectionReport>lambdaQuery()
                        .eq(EmployeeInjectionReport::getWorkDate, date)
                        .eq(EmployeeInjectionReport::getStatus, "已提交"));
        Map<String, BigDecimal> qtyByMachineProduct = new HashMap<>();
        Map<String, Set<String>> operatorsByMachineProduct = new HashMap<>();
        Map<String, Set<String>> shiftsByMachineProduct = new HashMap<>();
        for (EmployeeInjectionReport er : empReports) {
            String m = machineNorm(er.getMachine());
            String p = productNorm(er.getProductName());
            if (m.isEmpty() || p.isEmpty()) continue;
            String key = m + "|" + p;
            BigDecimal q = er.getQualifiedQty() != null ? er.getQualifiedQty()
                    : (er.getProductionQty() == null ? BigDecimal.ZERO : er.getProductionQty());
            qtyByMachineProduct.merge(key, q == null ? BigDecimal.ZERO : q.max(BigDecimal.ZERO), BigDecimal::add);
            if (!safe(er.getOperator()).isBlank()) operatorsByMachineProduct.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(er.getOperator().trim());
            if (!safe(er.getShift()).isBlank()) shiftsByMachineProduct.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(er.getShift().trim());
        }

        // 按 机台 + 产品 + 用料 归组
        Map<String, Group> groups = new LinkedHashMap<>();
        for (WorkLog log : logs) {
            String machine = safe(log.getMachine()).trim();
            if (machine.isEmpty()) continue;
            List<OrderRef> refs = readOrders(log);
            for (OrderRef ref : refs) {
                WorkOrder wo = !ref.pg.isEmpty() ? byPg.get(ref.pg) : null;
                if (wo == null && !ref.woNo.isEmpty()) wo = byWo.get(ref.woNo);
                if (wo == null) continue;
                String product = safe(wo.getName()).trim();
                if (product.isEmpty()) continue;
                String material = !safe(wo.getFeedMaterial()).isBlank() ? safe(wo.getFeedMaterial()).trim() : safe(wo.getMaterial()).trim();
                String key = machine + "|" + product + "|" + material;
                Group g = groups.computeIfAbsent(key, k -> new Group(machine, product, material));
                g.orders.putIfAbsent(orderKey(wo), wo);
                if (!safe(log.getState()).isBlank()) g.state = log.getState().trim();
                if (!safe(log.getOperator()).isBlank()) g.operators.add(log.getOperator().trim());
            }
        }
        if (groups.isEmpty()) return null;

        ProductionReport latest = reportMapper.selectOne(Wrappers.<ProductionReport>lambdaQuery()
                .eq(ProductionReport::getReportDate, date).orderByDesc(ProductionReport::getVersion).last("LIMIT 1"));
        ProductionReport previous = reportMapper.selectOne(Wrappers.<ProductionReport>lambdaQuery()
                .lt(ProductionReport::getReportDate, date)
                .orderByDesc(ProductionReport::getReportDate).orderByDesc(ProductionReport::getVersion).last("LIMIT 1"));
        Map<String, JsonNode> latestByKey = rowsByKey(latest);
        Map<String, JsonNode> previousByKey = rowsByKey(previous);

        ArrayNode rows = objectMapper.createArrayNode();
        Set<String> usedIds = new HashSet<>();
        int dayNo = date.getDayOfMonth();
        String dayKey = String.valueOf(dayNo);
        for (Group g : groups.values()) {
            String key = g.machine + "|" + g.product + "|" + g.material;
            JsonNode old = latestByKey.get(key);
            JsonNode prev = previousByKey.get(key);
            JsonNode base = old != null ? old : prev;
            ObjectNode row = objectMapper.createObjectNode();
            String id = old == null ? "" : text(old, "id");
            if (id.isBlank() || usedIds.contains(id)) {
                id = "rep_wl_" + date + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            }
            usedIds.add(id);
            row.put("id", id);
            row.put("machine", g.machine);
            row.put("state", !g.state.isBlank() ? g.state : (old != null ? text(old, "state") : "生产"));

            String mpKey = machineNorm(g.machine) + "|" + productNorm(g.product);
            Set<String> ops = new LinkedHashSet<>(g.operators);
            ops.addAll(operatorsByMachineProduct.getOrDefault(mpKey, Set.of()));
            if (ops.isEmpty() && old != null) {
                for (String op : text(old, "operator").split("、")) if (!op.isBlank()) ops.add(op.trim());
            }
            row.put("operator", String.join("、", ops));
            row.put("material", g.material);
            row.put("product", g.product);

            ObjectNode daily = buildDaily(date, base);
            Double dayQty = qtyByMachineProduct.get(mpKey) == null ? null : qtyByMachineProduct.get(mpKey).doubleValue();
            if (dayQty == null && base != null && base.path("daily").path(dayKey).isNumber()) {
                dayQty = base.path("daily").path(dayKey).asDouble();
            }
            if (dayQty == null) dayQty = 0d;
            daily.put(dayKey, dayQty);
            row.set("daily", daily);
            row.put("today", dayQty);

            Set<String> shifts = new LinkedHashSet<>(shiftsByMachineProduct.getOrDefault(mpKey, Set.of()));
            if (shifts.isEmpty() && base != null && !text(base, "shift").isBlank()) shifts.add(text(base, "shift").trim());
            if (shifts.isEmpty()) shifts.add("白班");
            row.put("shift", String.join("/", shifts));

            if (base != null && base.hasNonNull("productCumQty")) row.set("productCumQty", base.get("productCumQty"));

            ArrayNode orders = objectMapper.createArrayNode();
            for (WorkOrder wo : g.orders.values()) {
                double qty = wo.getReqQty() == null ? 0d : wo.getReqQty().doubleValue();
                if (qty <= 0) continue;
                LocalDate od = wo.getOrderDate();
                String woNo = safe(wo.getOrderNo());
                String pgNo = safe(wo.getHubPgNo());
                ObjectNode o = objectMapper.createObjectNode();
                o.put("key", (od == null ? "" : od.toString()) + "|" + woNo + "|" + g.product + "|" + g.material + "|" + pgNo);
                o.put("date", od == null ? "" : od.format(DateTimeFormatter.ofPattern("MM/dd")));
                o.put("sortDate", od == null ? "9999-12-31" : od.toString());
                o.put("qty", qty);
                o.put("remain", qty);
                o.put("woNo", woNo);
                o.put("hubPgNo", pgNo);
                o.put("name", g.product);
                o.put("material", g.material);
                o.put("planDate", date.toString());
                orders.add(o);
            }
            row.set("orders", orders);
            ArrayNode completedKeys = objectMapper.createArrayNode();
            if (base != null && base.path("completedKeys").isArray()) {
                for (JsonNode k : base.get("completedKeys")) completedKeys.add(k.asText());
            }
            row.set("completedKeys", completedKeys);
            row.put("completedQty", base == null ? 0d : base.path("completedQty").asDouble(0));
            rows.add(row);
        }

        reportBuilderService.normalizeGrouping(rows);
        reportBuilderService.rebalanceRows(date, rows);
        String json;
        try {
            json = objectMapper.writeValueAsString(rows);
        } catch (Exception e) {
            throw new IllegalStateException("生成生产报表失败：" + e.getMessage(), e);
        }
        if (latest != null && "草稿".equals(latest.getStatus())) {
            latest.setReportRows(json);
            reportMapper.updateById(latest);
            return reportMapper.selectById(latest.getId());
        }
        int version = latest == null ? 1 : latest.getVersion() + 1;
        ProductionReport report = new ProductionReport();
        report.setReportDate(date);
        report.setVersion(version);
        report.setStatus("草稿");
        report.setReportRows(json);
        reportMapper.insert(report);
        return reportMapper.selectById(report.getId());
    }

    private String orderKey(WorkOrder wo) {
        String pg = safe(wo.getHubPgNo()).trim();
        return !pg.isEmpty() ? "pg:" + pg : "wo:" + safe(wo.getOrderNo()).trim();
    }

    private List<OrderRef> readOrders(WorkLog log) {
        List<OrderRef> refs = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        String json = log.getExtraOrders();
        if (json != null && !json.isBlank()) {
            try {
                JsonNode arr = objectMapper.readTree(json);
                if (arr != null && arr.isArray()) {
                    for (JsonNode n : arr) {
                        String wo = safe(n.path("woNo").asText("")).trim();
                        String pg = safe(n.path("hubPgNo").asText("")).trim();
                        if (wo.isEmpty() && pg.isEmpty()) continue;
                        String key = pg + "|" + wo;
                        if (seen.add(key)) refs.add(new OrderRef(wo, pg));
                    }
                }
            } catch (Exception ignored) { }
        }
        if (refs.isEmpty() && log.getWoNo() != null && !log.getWoNo().isBlank()) {
            refs.add(new OrderRef(log.getWoNo().trim(), ""));
        }
        return refs;
    }

    private Map<String, JsonNode> rowsByKey(ProductionReport report) {
        Map<String, JsonNode> map = new LinkedHashMap<>();
        if (report == null || report.getReportRows() == null || report.getReportRows().isBlank()) return map;
        try {
            JsonNode arr = objectMapper.readTree(report.getReportRows());
            if (arr != null && arr.isArray()) {
                for (JsonNode row : arr) {
                    map.putIfAbsent(safe(row.path("machine").asText("")).trim() + "|"
                            + safe(row.path("product").asText("")).trim() + "|"
                            + safe(row.path("material").asText("")).trim(), row);
                }
            }
        } catch (Exception ignored) { }
        return map;
    }

    private ObjectNode buildDaily(LocalDate date, JsonNode old) {
        ObjectNode daily = objectMapper.createObjectNode();
        JsonNode oldDaily = old == null ? null : old.get("daily");
        for (int i = 1; i <= 31; i++) {
            String k = String.valueOf(i);
            if (oldDaily != null && oldDaily.has(k) && oldDaily.get(k).isNumber()) {
                daily.put(k, oldDaily.get(k).asDouble());
            } else if (oldDaily != null && oldDaily.has(k) && oldDaily.get(k).isNull()) {
                daily.putNull(k);
            } else if (i == date.getDayOfMonth()) {
                daily.put(k, 0);
            } else {
                daily.putNull(k);
            }
        }
        return daily;
    }

    private String machineNorm(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", "").replace("#", "号机").toLowerCase(Locale.ROOT);
        t = t.replace("一号机", "1号机").replace("二号机", "2号机").replace("三号机", "3号机")
                .replace("四号机", "4号机").replace("五号机", "5号机").replace("六号机", "6号机")
                .replace("七号机", "7号机").replace("八号机", "8号机").replace("九号机", "9号机");
        if (t.endsWith("号机")) return t.substring(0, t.length() - 2);
        if (t.endsWith("号")) return t.substring(0, t.length() - 1);
        return t;
    }

    private String productNorm(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    private String safe(String s) {
        return s == null ? "" : s;
    }

    private String text(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) return "";
        return node.get(field).asText("");
    }

    private static class OrderRef {
        final String woNo;
        final String pg;
        OrderRef(String woNo, String pg) {
            this.woNo = woNo == null ? "" : woNo;
            this.pg = pg == null ? "" : pg;
        }
    }

    private static class Group {
        final String machine;
        final String product;
        final String material;
        String state = "";
        final Set<String> operators = new LinkedHashSet<>();
        final Map<String, WorkOrder> orders = new LinkedHashMap<>();
        Group(String machine, String product, String material) {
            this.machine = machine;
            this.product = product;
            this.material = material == null ? "" : material;
        }
    }
}