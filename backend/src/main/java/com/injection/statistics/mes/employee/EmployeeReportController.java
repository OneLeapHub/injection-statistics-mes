package com.injection.statistics.mes.employee;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.injection.statistics.mes.auth.SysUser;
import com.injection.statistics.mes.auth.SysUserMapper;
import com.injection.statistics.mes.common.ApiResponse;
import com.injection.statistics.mes.common.BusinessException;
import com.injection.statistics.mes.integration.HubIdentityService;
import com.injection.statistics.mes.integration.IntegrationIdentity;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/v1/employee-reports")
@RequiredArgsConstructor
public class EmployeeReportController {
    private static final Set<String> ALLOWED_STATUS = Set.of("草稿", "已提交");
    private final EmployeeInjectionReportMapper mapper;
    private final SysUserMapper userMapper;
    private final HubIdentityService hubIdentityService;
    private final FeishuInjectionReportImportService feishuInjectionReportImportService;

    @GetMapping("/my")
    @PreAuthorize("hasAnyRole('EMPLOYEE','STAT','SUPERVISOR','ADMIN')")
    public ApiResponse<List<EmployeeInjectionReport>> my(@RequestParam(required = false) String date) {
        String username = currentUsername();
        LocalDate d = parseDate(date);
        List<EmployeeInjectionReport> rows = mapper.selectList(Wrappers.<EmployeeInjectionReport>lambdaQuery()
                .eq(EmployeeInjectionReport::getEmployeeUsername, username)
                .eq(EmployeeInjectionReport::getWorkDate, d)
                .orderByDesc(EmployeeInjectionReport::getId));
        return ApiResponse.ok(rows);
    }

    @PostMapping("/save")
    @PreAuthorize("hasAnyRole('EMPLOYEE','STAT','SUPERVISOR','ADMIN')")
    @Transactional
    public ApiResponse<Map<String, Object>> save(@RequestBody Map<String, Object> body) {
        String username = currentUsername();
        // 集成中心身份以 identity_key 为主键，不要求在本地账号表里另建账号
        String displayName = null;
        IntegrationIdentity hubIdentity = hubIdentityService.findActive(username);
        if (hubIdentity != null) {
            displayName = hubIdentity.getDisplayName();
        } else {
            SysUser user = userMapper.selectOne(Wrappers.<SysUser>lambdaQuery().eq(SysUser::getUsername, username));
            if (user == null) throw new BusinessException(401, "用户不存在");
            displayName = user.getDisplayName();
        }
        String status = text(body.get("status"), "草稿");
        if (!ALLOWED_STATUS.contains(status)) throw new BusinessException("不支持的报工状态");
        String operator = text(body.get("operator"), "").trim();
        String machine = text(body.get("machine"), "").trim();
        String shift = text(body.get("shift"), "").trim();
        if ("已提交".equals(status)) {
            if (operator.isEmpty()) throw new BusinessException("请填写操作人员");
            if (machine.isEmpty()) throw new BusinessException("请选择设备机台号");
            if (shift.isEmpty()) throw new BusinessException("请选择班次");
        }
        int defectQty = toInt(body.get("defectQty"), 0);
        if (defectQty < 0) throw new BusinessException("次品数量不能小于 0");
        BigDecimal productionQty = toDecimal(body.get("productionQty"), BigDecimal.ZERO);
        if (productionQty.signum() < 0) throw new BusinessException("生产数量不能小于 0");
        if (productionQty.compareTo(BigDecimal.ZERO) > 0 && BigDecimal.valueOf(defectQty).compareTo(productionQty) > 0) {
            throw new BusinessException("次品数量不能大于生产数量");
        }
        BigDecimal qualifiedQty = productionQty.subtract(BigDecimal.valueOf(defectQty)).max(BigDecimal.ZERO);
        int cavityBlockedCount = toInt(body.get("cavityBlockedCount"), 0);
        if (cavityBlockedCount < 0) throw new BusinessException("本物料型腔堵孔数不能小于 0");
        int moldBlockedProducts = toInt(body.get("moldBlockedProducts"), 0);
        if (moldBlockedProducts < 0) throw new BusinessException("模具型堵孔几种产品不能小于 0");
        int totalMoldShots = toInt(body.get("totalMoldShots"), 0);
        if (totalMoldShots < 0) throw new BusinessException("出模总次数不能小于 0");
        BigDecimal hours = toDecimal(body.get("machineHours"), BigDecimal.ZERO);
        if (hours.signum() < 0) throw new BusinessException("总机时不能小于 0");
        if (hours.compareTo(new BigDecimal("24")) > 0) throw new BusinessException("总机时不能超过 24 小时");
        LocalDateTime abnormalStart = toDateTime(body.get("abnormalStart"), "异常时间起");
        LocalDateTime abnormalEnd = toDateTime(body.get("abnormalEnd"), "异常时间止");
        if (abnormalStart != null && abnormalEnd != null && abnormalEnd.isBefore(abnormalStart)) {
            throw new BusinessException("异常时间止不能早于异常时间起");
        }
        LocalDate workDate = parseDate(text(body.get("workDate"), null));
        Long id = toLong(body.get("id"));
        EmployeeInjectionReport entity = null;
        if (id != null) {
            entity = mapper.selectById(id);
            if (entity == null || !username.equals(entity.getEmployeeUsername())) {
                throw new BusinessException("报工记录不存在或无权修改");
            }
        }
        boolean creating = entity == null;
        if (creating) entity = new EmployeeInjectionReport();
        entity.setWorkDate(workDate);
        entity.setEmployeeUsername(username);
        entity.setEmployeeName(displayName);
        entity.setOperator(operator);
        entity.setMachine(machine);
        entity.setMachineCode(text(body.get("machineCode"), "").trim());
        entity.setProductionLine(text(body.get("productionLine"), "").trim());
        entity.setWorkshop(text(body.get("workshop"), "").trim());
        entity.setOperationMethod(text(body.get("operationMethod"), "").trim());
        String machineType = text(body.get("machineType"), "").trim();
        entity.setMachineType(machineType);
        entity.setProductName(text(body.get("productName"), "").trim());
        entity.setSpecification(text(body.get("specification"), "").trim());
        entity.setDefectQty(defectQty);
        entity.setDefectDesc(text(body.get("defectDesc"), "").trim());
        entity.setShift(shift);
        entity.setMachineHours(hours);
        entity.setRemark(text(body.get("remark"), "").trim());
        entity.setAbnormality(text(body.get("abnormality"), "").trim());
        entity.setMaterialCode(text(body.get("materialCode"), "").trim());
        entity.setProductionQty(productionQty);
        entity.setQualifiedQty(qualifiedQty);
        entity.setProductCodeStart(text(body.get("productCodeStart"), "").trim());
        entity.setProductCodeEnd(text(body.get("productCodeEnd"), "").trim());
        entity.setCavityCount(calcMoldCount(machineType));
        entity.setCavityBlockedCount(cavityBlockedCount);
        entity.setMoldMaterialTypes(calcMoldCount(machineType));
        entity.setMoldBlockedProducts(moldBlockedProducts);
        String robotArm = text(body.get("robotArm"), "").trim();
        entity.setRobotArm(robotArm.isEmpty() ? "否" : robotArm);
        entity.setAbnormalStart(abnormalStart);
        entity.setAbnormalEnd(abnormalEnd);
        entity.setTotalMoldShots(totalMoldShots);
        entity.setWorkOrderCode(text(body.get("workOrderCode"), "").trim());
        entity.setMaterialPhoto(photoOrNull(body.get("materialPhoto")));
        entity.setMaterialTagPhoto(photoOrNull(body.get("materialTagPhoto")));
        entity.setLabelPhoto(photoOrNull(body.get("labelPhoto")));
        entity.setStatus(status);
        if ("已提交".equals(status)) {
            entity.setSubmittedAt(LocalDateTime.now());
        } else if (creating) {
            entity.setSubmittedAt(null);
        }
        if (creating) mapper.insert(entity); else mapper.updateById(entity);
        EmployeeInjectionReport saved = mapper.selectById(entity.getId());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", saved.getId());
        result.put("record", saved);
        result.put("message", "已提交".equals(status) ? "报工已提交" : "草稿已保存");
        return ApiResponse.ok(result);
    }

    /**
     * PC 管理端 / 车间统计：注塑车间工作明细列表（轻量字段，不含 base64 照片）。
     */
    @GetMapping("/manage")
    @PreAuthorize("hasAnyRole('STAT','MANAGER','ADMIN')")
    public ApiResponse<List<Map<String, Object>>> manageList(
            @RequestParam(required = false) String dateFrom,
            @RequestParam(required = false) String dateTo,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String machine,
            @RequestParam(required = false) String shift,
            @RequestParam(required = false) String keyword) {
        LambdaQueryWrapper<EmployeeInjectionReport> q = Wrappers.lambdaQuery();
        if (notBlank(dateFrom)) q.ge(EmployeeInjectionReport::getWorkDate, parseDate(dateFrom));
        if (notBlank(dateTo)) q.le(EmployeeInjectionReport::getWorkDate, parseDate(dateTo));
        if (notBlank(status)) q.eq(EmployeeInjectionReport::getStatus, status.trim());
        if (notBlank(machine)) q.eq(EmployeeInjectionReport::getMachine, machine.trim());
        if (notBlank(shift)) q.eq(EmployeeInjectionReport::getShift, shift.trim());
        if (notBlank(keyword)) {
            String kw = keyword.trim();
            q.and(w -> w.like(EmployeeInjectionReport::getEmployeeName, kw)
                    .or().like(EmployeeInjectionReport::getOperator, kw)
                    .or().like(EmployeeInjectionReport::getProductName, kw)
                    .or().like(EmployeeInjectionReport::getMachine, kw)
                    .or().like(EmployeeInjectionReport::getMaterialCode, kw)
                    .or().like(EmployeeInjectionReport::getDefectDesc, kw)
                    .or().like(EmployeeInjectionReport::getRemark, kw));
        }
        q.orderByDesc(EmployeeInjectionReport::getWorkDate).orderByDesc(EmployeeInjectionReport::getId);
        List<EmployeeInjectionReport> rows = mapper.selectList(q);
        List<Map<String, Object>> result = new ArrayList<>();
        for (EmployeeInjectionReport r : rows) result.add(toListItem(r));
        return ApiResponse.ok(result);
    }

    @PostMapping("/manage/import")
    @PreAuthorize("hasAnyRole('STAT','MANAGER','ADMIN')")
    @Transactional
    public ApiResponse<Map<String, Object>> manageImport(@RequestBody Map<String, Object> body) {
        Object rawRows = body.get("rows");
        if (!(rawRows instanceof List<?> list) || list.isEmpty()) {
            throw new BusinessException("没有可导入的数据");
        }
        if (list.size() > 5000) throw new BusinessException("单次最多导入 5000 条记录");
        int imported = 0;
        int skipped = 0;
        LocalDateTime now = LocalDateTime.now();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) { skipped++; continue; }
            LocalDate workDate = tryParseImportDate(str(m.get("workDate")));
            if (workDate == null) { skipped++; continue; }
            EmployeeInjectionReport entity = new EmployeeInjectionReport();
            entity.setWorkDate(workDate);
            String operator = str(m.get("operator")).trim();
            String employeeName = str(m.get("employeeName")).trim();
            String username = str(m.get("employeeUsername")).trim();
            entity.setEmployeeUsername(username.isEmpty() ? ("excel_import" + (imported + 1)) : username);
            entity.setEmployeeName(employeeName);
            entity.setOperator(operator);
            entity.setMachine(str(m.get("machine")).trim());
            entity.setMachineCode(str(m.get("machineCode")).trim());
            entity.setProductionLine(str(m.get("productionLine")).trim());
            entity.setWorkshop(str(m.get("workshop")).trim());
            entity.setOperationMethod(str(m.get("operationMethod")).trim());
            String machineType = str(m.get("machineType")).trim();
            entity.setMachineType(machineType);
            entity.setProductName(str(m.get("productName")).trim());
            entity.setSpecification(str(m.get("specification")).trim());
            BigDecimal productionQty = safeDecimal(m.get("productionQty"));
            BigDecimal defectDec = safeDecimal(m.get("defectQty"));
            int defectQty = (int) Math.max(0, defectDec.intValue());
            BigDecimal qualifiedInput = m.get("qualifiedQty") == null || str(m.get("qualifiedQty")).isBlank()
                    ? null : safeDecimal(m.get("qualifiedQty"));
            // 精简 Excel 只提供“生产数量（合格）”时，生产数量按合格数量落库，避免生产数量为 0
            boolean productionBlank = m.get("productionQty") == null || str(m.get("productionQty")).isBlank();
            if (productionBlank && qualifiedInput != null) productionQty = qualifiedInput;
            if (productionQty.compareTo(BigDecimal.valueOf(defectQty)) < 0) defectQty = productionQty.intValue();
            entity.setProductionQty(productionQty);
            entity.setDefectQty(defectQty);
            BigDecimal qualifiedQty = qualifiedInput == null
                    ? productionQty.subtract(BigDecimal.valueOf(defectQty)).max(BigDecimal.ZERO)
                    : qualifiedInput;
            entity.setQualifiedQty(qualifiedQty);
            entity.setDefectDesc(str(m.get("defectDesc")).trim());
            entity.setShift(str(m.get("shift")).trim());
            entity.setMachineHours(safeDecimal(m.get("machineHours")));
            entity.setRemark(str(m.get("remark")).trim());
            entity.setAbnormality(str(m.get("abnormality")).trim());
            entity.setMaterialCode(str(m.get("materialCode")).trim());
            entity.setProductCodeStart(str(m.get("productCodeStart")).trim());
            entity.setProductCodeEnd(str(m.get("productCodeEnd")).trim());
            entity.setCavityCount(safeInt(m.get("cavityCount"), calcMoldCount(machineType)));
            entity.setCavityBlockedCount(safeInt(m.get("cavityBlockedCount"), 0));
            entity.setMoldMaterialTypes(safeInt(m.get("moldMaterialTypes"), calcMoldCount(machineType)));
            entity.setMoldBlockedProducts(safeInt(m.get("moldBlockedProducts"), 0));
            String robotArm = str(m.get("robotArm")).trim();
            entity.setRobotArm(robotArm.isEmpty() ? "否" : robotArm);
            entity.setAbnormalStart(safeDateTime(m.get("abnormalStart")));
            entity.setAbnormalEnd(safeDateTime(m.get("abnormalEnd")));
            entity.setTotalMoldShots(safeInt(m.get("totalMoldShots"), 0));
            entity.setWorkOrderCode(str(m.get("workOrderCode")).trim());
            String status = str(m.get("status")).trim();
            if (!ALLOWED_STATUS.contains(status)) status = "已提交";
            entity.setStatus(status);
            entity.setSource("EXCEL");
            entity.setSubmittedAt("已提交".equals(status) ? now : null);
            entity.setCreatedAt(now);
            entity.setUpdatedAt(now);
            mapper.insert(entity);
            imported++;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("imported", imported);
        result.put("skipped", skipped);
        result.put("message", skipped > 0
                ? "导入完成：成功 " + imported + " 条，跳过无效行 " + skipped + " 条"
                : "导入完成：成功 " + imported + " 条");
        return ApiResponse.ok(result);
    }

    /**
     * 从飞书「注塑报工表」读取并导入注塑车间工作明细，同时生成考勤、回填生产报表。
     */
    @PostMapping("/manage/feishu-import")
    @PreAuthorize("hasAnyRole('STAT','MANAGER','ADMIN')")
    public ApiResponse<Map<String, Object>> manageFeishuImport(@RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.ok(feishuInjectionReportImportService.importFromFeishu(body == null ? Map.of() : body));
    }

    @GetMapping("/manage/{id}")
    @PreAuthorize("hasAnyRole('STAT','MANAGER','ADMIN')")
    public ApiResponse<EmployeeInjectionReport> manageDetail(@PathVariable Long id) {
        EmployeeInjectionReport row = mapper.selectById(id);
        if (row == null) throw new BusinessException(404, "注塑报工记录不存在");
        return ApiResponse.ok(row);
    }

    @PostMapping("/manage/batch-delete")
    @PreAuthorize("hasAnyRole('MANAGER','ADMIN')")
    @Transactional
    public ApiResponse<Map<String, Object>> manageBatchDelete(@RequestBody(required = false) Map<String, Object> body) {
        Object raw = body == null ? null : body.get("ids");
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            throw new BusinessException("请选择要删除的注塑报工记录");
        }
        Set<Long> ids = new LinkedHashSet<>();
        for (Object o : list) {
            if (o == null) continue;
            if (o instanceof Number n) ids.add(n.longValue());
            else {
                try { ids.add(Long.parseLong(String.valueOf(o).trim())); } catch (Exception ignored) { }
            }
        }
        if (ids.isEmpty()) throw new BusinessException("请选择要删除的注塑报工记录");
        int deleted = 0;
        for (Long id : ids) {
            deleted += mapper.deleteById(id);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deletedCount", deleted);
        result.put("message", "已删除 " + deleted + " 条注塑报工记录");
        return ApiResponse.ok(result);
    }

    @DeleteMapping("/manage/{id}")
    @PreAuthorize("hasAnyRole('MANAGER','ADMIN')")
    @Transactional
    public ApiResponse<Map<String, Object>> manageDelete(@PathVariable Long id) {
        EmployeeInjectionReport row = mapper.selectById(id);
        if (row == null) throw new BusinessException(404, "注塑报工记录不存在");
        mapper.deleteById(id);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("message", "注塑报工记录已删除");
        return ApiResponse.ok(result);
    }

    private Map<String, Object> toListItem(EmployeeInjectionReport r) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", r.getId());
        item.put("workDate", r.getWorkDate());
        item.put("employeeUsername", r.getEmployeeUsername());
        item.put("employeeName", r.getEmployeeName());
        item.put("operator", r.getOperator());
        item.put("machine", r.getMachine());
        item.put("machineCode", r.getMachineCode());
        item.put("productionLine", r.getProductionLine());
        item.put("workshop", r.getWorkshop());
        item.put("operationMethod", r.getOperationMethod());
        item.put("machineType", r.getMachineType());
        item.put("productName", r.getProductName());
        item.put("specification", r.getSpecification());
        item.put("productionQty", r.getProductionQty());
        item.put("qualifiedQty", r.getQualifiedQty());
        item.put("defectQty", r.getDefectQty());
        item.put("defectDesc", r.getDefectDesc());
        item.put("productCodeStart", r.getProductCodeStart());
        item.put("productCodeEnd", r.getProductCodeEnd());
        item.put("shift", r.getShift());
        item.put("machineHours", r.getMachineHours());
        item.put("cavityCount", r.getCavityCount());
        item.put("cavityBlockedCount", r.getCavityBlockedCount());
        item.put("moldMaterialTypes", r.getMoldMaterialTypes());
        item.put("moldBlockedProducts", r.getMoldBlockedProducts());
        item.put("remark", r.getRemark());
        item.put("robotArm", r.getRobotArm());
        item.put("abnormality", r.getAbnormality());
        item.put("abnormalStart", r.getAbnormalStart());
        item.put("abnormalEnd", r.getAbnormalEnd());
        item.put("totalMoldShots", r.getTotalMoldShots());
        item.put("workOrderCode", r.getWorkOrderCode());
        item.put("materialCode", r.getMaterialCode());
        item.put("hasPhoto", r.getMaterialPhoto() != null && !r.getMaterialPhoto().isBlank());
        item.put("hasTagPhoto", r.getMaterialTagPhoto() != null && !r.getMaterialTagPhoto().isBlank());
        item.put("hasLabelPhoto", r.getLabelPhoto() != null && !r.getLabelPhoto().isBlank());
        item.put("status", r.getStatus());
        item.put("submittedAt", r.getSubmittedAt());
        item.put("createdAt", r.getCreatedAt());
        item.put("updatedAt", r.getUpdatedAt());
        return item;
    }

    private String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private LocalDate tryParseImportDate(String s) {
        if (s == null || s.isBlank()) return null;
        String t = s.trim().replace('/', '-').replace('.', '-');
        if (t.length() > 10) t = t.substring(0, 10);
        try {
            return LocalDate.parse(t);
        } catch (Exception e) {
            return null;
        }
    }

    private BigDecimal safeDecimal(Object o) {
        if (o == null || String.valueOf(o).isBlank()) return BigDecimal.ZERO;
        try {
            String s = String.valueOf(o).replace(",", "").replace("小时", "").replace("h", "").replace("H", "").trim();
            if (s.isEmpty()) return BigDecimal.ZERO;
            return new BigDecimal(s);
        } catch (Exception e) {
            return BigDecimal.ZERO;
        }
    }

    private int safeInt(Object o, int def) {
        if (o == null || String.valueOf(o).isBlank()) return def;
        try {
            return safeDecimal(o).intValue();
        } catch (Exception e) {
            return def;
        }
    }

    private LocalDateTime safeDateTime(Object o) {
        if (o == null || String.valueOf(o).isBlank()) return null;
        try {
            return toDateTime(o, "时间");
        } catch (Exception e) {
            return null;
        }
    }

    private boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private String photoOrNull(Object o) {
        String s = text(o, null);
        return s == null || s.isBlank() ? null : s;
    }

    private LocalDateTime toDateTime(Object o, String label) {
        if (o == null || String.valueOf(o).isBlank()) return null;
        String s = String.valueOf(o).trim();
        try {
            return LocalDateTime.parse(s, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        } catch (Exception ignored) { }
        for (String pattern : new String[]{"yyyy-MM-dd HH:mm", "yyyy-MM-dd HH:mm:ss", "yyyy/MM/dd HH:mm", "yyyy/MM/dd HH:mm:ss"}) {
            try {
                return LocalDateTime.parse(s, DateTimeFormatter.ofPattern(pattern));
            } catch (Exception ignored) { }
        }
        try {
            return LocalDate.parse(s.length() > 10 ? s.substring(0, 10) : s).atStartOfDay();
        } catch (Exception e) {
            throw new BusinessException(label + "格式不正确");
        }
    }

    /**
     * 机台类型对应的型腔数 / 模具型物料种类数量：
     * 1*1、1*2、1*4、1*8 = 1；1+1、2+2、4+4、8+8 = 2；1+1+1 = 3。
     */
    private int calcMoldCount(String machineType) {
        if (machineType == null) return 0;
        String t = machineType.replace(" ", "").replace("×", "*").replace("＋", "+");
        if ("1+1+1".equals(t)) return 3;
        if (Set.of("1+1", "2+2", "4+4", "8+8").contains(t)) return 2;
        if (Set.of("1*1", "1*2", "1*4", "1*8").contains(t)) return 1;
        return 0;
    }

    private String currentUsername() {
        try {
            return String.valueOf(SecurityContextHolder.getContext().getAuthentication().getName());
        } catch (Exception e) {
            throw new BusinessException(401, "未登录或登录已过期");
        }
    }

    private LocalDate parseDate(String date) {
        if (date == null || date.isBlank()) return LocalDate.now();
        try {
            return LocalDate.parse(date);
        } catch (Exception e) {
            throw new BusinessException("日期格式应为 YYYY-MM-DD");
        }
    }

    private String text(Object o, String def) {
        return o == null ? def : String.valueOf(o);
    }

    private int toInt(Object o, int def) {
        if (o == null || String.valueOf(o).isBlank()) return def;
        try {
            return new BigDecimal(String.valueOf(o)).intValue();
        } catch (Exception e) {
            throw new BusinessException("次品数量格式不正确");
        }
    }

    private BigDecimal toDecimal(Object o, BigDecimal def) {
        if (o == null || String.valueOf(o).isBlank()) return def;
        try {
            return new BigDecimal(String.valueOf(o));
        } catch (Exception e) {
            throw new BusinessException("总机时格式不正确");
        }
    }

    private Long toLong(Object o) {
        if (o == null || String.valueOf(o).isBlank()) return null;
        try {
            return Long.valueOf(String.valueOf(o));
        } catch (Exception e) {
            throw new BusinessException("记录 ID 不正确");
        }
    }
}