package cn.iocoder.yudao.runtime.dbswitch;

import org.apache.dolphinscheduler.plugin.task.api.AbstractTask;
import org.apache.dolphinscheduler.plugin.task.api.ShellCommandExecutor;
import org.apache.dolphinscheduler.plugin.task.api.TaskCallBack;
import org.apache.dolphinscheduler.plugin.task.api.TaskConstants;
import org.apache.dolphinscheduler.plugin.task.api.TaskException;
import org.apache.dolphinscheduler.plugin.task.api.TaskExecutionContext;
import org.apache.dolphinscheduler.plugin.task.api.model.ApplicationInfo;
import org.apache.dolphinscheduler.plugin.task.api.model.TaskResponse;
import org.apache.dolphinscheduler.plugin.task.api.shell.ShellInterceptorBuilderFactory;

final class DbSwitchTask extends AbstractTask {
    private final DbSwitchParameters parameters;
    private final ShellCommandExecutor executor;
    private volatile boolean cancelled;
    private boolean pidPublished;

    DbSwitchTask(TaskExecutionContext context, DbSwitchParameters parameters) {
        super(context);
        this.parameters = parameters;
        this.executor = new ShellCommandExecutor(context);
    }

    @Override
    public DbSwitchParameters getParameters() {
        return parameters;
    }

    @Override
    public void handle(TaskCallBack callback) throws TaskException {
        if (cancelled) {
            setExitStatusCode(TaskConstants.EXIT_CODE_KILL);
            return;
        }
        try {
            TaskResponse response = executor.run(ShellInterceptorBuilderFactory.newBuilder()
                    .appendScript(parameters.runnerCommand()), new TaskCallBack() {
                @Override
                public void updateRemoteApplicationInfo(int instance, ApplicationInfo info) {
                    if (callback != null) {
                        callback.updateRemoteApplicationInfo(instance, info);
                    }
                }

                @Override
                public void updateTaskInstanceInfo(int instance) {
                    publishPid();
                    if (callback != null) {
                        callback.updateTaskInstanceInfo(instance);
                    }
                }
            });
            setProcessId(response.getProcessId());
            setExitStatusCode(cancelled ? TaskConstants.EXIT_CODE_KILL : response.getExitStatusCode());
        } catch (InterruptedException interrupted) {
            try {
                stopProcess();
            } finally {
                Thread.currentThread().interrupt();
            }
            throw new TaskException("DB Switch 任务执行被中断", interrupted);
        } catch (Exception failure) {
            // DS 可能已启动进程，但在 PID 回调前检测到任务过期。
            stopProcess();
            throw new TaskException("DB Switch 任务执行失败", failure);
        } finally {
            synchronized (this) {
                pidPublished = false;
            }
        }
    }

    // DS 在启动进程后发布 PID。提前到达的停止请求在此补送给同一进程。
    private synchronized void publishPid() {
        pidPublished = true;
        if (cancelled) {
            stopProcess();
        }
    }

    @Override
    public synchronized void cancel() {
        cancelled = true;
        if (pidPublished) {
            stopProcess();
        }
    }

    private synchronized void stopProcess() {
        try {
            executor.cancelApplication();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new TaskException("停止 DB Switch 进程被中断", interrupted);
        }
    }
}
