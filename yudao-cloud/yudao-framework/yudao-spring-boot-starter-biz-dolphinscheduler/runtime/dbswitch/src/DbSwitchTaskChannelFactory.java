package cn.iocoder.yudao.runtime.dbswitch;

import org.apache.dolphinscheduler.common.utils.JSONUtils;
import org.apache.dolphinscheduler.plugin.task.api.AbstractTask;
import org.apache.dolphinscheduler.plugin.task.api.TaskChannel;
import org.apache.dolphinscheduler.plugin.task.api.TaskChannelFactory;
import org.apache.dolphinscheduler.plugin.task.api.TaskExecutionContext;

public final class DbSwitchTaskChannelFactory implements TaskChannelFactory, TaskChannel {
    @Override
    public String getName() {
        return "DBSWITCH";
    }

    @Override
    public TaskChannel create() {
        return this;
    }

    @Override
    public DbSwitchParameters parseParameters(String json) {
        DbSwitchParameters parameters = JSONUtils.parseObject(json, DbSwitchParameters.class);
        if (parameters == null || !parameters.checkParameters()) {
            throw new IllegalArgumentException("DB Switch 需要完整的受管表同步计划");
        }
        return parameters;
    }

    @Override
    public AbstractTask createTask(TaskExecutionContext context) {
        return new DbSwitchTask(context, parseParameters(context.getTaskParams()));
    }
}
