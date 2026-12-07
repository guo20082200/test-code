package com.goaerion.testcode.http.quant.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 公司概况：Twelve Data /profile 接口返回的公司基本信息
 * <p>对应表 td_company_profile，DDL 见 doc/quant/fundamentals/fundamentals.sql
 */
@Data
@TableName("td_company_profile")
public class TdCompanyProfile {

    /** 自增主键（数据库 GENERATED ALWAYS AS IDENTITY 生成） */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 标的代码，如 AAPL；优先股用点号分隔，如 BRK.A */
    private String symbol;

    /** 交易所名称，如 NASDAQ */
    private String exchange;

    /** 交易所市场标识码（MIC，ISO 10383），如 XNGS */
    private String micCode;

    /** 公司名称，如 Apple Inc. */
    private String name;

    /** 所属板块，如 Technology */
    private String sector;

    /** 所属行业，如 Consumer Electronics */
    private String industry;

    /** 员工数量 */
    private Integer employees;

    /** 公司官网 */
    private String website;

    /** 公司简介 */
    private String description;

    /** 证券类型，如 Common Stock */
    private String type;

    /** 首席执行官姓名 */
    private String ceo;

    /** 地址 1（街道） */
    private String address;

    /** 地址 2（部门/楼层等） */
    private String address2;

    /** 城市 */
    private String city;

    /** 邮政编码 */
    private String zip;

    /** 州/省，如 CA */
    private String state;

    /** 国家，如 United States */
    private String country;

    /** 联系电话 */
    private String phone;

    /** 数据拉取时间 */
    private OffsetDateTime fetchedAt;

    /** 数据更新时间 */
    private OffsetDateTime updatedAt;
}