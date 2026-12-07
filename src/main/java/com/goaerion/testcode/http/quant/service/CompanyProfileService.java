package com.goaerion.testcode.http.quant.service;

import com.goaerion.testcode.http.quant.entity.TdCompanyProfile;

import java.util.List;

/**
 * 公司概况服务：Twelve Data /profile 数据落库与查询（td_company_profile）
 */
public interface CompanyProfileService {

    /**
     * 幂等保存单条公司概况：按 (symbol, mic_code) 存在则更新，否则新增
     */
    void save(TdCompanyProfile profile);

    /**
     * 幂等批量保存公司概况，返回处理条数
     */
    int saveBatch(List<TdCompanyProfile> profiles);

    /**
     * 精确查询：标的代码 + 市场标识码；micCode 为空时退化为仅按 symbol 查询（取第一条）
     */
    TdCompanyProfile get(String symbol, String micCode);

    /**
     * 查询标的所有交易所的上市记录
     */
    List<TdCompanyProfile> listBySymbol(String symbol);

    /**
     * 按板块查询
     */
    List<TdCompanyProfile> listBySector(String sector);

    /**
     * 按国家查询
     */
    List<TdCompanyProfile> listByCountry(String country);
}