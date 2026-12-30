-- 排产/生产计划/生产报表「用料」与工单管理保持一致：统一使用派工单用料明细（work_order.feed_material）
ALTER TABLE plan_work_order MODIFY COLUMN material VARCHAR(500) NULL;
ALTER TABLE plan_item MODIFY COLUMN material VARCHAR(500) NULL;

UPDATE plan_work_order p
JOIN work_order w ON p.external_id = w.external_id
SET p.material = LEFT(COALESCE(NULLIF(w.feed_material, ''), w.material, ''), 500)
WHERE w.feed_material IS NOT NULL AND w.feed_material <> '';

UPDATE plan_item i
JOIN plan_work_order p ON i.wo_id = CONCAT('pwo_', p.id)
SET i.material = p.material
WHERE p.material IS NOT NULL AND p.material <> '';