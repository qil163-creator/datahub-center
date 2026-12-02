package cn.iocoder.yudao.module.asset.framework.catalog.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Configuration(proxyBeanMethods = false)
public class AssetCatalogExecutionConfiguration {

    @Bean(name = "assetCatalogLinkExecutor", defaultCandidate = false, destroyMethod = "shutdown")
    public ExecutorService assetCatalogLinkExecutor() {
        // 只传递已提交的操作编号，后台线程不继承操作者或请求上下文。
        return new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64),
                Thread.ofPlatform().name("asset-catalog-link-", 1).inheritInheritableThreadLocals(false).factory());
    }
}
