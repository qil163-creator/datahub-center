package cn.iocoder.yudao.module.asset.dal.mysql.market;

import cn.iocoder.yudao.framework.mybatis.core.mapper.BaseMapperX;
import cn.iocoder.yudao.framework.mybatis.core.query.LambdaQueryWrapperX;
import cn.iocoder.yudao.module.asset.controller.admin.market.vo.MarketApiDocumentImpactRespVO.Document;
import cn.iocoder.yudao.module.asset.dal.dataobject.market.MarketResourceEndpointDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface MarketResourceEndpointMapper extends BaseMapperX<MarketResourceEndpointDO> {

    /** 与集市消费目录一致，只列出已发布的资产及其绑定。 */
    @Select("""
            SELECT DISTINCT a.id AS "assetId", a.asset_name AS "assetName", a.published_version AS "assetVersion"
            FROM dh_market_resource_endpoint e JOIN dh_asset_data_asset a ON a.id=e.asset_id
            WHERE e.api_id=#{apiId} AND e.endpoint_type=1 AND e.deleted=0 AND a.deleted=0 AND a.status=1
            ORDER BY a.id LIMIT 101
            """)
    List<Document> selectPublishedDocumentImpacts(@Param("apiId") long apiId);

    /**
     * 按资产编号查询市场资源端点列表。
     */
    default List<MarketResourceEndpointDO> selectListByAssetId(Long assetId) {
        return selectList(new LambdaQueryWrapperX<MarketResourceEndpointDO>()
                .eq(MarketResourceEndpointDO::getAssetId, assetId)
                .eq(MarketResourceEndpointDO::getEndpointType, MarketResourceEndpointDO.TYPE_API)
                .orderByDesc(MarketResourceEndpointDO::getId));
    }

    /**
     * 按资产与API查询市场资源端点。
     */
    default MarketResourceEndpointDO selectByAssetAndApi(Long assetId, Long apiId) {
        return selectOne(new LambdaQueryWrapperX<MarketResourceEndpointDO>()
                .eq(MarketResourceEndpointDO::getAssetId, assetId)
                .eq(MarketResourceEndpointDO::getApiId, apiId)
                .eq(MarketResourceEndpointDO::getEndpointType, MarketResourceEndpointDO.TYPE_API)
                .last("LIMIT 1"));
    }
}
