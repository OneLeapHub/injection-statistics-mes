package com.injection.statistics.mes.worklog;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@TableName("work_log")
public class WorkLog {
    @TableId(type = IdType.AUTO)
    private Long id;
    private LocalDate logDate;
    private String rowKey;
    private String machine;
    private String state;
    private String operator;
    private String woNo;
    private Integer started;
    private String startTime;
    private Integer sortOrder;
    private LocalDateTime updatedAt;
    /** 由工单号带出的派工单号（仅展示，不落 work_log 表） */
    @TableField(exist = false)
    private String hubPgNo;
    /** 由工单号带出的产品名称（仅展示，不落 work_log 表） */
    @TableField(exist = false)
    private String productName;
}