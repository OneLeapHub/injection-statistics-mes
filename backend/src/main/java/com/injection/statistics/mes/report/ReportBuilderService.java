package com.injection.statistics.mes.report;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.injection.statistics.mes.common.BusinessDate;
import com.injection.statistics.mes.order.WorkOrder;
import com.injection.statistics.mes.order.WorkOrderMapper;
import com.injection.statistics.mes.plan.PlanItem;
import com.injection.statistics.mes.plan.PlanItemMapper;
import com.injection.statistics.mes.plan.PlanWorkOrderSyncService;
import com.injection.statistics.mes.plan.ProductionPlan;
import com.injection.statistics.mes.plan.ProductionPlanMapper;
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
 * 根据当日已发布生产计划 + 报工记录生成/刷新生产报表草稿。
 * 已存在的草稿会保留人工录入的 today/daily 数据，只同步机台、作业者、状态等基础信息。
 *
 * 生产报表「下单日期」为累积列表：同一机台+产品可累计多张下单，按日期先后依次抵扣生产数量；
 * 某张下单差额 = 0 时自动完工，并从下单日期中移除该日期。
 */
@Service
@RequiredArgsConstructor
public class ReportBuilderService {
    private final ProductionPlanMapper planMapper;
    private final PlanItemMapper planItemMapper;
    private final WorkLogMapper workLogMapper;
    private final ProductionReportMapper reportMapper;
    private final ObjectMapper objectMapper;
    private final WorkOrderMapper workOrderMapper;
    private final PlanWorkOrderSyncService planWorkOrderSyncService;
    private final CarryForwardService carryForwardService;

    /**
     * 定时任务调用：自动补齐昨天、今天已发布计划对应的生产报表草稿。
     */
    @Transactional
    public int autoGenerateRecent() {
        LocalDate today = BusinessDate.todayDate();
        List<ProductionPlan> plans = planMapper.selectList(Wrappers.<ProductionPlan>lambdaQuery()
                .ge(ProductionPlan::getPlanDate, today.minusDays(1))
                .le(ProductionPlan::getPlanDate, today));
        int generated = 0;
        for (ProductionPlan plan : plans) {
            if (plan.getPlanDate() == null) continue;
            ProductionReport latest = reportMapper.selectOne(Wrappers.<ProductionReport>lambdaQuery()
                    .eq(ProductionReport::getReportDate, plan.getPlanDate())
                    .orderByDesc(ProductionReport::getVersion).last("LIMIT 1"));
            if (latest != null && !"草稿".equals(latest.getStatus())) continue;
            if (generateDraft(plan.getPlanDate()) != null) generated++;
        }
        return generated;
    }

    /**
     * 生成或刷新指定日期的生产报表草稿。
     * 当日没有已发布生产计划明细时返回 null。
     */
    @Transactional
    public ProductionReport generateDraft(LocalDate date) {
        ProductionPlan plan = planMapper.selectOne(Wrappers.<ProductionPlan>lambdaQuery()
                .eq(ProductionPlan::getPlanDate, date).last("LIMIT 1"));
        if (plan == null) return null;
        List<PlanItem> items = planItemMapper.selectList(Wrappers.<PlanItem>lambdaQuery()
                .eq(PlanItem::getPlanId, plan.getId())
                .orderByAsc(PlanItem::getSortOrder).orderByAsc(PlanItem::getId));
        if (items == null || items.isEmpty()) return null;

        // 只有已确认开工的报工记录才回填到生产报表（作业者/机台状态）
        List<WorkLog> logs = workLogMapper.selectList(Wrappers.<WorkLog>lambdaQuery()
                .eq(WorkLog::getLogDate, date)
                .eq(WorkLog::getStarted, 1)
                .orderByAsc(WorkLog::getSortOrder).orderByAsc(WorkLog::getId));

        Map<String, WorkLog> logByMachine = new HashMap<>();
        Map<String, WorkLog> logByWo = new HashMap<>();
        for (WorkLog log : logs) {
            if (log.getMachine() != null && !log.getMachine().isBlank()) {
                logByMachine.putIfAbsent(log.getMachine().trim(), log);
            }
            if (log.getWoNo() != null && !log.getWoNo().isBlank()) {
                logByWo.putIfAbsent(log.getWoNo().trim(), log);
            }
        }

        ProductionReport latest = reportMapper.selectOne(Wrappers.<ProductionReport>lambdaQuery()
                .eq(ProductionReport::getReportDate, date)
                .orderByDesc(ProductionReport::getVersion).last("LIMIT 1"));
        Map<String, JsonNode> existingByKey = rowsByKey(latest);
        ProductionReport previous = reportMapper.selectOne(Wrappers.<ProductionReport>lambdaQuery()
                .lt(ProductionReport::getReportDate, date)
                .orderByDesc(ProductionReport::getReportDate).orderByDesc(ProductionReport::getVersion).last("LIMIT 1"));
        Map<String, JsonNode> previousByKey = rowsByKey(previous);
        // 兼容旧报表：旧数据的「用料」存的是工单物料编码，现在统一成工单管理里的派工单用料明细，
        // 生成/刷新时用旧编码找到旧行，把日产量、累计和下单历史平滑继承过来，避免拆成两行。
        Map<String, String> legacyCodeByFeed = new HashMap<>();
        Map<String, WorkOrder> woByNo = new HashMap<>();
        Map<String, WorkOrder> woByPg = new HashMap<>();
        for (WorkOrder w : workOrderMapper.selectList(null)) {
            String feed = safe(w.getFeedMaterial()).trim();
            String code = safe(w.getMaterial()).trim();
            if (!feed.isEmpty() && !code.isEmpty() && !feed.equals(code)) legacyCodeByFeed.putIfAbsent(feed, code);
            String no = safe(w.getOrderNo()).trim();
            if (!no.isEmpty()) woByNo.putIfAbsent(no, w);
            String pg = safe(w.getHubPgNo()).trim();
            if (!pg.isEmpty()) woByPg.putIfAbsent(pg, w);
        }

        ArrayNode rows = objectMapper.createArrayNode();
        Set<String> usedIds = new HashSet<>();
        // 同一机台 + 同一产品 + 同一用料归纳为一行（可包含多个下单日期/多个派工单）；不同产品或不同用料分行
        Map<String, List<PlanItem>> groupedItems = new LinkedHashMap<>();
        for (PlanItem item : items) {
            String machine = safe(item.getMachine()).trim();
            String product = safe(item.getName()).trim();
            String material = safe(item.getMaterial()).trim();
            groupedItems.computeIfAbsent(rowKey(machine, product, material), k -> new ArrayList<>()).add(item);
        }
        for (Map.Entry<String, List<PlanItem>> entry : groupedItems.entrySet()) {
            List<PlanItem> groupItems = entry.getValue();
            if (groupItems.isEmpty()) continue;
            PlanItem first = groupItems.get(0);
            String machine = safe(first.getMachine()).trim();
            String product = safe(first.getName()).trim();
            String material = safe(first.getMaterial()).trim();
            String key = entry.getKey();
            JsonNode old = existingByKey.get(key);
            JsonNode prev = previousByKey.get(key);
            String legacyCode = legacyCodeByFeed.get(material);
            if (old == null && legacyCode != null) old = existingByKey.get(rowKey(machine, product, legacyCode));
            if (prev == null && legacyCode != null) prev = previousByKey.get(rowKey(machine, product, legacyCode));
            JsonNode base = old != null ? old : prev;
            WorkLog log = null;
            for (PlanItem it : groupItems) {
                log = logByWo.get(safe(it.getWoNo()).trim());
                if (log != null) break;
            }
            if (log == null) log = logByMachine.get(machine);

            ObjectNode row = objectMapper.createObjectNode();
            String id = old != null ? text(old, "id") : "";
            if (id.isBlank() || usedIds.contains(id)) {
                String firstRowId = first.getRowId() != null && !first.getRowId().isBlank()
                        ? first.getRowId() : "rep_" + (first.getId() == null ? UUID.randomUUID().toString().substring(0, 8) : first.getId());
                id = firstRowId;
                if (usedIds.contains(id)) id = id + "_" + UUID.randomUUID().toString().substring(0, 4);
            }
            usedIds.add(id);
            row.put("id", id);
            row.put("machine", machine);
            String state = log != null && !safe(log.getState()).isBlank() ? safe(log.getState()) : safe(first.getMachineState());
            row.put("state", state);
            String operator = log != null ? safe(log.getOperator()) : "";
            if (operator.isBlank() && old != null) operator = text(old, "operator");
            row.put("operator", operator);
            row.put("material", material);
            row.put("product", product);

            // 产品规格：取派工单上的产品规格（同步派工单时落在工单 model，计划明细 spec 同源）
            String spec = "";
            for (PlanItem it : groupItems) {
                String s = safe(it.getSpec()).trim();
                if (!s.isEmpty()) { spec = s; break; }
            }
            if (spec.isEmpty()) {
                for (PlanItem it : groupItems) {
                    WorkOrder w = woByPg.get(safe(it.getHubPgNo()).trim());
                    if (w == null) w = woByNo.get(safe(it.getWoNo()).trim());
                    String s = w == null ? "" : safe(w.getModel()).trim();
                    if (!s.isEmpty()) { spec = s; break; }
                }
            }
            row.put("spec", spec);

            ObjectNode daily = buildDaily(date, base);
            row.set("daily", daily);
            int day = date.getDayOfMonth();
            double today = 0;
            if (old != null && old.has("today") && old.get("today").isNumber()) {
                today = old.get("today").asDouble();
            } else if (daily.has(String.valueOf(day)) && daily.get(String.valueOf(day)).isNumber()) {
                today = daily.get(String.valueOf(day)).asDouble();
            }
            row.put("today", today);
            String shift = old != null && !text(old, "shift").isBlank() ? text(old, "shift")
                    : (prev != null && !text(prev, "shift").isBlank() ? text(prev, "shift") : "白班");
            row.put("shift", shift);
            if (old != null && old.hasNonNull("productCumQty")) {
                row.set("productCumQty", old.get("productCumQty"));
            } else if (prev != null && prev.hasNonNull("productCumQty")) {
                row.set("productCumQty", prev.get("productCumQty"));
            }

            // 累积下单列表 + 已完成下单键，从上一天/旧版本继承
            ArrayNode orders = objectMapper.createArrayNode();
            Set<String> seenKeys = new HashSet<>();
            JsonNode baseOrders = base == null ? null : base.get("orders");
            if (baseOrders != null && baseOrders.isArray()) {
                orders = baseOrders.deepCopy();
                for (JsonNode o : orders) seenKeys.add(text(o, "key"));
            } else if (base != null && !text(base, "orderDate").isBlank() && num(base, "orderQty") > 0) {
                ObjectNode o = objectMapper.createObjectNode();
                String d = text(base, "orderDate");
                o.put("key", "legacy|" + d + "|" + product + "|" + material);
                o.put("date", d);
                o.put("sortDate", guessDate(d, date));
                o.put("qty", num(base, "orderQty"));
                o.put("remain", num(base, "orderQty"));
                o.put("name", product);
                o.put("material", material);
                orders.add(o);
                seenKeys.add(text(o, "key"));
            }
            Set<String> completedKeys = new LinkedHashSet<>();
            JsonNode baseDone = base == null ? null : base.get("completedKeys");
            if (baseDone != null && baseDone.isArray()) for (JsonNode k : baseDone) completedKeys.add(k.asText());
            double completedQty = base == null ? 0 : num(base, "completedQty");

            // 同一行的多个下单（多个派工单）依次追加，已存在相同工单+产品+用料时不重复追加
            for (PlanItem item : groupItems) {
                LocalDate orderDay = item.getReleaseDate() != null ? item.getReleaseDate() : date;
                String itemPgNo = safe(item.getHubPgNo()).trim();
                String itemWoNo = safe(item.getWoNo()).trim();
                String itemProduct = safe(item.getName()).trim();
                String itemMaterial = safe(item.getMaterial()).trim();
                String orderKey = date + "|" + itemWoNo + "|" + itemProduct + "|" + itemMaterial + "|" + itemPgNo;
                double orderQty = item.getReqQty() != null && item.getReqQty().doubleValue() > 0
                        ? item.getReqQty().doubleValue()
                        : (item.getQty() == null ? 0 : item.getQty().doubleValue());
                boolean activeSameWo = false;
                for (JsonNode o : orders) {
                    if (itemWoNo.equals(text(o, "woNo").trim())
                            && itemProduct.equals(text(o, "name").trim())
                            && itemMaterial.equals(text(o, "material").trim())) {
                        activeSameWo = true;
                        break;
                    }
                }
                if (orderQty > 0 && !activeSameWo && !completedKeys.contains(orderKey) && !seenKeys.contains(orderKey)) {
                    ObjectNode o = objectMapper.createObjectNode();
                    o.put("key", orderKey);
                    o.put("date", orderDay.format(DateTimeFormatter.ofPattern("MM/dd")));
                    o.put("sortDate", orderDay.toString());
                    o.put("qty", orderQty);
                    o.put("remain", orderQty);
                    o.put("woNo", itemWoNo);
                    o.put("hubPgNo", itemPgNo);
                    o.put("name", itemProduct);
                    o.put("material", itemMaterial);
                    o.put("planDate", date.toString());
                    orders.add(o);
                    seenKeys.add(orderKey);
                }
            }

            row.set("orders", orders);
            ArrayNode ck = objectMapper.createArrayNode();
            for (String k : completedKeys) ck.add(k);
            row.set("completedKeys", ck);
            row.put("completedQty", completedQty);
            rebalanceRow(date, row);
            rows.add(row);
        }

        // 前一日未完工且当日生产计划未更新该机台的机台产品行，自动带入当日生产报表并继续向后延续
        for (ObjectNode carried : carryForwardService.findCarryForwardRows(date)) {
            String key = rowKey(text(carried, "machine"), text(carried, "product"), text(carried, "material"));
            if (usedIds.contains("key:" + key)) continue;
            ObjectNode old = existingByKey.get(key) != null && existingByKey.get(key).isObject()
                    ? (ObjectNode) existingByKey.get(key) : null;
            ObjectNode row;
            if (old != null) {
                // 当日已有草稿行（人工维护过日产量/产品累计等），沿用当日行
                row = old.deepCopy();
            } else {
                row = carried;
                ObjectNode daily = buildDaily(date, row);
                row.set("daily", daily);
                int dayNo = date.getDayOfMonth();
                double todayVal = daily.hasNonNull(String.valueOf(dayNo)) && daily.get(String.valueOf(dayNo)).isNumber()
                        ? daily.get(String.valueOf(dayNo)).asDouble() : 0;
                row.put("today", todayVal);
            }
            String id = text(row, "id");
            if (id.isBlank() || usedIds.contains(id)) {
                id = "rep_carry_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
                row.put("id", id);
            }
            usedIds.add(id);
            usedIds.add("key:" + key);
            rebalanceRow(date, row);
            rows.add(row);
        }

        try {
            enrichMaterialCodes(rows);
            normalizeGrouping(rows);
            rebalanceRows(date, rows);
            String json = objectMapper.writeValueAsString(rows);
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
        } catch (Exception e) {
            throw new IllegalStateException("生成生产报表失败：" + e.getMessage(), e);
        }
    }

    private Map<String, JsonNode> rowsByKey(ProductionReport report) {
        Map<String, JsonNode> map = new LinkedHashMap<>();
        if (report == null || report.getReportRows() == null || report.getReportRows().isBlank()) return map;
        try {
            JsonNode arr = objectMapper.readTree(report.getReportRows());
            if (arr != null && arr.isArray()) {
                for (JsonNode row : arr) {
                    map.putIfAbsent(rowKey(text(row, "machine"), text(row, "product"), text(row, "material")), row);
                }
            }
        } catch (Exception ignored) { }
        return map;
    }

    /**
     * 对已保存/发布的报表行执行「下单日期累计 + 先旧后新抵扣 + 差额=0自动完工并删除下单日期」。
     */
    public void rebalanceRows(LocalDate date, ArrayNode rows) {
        if (rows == null) return;
        for (JsonNode row : rows) {
            if (row != null && row.isObject()) rebalanceRow(date, (ObjectNode) row);
        }
    }

    private void rebalanceRow(LocalDate date, ObjectNode row) {
        ArrayNode orders = row.has("orders") && row.get("orders").isArray()
                ? (ArrayNode) row.get("orders") : objectMapper.createArrayNode();
        if (!row.has("orders")) {
            // 兼容旧数据：把单个下单日期 + 数量升级成下单列表
            String od = text(row, "orderDate");
            double oq = num(row, "orderQty");
            if (!od.isBlank() && oq > 0) {
                ObjectNode o = objectMapper.createObjectNode();
                o.put("key", "legacy|" + od + "|" + text(row, "product"));
                o.put("date", od);
                o.put("sortDate", guessDate(od, date));
                o.put("qty", oq);
                o.put("remain", oq);
                orders.add(o);
            }
        }
        Set<String> completedKeys = new LinkedHashSet<>();
        JsonNode ckNode = row.get("completedKeys");
        if (ckNode != null && ckNode.isArray()) for (JsonNode k : ckNode) completedKeys.add(k.asText());
        double completedQty = num(row, "completedQty");

        // 累计生产数量 = 1 日至报表日 daily 之和（当日缺失时回退 today）
        double produced = 0;
        int day = date.getDayOfMonth();
        JsonNode daily = row.get("daily");
        for (int i = 1; i <= day; i++) {
            String k = String.valueOf(i);
            if (daily != null && daily.hasNonNull(k) && daily.get(k).isNumber()) {
                produced += daily.get(k).asDouble();
            } else if (i == day && row.hasNonNull("today") && row.get("today").isNumber()) {
                produced += row.get("today").asDouble();
            }
        }
        double available = Math.max(0, produced - completedQty);

        List<JsonNode> sorted = new ArrayList<>();
        for (JsonNode o : orders) if (o != null && o.isObject()) sorted.add(o);
        sorted.sort(Comparator.comparing(o -> text(o, "sortDate")));

        ArrayNode remainOrders = objectMapper.createArrayNode();
        List<String> dates = new ArrayList<>();
        double remainTotal = 0;
        for (JsonNode oNode : sorted) {
            ObjectNode o = (ObjectNode) oNode;
            double qty = num(o, "qty");
            String oKey = text(o, "key");
            if (qty <= 0) continue;
            if (completedKeys.contains(oKey)) continue;
            if (available >= qty) {
                // 这张下单已填满 -> 自动完工并从下单日期中移除
                available -= qty;
                completedQty += qty;
                completedKeys.add(oKey);
                autoComplete(date, o);
                continue;
            }
            double rem = qty - available;
            available = 0;
            o.put("remain", rem);
            remainOrders.add(o);
            remainTotal += rem;
            String d = text(o, "date");
            if (!d.isBlank() && !dates.contains(d)) dates.add(d);
        }
        row.set("orders", remainOrders);
        ArrayNode ck = objectMapper.createArrayNode();
        for (String k : completedKeys) ck.add(k);
        row.set("completedKeys", ck);
        row.put("completedQty", round(completedQty));
        ArrayNode datesNode = objectMapper.createArrayNode();
        for (String d : dates) datesNode.add(d);
        row.set("orderDates", datesNode);
        row.put("orderDate", String.join("、", dates));
        row.put("orderQty", round(remainTotal));
    }

    private void autoComplete(LocalDate date, JsonNode order) {
        String woNo = text(order, "woNo");
        if (woNo.isBlank()) return;
        String name = text(order, "name");
        var query = Wrappers.<WorkOrder>lambdaQuery().eq(WorkOrder::getOrderNo, woNo);
        if (!name.isBlank()) query.eq(WorkOrder::getName, name);
        query.last("LIMIT 1");
        WorkOrder wo = workOrderMapper.selectOne(query);
        if (wo == null) return;
        if ("已完工".equals(wo.getStatus())) return;
        wo.setStatus("已完工");
        if (wo.getFinishDate() == null) wo.setFinishDate(date);
        if (wo.getStartDate() == null) wo.setStartDate(date);
        if (wo.getDoneQty() == null || wo.getDoneQty().compareTo(BigDecimal.ZERO) == 0) {
            wo.setDoneQty(wo.getReqQty());
        }
        workOrderMapper.updateById(wo);
        planWorkOrderSyncService.syncOne(wo);
    }

    public int countRows(ProductionReport report) {
        if (report == null || report.getReportRows() == null || report.getReportRows().isBlank()) return 0;
        try {
            JsonNode rows = objectMapper.readTree(report.getReportRows());
            return rows != null && rows.isArray() ? rows.size() : 0;
        } catch (Exception e) {
            return 0;
        }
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

    private double number(BigDecimal v) {
        return v == null ? 0 : v.doubleValue();
    }

    private double num(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) return 0;
        JsonNode v = node.get(field);
        if (v.isNumber()) return v.asDouble();
        try { return Double.parseDouble(v.asText()); } catch (Exception e) { return 0; }
    }

    private double round(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private String guessDate(String mmdd, LocalDate ref) {
        try {
            String[] p = mmdd.trim().split("[/\\-]");
            int m = Integer.parseInt(p[0]);
            int d = Integer.parseInt(p[1]);
            if (p.length >= 3) return String.format("%04d-%02d-%02d", Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]));
            int y = ref.getYear();
            if (m > ref.getMonthValue() + 1) y -= 1;
            return String.format("%04d-%02d-%02d", y, m, d);
        } catch (Exception e) {
            return ref.toString();
        }
    }

    private String rowKey(String machine, String product, String material) {
        return safe(machine).trim() + "|" + safe(product).trim() + "|" + safe(material).trim();
    }

    /**
     * 生产报表行的隐藏「物料编码」列：用于注塑车间工作明细回写生产报表时按 机台号 + 物料编码 校验。
     * 物料编码取当前派工单（hub-dispatch）的 kd_material_code，前端不展示。
     * 同一工单号(MO)下可能有多条派工单明细（不同产品），按派工单号优先、工单号+产品名称/用料兜底区分。
     */
    public void enrichMaterialCodes(ArrayNode rows) {
        if (rows == null || rows.isEmpty()) return;
        List<WorkOrder> allOrders = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                .orderByAsc(WorkOrder::getOrderDate).orderByAsc(WorkOrder::getId));
        if (allOrders == null || allOrders.isEmpty()) return;
        List<WorkOrder> dispatchOrders = new ArrayList<>();
        for (WorkOrder wo : allOrders) {
            if (safe(wo.getMaterial()).trim().isEmpty()) continue;
            if (!safe(wo.getHubPgNo()).trim().isEmpty() || "HUB_DISPATCH".equalsIgnoreCase(safe(wo.getSource()))) {
                dispatchOrders.add(wo);
            }
        }
        List<WorkOrder> primaryOrders = dispatchOrders.isEmpty() ? allOrders : dispatchOrders;
        Map<String, WorkOrder> byPg = new HashMap<>();
        for (WorkOrder wo : primaryOrders) {
            String pg = safe(wo.getHubPgNo()).trim();
            if (!pg.isEmpty()) byPg.putIfAbsent(pg, wo);
        }
        for (WorkOrder wo : allOrders) {
            if (safe(wo.getMaterial()).trim().isEmpty()) continue;
            String pg = safe(wo.getHubPgNo()).trim();
            if (!pg.isEmpty()) byPg.putIfAbsent(pg, wo);
        }
        Map<String, List<WorkOrder>> byNo = new HashMap<>();
        for (WorkOrder wo : primaryOrders) {
            String no = safe(wo.getOrderNo()).trim();
            if (!no.isEmpty()) byNo.computeIfAbsent(no, k -> new ArrayList<>()).add(wo);
        }
        for (JsonNode node : rows) {
            if (!(node instanceof ObjectNode)) continue;
            ObjectNode row = (ObjectNode) node;
            String product = text(row, "product").trim();
            String material = text(row, "material").trim();
            WorkOrder matched = null;
            JsonNode orderArr = row.get("orders");
            if (orderArr != null && orderArr.isArray()) {
                for (JsonNode o : orderArr) {
                    String pg = safe(o.path("hubPgNo").asText("")).trim();
                    String no = safe(o.path("woNo").asText("")).trim();
                    String orderProduct = safe(o.path("name").asText("")).trim();
                    String targetProduct = !product.isEmpty() ? product : orderProduct;
                    WorkOrder wo = !pg.isEmpty() ? byPg.get(pg) : null;
                    if (wo == null && !no.isEmpty()) {
                        List<WorkOrder> candidates = byNo.get(no);
                        if (candidates != null && !candidates.isEmpty()) {
                            wo = pickBestOrder(candidates, targetProduct, material);
                        }
                    }
                    if (wo != null && !safe(wo.getMaterial()).trim().isEmpty()
                            && (!safe(wo.getHubPgNo()).trim().isEmpty()
                            || targetProduct.isEmpty()
                            || orderMatchScore(wo, targetProduct, material) > 0)) {
                        matched = wo;
                        break;
                    }
                }
            }
            if (matched == null && !product.isEmpty()) {
                matched = findOrderByProduct(primaryOrders, product, material);
                if (matched == null && primaryOrders != allOrders) {
                    matched = findOrderByProduct(allOrders, product, material);
                }
            }
            if (matched != null) {
                row.put("materialCode", safe(matched.getMaterial()).trim());
                String matchedSpec = safe(matched.getModel()).trim();
                if (!matchedSpec.isEmpty()) row.put("spec", matchedSpec);
            } else if (!row.has("materialCode")) row.put("materialCode", "");
        }
    }

    private WorkOrder pickBestOrder(List<WorkOrder> candidates, String product, String material) {
        if (candidates == null || candidates.isEmpty()) return null;
        if (candidates.size() == 1) return candidates.get(0);
        WorkOrder best = null;
        int bestScore = 0;
        for (WorkOrder c : candidates) {
            int score = orderMatchScore(c, product, material);
            if (score > bestScore) {
                bestScore = score;
                best = c;
            }
        }
        return best;
    }

    private WorkOrder findOrderByProduct(List<WorkOrder> orders, String product, String material) {
        WorkOrder best = null;
        int bestScore = 0;
        for (WorkOrder wo : orders) {
            String code = safe(wo.getMaterial()).trim();
            if (code.isEmpty()) continue;
            if (!matchesProductName(wo, product)) continue;
            if (!material.isEmpty()) {
                String feed = safe(wo.getFeedMaterial()).trim();
                if (!material.equals(feed) && !material.equals(code)) continue;
            }
            int score = orderMatchScore(wo, product, material);
            if (score > bestScore) {
                bestScore = score;
                best = wo;
            }
        }
        return best;
    }

    private boolean matchesProductName(WorkOrder wo, String product) {
        String name = safe(wo.getName()).trim();
        String p = safe(product).trim();
        if (name.isEmpty() || p.isEmpty()) return false;
        return p.equals(name) || p.startsWith(name + "-") || name.startsWith(p + "-");
    }

    private int orderMatchScore(WorkOrder wo, String product, String material) {
        int score = 0;
        if (matchesProductName(wo, product)) score += 4;
        String code = safe(wo.getMaterial()).trim();
        String feed = safe(wo.getFeedMaterial()).trim();
        if (!safe(material).trim().isEmpty()
                && (safe(material).trim().equals(code) || safe(material).trim().equals(feed))) score += 2;
        return score;
    }

    /**
     * 合并同一机台 + 产品 + 用料的历史重复行（兼容旧版本按机台+产品拆行留下的数据）。
     */
    public void normalizeGrouping(ArrayNode rows) {
        if (rows == null || rows.size() <= 1) return;
        Map<String, ObjectNode> merged = new LinkedHashMap<>();
        Set<String> completedMerge = new HashSet<>();
        for (JsonNode node : rows) {
            if (node == null || !node.isObject()) continue;
            ObjectNode row = (ObjectNode) node;
            String key = rowKey(text(row, "machine"), text(row, "product"), text(row, "material"));
            ObjectNode exist = merged.get(key);
            if (exist == null) {
                merged.put(key, row);
                continue;
            }
            // 合并日产量、今日产量、累计/完工
            ObjectNode dailyA = exist.has("daily") && exist.get("daily").isObject() ? (ObjectNode) exist.get("daily") : objectMapper.createObjectNode();
            JsonNode dailyBNode = row.get("daily");
            if (dailyBNode != null && dailyBNode.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> it = dailyBNode.fields();
                while (it.hasNext()) {
                    Map.Entry<String, JsonNode> e = it.next();
                    if (e.getValue() != null && e.getValue().isNumber()) {
                        double sum = dailyA.path(e.getKey()).isNumber() ? dailyA.path(e.getKey()).asDouble() : 0;
                        dailyA.put(e.getKey(), sum + e.getValue().asDouble());
                    }
                }
            }
            exist.set("daily", dailyA);
            exist.put("today", num(exist, "today") + num(row, "today"));
            exist.put("completedQty", num(exist, "completedQty") + num(row, "completedQty"));
            Set<String> ops = new LinkedHashSet<>();
            for (String op : (text(exist, "operator") + "、" + text(row, "operator")).split("、")) if (!op.isBlank()) ops.add(op.trim());
            if (!ops.isEmpty()) exist.put("operator", String.join("、", ops));
            Set<String> shifts = new LinkedHashSet<>();
            for (String sh : (text(exist, "shift") + "/" + text(row, "shift")).split("/")) if (!sh.isBlank()) shifts.add(sh.trim());
            if (!shifts.isEmpty()) exist.put("shift", String.join("/", shifts));
            ArrayNode ordersA = exist.has("orders") && exist.get("orders").isArray() ? (ArrayNode) exist.get("orders") : objectMapper.createArrayNode();
            Set<String> seen = new HashSet<>();
            for (JsonNode o : ordersA) seen.add(text(o, "woNo") + "|" + text(o, "name") + "|" + text(o, "material") + "|" + text(o, "sortDate"));
            JsonNode ordersB = row.get("orders");
            if (ordersB != null && ordersB.isArray()) {
                for (JsonNode o : ordersB) {
                    String ok = text(o, "woNo") + "|" + text(o, "name") + "|" + text(o, "material") + "|" + text(o, "sortDate");
                    if (seen.add(ok)) ordersA.add(o.deepCopy());
                }
            }
            exist.set("orders", ordersA);
            if (text(exist, "materialCode").trim().isEmpty() && !text(row, "materialCode").trim().isEmpty()) {
                exist.put("materialCode", text(row, "materialCode").trim());
            }
            Set<String> cks = new LinkedHashSet<>();
            for (String f : new String[]{"completedKeys"}) {
                for (JsonNode arr : new JsonNode[]{exist.get(f), row.get(f)}) {
                    if (arr != null && arr.isArray()) for (JsonNode k : arr) cks.add(k.asText());
                }
            }
            ArrayNode ckA = objectMapper.createArrayNode();
            for (String k : cks) ckA.add(k);
            exist.set("completedKeys", ckA);
        }
        rows.removeAll();
        for (ObjectNode row : merged.values()) rows.add(row);
    }

    private String safe(String s) {
        return s == null ? "" : s;
    }

    private String text(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) return "";
        return node.get(field).asText("");
    }
}