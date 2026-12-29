-- 机台命名统一由「N#」改为「N号机」（1号机、38号机…），同步历史排产、变更、工作明细及报工数据
UPDATE plan_item SET machine = REPLACE(machine, '#', '号机') WHERE machine LIKE '%#%';
UPDATE plan_qty_change SET machine = REPLACE(machine, '#', '号机') WHERE machine LIKE '%#%';
UPDATE work_log SET machine = REPLACE(machine, '#', '号机') WHERE machine LIKE '%#%';
UPDATE employee_injection_report SET machine = REPLACE(machine, '#', '号机') WHERE machine LIKE '%#%';
UPDATE production_report
SET report_rows = CAST(REGEXP_REPLACE(CAST(report_rows AS CHAR), '([0-9]+)#', '$1号机') AS JSON)
WHERE CAST(report_rows AS CHAR) REGEXP '[0-9]+#';