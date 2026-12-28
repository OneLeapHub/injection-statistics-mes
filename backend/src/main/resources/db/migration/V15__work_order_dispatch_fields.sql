-- 生产订单通知单（总工单）聚合字段：金蝶生产工单 + 集中心生产派工单头/用料明细
ALTER TABLE work_order
  ADD COLUMN feed_material VARCHAR(500) NULL COMMENT '用料（hub-dispatch.dispatch-mat 聚合）' AFTER material,
  ADD COLUMN corresponding_product VARCHAR(500) NULL COMMENT '对应成品(状态)' AFTER feed_material,
  ADD COLUMN customer_part_spec VARCHAR(500) NULL COMMENT '客户料号/规格' AFTER corresponding_product,
  ADD COLUMN cycle_seconds DECIMAL(18,2) NULL DEFAULT 0 COMMENT '周期(s)' AFTER customer_part_spec,
  ADD COLUMN daily_output DECIMAL(18,2) NULL DEFAULT 0 COMMENT '日产量' AFTER cycle_seconds,
  ADD COLUMN gate_total_weight DECIMAL(18,4) NULL DEFAULT 0 COMMENT '浇口总重量' AFTER daily_output,
  ADD COLUMN product_net_weight DECIMAL(18,4) NULL DEFAULT 0 COMMENT '产品净重' AFTER gate_total_weight,
  ADD COLUMN gate_unit_weight DECIMAL(18,4) NULL DEFAULT 0 COMMENT '含浇口单重' AFTER product_net_weight,
  ADD COLUMN hub_pg_no VARCHAR(64) NULL COMMENT '本地派工单号 pg_no' AFTER gate_unit_weight,
  ADD COLUMN hub_ppbom_no VARCHAR(64) NULL COMMENT '金蝶 PPBOM 单号' AFTER hub_pg_no,
  ADD COLUMN hub_wms_pgd_no VARCHAR(64) NULL COMMENT 'WMS 派工单号' AFTER hub_ppbom_no,
  ADD COLUMN start_time_text VARCHAR(32) NULL COMMENT '金蝶开工时间原文（含时分秒）' AFTER hub_wms_pgd_no,
  ADD COLUMN finish_time_text VARCHAR(32) NULL COMMENT '金蝶完工时间原文（含时分秒）' AFTER start_time_text;