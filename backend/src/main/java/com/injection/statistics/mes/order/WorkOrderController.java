package com.injection.statistics.mes.order;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.injection.statistics.mes.common.ApiResponse;
import com.injection.statistics.mes.common.BusinessException;
import com.injection.statistics.mes.common.PageResult;
import com.injection.statistics.mes.plan.PlanWorkOrderSyncService;
import com.injection.statistics.mes.system.SettingService;
import com.injection.statistics.mes.sync.SyncLog;
import com.injection.statistics.mes.sync.SyncLogMapper;
import com.injection.statistics.mes.worklog.WorkLog;
import com.injection.statistics.mes.worklog.WorkLogMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/work-orders")
@RequiredArgsConstructor
@PreAuthorize("hasAnyRole('STAT','ADMIN')")
public class WorkOrderController {
    private final WorkOrderMapper mapper;
    private final WorkLogMapper workLogMapper;
    private final PlanWorkOrderSyncService planWorkOrderSyncService;
    private final SyncLogMapper syncLogMapper;
    private final SettingService settingService;
    private final ObjectMapper objectMapper;

    @GetMapping
    public ApiResponse<PageResult<WorkOrder>> list(@RequestParam(required = false) String status,
                                                   @RequestParam(required = false) String keyword,
                                                   @RequestParam(required = false) String date,
                                                   @RequestParam(defaultValue = "1") long page,
                                                   @RequestParam(defaultValue = "50") long size) {
        var query = Wrappers.<WorkOrder>lambdaQuery();
        if (status != null && !status.isBlank()) query.eq(WorkOrder::getStatus, status);
        LocalDate dateVal = (date != null && !date.isBlank()) ? LocalDate.parse(date) : null;
        if (dateVal != null) query.le(WorkOrder::getOrderDate, dateVal);
        query.orderByDesc(WorkOrder::getOrderDate).orderByDesc(WorkOrder::getId);
        String kw = keyword == null ? "" : keyword.trim();
        Page<WorkOrder> p;
        // 搜索纯数字时优先按派工单号（hub_pg_no）搜索；有派工单结果就直接返回，没有结果再回退全字段模糊搜索
        if (!kw.isEmpty() && kw.matches("\\d+")) {
            var pgQuery = Wrappers.<WorkOrder>lambdaQuery();
            if (status != null && !status.isBlank()) pgQuery.eq(WorkOrder::getStatus, status);
            if (dateVal != null) pgQuery.le(WorkOrder::getOrderDate, dateVal);
            pgQuery.like(WorkOrder::getHubPgNo, kw).orderByDesc(WorkOrder::getOrderDate).orderByDesc(WorkOrder::getId);
            p = mapper.selectPage(new Page<>(page, size), pgQuery);
            if (p.getTotal() == 0) {
                query.and(w -> w.like(WorkOrder::getOrderNo, kw).or().like(WorkOrder::getHubPgNo, kw)
                        .or().like(WorkOrder::getName, kw)
                        .or().like(WorkOrder::getCustomer, kw).or().like(WorkOrder::getMold, kw));
                p = mapper.selectPage(new Page<>(page, size), query);
            }
        } else {
            if (!kw.isEmpty()) {
                query.and(w -> w.like(WorkOrder::getOrderNo, kw).or().like(WorkOrder::getHubPgNo, kw)
                        .or().like(WorkOrder::getName, kw)
                        .or().like(WorkOrder::getCustomer, kw).or().like(WorkOrder::getMold, kw));
            }
            p = mapper.selectPage(new Page<>(page, size), query);
        }
        fillActualStartDates(p.getRecords());
        return ApiResponse.ok(new PageResult<>(p.getRecords(), p.getTotal(), page, size, null, false));
    }

    /**
     * 工单的“实际开工日期”取自报工记录：以派工单号（hubPgNo）为主匹配确认开工的报工日期，
     * 同一派工单有多条已开工记录时取最早一条；旧数据没有派工单号时回退按工单号（orderNo）匹配。
     */
    private void fillActualStartDates(List<WorkOrder> records) {
        if (records == null || records.isEmpty()) return;
        // 同时兼容单工单号（wo_no）和同一机台多派工单（extra_orders），保证 PC/移动端开工状态一致
        List<WorkLog> logs = workLogMapper.selectList(Wrappers.<WorkLog>lambdaQuery()
                .eq(WorkLog::getStarted, 1)
                .isNotNull(WorkLog::getLogDate)
                .orderByAsc(WorkLog::getLogDate)
                .orderByAsc(WorkLog::getStartTime)
                .orderByAsc(WorkLog::getId));
        Map<String, LocalDate> earliestByPg = new HashMap<>();
        Map<String, LocalDate> earliestByWo = new HashMap<>();
        for (WorkLog log : logs) {
            if (log.getLogDate() == null) continue;
            String primary = log.getWoNo() == null ? "" : log.getWoNo().trim();
            if (!primary.isEmpty()) {
                if (primary.toUpperCase().startsWith("PG")) earliestByPg.putIfAbsent(primary, log.getLogDate());
                else earliestByWo.putIfAbsent(primary, log.getLogDate());
            }
            if (log.getExtraOrders() == null || log.getExtraOrders().isBlank()) continue;
            try {
                JsonNode arr = objectMapper.readTree(log.getExtraOrders());
                if (arr != null && arr.isArray()) {
                    for (JsonNode o : arr) {
                        String wo = o.path("woNo").asText("").trim();
                        String pg = o.path("hubPgNo").asText("").trim();
                        if (!pg.isEmpty()) earliestByPg.putIfAbsent(pg, log.getLogDate());
                        if (!wo.isEmpty()) earliestByWo.putIfAbsent(wo, log.getLogDate());
                    }
                }
            } catch (Exception ignored) { }
        }
        for (WorkOrder wo : records) {
            String pg = wo.getHubPgNo() == null ? "" : wo.getHubPgNo().trim();
            LocalDate start = null;
            if (!pg.isEmpty()) {
                start = earliestByPg.get(pg);
                if (start == null) start = earliestByPg.get(pg.toUpperCase());
            }
            if (start == null && wo.getOrderNo() != null) {
                start = earliestByWo.get(wo.getOrderNo().trim());
            }
            wo.setActualStartDate(start);
            if (start != null && !"已完工".equals(wo.getStatus()) && !"生产中".equals(wo.getStatus())) {
                wo.setStatus("生产中");
                if (wo.getStartDate() == null) wo.setStartDate(start);
                mapper.updateById(wo);
                planWorkOrderSyncService.syncOne(wo);
            }
        }
    }

    @GetMapping("/incremental")
    public ApiResponse<Map<String, Object>> incremental(@RequestParam(defaultValue = "0") long cursor,
                                                        @RequestParam(defaultValue = "100") int limit) {
        int safeLimit = Math.min(Math.max(limit, 1), 500);
        List<WorkOrder> records = mapper.selectList(Wrappers.<WorkOrder>lambdaQuery()
                .gt(WorkOrder::getId, cursor).orderByAsc(WorkOrder::getId).last("LIMIT " + (safeLimit + 1)));
        boolean hasMore = records.size() > safeLimit;
        if (hasMore) records = records.subList(0, safeLimit);
        String nextCursor = records.isEmpty() ? String.valueOf(cursor) : String.valueOf(records.get(records.size() - 1).getId());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("records", records);
        result.put("items", records);
        result.put("nextCursor", nextCursor);
        result.put("hasMore", hasMore);
        result.put("count", records.size());
        return ApiResponse.ok(result);
    }

    @GetMapping("/{id}")
    public ApiResponse<WorkOrder> detail(@PathVariable Long id) {
        WorkOrder wo = mapper.selectById(id);
        if (wo == null) throw new BusinessException(404, "工单不存在");
        fillActualStartDates(List.of(wo));
        return ApiResponse.ok(wo);
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('STAT','ADMIN')")
    @Transactional
    public ApiResponse<Map<String, Object>> create(@RequestBody WorkOrder body) {
        if (body.getName() == null || body.getName().isBlank()) throw new BusinessException("产品名称不能为空");
        if (body.getOrderNo() == null || body.getOrderNo().isBlank()) {
            body.setOrderNo("WO-" + LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE) + "-" + String.format("%03d", (System.currentTimeMillis() / 1000) % 1000));
        }
        if (mapper.selectCount(Wrappers.<WorkOrder>lambdaQuery().eq(WorkOrder::getOrderNo, body.getOrderNo())) > 0) {
            throw new BusinessException("工单号已存在：" + body.getOrderNo());
        }
        body.setId(null);
        if (body.getStatus() == null || body.getStatus().isBlank()) body.setStatus("待开工");
        if (body.getOrderDate() == null) body.setOrderDate(LocalDate.now());
        if (body.getReqQty() == null) body.setReqQty(BigDecimal.ZERO);
        if (body.getDoneQty() == null) body.setDoneQty(BigDecimal.ZERO);
        mapper.insert(body);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", body.getId());
        result.put("orderNo", body.getOrderNo());
        return ApiResponse.ok(result);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAnyRole('STAT','ADMIN')")
    @Transactional
    public ApiResponse<WorkOrder> update(@PathVariable Long id, @RequestBody WorkOrder body) {
        WorkOrder existing = require(id);
        if ("已完工".equals(existing.getStatus())) throw new BusinessException("已完工工单已锁定，不能修改");
        body.setId(id);
        body.setOrderNo(existing.getOrderNo());
        body.setStatus(existing.getStatus());
        body.setDoneQty(existing.getDoneQty());
        mapper.updateById(body);
        WorkOrder updated = mapper.selectById(id);
        planWorkOrderSyncService.syncOne(updated);
        return ApiResponse.ok(updated);
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAnyRole('STAT','ADMIN')")
    @Transactional
    public ApiResponse<Map<String, Object>> delete(@PathVariable Long id) {
        WorkOrder existing = require(id);
        if ("已完工".equals(existing.getStatus())) throw new BusinessException("已完工工单已锁定，不能删除");
        mapper.deleteById(id);
        return ApiResponse.ok(Map.of("id", id));
    }

    @PostMapping("/{id}/start")
    @PreAuthorize("hasAnyRole('STAT','ADMIN')")
    @Transactional
    public ApiResponse<WorkOrder> start(@PathVariable Long id) {
        WorkOrder wo = require(id);
        if ("已完工".equals(wo.getStatus())) throw new BusinessException("已完工工单不能重新开工");
        if ("待开工".equals(wo.getStatus())) {
            wo.setStatus("生产中");
            if (wo.getStartDate() == null) wo.setStartDate(LocalDate.now());
            mapper.updateById(wo);
            planWorkOrderSyncService.syncOne(wo);
        }
        return ApiResponse.ok(wo);
    }

    @PostMapping("/{id}/finish")
    @PreAuthorize("hasAnyRole('STAT','ADMIN')")
    @Transactional
    public ApiResponse<WorkOrder> finish(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        WorkOrder wo = require(id);
        if ("已完工".equals(wo.getStatus())) return ApiResponse.ok(wo);
        wo.setStatus("已完工");
        if (wo.getFinishDate() == null) wo.setFinishDate(LocalDate.now());
        if (wo.getStartDate() == null) wo.setStartDate(LocalDate.now());
        if (body != null && body.get("doneQty") != null) {
            wo.setDoneQty(new BigDecimal(String.valueOf(body.get("doneQty"))));
        } else if (wo.getDoneQty() == null || wo.getDoneQty().compareTo(BigDecimal.ZERO) == 0) {
            wo.setDoneQty(wo.getReqQty());
        }
        mapper.updateById(wo);
        planWorkOrderSyncService.syncOne(wo);
        return ApiResponse.ok(wo);
    }

    @PostMapping("/sync")
    @PreAuthorize("hasAnyRole('STAT','ADMIN')")
    @Transactional
    public ApiResponse<Map<String, Object>> sync() {
        long count = mapper.selectCount(null);
        LocalDateTime now = LocalDateTime.now();
        SyncLog log = new SyncLog();
        log.setSource("KINGDEE_WORK_ORDER");
        log.setDirection("pull");
        log.setStatus("SUCCESS");
        log.setTotalCount((int) count);
        log.setSuccessCount((int) count);
        log.setMessage("工单同步完成，共 " + count + " 条");
        log.setStartedAt(now);
        log.setFinishedAt(now);
        syncLogMapper.insert(log);
        settingService.put("ordersSyncAt", now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")), "工单最近同步时间");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", log.getId());
        result.put("syncLogId", log.getId());
        result.put("totalCount", count);
        result.put("syncedAt", now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
        return ApiResponse.ok(result);
    }

    private WorkOrder require(Long id) {
        WorkOrder wo = mapper.selectById(id);
        if (wo == null) throw new BusinessException(404, "工单不存在");
        return wo;
    }
}