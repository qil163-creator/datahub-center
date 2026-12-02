package cn.iocoder.yudao.module.dataforge.service.runalert;

import cn.iocoder.yudao.module.dataforge.dal.dataobject.runalert.RunAlertDO;
import cn.iocoder.yudao.module.dataforge.service.operations.FullSyncInstanceService;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.*;

class RunAlertFullSyncProbeTest {

    @Test
    void failedAndQueuedAreObservedSeparatelyAndRequireTimeEvidence() {
        var now = LocalDateTime.of(2026, 12, 2, 12, 0);
        String observed = now.minusHours(1).atZone(ZoneId.systemDefault()).toOffsetDateTime().toString();
        var properties = new RunAlertProperties();

        var observedFailure = new FullSyncInstanceService.Instance(55, "运行55", "FAILURE",
                null, observed, false, 2, null);
        var failed = RunAlertFullSyncProbe.fromInstance(19L, observedFailure, now, properties);
        assertNotNull(failed);
        assertEquals(RunAlertDO.EVENT_FAILURE, failed.getEventType());
        assertEquals("DS:55", failed.getEventKey());
        assertEquals(2L, failed.getVersionId());
        assertEquals("/develop/integrate/full-sync/detail/19?tab=instances&instanceId=55",
                RunAlertService.templateParams(failed).get("opsPath"));

        assertNull(RunAlertFullSyncProbe.fromInstance(19L, new FullSyncInstanceService.Instance(
                55, "运行55", "UNKNOWN", null, observed, false, null, null), now, properties));
        assertNull(RunAlertFullSyncProbe.fromInstance(19L, new FullSyncInstanceService.Instance(
                55, "运行55", "WAITING", observed, null, false, null, null), now, properties));
        var queued = RunAlertFullSyncProbe.fromInstance(19L, new FullSyncInstanceService.Instance(
                55, "运行55", "WAITING", null, null, false, 2, observed), now, properties);
        assertNotNull(queued);
        assertEquals(RunAlertDO.EVENT_QUEUED, queued.getEventType());
    }
}
