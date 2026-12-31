-- 按业务要求清空报工记录、生产报表、注塑车间工作明细三张表的数据
DELETE FROM work_log;
DELETE FROM production_report;
DELETE FROM employee_injection_report;
