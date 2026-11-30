package com.finguard.backend.common.config;

import com.finguard.backend.common.observability.TraceContext;
import org.slf4j.MDC;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * Bounded thread pool for statement imports. Without it, {@code @Async} would spawn an
 * unbounded thread per call. When the pool and queue are full, submission is rejected
 * (see {@code ImportService}) rather than silently piling up work.
 */
@Configuration
@EnableAsync
public class AsyncConfig {

    public static final String IMPORT_EXECUTOR = "importTaskExecutor";
    public static final String EVENT_EXECUTOR = "eventDeliveryExecutor";

    /**
     * Delivers freshly committed domain events off the thread that wrote them. That thread still holds its database
     * connection while its after-commit hooks run, so delivering there needed a second connection per request and
     * exhausted the pool under concurrent writes. Few threads on purpose: they bound the connections delivery can take.
     * When the queue is full the task is dropped; the event is stored and the scheduled relay delivers it.
     */
    @Bean(name = EVENT_EXECUTOR)
    public Executor eventDeliveryExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(1000);
        executor.setThreadNamePrefix("events-");
        executor.setTaskDecorator(mdcPropagatingTaskDecorator());
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.DiscardPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(20);
        executor.initialize();
        return executor;
    }

    @Bean(name = IMPORT_EXECUTOR)
    public Executor importTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(5);
        executor.setQueueCapacity(10);
        executor.setThreadNamePrefix("import-");
        executor.setTaskDecorator(mdcPropagatingTaskDecorator());
        executor.initialize();
        return executor;
    }

    static TaskDecorator mdcPropagatingTaskDecorator() {
        return runnable -> {
            Map<String, String> parentContext = MDC.getCopyOfContextMap();
            return () -> {
                Map<String, String> previous = MDC.getCopyOfContextMap();
                try {
                    if (parentContext != null) {
                        MDC.setContextMap(parentContext);
                        // Mint a child span ID for the async worker while preserving the parent trace_id
                        MDC.put(TraceContext.MDC_SPAN_ID, TraceContext.newSpanId());
                    } else {
                        MDC.clear();
                    }
                    runnable.run();
                } finally {
                    if (previous != null) {
                        MDC.setContextMap(previous);
                    } else {
                        MDC.clear();
                    }
                }
            };
        };
    }
}
