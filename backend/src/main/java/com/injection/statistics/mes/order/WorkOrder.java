package com.injection.statistics.mes.order;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@TableName("work_order")
public class WorkOrder {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String orderNo;
    private String customer;
    private String mold;
    /** 生产车间（金蝶工单 FWorkShopID.FName，多明细行时优先取注塑车间行） */
    private String workshop;
    private String material;
    /** 用料：hub-dispatch.dispatch-mat 主料明细聚合 */
    private String feedMaterial;
    /** 对应成品(状态) */
    private String correspondingProduct;
    /** 客户料号/规格 */
    private String customerPartSpec;
    private BigDecimal cycleSeconds;
    private BigDecimal dailyOutput;
    private BigDecimal gateTotalWeight;
    private BigDecimal productNetWeight;
    private BigDecimal gateUnitWeight;
    /** 集成本地派工单号 / 金蝶 PPBOM 单号 / WMS 派工单号 */
    private String hubPgNo;
    private String hubPpbomNo;
    private String hubWmsPgdNo;
    /** 金蝶 FStartDate / FFinishDate 原文 */
    private String startTimeText;
    private String finishTimeText;
    private String name;
    private String model;
    private LocalDate orderDate;
    private BigDecimal reqQty;
    private LocalDate startDate;
    /** 报工记录里的实际开工日期（取最早一条已开工报工的 log_date，不落 work_order 表） */
    @TableField(exist = false)
    private LocalDate actualStartDate;
    private LocalDate finishDate;
    private BigDecimal doneQty;
    private String status;
    private String sales;
    private String process;
    /** 模穴数：优先取金蝶工单模穴数字段，取不到时可在工单管理手工维护 */
    private Integer cavities;
    private String remark;
    private String planRemark;
    /** 系统备注：本系统人工维护，金蝶同步不会覆盖 */
    private String systemRemark;
    private String source;
    private String externalId;
    @TableLogic
    private Integer deleted;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}