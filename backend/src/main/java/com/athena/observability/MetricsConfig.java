package com.athena.observability;

import com.athena.access.service.AccessPolicyService;
import com.athena.eval.worker.EvalTrialRunner;
import com.athena.eval.worker.EvalWorkerScheduler;
import com.athena.memory.service.MemoryIndexService;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 将核心运行期只读指标绑定到 Micrometer MeterRegistry，供 /actuator/prometheus 抓取。 */
@Configuration
public class MetricsConfig {

    @Bean
    public MeterBinder memoryIndexMetricsBinder(
            ObjectProvider<MemoryIndexService> memoryIndexServiceProvider) {
        return registry -> {
            MemoryIndexService service = memoryIndexServiceProvider.getIfAvailable();
            if (service == null) {
                return;
            }
            // Micrometer Prometheus 导出会自动追加 _total 后缀：memory_index_write_dropped_total
            FunctionCounter.builder(
                            "memory.index.write.dropped",
                            service,
                            svc -> (double) svc.getWriteDroppedTotal())
                    .description(
                            "Total number of memory index write tasks dropped due to queue"
                                + " backpressure")
                    .register(registry);
            Gauge.builder(
                            "memory.index.write.queue.depth",
                            service,
                            MemoryIndexService::getWriteQueueDepth)
                    .description("Current depth of the bounded memory index write queue")
                    .register(registry);
            Gauge.builder(
                            "memory.index.pending.reindex",
                            service,
                            MemoryIndexService::getPendingReindexCount)
                    .description("Number of memory IDs pending background reindex reconciliation")
                    .register(registry);
            Gauge.builder(
                            "memory.index.pending.project.deletes",
                            service,
                            MemoryIndexService::getPendingProjectDeleteCount)
                    .description(
                            "Number of project vector delete operations pending retry"
                                + " reconciliation")
                    .register(registry);
            FunctionCounter.builder(
                            "memory.index.pending.overflow.dropped",
                            service,
                            svc -> (double) svc.getPendingOverflowDroppedTotal())
                    .description(
                            "Total number of pending reindex or project delete entries dropped due"
                                + " to cap")
                    .register(registry);
        };
    }

    @Bean
    public MeterBinder accessSnapshotCacheMetricsBinder(
            ObjectProvider<AccessPolicyService> accessPolicyServiceProvider) {
        return registry -> {
            AccessPolicyService service = accessPolicyServiceProvider.getIfAvailable();
            if (service == null) {
                return;
            }
            FunctionCounter.builder(
                            "access.snapshot.cache.hits",
                            service,
                            svc -> (double) svc.getSnapshotCacheStats().hits())
                    .description("Total number of local access snapshot cache hits")
                    .register(registry);
            FunctionCounter.builder(
                            "access.snapshot.cache.misses",
                            service,
                            svc -> (double) svc.getSnapshotCacheStats().misses())
                    .description(
                            "Total number of local access snapshot cache misses (including expired"
                                + " entries)")
                    .register(registry);
            FunctionCounter.builder(
                            "access.snapshot.cache.evictions",
                            service,
                            svc -> (double) svc.getSnapshotCacheStats().evictions())
                    .description(
                            "Total number of local access snapshot cache entries evicted or"
                                + " invalidated")
                    .register(registry);
            Gauge.builder(
                            "access.snapshot.cache.size",
                            service,
                            svc -> (double) svc.getSnapshotCacheStats().size())
                    .description("Current number of entries in the local access snapshot cache")
                    .register(registry);
        };
    }

    @Bean
    public MeterBinder evalWorkerMetricsBinder(
            ObjectProvider<EvalWorkerScheduler> schedulerProvider,
            ObjectProvider<EvalTrialRunner> runnerProvider) {
        return registry -> {
            EvalWorkerScheduler scheduler = schedulerProvider.getIfAvailable();
            if (scheduler != null) {
                FunctionCounter.builder(
                                "eval.trial.lease.renew.failures",
                                scheduler,
                                s -> (double) s.getLeaseRenewFailureTotal())
                        .description("Total number of eval trial lease renewal errors")
                        .register(registry);
                FunctionCounter.builder(
                                "eval.trial.lease.lost",
                                scheduler,
                                s -> (double) s.getLeaseLostTotal())
                        .description(
                                "Total number of eval trial leases lost during heartbeat renewal")
                        .register(registry);
                FunctionCounter.builder(
                                "eval.trial.lease.expired",
                                scheduler,
                                s -> (double) s.getLeaseExpiredTotal())
                        .description(
                                "Total number of expired eval trial leases reclaimed as failed")
                        .register(registry);
            }
            EvalTrialRunner runner = runnerProvider.getIfAvailable();
            if (runner != null) {
                FunctionCounter.builder(
                                "eval.trial.grading.timeouts",
                                runner,
                                r -> (double) r.getGradingTimeoutTotal())
                        .description("Total number of eval trials failed due to grading timeout")
                        .register(registry);
                FunctionCounter.builder(
                                "eval.trial.budget.exceeded",
                                runner,
                                r -> (double) r.getBudgetExceededTotal())
                        .description(
                                "Total number of eval trials stopped due to turn or tool budget"
                                    + " limits")
                        .register(registry);
            }
        };
    }
}
