-- 注塑车间工作明细新增“事项说明”列
ALTER TABLE employee_injection_report ADD COLUMN item_desc VARCHAR(500) NULL COMMENT '事项说明' AFTER remark;