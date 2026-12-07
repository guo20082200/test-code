package com.goaerion.testcode.http.quant.storage;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.goaerion.testcode.http.quant.entity.TdCompanyProfile;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 公司概况 Mapper：查询走 BaseMapper + LambdaQueryWrapper，upsert 见 TdCompanyProfileMapper.xml
 */
@Mapper
public interface TdCompanyProfileMapper extends BaseMapper<TdCompanyProfile> {

    /**
     * 幂等写入单条公司概况：按 (symbol, mic_code) 冲突时更新全部业务字段
     *
     * @return 影响行数（新增或更新均为 1）
     */
    int upsert(TdCompanyProfile profile);

    /**
     * 幂等批量写入公司概况：同一 (symbol, mic_code) 冲突时更新
     *
     * @return 影响行数合计
     */
    int upsertBatch(@Param("list") List<TdCompanyProfile> profiles);
}