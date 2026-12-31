package com.injection.statistics.mes.plan;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.injection.statistics.mes.common.ApiResponse;
import com.injection.statistics.mes.common.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/plan-work-orders")
@RequiredArgsConstructor
public class PlanWorkOrderController {
    private final PlanWorkOrderMapper mapper;
    private final PlanWorkOrderSyncService syncService;

    @GetMapping
    public ApiResponse<List<PlanWorkOrder>> list(@RequestParam(required = false) String keyword) {
        String kw = keyword == null ? "" : keyword.trim();
        if (!kw.isEmpty() && kw.matches("\\d+")) {
            // 纯数字优先按派工单号搜索，有结果直接返回；没有匹配再回退全字段模糊搜索
            List<PlanWorkOrder> pgRows = mapper.selectList(Wrappers.<PlanWorkOrder>lambdaQuery()
                    .and(w -> w.isNull(PlanWorkOrder::getFinished).or().ne(PlanWorkOrder::getFinished, "已完工"))
                    .like(PlanWorkOrder::getHubPgNo, kw)
                    .orderByDesc(PlanWorkOrder::getReleaseDate).orderByDesc(PlanWorkOrder::getStartDate).orderByDesc(PlanWorkOrder::getId));
            if (pgRows != null && !pgRows.isEmpty()) return ApiResponse.ok(pgRows);
        }
        var query = Wrappers.<PlanWorkOrder>lambdaQuery()
                .and(w -> w.isNull(PlanWorkOrder::getFinished).or().ne(PlanWorkOrder::getFinished, "已完工"))
                .orderByDesc(PlanWorkOrder::getReleaseDate).orderByDesc(PlanWorkOrder::getStartDate).orderByDesc(PlanWorkOrder::getId);
        if (!kw.isEmpty()) {
            query.and(w -> w.like(PlanWorkOrder::getPlanWoNo, kw).or().like(PlanWorkOrder::getHubPgNo, kw)
                    .or().like(PlanWorkOrder::getName, kw)
                    .or().like(PlanWorkOrder::getCustomer, kw).or().like(PlanWorkOrder::getMaterial, kw)
                    .or().like(PlanWorkOrder::getSpec, kw).or().like(PlanWorkOrder::getMold, kw));
        }
        return ApiResponse.ok(mapper.selectList(query));
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('SUPERVISOR','ADMIN')")
    @Transactional
    public ApiResponse<Map<String, Object>> create(@RequestBody PlanWorkOrder body) {
        if (body.getName() == null || body.getName().isBlank()) throw new BusinessException("产品名称不能为空");
        if (body.getPlanWoNo() == null || body.getPlanWoNo().isBlank()) {
            body.setPlanWoNo("WO-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd")) + "-" + String.format("%03d", (System.currentTimeMillis() / 1000) % 1000));
        }
        body.setId(null);
        mapper.insert(body);
        return ApiResponse.ok(Map.of("id", body.getId(), "planWoNo", body.getPlanWoNo()));
    }

    @PostMapping("/sync")
    @PreAuthorize("hasAnyRole('SUPERVISOR','ADMIN')")
    public ApiResponse<Map<String, Object>> sync() {
        return ApiResponse.ok(syncService.syncFromWorkOrders());
    }
}