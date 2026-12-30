package org.springframework.scheduling;

public interface TaskScheduler {
    Object schedule(Runnable task, java.time.Instant startTime);
}
