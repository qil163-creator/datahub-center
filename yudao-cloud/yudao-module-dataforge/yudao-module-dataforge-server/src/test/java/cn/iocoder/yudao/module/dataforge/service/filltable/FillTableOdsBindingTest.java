package cn.iocoder.yudao.module.dataforge.service.filltable;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.test.core.ut.BaseMockitoUnitTest;
import cn.iocoder.yudao.module.dataforge.controller.admin.filltable.vo.FillTableSaveReqVO;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.database.DatabaseDO;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.filltable.FillTableDO;
import cn.iocoder.yudao.module.dataforge.dal.mysql.database.DatabaseMapper;
import cn.iocoder.yudao.module.dataforge.dal.mysql.filltable.FillTableMapper;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FillTableOdsBindingTest extends BaseMockitoUnitTest {

    @InjectMocks private FillTableServiceImpl service;
    @Mock private FillTableMapper tables;
    @Mock private DatabaseMapper databases;

    @Test
    void localProfileResolvesTheConfiguredOdsDataSource() {
        try (var context = new GenericApplicationContext()) {
            var environment = new MockEnvironment()
                    .withProperty("spring.profiles.active", "local")
                    .withProperty("spring.cloud.nacos.config.enabled", "false")
                    .withProperty("spring.cloud.nacos.discovery.enabled", "false");
            context.setEnvironment(environment);
            new ConfigDataApplicationContextInitializer().initialize(context);
            assertEquals("3", environment.getProperty("yudao.dataforge.fill.ods-database-id"));
        }
    }

    private DatabaseDO configureOds() {
        DatabaseDO target = new DatabaseDO();
        target.setId(81L);
        target.setStatus(0);
        target.setUsageType(2);
        ReflectionTestUtils.setField(service, "odsDatabaseId", 81L);
        when(databases.selectById(81L)).thenReturn(target);
        return target;
    }

    private FillTableSaveReqVO request(String name) {
        FillTableSaveReqVO req = new FillTableSaveReqVO();
        req.setTableEngName(name);
        req.setTableCnName("学生明细");
        return req;
    }

    @Test
    void bindsConfiguredIdAndAddsPrefixExactlyOnce() {
        configureOds();
        for (String name : new String[]{"student", "ods_student"}) {
            var req = request(name);
            service.createFillTable(req);
            assertEquals(81L, req.getDatabaseId());
            assertEquals("ods_student", req.getTableEngName());
        }
        verify(tables, times(2)).insert(any(FillTableDO.class));
    }

    @Test
    void rejectsForeignDatabaseMissingBindingAndDisabledTarget() {
        assertThrows(ServiceException.class, () -> service.createFillTable(request("student")));
        DatabaseDO target = configureOds();
        var req = request("student");
        req.setDatabaseId(9L);
        assertThrows(ServiceException.class, () -> service.createFillTable(req));
        target.setStatus(1);
        assertThrows(ServiceException.class, () -> service.createFillTable(request("student")));
        verifyNoInteractions(tables);
    }

    @Test
    void legacyTemplateStillUsesItsOriginalLocation() {
        FillTableDO old = FillTableDO.builder().id(91L).databaseId(2L).tableEngName("students_info").status(0).build();
        when(tables.selectById(91L)).thenReturn(old);
        when(databases.selectById(2L)).thenReturn(new DatabaseDO());
        var req = request("students_info");
        req.setId(91L);
        service.updateFillTable(req);
        assertEquals(2L, req.getDatabaseId());
        assertEquals("students_info", req.getTableEngName());
        req.setTableEngName("student_archive");
        service.updateFillTable(req);
        assertEquals("student_archive", req.getTableEngName());
    }

    @Test
    void editingExistingOdsKeepsItsOriginalBindingAfterConfigurationChanges() {
        var old = FillTableDO.builder().id(91L).databaseId(2L).tableEngName("ods_old").status(0).build();
        when(tables.selectById(91L)).thenReturn(old);
        when(databases.selectById(2L)).thenReturn(new DatabaseDO());
        var req = request("renamed");
        req.setId(91L);
        service.updateFillTable(req);
        assertEquals("ods_renamed", req.getTableEngName());
        assertEquals(2L, req.getDatabaseId());
        req.setDatabaseId(3L);
        assertThrows(ServiceException.class, () -> service.updateFillTable(req));
    }
}
