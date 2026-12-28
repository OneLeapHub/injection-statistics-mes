-- 工单系统备注：本系统人工维护，金蝶同步不会覆盖
ALTER TABLE work_order ADD COLUMN system_remark VARCHAR(500) NULL COMMENT '系统备注（人工维护）' AFTER plan_remark;