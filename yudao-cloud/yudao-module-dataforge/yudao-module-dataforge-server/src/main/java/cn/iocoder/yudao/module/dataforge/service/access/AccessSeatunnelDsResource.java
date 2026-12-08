package cn.iocoder.yudao.module.dataforge.service.access;

import cn.hutool.crypto.digest.DigestUtil;
import cn.hutool.json.JSONObject;
import cn.iocoder.yudao.framework.dolphinscheduler.DolphinSchedulerClient;
import cn.iocoder.yudao.framework.dolphinscheduler.api.ResourceApi;
import cn.iocoder.yudao.framework.dolphinscheduler.model.NativeTaskParameters;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** 保存接入运行冻结的作业文件，DS 任务参数只引用其资源名。 */
final class AccessSeatunnelDsResource {

    private AccessSeatunnelDsResource() {
    }

    static String store(DolphinSchedulerClient ds, long runId, String raw, String format) {
        if (runId <= 0) {
            throw new IllegalArgumentException("接入运行编号无效");
        }
        NativeSeatunnelConfig.validate(raw, format);
        String suffix = "json".equals(NativeSeatunnelConfig.normalizeFormat(format)) ? ".json" : ".conf";
        byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
        String digest = DigestUtil.sha256Hex(bytes);
        String fileName = "datahub-access-" + runId + "-" + digest + suffix;
        ResourceApi resources = ds.resource();
        var rootResult = requireSuccess(resources.queryResourceBaseDir("FILE"));
        if (!(rootResult.get("data") instanceof String root) || root.isBlank()) {
            throw new IllegalStateException("DS 未返回执行账号的资源根目录");
        }
        String fullName = new NativeTaskParameters.Resource(root + (root.endsWith("/") ? "" : "/") + fileName)
                .resourceName();
        if (!exists(resources, root, fileName, fullName)) {
            try {
                upload(resources, root, fileName, suffix, bytes);
            } catch (RuntimeException unknown) {
                // 创建接口拒绝覆盖，响应丢失或并发创建时按同名文件的实际内容恢复。
                if (!exists(resources, root, fileName, fullName)) {
                    throw new IllegalStateException("未能在 DS 资源中心创建 SeaTunnel 配置文件");
                }
            }
        }
        if (!digest.equals(resources.resourceSha256(fullName, bytes.length))) {
            throw new IllegalStateException("DS SeaTunnel 配置文件与冻结的作业内容不一致");
        }
        return fullName;
    }

    private static boolean exists(ResourceApi resources, String root, String fileName, String fullName) {
        var page = requireSuccess(resources.pagingResourceItemRequest(root, "FILE", fileName, 1, 10))
                .getJSONObject("data");
        var files = page == null ? null : page.getJSONArray("totalList");
        if (files == null) {
            throw new IllegalStateException("DS 未返回资源目录条目");
        }
        return files.stream().anyMatch(entry -> entry instanceof JSONObject file
                && fullName.equals(file.getStr("fullName")));
    }

    private static void upload(ResourceApi resources, String root, String fileName, String suffix,
            byte[] bytes) {
        try {
            Path uploadFile = Files.createTempFile("datahub-seatunnel-", suffix);
            try {
                Files.write(uploadFile, bytes);
                requireSuccess(resources.createFile("FILE", fileName, root, uploadFile.toFile()));
            } finally {
                Files.deleteIfExists(uploadFile);
            }
        } catch (IOException failure) {
            throw new IllegalStateException("无法准备或清理 SeaTunnel 配置上传文件");
        }
    }

    private static JSONObject requireSuccess(JSONObject result) {
        if (result == null || result.getInt("code", -1) != 0) {
            throw new IllegalStateException("DS 资源中心请求失败");
        }
        return result;
    }
}
