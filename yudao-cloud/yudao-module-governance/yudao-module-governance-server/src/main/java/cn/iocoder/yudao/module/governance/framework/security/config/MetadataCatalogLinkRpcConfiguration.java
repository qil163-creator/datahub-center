package cn.iocoder.yudao.module.governance.framework.security.config;

import cn.iocoder.yudao.framework.common.enums.WebFilterOrderEnum;
import cn.iocoder.yudao.module.governance.api.metadata.MetadataCatalogLinkApi;
import cn.iocoder.yudao.module.governance.framework.security.StandardTermRpcFilter;
import cn.iocoder.yudao.module.governance.framework.security.StandardTermRpcProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 只保护目录挂接操作路径，复用资产服务证书指纹及轮换配置。 */
@Configuration(proxyBeanMethods = false)
public class MetadataCatalogLinkRpcConfiguration {

    @Bean
    public FilterRegistrationBean<StandardTermRpcFilter> metadataCatalogLinkRpcFilter(
            StandardTermRpcProperties properties) {
        var registration = new FilterRegistrationBean<>(new StandardTermRpcFilter(properties::getPeers));
        registration.addUrlPatterns(MetadataCatalogLinkApi.PATH);
        registration.setOrder(WebFilterOrderEnum.TENANT_CONTEXT_FILTER - 3);
        registration.setName("metadataCatalogLinkRpcFilter");
        return registration;
    }

}
