package dev.adityaraj.steadyflow.webhook.config;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.HexFormat;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;

import dev.adityaraj.steadyflow.engine.Backoff;
import dev.adityaraj.steadyflow.engine.EngineMetrics;
import dev.adityaraj.steadyflow.engine.StepProcessor;
import dev.adityaraj.steadyflow.engine.api.WorkflowRegistry;
import dev.adityaraj.steadyflow.engine.internal.StepRepository;
import dev.adityaraj.steadyflow.engine.internal.TaskRepository;
import dev.adityaraj.steadyflow.engine.internal.WorkflowRepository;
import dev.adityaraj.steadyflow.worker.QueueGauges;
import dev.adityaraj.steadyflow.worker.Worker;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The worker role: one {@link Worker} per process, started after the context is ready and stopped on shutdown,
 * and the engine's meters (ADR 0026). They exist only in worker processes, because only workers run steps.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnRole(Role.WORKER)
class WorkerConfig {

    @Bean
    String workerId() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            host = "unknown-host";
        }
        // A random suffix keeps two processes on one host apart, and a restarted process distinct from its past self.
        // ThreadLocalRandom lives in java.base; RandomGenerator.getDefault() needs the jdk.random module,
        // which the runtime JRE image lacks (found by the Compose smoke run in M1).
        byte[] suffix = new byte[3];
        ThreadLocalRandom.current().nextBytes(suffix);
        return host + "-" + HexFormat.of().formatHex(suffix);
    }

    @Bean
    EngineMetrics engineMetrics(MeterRegistry registry) {
        return new EngineMetrics(registry);
    }

    @Bean
    StepProcessor stepProcessor(WorkflowRegistry registry, WorkflowRepository workflows, StepRepository steps,
                                TaskRepository tasks, TransactionTemplate engineTransactionTemplate,
                                EngineProperties engineProperties, EngineMetrics metrics, String workerId) {
        // java.util.Random is thread-safe, and the backoff only needs spread, not unpredictability.
        return new StepProcessor(registry, workflows, steps, tasks, engineTransactionTemplate,
                engineProperties.toSettings(), new Backoff(new Random()), metrics, workerId);
    }

    @Bean
    Worker worker(String workerId, TaskRepository tasks, StepProcessor processor, EngineProperties engineProperties,
                  WorkerProperties workerProperties, EngineMetrics metrics) {
        return new Worker(workerId, tasks, processor, engineProperties.toSettings(), workerProperties.toSettings(),
                metrics);
    }

    @Bean
    QueueGauges queueGauges(TaskRepository tasks, WorkflowRepository workflows, EngineMetrics metrics,
                            WorkerProperties workerProperties) {
        return new QueueGauges(tasks, workflows, metrics, workerProperties.gaugeRefresh());
    }

    @Bean
    SmartLifecycle workerLifecycle(Worker worker, QueueGauges gauges) {
        return new SmartLifecycle() {
            @Override
            public void start() {
                gauges.start();
                worker.start();
            }

            @Override
            public void stop() {
                worker.stop();
                gauges.stop();
            }

            @Override
            public boolean isRunning() {
                return worker.isRunning();
            }

            @Override
            public int getPhase() {
                // Start after the web server and other defaults, stop before them.
                return DEFAULT_PHASE + 1;
            }
        };
    }
}
