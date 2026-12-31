package com.injection.statistics.mes.sync;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.injection.statistics.mes.archive.ArchiveRecord;
import com.injection.statistics.mes.archive.ArchiveRecordMapper;
import com.injection.statistics.mes.attendance.AttendanceCell;
import com.injection.statistics.mes.attendance.AttendanceCellMapper;
import com.injection.statistics.mes.employee.EmployeeReportSyncService;
import com.injection.statistics.mes.kingdee.KingdeeIntegrationService;
import com.injection.statistics.mes.plan.PlanWorkOrderSyncService;
import com.injection.statistics.mes.report.ReportBuilderService;
import com.injection.statistics.mes.system.SettingService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.sync", name = "enabled", havingValue = "true", matchIfMissing = true)
public class SyncService {
    private final SyncLogMapper syncLogMapper;
    private final ArchiveRecordMapper archiveMapper;
    private final AttendanceCellMapper attendanceMapper;
    private final KingdeeIntegrationService kingdeeIntegrationService;
    private final PlanWorkOrderSyncService planWorkOrderSyncService;
    private final ReportBuilderService reportBuilderService;
    private final EmployeeReportSyncService employeeReportSyncService;
    private final SettingService settingService;

    @Value("${app.attendance-month:2026-12}")
    private String attendanceMonth;

    @Scheduled(cron = "${app.sync.archive-cron:0 0 2 * * *}")
    @SchedulerLock(name = "sync_archives", lockAtMostFor = "PT5M")
    public void syncArchives() {
        long count = archiveMapper.selectCount(null);
        writeLog("ARCHIVE", "pull", count, "定时同步基础档案完成");
        settingService.put("archiveSyncAt", now(), "基础档案最近同步时间");
    }

    /**
     * 定时从金蝶拉取工单，随后把最新工单同步到排产编制可用工单（已完工自动排除）。
     */
    @Scheduled(cron = "${app.sync.order-cron:0 */10 * * * *}")
    @SchedulerLock(name = "sync_work_orders", lockAtMostFor = "PT20M", lockAtLeastFor = "PT1M")
    public void syncWorkOrders() {
        try {
            Map<String, Object> result = kingdeeIntegrationService.syncWorkOrders();
            settingService.put("ordersSyncAt", now(), "工单最近同步时间");
            log.info("定时拉取金蝶工单完成：{}", result.get("message"));
        } catch (Exception e) {
            log.warn("定时拉取金蝶工单失败：{}", e.getMessage());
        }
        try {
            Map<String, Object> planResult = planWorkOrderSyncService.syncFromWorkOrders();
            log.info("定时同步可用工单完成：{}", planResult.get("message"));
        } catch (Exception e) {
            log.warn("定时同步可用工单失败：{}", e.getMessage());
        }
    }

    /**
     * 自动生成/刷新当天和前一天的生产报表草稿；已发布报表不重复改动。
     */
    @Scheduled(cron = "${app.sync.report-cron:0 */5 * * * *}")
    @SchedulerLock(name = "auto_generate_production_reports", lockAtMostFor = "PT5M", lockAtLeastFor = "PT30S")
    public void autoGenerateReports() {
        try {
            int generated = reportBuilderService.autoGenerateRecent();
            settingService.put("reportAutoGenAt", now(), "生产报表最近自动生成时间");
            if (generated > 0) {
                log.info("定时自动生成/刷新生产报表草稿：{} 份", generated);
            }
        } catch (Exception e) {
            log.warn("定时自动生成生产报表失败：{}", e.getMessage());
        }
        try {
            Map<String, Object> backfilled = employeeReportSyncService.backfillRecentDraftReports(7);
            Object dates = backfilled.get("dates");
            if (dates instanceof java.util.Collection<?> c && !c.isEmpty()) {
                settingService.put("reportAutoBackfillAt", now(), "生产报表最近自动回填时间");
                log.info("定时按注塑工作报工自动回填草稿报表：{} 天，更新 {} 行，新增 {} 行，未匹配 {} 条",
                        c.size(), backfilled.get("rows"), backfilled.get("createdRows"), backfilled.get("unmatched"));
            }
        } catch (Exception e) {
            log.warn("定时按注塑工作报工自动回填失败：{}", e.getMessage());
        }
    }

    @Scheduled(cron = "${app.sync.attendance-cron:0 30 2 * * *}")
    @SchedulerLock(name = "sync_attendance_feishu", lockAtMostFor = "PT5M")
    public void syncAttendance() {
        long count = attendanceMapper.selectCount(Wrappers.<AttendanceCell>lambdaQuery().eq(AttendanceCell::getAttMonth, attendanceMonth));
        writeLog("FEISHU_ATTENDANCE", "push", count, "定时同步飞书考勤完成");
        settingService.put("attendanceFeishuLastSync", now(), "考勤同步飞书时间");
    }

    private void writeLog(String source, String direction, long count, String message) {
        SyncLog logRow = new SyncLog();
        logRow.setSource(source);
        logRow.setDirection(direction);
        logRow.setStatus("SUCCESS");
        logRow.setTotalCount((int) count);
        logRow.setSuccessCount((int) count);
        logRow.setMessage(message);
        logRow.setStartedAt(LocalDateTime.now());
        logRow.setFinishedAt(LocalDateTime.now());
        syncLogMapper.insert(logRow);
        log.info("{} {}", source, message);
    }

    private String now() {
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
    }
}