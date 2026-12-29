-- 计划明细保存工单派工单号，编制计划/生产计划列表在工单号后展示
ALTER TABLE plan_item
  ADD COLUMN hub_pg_no VARCHAR(64) NULL COMMENT '派工单号' AFTER wo_no;
UPDATE plan_item pi
  JOIN work_order wo ON wo.order_no = pi.wo_no
SET pi.hub_pg_no = wo.hub_pg_no
WHERE pi.hub_pg_no IS NULL AND wo.hub_pg_no IS NOT NULL;