-- 排产工单带上派工单号（hub-dispatch.dispatch-head.pg_no），供排产工单详情展示
ALTER TABLE plan_work_order ADD COLUMN hub_pg_no VARCHAR(64) NULL COMMENT '派工单号' AFTER plan_wo_no;