-- 删除演示/虚拟考勤数据，考勤名单改为实时读取基础档案中的真实人员
DELETE FROM attendance_cell WHERE emp_id LIKE 'EMP%';
DELETE FROM attendance_setting WHERE emp_id LIKE 'EMP%' OR emp_id IN ('mgmt', 'worker');
