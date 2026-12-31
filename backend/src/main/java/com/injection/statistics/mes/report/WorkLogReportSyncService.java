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
 * 1）当天报工记录按 机台号 + 派工单号 定位，派工单号关联工单带出产品、用料、固定计划数量和下单日期；
 * 2）同一机台 + 同一产品 + 同一用料归纳为一行（可包含多个派工单），不同产品或不同用料分行；
 * 3）跨日规则：
 *    - 次日同机台有新派工单 -> 用新报工更新该机台行，不再带入前一日旧行；
 *    - 次日没有该机台报工记录 -> 前一日该机台未完工行原样自动带入；
 *    - 次日同一派工单换到别的机台生产 -> 把前一日该派工单行除机台号、状态外的信息带入新机台行。
 */
@Service
@RequiredArgsConstructor
public class WorkLogReportSyncService {
    private final WorkLogMapper workLogMapper;
    private final WorkOrderMapper workOrderMapper;
    private final EmployeeInjectionReportMapper employeeReportMapper;
    private final ProductionReportMapper reportMapper;
    private final ReportBuilderService reportBuilderService;
    private final CarryForwardService carryForwardService;
    private final ObjectMapper objectMapper;

    @Transactional
    public ProductionReport syncDate(LocalDate date) {
        if (date == null) return null;
        List<WorkLog> logs = workLogMapper.selectList(Wrappers.<WorkLog>lambdaQuery()
                .eq(WorkLog::getLogDate, date)
                .orderByAsc(WorkLog::getSortOrder).orderByAsc(WorkLog::getId));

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

        // 按 机台 + 产品 + 用料 归组当天报工
        Map<String, Group> groups = new LinkedHashMap<>();
        Set<String> todayMachines = new HashSet<>();
        Map<String, Group> groupByOrderKey = new HashMap<>();
        for (WorkLog log : logs) {
            String machine = safe(log.getMachine()).trim();
            if (machine.isEmpty()) continue;
            todayMachines.add(machineNorm(machine));
            for (OrderRef ref : readOrders(log)) {
                WorkOrder wo = !ref.pg.isEmpty() ? byPg.get(ref.pg) : null;
                if (wo == null && !ref.woNo.isEmpty()) wo = byWo.get(ref.woNo);
                if (wo == null) continue;
                String product = safe(wo.getName()).trim();
                if (product.isEmpty()) continue;
                String material = !safe(wo.getFeedMaterial()).isBlank() ? safe(wo.getFeedMaterial()).trim() : safe(wo.getMaterial()).trim();
                String key = machine + "|" + product + "|" + material;
                Group g = groups.computeIfAbsent(key, k -> new Group(machine, product, material));
                String oKey = orderKey(wo);
                g.orders.putIfAbsent(oKey, wo);
                if (ref.planQty != null && ref.planQty >= 0) g.planQtyByOrder.put(oKey, ref.planQty);
                groupByOrderKey.putIfAbsent(oKey, g);
                if (!safe(log.getState()).isBlank()) g.state = log.getState().trim();
                if (!safe(log.getOperator()).isBlank()) g.operators.add(log.getOperator().trim());
            }
        }

        ProductionReport previous = reportMapper.selectOne(Wrappers.<ProductionReport>lambdaQuery()
                .lt(ProductionReport::getReportDate, date)
                .orderByDesc(ProductionReport::getReportDate).orderByDesc(ProductionReport::getVersion).last("LIMIT 1"));
        Map<String, JsonNode> previousByKey = rowsByKey(previous);
        // 同一派工单从前一日某机台换到今日另一机台：记录要继承的前一日行
        Map<String, ObjectNode> movedBaseByGroup = new HashMap<>();
        List<ObjectNode> carriedRows = new ArrayList<>();
        if (previous != null && previous.getReportRows() != null && !previous.getReportRows().isBlank()) {
            try {
                JsonNode prevArr = objectMapper.readTree(previous.getReportRows());
                if (prevArr != null && prevArr.isArray()) {
                    for (JsonNode node : prevArr) {
                        if (node == null || !node.isObject()) continue;
                        ObjectNode prevRow = ((ObjectNode) node).deepCopy();
                        ArrayNode active = carryForwardService.activeUnfinishedOrders(prevRow);
                        if (active == null || active.isEmpty()) continue;
                        String prevMachineNorm = machineNorm(text(prevRow, "machine"));

                        // 规则3：前一日派工单今天换到另一台机台生产 -> 带入新机台行（除机台号、状态外）
                        Group movedTarget = null;
                        for (JsonNode o : active) {
                            String ok = orderKeyFromJson(o);
                            if (ok.isEmpty()) continue;
                            Group candidate = groupByOrderKey.get(ok);
                            if (candidate != null && !candidate.machineNorm.equals(prevMachineNorm)) {
                                movedTarget = candidate;
                                break;
                            }
                        }
                        if (movedTarget != null) {
                            movedBaseByGroup.putIfAbsent(movedTarget.key(), prevRow);
                            continue;
                        }
                        // 规则1：今日同机台已有报工（新派工单 xx） -> 不再带入前一日旧行
                        if (todayMachines.contains(prevMachineNorm)) continue;
                        // 规则2：今日没有该机台报工 -> 前一日该机台未完工行自动带入今日
                        carriedRows.add(prevRow);
                    }
                }
            } catch (Exception ignored) { }
        }

        ProductionReport latest = reportMapper.selectOne(Wrappers.<ProductionReport>lambdaQuery()
                .eq(ProductionReport::getReportDate, date).orderByDesc(ProductionReport::getVersion).last("LIMIT 1"));
        Map<String, JsonNode> latestByKey = rowsByKey(latest);
        if (groups.isEmpty() && carriedRows.isEmpty()) return null;

        ArrayNode rows = objectMapper.createArrayNode();
        Set<String> usedIds = new HashSet<>();
        Set<String> usedKeys = new HashSet<>();
        String dayKey = String.valueOf(date.getDayOfMonth());
        for (Group g : groups.values()) {
            String key = g.machine + "|" + g.product + "|" + g.material;
            JsonNode old = latestByKey.get(key);
            JsonNode prev = previousByKey.get(key);
            ObjectNode movedBase = movedBaseByGroup.get(key);
            JsonNode base = movedBase != null ? movedBase : (old != null ? old : prev);
            ObjectNode row;
            if (movedBase != null) {
                // 规则3：复制前一日派工单所有信息，仅替换机台号和状态
                row = movedBase.deepCopy();
            } else {
                row = objectMapper.createObjectNode();
            }
            String id = old == null ? "" : text(old, "id");
            if (movedBase != null && !text(movedBase, "id").isBlank()) id = text(movedBase, "id");
            if (id.isBlank() || usedIds.contains(id)) {
                id = "rep_wl_" + date + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            }
            usedIds.add(id);
            row.put("id", id);
            row.put("machine", g.machine);
            row.put("state", !g.state.isBlank() ? g.state : (movedBase != null ? "" : (old != null ? text(old, "state") : "生产")));

            String mpKey = machineNorm(g.machine) + "|" + productNorm(g.product);
            ObjectNode daily = buildDaily(date, base);
            Double dayQty = qtyByMachineProduct.get(mpKey) == null ? null : qtyByMachineProduct.get(mpKey).doubleValue();
            if (dayQty == null && base != null && base.path("daily").path(dayKey).isNumber()) {
                dayQty = base.path("daily").path(dayKey).asDouble();
            }
            if (dayQty == null) dayQty = 0d;
            daily.put(dayKey, dayQty);
            row.set("daily", daily);
            row.put("today", dayQty);

            if (movedBase == null) {
                Set<String> ops = new LinkedHashSet<>(g.operators);
                ops.addAll(operatorsByMachineProduct.getOrDefault(mpKey, Set.of()));
                if (ops.isEmpty() && old != null) {
                    for (String op : text(old, "operator").split("、")) if (!op.isBlank()) ops.add(op.trim());
                }
                row.put("operator", String.join("、", ops));
                row.put("material", g.material);
                row.put("product", g.product);
                Set<String> shifts = new LinkedHashSet<>(shiftsByMachineProduct.getOrDefault(mpKey, Set.of()));
                if (shifts.isEmpty() && base != null && !text(base, "shift").isBlank()) shifts.add(text(base, "shift").trim());
                if (shifts.isEmpty()) shifts.add("白班");
                row.put("shift", String.join("/", shifts));
                if (base != null && base.hasNonNull("productCumQty")) row.set("productCumQty", base.get("productCumQty"));
            } else {
                // 除机台号、状态外全部沿用前一日行；若前一日备注字段缺失则补齐
                if (!row.hasNonNull("material")) row.put("material", g.material);
                if (!row.hasNonNull("product")) row.put("product", g.product);
            }
            // 产品规格：取派工单上的产品规格（工单 model 由 hub-dispatch 的 kd_material_spec 同步）
            String groupSpec = "";
            for (WorkOrder wo : g.orders.values()) {
                String s = safe(wo.getModel()).trim();
                if (!s.isEmpty()) { groupSpec = s; break; }
            }
            if (!groupSpec.isEmpty()) row.put("spec", groupSpec);
            else if (!row.hasNonNull("spec")) row.put("spec", "");
            String groupMaterialCode = "";
            for (WorkOrder wo : g.orders.values()) {
                String c = safe(wo.getMaterial()).trim();
                if (!c.isEmpty()) { groupMaterialCode = c; break; }
            }
            if (!groupMaterialCode.isEmpty()) row.put("materialCode", groupMaterialCode);
            else if (!row.hasNonNull("materialCode")) row.put("materialCode", "");

            // 合并派工单：规则3保留前一日派工单，同时补充今日新增的其他派工单
            ArrayNode orders = row.has("orders") && row.get("orders").isArray()
                    ? (ArrayNode) row.get("orders") : objectMapper.createArrayNode();
            Set<String> seenKeys = new LinkedHashSet<>();
            for (JsonNode o : orders) seenKeys.add(orderKeyFromJson(o));
            for (Map.Entry<String, WorkOrder> oe : g.orders.entrySet()) {
                WorkOrder wo = oe.getValue();
                String ok = oe.getKey();
                Double overrideQty = g.planQtyByOrder.get(ok);
                double qty = overrideQty != null ? overrideQty
                        : (wo.getReqQty() == null ? 0d : wo.getReqQty().doubleValue());
                if (overrideQty == null && qty <= 0) continue;
                if (qty < 0) continue;
                if (!seenKeys.add(ok)) continue;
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
            if (!row.has("completedKeys")) row.set("completedKeys", objectMapper.createArrayNode());
            if (!row.has("completedQty")) row.put("completedQty", 0d);
            rows.add(row);
            usedKeys.add(key);
        }

        // 规则2：前一日未完工且今日该机台无报工记录的行，原样自动带入今日（保留历史日产量，今日产量为0）
        for (ObjectNode prevRow : carriedRows) {
            String key = text(prevRow, "machine").trim() + "|" + text(prevRow, "product").trim() + "|" + text(prevRow, "material").trim();
            if (usedKeys.contains(key)) continue;
            ObjectNode row = prevRow.deepCopy();
            String id = text(row, "id");
            if (id.isBlank() || usedIds.contains(id)) id = "rep_carry_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            row.put("id", id);
            usedIds.add(id);
            ObjectNode daily = buildDaily(date, row);
            daily.put(dayKey, 0);
            row.set("daily", daily);
            row.put("today", 0);
            row.put("carriedFrom", previous == null ? "" : previous.getReportDate().toString());
            rows.add(row);
            usedKeys.add(key);
        }

        reportBuilderService.enrichMaterialCodes(rows);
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
        return "k:" + (!pg.isEmpty() ? pg : safe(wo.getOrderNo()).trim());
    }

    private String orderKeyFromJson(JsonNode o) {
        if (o == null) return "";
        String pg = safe(o.path("hubPgNo").asText("")).trim();
        String wo = safe(o.path("woNo").asText("")).trim();
        String k = !pg.isEmpty() ? pg : wo;
        return k.isEmpty() ? "" : "k:" + k;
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
                        Double planQty = null;
                        JsonNode pq = n.get("planQty");
                        if (pq != null && pq.isNumber()) planQty = pq.asDouble();
                        if (seen.add(key)) refs.add(new OrderRef(wo, pg, planQty));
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
        final Double planQty;
        OrderRef(String woNo, String pg) {
            this(woNo, pg, null);
        }
        OrderRef(String woNo, String pg, Double planQty) {
            this.woNo = woNo == null ? "" : woNo;
            this.pg = pg == null ? "" : pg;
            this.planQty = planQty;
        }
    }

    private static class Group {
        final String machine;
        final String product;
        final String material;
        final String machineNorm;
        String state = "";
        final Set<String> operators = new LinkedHashSet<>();
        final Map<String, WorkOrder> orders = new LinkedHashMap<>();
        final Map<String, Double> planQtyByOrder = new HashMap<>();
        Group(String machine, String product, String material) {
            this.machine = machine;
            this.product = product;
            this.material = material == null ? "" : material;
            this.machineNorm = machine == null ? "" : machine.replaceAll("\\s+", "").toLowerCase(Locale.ROOT)
                    .replace("#", "号机").replaceAll("号机$", "");
        }
        String key() {
            return machine + "|" + product + "|" + material;
        }
    }
}