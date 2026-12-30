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
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * 生产报表回填：按目标日期（默认昨天）已提交的注塑工作报工记录，
 * 以 机台号 + 产品名称 校验匹配生产报表行，回填作业者、班次和当天合格生产数量。
 * 同一行包含多个班次时，按班次分别汇总数量与作业者，写入 shiftDetails 并合并展示。
 */
@Service
@RequiredArgsConstructor
public class ReportBackfillService {
    private final EmployeeInjectionReportMapper employeeReportMapper;
    private final ProductionReportMapper reportMapper;
    private final ReportBuilderService reportBuilderService;
    private final ObjectMapper objectMapper;

    @Transactional
    public Map<String, Object> backfill(LocalDate targetDate) {
        LocalDate date = targetDate == null ? BusinessDate.todayDate().minusDays(1) : targetDate;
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

        // 按 机台号 + 产品名称 归组，组内再按班次汇总
        Map<String, ProductGroup> groups = new LinkedHashMap<>();
        for (EmployeeInjectionReport er : reports) {
            String machine = safe(er.getMachine()).trim();
            String product = safe(er.getProductName()).trim();
            if (machine.isEmpty() || product.isEmpty()) continue;
            String key = machineNorm(machine) + "|" + productNorm(product);
            ProductGroup g = groups.computeIfAbsent(key, k -> new ProductGroup(machine, product));
            String shift = safe(er.getShift()).trim();
            if (shift.isEmpty()) shift = "未填班次";
            String shiftKey = shift;
            ShiftStat st = g.byShift.computeIfAbsent(shiftKey, k -> new ShiftStat(shiftKey));
            if (!safe(er.getOperator()).isBlank()) st.operators.add(er.getOperator().trim());
            BigDecimal q = er.getQualifiedQty() != null ? er.getQualifiedQty()
                    : (er.getProductionQty() == null ? BigDecimal.ZERO : er.getProductionQty());
            if (q != null && q.signum() > 0) st.qty = st.qty.add(q);
            String materialCode = safe(er.getMaterialCode()).trim();
            if (!materialCode.isEmpty()) g.materialCodes.add(materialCode);
        }

        ArrayNode rows;
        try {
            JsonNode node = objectMapper.readTree(latest.getReportRows() == null ? "[]" : latest.getReportRows());
            rows = node != null && node.isArray() ? (ArrayNode) node : objectMapper.createArrayNode();
        } catch (Exception e) {
            rows = objectMapper.createArrayNode();
        }

        int updatedRows = 0;
        BigDecimal totalQty = BigDecimal.ZERO;
        Set<String> usedGroups = new HashSet<>();
        int dayNo = date.getDayOfMonth();
        String dayKey = String.valueOf(dayNo);
        for (JsonNode node : rows) {
            if (node == null || !node.isObject()) continue;
            ObjectNode row = (ObjectNode) node;
            String machine = safe(row.path("machine").asText(""));
            String product = safe(row.path("product").asText(""));
            ProductGroup g = findGroup(groups, machine, product, safe(row.path("material").asText("")));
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
                unmatched.add(g.machine + " + " + g.product + "（" + qty.stripTrailingZeros().toPlainString() + "）");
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

    private ProductGroup findGroup(Map<String, ProductGroup> groups, String machine, String product, String material) {
        if (machine.isBlank() || product.isBlank()) return null;
        String exactKey = machineNorm(machine) + "|" + productNorm(product);
        ProductGroup exact = groups.get(exactKey);
        if (exact != null) return exact;
        // 兼容产品名称带规格后缀的旧报表行：机台号一致且产品名前缀匹配
        for (ProductGroup g : groups.values()) {
            if (!g.machineNorm.equals(machineNorm(machine))) continue;
            if (productNorm(product).startsWith(g.productNorm + "-")
                    || g.productNorm.startsWith(productNorm(product) + "-")) {
                return g;
            }
        }
        return null;
    }

    private int shiftOrder(String shift) {
        String s = safe(shift);
        if (s.contains("白")) return 1;
        if (s.contains("夜")) return 2;
        return 3;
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

    private static class ProductGroup {
        final String machine;
        final String product;
        final String machineNorm;
        final String productNorm;
        final String key;
        final Map<String, ShiftStat> byShift = new LinkedHashMap<>();
        final Set<String> materialCodes = new LinkedHashSet<>();
        ProductGroup(String machine, String product) {
            this.machine = machine;
            this.product = product;
            this.machineNorm = machine.replaceAll("\\s+", "").replace("#", "号机").toLowerCase(Locale.ROOT)
                    .replaceAll("号机$", "").replaceAll("号$", "");
            this.productNorm = product.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
            this.key = this.machineNorm + "|" + this.productNorm;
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