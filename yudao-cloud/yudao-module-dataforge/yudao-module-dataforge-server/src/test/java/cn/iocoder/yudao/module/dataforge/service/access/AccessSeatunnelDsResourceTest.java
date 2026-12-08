package cn.iocoder.yudao.module.dataforge.service.access;

import cn.hutool.crypto.digest.DigestUtil;
import cn.hutool.json.JSONObject;
import cn.iocoder.yudao.framework.dolphinscheduler.DolphinSchedulerClient;
import cn.iocoder.yudao.framework.dolphinscheduler.api.ResourceApi;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AccessSeatunnelDsResourceTest {

    private static final String ROOT = "file:////managed/fixture/resources/";
    private final DolphinSchedulerClient ds = mock(DolphinSchedulerClient.class);
    private final ResourceApi resources = mock(ResourceApi.class);
    private byte[] uploaded;
    private String fullName;
    private Path temporaryFile;
    private boolean loseUploadResponse;

    @BeforeEach
    void resourceCenter() {
        when(ds.resource()).thenReturn(resources);
        when(resources.queryResourceBaseDir("FILE")).thenReturn(success(ROOT));
        when(resources.pagingResourceItemRequest(eq(ROOT), eq("FILE"), anyString(), eq(1), eq(10)))
                .thenAnswer(call -> success(Map.of("totalList", uploaded == null ? List.of()
                        : List.of(Map.of("fullName", fullName)))));
        when(resources.createFile(eq("FILE"), anyString(), eq(ROOT), any(File.class))).thenAnswer(call -> {
            fullName = ROOT + call.getArgument(1, String.class);
            temporaryFile = call.getArgument(3, File.class).toPath();
            uploaded = Files.readAllBytes(temporaryFile);
            if (loseUploadResponse) {
                throw new IllegalStateException("响应丢失");
            }
            return success(null);
        });
        when(resources.resourceSha256(anyString(), anyLong())).thenAnswer(call -> DigestUtil.sha256Hex(uploaded));
    }

    @ParameterizedTest
    @CsvSource({"json,json", "hocon,conf"})
    void retainsOriginalBytesAndReusesVerifiedResource(String format, String extension) {
        String raw = format.equals("json") ? "{\"fixture\":\"中文 ${VAR}\"}\r\n"
                : "# 配置\r\nenv { job.name = ${VAR} }\n";
        byte[] expected = raw.getBytes(StandardCharsets.UTF_8);
        String expectedName = ROOT + "datahub-access-31-" + DigestUtil.sha256Hex(expected) + "." + extension;

        assertThat(AccessSeatunnelDsResource.store(ds, 31, raw, format)).isEqualTo(expectedName);
        assertThat(uploaded).isEqualTo(expected);
        assertThat(temporaryFile).doesNotExist();
        assertThat(AccessSeatunnelDsResource.store(ds, 31, raw, format)).isEqualTo(expectedName);
        verify(resources, times(1)).createFile(anyString(), anyString(), anyString(), any(File.class));
        verify(resources, times(2)).resourceSha256(expectedName, expected.length);
    }

    @Test
    void recoversAnUploadWithLostResponseByHashingActualResource() {
        loseUploadResponse = true;
        String name = AccessSeatunnelDsResource.store(ds, 7, "{}", null);
        verify(resources, times(1)).createFile(anyString(), anyString(), anyString(), any(File.class));
        verify(resources).resourceSha256(name, 2);
        assertThat(temporaryFile).doesNotExist();
    }

    @Test
    void refusesAnExistingFileWithMismatchedContent() {
        uploaded = "ab".getBytes(StandardCharsets.UTF_8);
        fullName = ROOT + "datahub-access-42-" + DigestUtil.sha256Hex("{}") + ".json";
        assertThatThrownBy(() -> AccessSeatunnelDsResource.store(ds, 42, "{}", "json"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("内容不一致");
        verify(resources, never()).createFile(anyString(), anyString(), anyString(), any(File.class));
    }

    @Test
    void stopsWhenResourceCreationFailedWithoutAFile() {
        when(resources.createFile(eq("FILE"), anyString(), eq(ROOT), any(File.class))).thenThrow(
                new IllegalStateException("远端响应含私有配置"));
        assertThatThrownBy(() -> AccessSeatunnelDsResource.store(ds, 42, "{}", null))
                .isInstanceOf(IllegalStateException.class).hasMessage("未能在 DS 资源中心创建 SeaTunnel 配置文件")
                .hasNoCause();
        verify(resources, never()).resourceSha256(anyString(), anyLong());
    }

    private static JSONObject success(Object data) {
        return new JSONObject().set("code", 0).set("data", data);
    }
}
