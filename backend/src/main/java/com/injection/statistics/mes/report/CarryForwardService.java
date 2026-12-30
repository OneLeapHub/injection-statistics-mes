package com.injection.statistics.mes.report;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.injection.statistics.mes.order.WorkOrder;
import com.injection.statistics.mes.order.WorkOrderMapper;
import com.injection.statistics.mes.plan.PlanItem;
import com.injection.statistics.mes.plan.PlanItemMapper;
import com.injection.statistics.mes.plan.PlanWorkOrder;
import com.injection.statistics.mes.plan.PlanWorkOrderMapper;
import com.injection.statistics.mes.plan.ProductionPlan;
import com.injection.statistics.mes.plan.ProductionPlanMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 生产报表未完工机台行自动带入：
 * 前一日生产报表中工单未完工（仍有剩余数量且工单状态不是已完工）的机台产品行，
 * 若当日生产计划没有更新该机台（当日计划中不存在该机台明细），则自动带入当日生产报表/后续排产草稿，
 * 直至工单完工或生产计划更新该机台为止。
 */
@Service
@RequiredArgsConstructor
public class CarryForwardService {
    private final ProductionReportMapper reportMapper;
    private final ProductionPlanMapper planMapper;
    private final PlanItemMapper planItemMapper;
    private final WorkOrderMapper workOrderMapper;
    private final PlanWorkOrderMapper planWorkOrderMapper;
    private final ObjectMapper objectMapper;

    /** 当日已发布/已存在生产计划里出现过的 机台+产品+用料 组合（同机台不同产品或同产品不同用料互不影响） */
    public Set<String> planKeys(LocalDate date) {
        Set<String> keys = new HashSet<>();
        ProductionPlan plan = planMapper.selectOne(Wrappers.<ProductionPlan>lambdaQuery()
                .eq(ProductionPlan::getPlanDate, date).orderByDesc(ProductionPlan::getId).last("LIMIT 1"));
        if (plan == null) return keys;
        List<PlanItem> items = planItemMapper.selectList(Wrappers.<PlanItem>lambdaQuery().eq(PlanItem::getPlanId, plan.getId()));
        for (PlanItem item : items) {
            if (item == null || item.getMachine() == null) continue;
            String m = item.getMachine().trim();
            if (!m.isEmpty() && !"未分配".equals(m)) {
                keys.add(m + "|" + (item.getName() == null ? "" : item.getName().trim())
                        + "|" + (item.getMaterial() == null ? "" : item.getMaterial().trim()));
            }
        }
        return keys;
    }

    /** 兼容旧调用：返回当日生产计划中出现过的机台 */
    public Set<String> planMachines(LocalDate date) {
        Set<String> machines = new HashSet<>();
        for (String key : planKeys(date)) {
            int i = key.indexOf('|');
            if (i > 0) machines.add(key.substring(0, i));
        }
        return machines;
    }

    /**
     * 从所选日期之前最近一期生产报表里，找出应自动带入的未完工机台产品行（已剔除完工/无剩余工单）。
     */
    public List<ObjectNode> findCarryForwardRows(LocalDate date) {
        List<ObjectNode> result = new ArrayList<>();
        ProductionReport prev = reportMapper.selectOne(Wrappers.<ProductionReport>lambdaQuery()
                .lt(ProductionReport::getReportDate, date)
                .orderByDesc(ProductionReport::getReportDate)
                .orderByDesc(ProductionReport::getVersion)
                .last("LIMIT 1"));
        if (prev == null || prev.getReportRows() == null || prev.getReportRows().isBlank()) return result;
        JsonNode arr;
        try {
            arr = objectMapper.readTree(prev.getReportRows());
        } catch (Exception e) {
            return result;
        }
        if (arr == null || !arr.isArray()) return result;
        Set<String> planKeys = planKeys(date);
        for (JsonNode node : arr) {
            if (node == null || !node.isObject()) continue;
            ObjectNode row = ((ObjectNode) node).deepCopy();
            String machine = text(row, "machine").trim();
            String product = text(row, "product").trim();
            String material = text(row, "material").trim();
            if (machine.isEmpty() || product.isEmpty()) continue;
            // 当日生产计划已经更新了同机台+同产品+同用料 -> 不再带入；不同产品或不同用料仍各自带入
            if (planKeys.contains(machine + "|" + product + "|" + material)) continue;
            ArrayNode active = activeUnfinishedOrders(row);
            if (active.isEmpty()) continue;
            row.set("orders", active);
            double remainTotal = 0;
            Set<String> dates = new LinkedHashSet<>();
            for (JsonNode o : active) {
                remainTotal += num(o, "remain");
                String d = text(o, "date");
                if (!d.isBlank()) dates.add(d);
            }
            row.put("orderQty", round(remainTotal));
            row.put("orderDate", String.join("、", dates));
            ArrayNode datesNode = objectMapper.createArrayNode();
            for (String d : dates) datesNode.add(d);
            row.set("orderDates", datesNode);
            row.put("carriedFrom", prev.getReportDate().toString());
            result.add(row);
        }
        return result;
    }

    /** 将应带入的未完工行转换为排产编制草稿行（rowId 以 carry_ 开头，便于统计时排除重复计划数量） */
    public List<PlanItem> buildCarryOverPlanItems(LocalDate date) {
        List<PlanItem> items = new ArrayList<>();
        for (ObjectNode row : findCarryForwardRows(date)) {
            ArrayNode orders = (ArrayNode) row.get("orders");
            if (orders == null || orders.isEmpty()) continue;
            String machine = text(row, "machine").trim();
            String product = text(row, "product").trim();
            String material = text(row, "material").trim();
            String woNo = text(orders.get(0), "woNo").trim();
            if (machine.isEmpty() || product.isEmpty() || woNo.isEmpty()) continue;

            PlanWorkOrder pwo = findPlanWo(woNo, product, material);
            WorkOrder wo = findWorkOrder(woNo, product, material);

            PlanItem item = new PlanItem();
            String prevId = text(row, "id").replaceAll("[^A-Za-z0-9_]", "_");
            item.setRowId("carry_" + (prevId.isBlank() ? UUID.randomUUID().toString().replace("-", "").substring(0, 8) : prevId));
            item.setWoId(pwo != null ? "pwo_" + pwo.getId() : "");
            item.setWoNo(woNo);
            item.setHubPgNo(pwo != null ? pwo.getHubPgNo() : (wo != null ? wo.getHubPgNo() : ""));
            item.setMachine(machine);
            String state = text(row, "state").trim();
            item.setMachineState(state.isEmpty() ? "待调机" : state);
            item.setName(product);
            item.setMaterial(material);
            item.setFinishedState(pwo != null ? pwo.getFinished() : (wo != null ? wo.getStatus() : ""));
            item.setSpec(pwo != null ? pwo.getSpec() : (wo != null ? wo.getModel() : ""));
            double remainTotal = num(row, "orderQty");
            BigDecimal qty = BigDecimal.valueOf(remainTotal);
            item.setQty(qty);
            item.setReqQty(qty);
            item.setPlanDate(date);
            item.setStartDate(pwo != null ? pwo.getStartDate() : (wo != null ? wo.getStartDate() : null));
            item.setReleaseDate(pwo != null ? pwo.getReleaseDate() : (wo != null ? wo.getOrderDate() : null));
            item.setSales(pwo != null ? pwo.getSales() : (wo != null ? wo.getSales() : ""));
            item.setCustomer(pwo != null ? pwo.getCustomer() : (wo != null ? wo.getCustomer() : ""));
            item.setMold(pwo != null ? pwo.getMold() : (wo != null ? wo.getMold() : ""));
            item.setProcess(pwo != null ? pwo.getProcess() : (wo != null ? wo.getProcess() : ""));
            item.setRemark("前日未完工自动带入");
            item.setPlanStatus("草稿");
            items.add(item);
        }
        return items;
    }

    /** 一行里仍可继续生产的工单：有工单号、未填满（remain>0）、不在完工列表、且工单状态不是已完工 */
    public ArrayNode activeUnfinishedOrders(ObjectNode row) {
        ArrayNode active = objectMapper.createArrayNode();
        Set<String> completed = new HashSet<>();
        JsonNode ck = row.get("completedKeys");
        if (ck != null && ck.isArray()) for (JsonNode k : ck) completed.add(k.asText());
        JsonNode orders = row.get("orders");
        if (orders == null || !orders.isArray()) return active;
        String rowProduct = text(row, "product");
        String rowMaterial = text(row, "material");
        for (JsonNode node : orders) {
            if (node == null || !node.isObject()) continue;
            ObjectNode o = (ObjectNode) node;
            String key = text(o, "key");
            if (!key.isBlank() && completed.contains(key)) continue;
            double qty = num(o, "qty");
            double remain = o.hasNonNull("remain") ? num(o, "remain") : qty;
            if (qty <= 0 || remain <= 0) continue;
            String woNo = text(o, "woNo").trim();
            if (woNo.isEmpty()) continue;
            String name = text(o, "name");
            if (name.isBlank()) name = rowProduct;
            String mat = text(o, "material");
            if (mat.isBlank()) mat = rowMaterial;
            if (isWorkOrderCompleted(woNo, name, mat)) continue;
            ObjectNode copy = o.deepCopy();
            copy.put("remain", remain);
            active.add(copy);
        }
        return active;
    }

    private boolean isWorkOrderCompleted(String woNo, String name, String material) {
        List<WorkOrder> list = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery().eq(WorkOrder::getOrderNo, woNo));
        if (list == null || list.isEmpty()) return false;
        WorkOrder match = null;
        for (WorkOrder w : list) {
            if (match == null && eq(w.getName(), name) && eq(w.getMaterial(), material)) match = w;
        }
        if (match == null) {
            for (WorkOrder w : list) if (eq(w.getName(), name)) { match = w; break; }
        }
        if (match != null) return "已完工".equals(match.getStatus());
        for (WorkOrder w : list) if (!"已完工".equals(w.getStatus())) return false;
        return true;
    }

    private PlanWorkOrder findPlanWo(String woNo, String name, String material) {
        List<PlanWorkOrder> list = planWorkOrderMapper.selectList(Wrappers.<PlanWorkOrder>lambdaQuery().eq(PlanWorkOrder::getPlanWoNo, woNo));
        if (list == null || list.isEmpty()) return null;
        for (PlanWorkOrder p : list) {
            if (eq(p.getName(), name) && eq(p.getMaterial(), material)) return p;
            if (Integer.valueOf(1).equals(p.getDeleted())) continue;
        }
        for (PlanWorkOrder p : list) if (!Integer.valueOf(1).equals(p.getDeleted())) return p;
        return list.get(0);
    }

    private WorkOrder findWorkOrder(String woNo, String name, String material) {
        List<WorkOrder> list = workOrderMapper.selectList(Wrappers.<WorkOrder>lambdaQuery().eq(WorkOrder::getOrderNo, woNo));
        if (list == null || list.isEmpty()) return null;
        for (WorkOrder w : list) if (eq(w.getName(), name) && eq(w.getMaterial(), material)) return w;
        for (WorkOrder w : list) if (eq(w.getName(), name)) return w;
        return list.get(0);
    }

    private boolean eq(String a, String b) {
        return (a == null ? "" : a.trim()).equals(b == null ? "" : b.trim());
    }

    private String text(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) return "";
        return node.get(field).asText("");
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
}