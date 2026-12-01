package cn.iocoder.yudao.runtime.dbswitch;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.dolphinscheduler.common.utils.JSONUtils;
import org.apache.dolphinscheduler.plugin.task.api.AbstractTask;
import org.apache.dolphinscheduler.plugin.task.api.TaskChannel;
import org.apache.dolphinscheduler.plugin.task.api.TaskChannelFactory;
import org.apache.dolphinscheduler.plugin.task.api.TaskConstants;
import org.apache.dolphinscheduler.plugin.task.api.TaskExecutionContext;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.ServiceLoader;

public final class DbSwitchPluginContractTest {
    public static void main(String[] args) {
        TaskChannel channel = null;
        for (TaskChannelFactory factory : ServiceLoader.load(TaskChannelFactory.class)) {
            if ("DBSWITCH".equals(factory.getName())) {
                channel = factory.create();
            }
        }
        if (channel == null) {
            throw new AssertionError("DS 服务加载器未发现 DB Switch");
        }
        ObjectNode params = JSONUtils.createObjectNode();
        ObjectNode job = params.putObject("job");
        for (String side : new String[] {"source", "target"}) {
            job.put(side + "DatabaseId", "9007199254740993");
            job.put(side + "Product", "POSTGRESQL");
            job.put(side + "Schema", "public");
            job.put(side + "Table", "table_" + side);
        }
        job.put("batchSize", 100);
        job.putArray("upsertKeys");
        job.putArray("columns").add("id").add("销售额");
        String command = ((DbSwitchParameters) channel.parseParameters(params.toString())).runnerCommand();
        if (!command.matches("exec /opt/datahub/dbswitch/bin/run [A-Za-z0-9_-]+")) {
            throw new AssertionError("执行命令必须使用固定入口和单一编码参数");
        }
        String encoded = command.substring(command.lastIndexOf(' ') + 1);
        if (!job.equals(JSONUtils.parseObject(new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8)))) {
            throw new AssertionError("计划编码有损");
        }

        TaskExecutionContext context = new TaskExecutionContext();
        context.setTaskParams(params.toString());
        AbstractTask task = channel.createTask(context);
        task.cancel();
        task.handle(null);
        if (task.getExitStatusCode() != TaskConstants.EXIT_CODE_KILL) {
            throw new AssertionError("启动前已取消的任务应直接停止");
        }
        job.put("sourceProduct", "SQLITE3");
        job.put("sourceSchema", "");
        channel.parseParameters(params.toString());
        job.put("unexpected", "unsupported");
        try {
            channel.parseParameters(params.toString());
            throw new AssertionError("额外的同步计划字段应被拒绝");
        } catch (IllegalArgumentException expected) {
            System.out.println("DBSWITCH SPI、计划序列化、参数约束和启动前取消验证通过");
        }
    }
}
