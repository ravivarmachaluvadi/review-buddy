package org.springframework.scheduling.quartz;

import org.quartz.Job;
import org.quartz.JobExecutionContext;

public abstract class QuartzJobBean implements Job {
    public final void execute(JobExecutionContext context) { executeInternal(context); }
    protected abstract void executeInternal(JobExecutionContext context);
}
