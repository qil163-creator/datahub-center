package cn.iocoder.yudao.module.supply.service.dataapi;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.module.supply.controller.admin.dataapi.vo.DataApiPublishPreviewRespVO.Change;
import cn.iocoder.yudao.module.supply.controller.admin.dataapi.vo.DataApiSaveReqVO.FieldItem;
import cn.iocoder.yudao.module.supply.controller.admin.dataapi.vo.DataApiSaveReqVO.ParamItem;
import cn.iocoder.yudao.module.supply.dal.dataobject.dataapi.DataApiDO;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/** 比较已发布快照与候选发布配置；摘要只展示契约元数据。 */
final class DataApiReleaseDiff {

    private DataApiReleaseDiff() { }

    static List<Change> compare(DataApiDO active, DataApiDO draft) {
        List<Change> result = new ArrayList<>();
        var before = active == null ? new DataApiDO() : active;
        compareItems(result, "请求参数", read(before.getRequestParamsJson(), new TypeReference<List<ParamItem>>() {}),
                read(draft.getRequestParamsJson(), new TypeReference<List<ParamItem>>() {}),
                ParamItem::getName, item -> summary(item.getParamType(),
                        Integer.valueOf(1).equals(item.getNullable()) ? "选填" : "必填",
                        StrUtil.isBlank(item.getDefaultValue()) ? "" : "有默认值",
                        item.getDescription()));
        compareItems(result, "返回字段", read(before.getResponseFieldsJson(), new TypeReference<List<FieldItem>>() {}),
                read(draft.getResponseFieldsJson(), new TypeReference<List<FieldItem>>() {}),
                item -> StrUtil.blankToDefault(item.getOutputName(), item.getName()),
                item -> summary(item.getDataType(), item.getName(), item.getModel(),
                        Integer.valueOf(1).equals(item.getDesensitize()) ? "脱敏" : "",
                        item.getTimeFormat(), item.getDescription()));
        compareItems(result, "接口定义", List.of(wire(before)), List.of(wire(draft)), ignored -> "请求地址与协议",
                item -> item);
        if (active != null && !Objects.equals(DataApiContract.contractHash(active), DataApiContract.contractHash(draft))) {
            result.add(new Change("授权合同", "合同摘要", "MODIFIED", "当前合同", "草稿合同"));
        }
        return List.copyOf(result);
    }

    static String wire(DataApiDO api) {
        return summary(api.getMethod(), api.getVersion(), api.getPath(), api.getAuthType(), api.getResultFormat());
    }

    private static <T> List<T> read(String value, TypeReference<List<T>> type) {
        List<T> items = StrUtil.isBlank(value) ? null : JsonUtils.parseObject(value, type);
        return items == null ? List.of() : items;
    }

    private static String summary(Object... values) {
        return java.util.Arrays.stream(values).filter(Objects::nonNull).map(Object::toString)
                .filter(StrUtil::isNotBlank).collect(java.util.stream.Collectors.joining(" · "));
    }

    private static <T> void compareItems(List<Change> result, String section, List<T> before, List<T> after,
            Function<T, String> name, Function<T, String> summary) {
        Map<String, T> previous = byName(before, name);
        Map<String, T> next = byName(after, name);
        var keys = new LinkedHashSet<>(previous.keySet());
        keys.addAll(next.keySet());
        for (String key : keys) {
            T old = previous.get(key);
            T current = next.get(key);
            if (!Objects.equals(old, current)) {
                result.add(new Change(section, key, old == null ? "ADDED" : current == null ? "REMOVED" : "MODIFIED",
                        old == null ? null : summary.apply(old), current == null ? null : summary.apply(current)));
            }
        }
    }

    private static <T> Map<String, T> byName(List<T> items, Function<T, String> key) {
        Map<String, T> result = new LinkedHashMap<>();
        for (T item : items) {
            if (item != null && StrUtil.isNotBlank(key.apply(item))) {
                result.put(key.apply(item), item);
            }
        }
        return result;
    }
}
