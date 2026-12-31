package com.injection.statistics.mes.sync;

import com.injection.statistics.mes.employee.EmployeeReportSyncService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Map;

/**
 * 应用启动后立即按注塑工作报工兜底回填近 7 天仍为草稿的生产报表，
 * 避免部署后要等下一次定时任务才刷新历史日期。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.sync", name = "enabled", havingValue = "true", matchIfMissing = true)
public class StartupReportBackfillRunner {
    private final EmployeeReportSyncService employeeReportSyncService;

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        try {
            Map<String, Object> result = employeeReportSyncService.backfillRecentDraftReports(7);
            Object dates = result.get("dates");
            if (dates instanceof Collection<?> c && !c.isEmpty()) {
                log.info("启动后自动回填草稿生产报表：{} 天（{}），更新 {} 行，新增 {} 行，未匹配 {} 条",
                        c.size(), dates, result.get("rows"), result.get("createdRows"), result.get("unmatched"));
            }
        } catch (Exception e) {
            log.warn("启动后自动回填草稿生产报表失败：{}", e.getMessage());
        }
    }
}
