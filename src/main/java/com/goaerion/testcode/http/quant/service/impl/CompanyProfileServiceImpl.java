package com.goaerion.testcode.http.quant.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.goaerion.testcode.http.quant.entity.TdCompanyProfile;
import com.goaerion.testcode.http.quant.storage.TdCompanyProfileMapper;
import com.goaerion.testcode.http.quant.service.CompanyProfileService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 公司概况服务实现
 */
@Service
@RequiredArgsConstructor
public class CompanyProfileServiceImpl implements CompanyProfileService {

    private final TdCompanyProfileMapper tdCompanyProfileMapper;

    @Override
    public void save(TdCompanyProfile profile) {
        tdCompanyProfileMapper.upsert(profile);
    }

    @Override
    @Transactional
    public int saveBatch(List<TdCompanyProfile> profiles) {
        if (profiles == null || profiles.isEmpty()) {
            return 0;
        }
        return tdCompanyProfileMapper.upsertBatch(profiles);
    }

    @Override
    public TdCompanyProfile get(String symbol, String micCode) {
        List<TdCompanyProfile> list = tdCompanyProfileMapper.selectList(new LambdaQueryWrapper<TdCompanyProfile>()
                .eq(TdCompanyProfile::getSymbol, symbol)
                .eq(micCode != null && !micCode.isEmpty(), TdCompanyProfile::getMicCode, micCode)
                .orderByAsc(TdCompanyProfile::getId)
                .last("LIMIT 1"));
        return list.isEmpty() ? null : list.get(0);
    }

    @Override
    public List<TdCompanyProfile> listBySymbol(String symbol) {
        return tdCompanyProfileMapper.selectList(new LambdaQueryWrapper<TdCompanyProfile>()
                .eq(TdCompanyProfile::getSymbol, symbol)
                .orderByAsc(TdCompanyProfile::getId));
    }

    @Override
    public List<TdCompanyProfile> listBySector(String sector) {
        return tdCompanyProfileMapper.selectList(new LambdaQueryWrapper<TdCompanyProfile>()
                .eq(TdCompanyProfile::getSector, sector)
                .orderByAsc(TdCompanyProfile::getSymbol));
    }

    @Override
    public List<TdCompanyProfile> listByCountry(String country) {
        return tdCompanyProfileMapper.selectList(new LambdaQueryWrapper<TdCompanyProfile>()
                .eq(TdCompanyProfile::getCountry, country)
                .orderByAsc(TdCompanyProfile::getSymbol));
    }
}