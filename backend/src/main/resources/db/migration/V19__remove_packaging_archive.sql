-- 移除包装档案（页面已下线该档案，清理历史演示/同步数据）
DELETE FROM archive_record WHERE seg = 'packaging';
