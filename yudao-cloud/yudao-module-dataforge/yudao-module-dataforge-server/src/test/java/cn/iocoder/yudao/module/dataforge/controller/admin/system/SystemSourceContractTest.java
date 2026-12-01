package cn.iocoder.yudao.module.dataforge.controller.admin.system;

import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.jackson.config.YudaoJacksonAutoConfiguration;
import cn.iocoder.yudao.module.dataforge.controller.admin.system.vo.SystemSourcePageReqVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.system.vo.SystemSourceSaveReqVO;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.systemsource.SystemSourceDO;
import cn.iocoder.yudao.module.dataforge.dal.mysql.systemsource.SystemSourceMapper;
import cn.iocoder.yudao.module.dataforge.service.system.SystemSourceServiceImpl;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SystemSourceContractTest {

    private final JsonMapper json = JsonMapper.builder()
            .addModule(new YudaoJacksonAutoConfiguration().timestampSupportModuleBean())
            .build();

    @Test
    void preservesHighDepartmentAndOwnerIdsThroughWriteAndRead() {
        var req = json.readValue("""
                {"id":7,"name":"来源系统","type":"BUSINESS","sortOrder":0,"status":0,
                 "deptId":"9007199254740993","ownerUserId":"9007199254740995"}
                """, SystemSourceSaveReqVO.class);

        var mapper = mock(SystemSourceMapper.class);
        var service = new SystemSourceServiceImpl();
        ReflectionTestUtils.setField(service, "systemSourceMapper", mapper);
        var controller = new SystemSourceController();
        ReflectionTestUtils.setField(controller, "systemSourceService", service);

        assertEquals(7L, controller.createSystemSource(req).getCheckedData());
        var inserted = ArgumentCaptor.forClass(SystemSourceDO.class);
        verify(mapper).insert(inserted.capture());
        var record = inserted.getValue();
        assertEquals(9007199254740993L, record.getDeptId());
        assertEquals(9007199254740995L, record.getOwnerUserId());

        when(mapper.selectById(7L)).thenReturn(record);
        service.updateSystemSource(req);
        var updated = ArgumentCaptor.forClass(SystemSourceDO.class);
        verify(mapper).updateById(updated.capture());
        assertEquals(record.getDeptId(), updated.getValue().getDeptId());
        assertEquals(record.getOwnerUserId(), updated.getValue().getOwnerUserId());

        var detail = controller.getSystemSource(7L).getCheckedData();
        var detailJson = json.readTree(json.writeValueAsString(detail));
        assertTrue(detailJson.get("deptId").isString());
        assertEquals("9007199254740993", detailJson.get("deptId").asString());
        assertEquals("9007199254740995", detailJson.get("ownerUserId").asString());

        var filter = new SystemSourcePageReqVO();
        filter.setDeptId(record.getDeptId());
        when(mapper.selectPage(filter)).thenReturn(new PageResult<>(List.of(record), 1L));
        var page = controller.getSystemSourcePage(filter).getCheckedData();
        assertEquals(record.getDeptId(), page.getList().getFirst().getDeptId());

        record.setDeptId(100L);
        var oldRecord = controller.getSystemSource(7L).getCheckedData();
        var oldJson = json.readTree(json.writeValueAsString(oldRecord));
        assertTrue(oldJson.get("deptId").isNumber());
        assertEquals(100L, oldJson.get("deptId").asLong());
    }
}
