package com.injection.statistics.mes.report;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.injection.statistics.mes.common.BusinessDate;
import com.injection.statistics.mes.common.BusinessException;
import com.injection.statistics.mes.employee.EmployeeInjectionReport;
import com.injection.statistics.mes.employee.EmployeeInjectionReportMapper;
import com.injection.statistics.mes.order.WorkOrder;
import com.injection.statistics.mes.order.WorkOrderMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * 生产报表回填：按目标日期（默认当天）已提交的注塑工作报工记录，
 * 以 机台号 + 物料编码 校验匹配生产报表行，回填作业者、班次和当天合格生产数量。
 * 同一行包含多个班次时，按班次分别汇总数量与作业者，写入 shiftDetails 并合并展示。
 */
@Service
@RequiredArgsConstructor
public class ReportBackfillService {
    private final EmployeeInjectionReportMapper employeeReportMapper;
    private final WorkOrderMapper workOrderMapper;
    private final ProductionReportMapper reportMapper;
    private final ReportBuilderService reportBuilderService;
    private final ObjectMapper objectMapper;

    @Transactional
    public Map<String, Object> backfill(LocalDate targetDate) {
        LocalDate date = targetDate == null ? BusinessDate.todayDate() : targetDate;
        ProductionReport latest = reportMapper.selectOne(Wrappers.<ProductionReport>lambdaQuery()
                .eq(ProductionReport::getReportDate, date)
                .orderByDesc(ProductionReport::getVersion).last("LIMIT 1"));
        if (latest == null) {
            throw new BusinessException("目标日期 " + date + " 暂无生产报表，请先生成该日生产报表后再回填");
        }

        List<EmployeeInjectionReport> reports = employeeReportMapper.selectList(
                Wrappers.<EmployeeInjectionReport>lambdaQuery()
                        .eq(EmployeeInjectionReport::getWorkDate, date)
                        .eq(EmployeeInjectionReport::getStatus, "已提交")
                        .orderByAsc(EmployeeInjectionReport::getId));
        enrichEmployeeMaterialCodes(reports);

        // 按 机台号 + 物料编码 归组，组内再按班次汇总
        Map<String, ProductGroup> groups = new LinkedHashMap<>();
        for (EmployeeInjectionReport er : reports) {
            String machine = safe(er.getMachine()).trim();
            String product = safe(er.getProductName()).trim();
            String materialCode = safe(er.getMaterialCode()).trim();
            if (machine.isEmpty()) continue;
            String key = machineNorm(machine) + "|" + materialNorm(materialCode);
            ProductGroup g = groups.computeIfAbsent(key, k -> new ProductGroup(machine, product, materialCode));
            String shift = safe(er.getShift()).trim();
            if (shift.isEmpty()) shift = "未填班次";
            String shiftKey = shift;
            ShiftStat st = g.byShift.computeIfAbsent(shiftKey, k -> new ShiftStat(shiftKey));
            if (!safe(er.getOperator()).isBlank()) st.operators.add(er.getOperator().trim());
            BigDecimal q = er.getQualifiedQty() != null ? er.getQualifiedQty()
                    : (er.getProductionQty() == null ? BigDecimal.ZERO : er.getProductionQty());
            if (q != null && q.signum() > 0) st.qty = st.qty.add(q);
        }

        ArrayNode rows;
        try {
            JsonNode node = objectMapper.readTree(latest.getReportRows() == null ? "[]" : latest.getReportRows());
            rows = node != null && node.isArray() ? (ArrayNode) node : objectMapper.createArrayNode();
        } catch (Exception e) {
            rows = objectMapper.createArrayNode();
        }
        // 补齐报表行隐藏的物料编码（来自派工单/工单），按 机台号 + 物料编码 校验
        reportBuilderService.enrichMaterialCodes(rows);

        int updatedRows = 0;
        BigDecimal totalQty = BigDecimal.ZERO;
        Set<String> usedGroups = new HashSet<>();
        int dayNo = date.getDayOfMonth();
        String dayKey = String.valueOf(dayNo);
        for (JsonNode node : rows) {
            if (node == null || !node.isObject()) continue;
            ObjectNode row = (ObjectNode) node;
            String machine = safe(row.path("machine").asText(""));
            String materialCode = safe(row.path("materialCode").asText(""));
            ProductGroup g = findGroup(groups, machine, materialCode);
            if (g == null) continue;

            List<ShiftStat> shifts = new ArrayList<>(g.byShift.values());
            shifts.sort(Comparator.comparingInt((ShiftStat s) -> shiftOrder(s.shift)).thenComparing(s -> s.shift));

            Set<String> allOperators = new LinkedHashSet<>();
            ArrayNode details = objectMapper.createArrayNode();
            BigDecimal groupQty = BigDecimal.ZERO;
            for (ShiftStat st : shifts) {
                groupQty = groupQty.add(st.qty);
                allOperators.addAll(st.operators);
                ObjectNode d = objectMapper.createObjectNode();
                d.put("shift", st.shift);
                d.put("operator", String.join("、", st.operators));
                d.put("qty", st.qty.setScale(4, RoundingMode.HALF_UP).doubleValue());
                details.add(d);
            }
            double qty = groupQty.setScale(4, RoundingMode.HALF_UP).doubleValue();
            row.put("operator", String.join("、", allOperators));
            row.put("shift", String.join("/", shifts.stream().map(s -> s.shift).toList()));
            ObjectNode daily = row.has("daily") && row.get("daily").isObject()
                    ? (ObjectNode) row.get("daily") : objectMapper.createObjectNode();
            daily.put(dayKey, qty);
            row.set("daily", daily);
            row.put("today", qty);
            row.set("shiftDetails", details);
            row.put("backfilledDate", date.toString());
            row.put("backfilledAt", LocalDateTime.now().toString());
            updatedRows++;
            totalQty = totalQty.add(groupQty);
            usedGroups.add(g.key);
        }

        List<String> unmatched = new ArrayList<>();
        for (ProductGroup g : groups.values()) {
            if (!usedGroups.contains(g.key)) {
                BigDecimal qty = BigDecimal.ZERO;
                for (ShiftStat st : g.byShift.values()) qty = qty.add(st.qty);
                unmatched.add(g.machine + " + " + g.product + "（物料编码：" + (g.materialCode.isEmpty() ? "无" : g.materialCode) + "，" + qty.stripTrailingZeros().toPlainString() + "）");
            }
        }

        try {
            reportBuilderService.rebalanceRows(date, rows);
        } catch (Exception ignored) { }

        String json;
        try {
            json = objectMapper.writeValueAsString(rows);
        } catch (Exception e) {
            throw new BusinessException("回填生产报表失败：" + e.getMessage());
        }

        ProductionReport target;
        if ("草稿".equals(latest.getStatus())) {
            latest.setReportRows(json);
            reportMapper.updateById(latest);
            target = latest;
        } else {
            // 已发布版本保持只读，回填生成新草稿版本
            ProductionReport draft = new ProductionReport();
            draft.setReportDate(date);
            draft.setVersion(latest.getVersion() + 1);
            draft.setStatus("草稿");
            draft.setReportRows(json);
            reportMapper.insert(draft);
            target = reportMapper.selectById(draft.getId());
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("date", date.toString());
        result.put("reportId", target == null ? null : target.getId());
        result.put("version", target == null ? latest.getVersion() : target.getVersion());
        result.put("status", target == null ? "草稿" : target.getStatus());
        result.put("updatedRows", updatedRows);
        result.put("totalQty", totalQty.setScale(4, RoundingMode.HALF_UP).doubleValue());
        result.put("sourceRows", reports.size());
        result.put("matchedProducts", usedGroups.size());
        result.put("unmatched", unmatched);
        return result;
    }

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
                try { employeeReportMapper.updateById(r); } catch (Exception ignored) { }
            }
        }
    }

    private ProductGroup findGroup(Map<String, ProductGroup> groups, String machine, String materialCode) {
        if (machine.isBlank() || materialCode.isBlank()) return null;
        return groups.get(machineNorm(machine) + "|" + materialNorm(materialCode));
    }

    private int shiftOrder(String shift) {
        String s = safe(shift);
        if (s.contains("白")) return 1;
        if (s.contains("夜")) return 2;
        return 3;
    }

    private static String machineNorm(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", "").replace("#", "号机").toLowerCase(Locale.ROOT);
        t = t.replace("一号机", "1号机").replace("二号机", "2号机").replace("三号机", "3号机")
                .replace("四号机", "4号机").replace("五号机", "5号机").replace("六号机", "6号机")
                .replace("七号机", "7号机").replace("八号机", "8号机").replace("九号机", "9号机");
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

    private static String materialNorm(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    private String safe(String s) {
        return s == null ? "" : s;
    }

    private static class ProductGroup {
        final String machine;
        final String product;
        final String materialCode;
        final String machineNorm;
        final String materialNorm;
        final String key;
        final Map<String, ShiftStat> byShift = new LinkedHashMap<>();
        ProductGroup(String machine, String product, String materialCode) {
            this.machine = machine;
            this.product = product;
            this.materialCode = materialCode == null ? "" : materialCode;
            this.machineNorm = ReportBackfillService.machineNorm(machine);
            this.materialNorm = ReportBackfillService.materialNorm(this.materialCode);
            this.key = this.machineNorm + "|" + this.materialNorm;
        }
    }

    private static class ShiftStat {
        final String shift;
        final Set<String> operators = new LinkedHashSet<>();
        BigDecimal qty = BigDecimal.ZERO;
        ShiftStat(String shift) {
            this.shift = shift;
        }
    }
}