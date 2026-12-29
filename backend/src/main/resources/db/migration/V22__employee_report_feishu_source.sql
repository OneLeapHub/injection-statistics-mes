-- 记录报工来源，便于飞书报工表重复导入时按 recordId 更新而不是重复插入
ALTER TABLE employee_injection_report
  ADD COLUMN source VARCHAR(32) NULL COMMENT '数据来源：FEISHU_REPORT/EXCEL/MOBILE',
  ADD COLUMN source_record_id VARCHAR(128) NULL COMMENT '来源记录ID（飞书 record_id）';
CREATE INDEX idx_emp_report_source_record ON employee_injection_report (source_record_id);
