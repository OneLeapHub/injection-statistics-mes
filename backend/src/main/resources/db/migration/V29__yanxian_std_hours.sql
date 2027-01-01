-- 按业务要求：严娴（emp_id=d9977d1a）标准工时改为 8 小时
-- 1) 已有的月度设置直接改为 8 小时
UPDATE attendance_setting SET std_hours = 8.00 WHERE emp_id = 'd9977d1a';

-- 2) 没有该员工月度设置的月份补一条 8 小时记录（当前考勤月份、已有月份及 2026-12/2027-01）
INSERT INTO attendance_setting (att_month, worker_group, emp_id, std_hours)
SELECT m.att_month, 'mgmt', 'd9977d1a', 8.00
FROM (
  SELECT DISTINCT att_month FROM attendance_setting
  UNION SELECT IFNULL((SELECT setting_value FROM system_setting WHERE setting_key = 'attendanceMonth' LIMIT 1), DATE_FORMAT(CURDATE(), '%Y-%m'))
  UNION SELECT '2026-12'
  UNION SELECT '2027-01'
) m
WHERE NOT EXISTS (
  SELECT 1 FROM attendance_setting t WHERE t.att_month = m.att_month AND t.emp_id = 'd9977d1a'
);
