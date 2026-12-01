package cn.iocoder.yudao.module.governance.service.master;

import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.module.governance.controller.admin.master.vo.MasterDistributeConfigVO;
import cn.iocoder.yudao.module.governance.controller.admin.master.vo.MasterDistributeConfigVO.MqConfig;
import cn.iocoder.yudao.module.governance.controller.admin.master.vo.MasterDistributeConfigVO.RabbitConfig;
import cn.iocoder.yudao.module.governance.dal.dataobject.master.MasterDistributeDO;

import java.util.Objects;

/** 分离派发任务中的 RabbitMQ 凭据，并在编辑相同连接时沿用已有密码。 */
final class MasterDistributeRabbitCredentials {

    private MasterDistributeRabbitCredentials() {
    }

    static void store(MasterDistributeDO task, MqConfig mq) {
        var secrets = new RabbitConfig();
        if (mq.getRabbit() != null) {
            if ("rabbitmq".equals(mq.getMqType())) {
                secrets.setPassword(mq.getRabbit().getPassword());
            }
            mq.getRabbit().setPassword(null);
            mq.getRabbit().setPasswordConfigured(null);
        }
        task.setRequestSecrets(secrets.getPassword() == null ? null : JsonUtils.toJsonString(secrets));
    }

    static void restore(MasterDistributeDO task, MqConfig mq) {
        if (mq != null && mq.getRabbit() != null && task.getRequestSecrets() != null) {
            var secret = JsonUtils.parseObject(task.getRequestSecrets(), RabbitConfig.class).getPassword();
            if (secret != null) {
                mq.getRabbit().setPassword(secret);
            }
        }
    }

    static void redact(MasterDistributeDO task, MqConfig mq) {
        if (mq == null || mq.getRabbit() == null) {
            return;
        }
        restore(task, mq);
        var rabbit = mq.getRabbit();
        rabbit.setPasswordConfigured(rabbit.getPassword() != null && !rabbit.getPassword().isEmpty());
        rabbit.setPassword(null);
    }

    static void retain(MasterDistributeDO old, MqConfig next) {
        if (!Integer.valueOf(3).equals(old.getDistributeType()) || next == null
                || !"rabbitmq".equals(next.getMqType()) || next.getRabbit() == null) {
            return;
        }
        var rabbit = next.getRabbit();
        if (!Boolean.TRUE.equals(rabbit.getPasswordConfigured())
                || rabbit.getPassword() != null && !rabbit.getPassword().isEmpty()) {
            return;
        }
        var prior = JsonUtils.parseObject(old.getDistributeJson(), MasterDistributeConfigVO.class).getMq();
        if (prior == null || !"rabbitmq".equals(prior.getMqType()) || prior.getRabbit() == null) {
            return;
        }
        var previous = prior.getRabbit();
        if (Objects.equals(previous.getHost(), rabbit.getHost()) && Objects.equals(previous.getPort(), rabbit.getPort())
                && Objects.equals(previous.getUsername(), rabbit.getUsername())
                && Objects.equals(previous.getVirtualHost(), rabbit.getVirtualHost())) {
            restore(old, prior);
            rabbit.setPassword(previous.getPassword());
        }
    }
}
