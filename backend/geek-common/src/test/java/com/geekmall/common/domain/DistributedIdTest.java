package com.geekmall.common.domain;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DistributedIdTest {

    @Test
    void concurrentTwoWorkerInstancesGenerateUniqueMonotonicJsSafeIds() throws Exception {
        int idsPerWorker = 30_000;
        DistributedId.Generator workerA = DistributedId.create(1);
        DistributedId.Generator workerB = DistributedId.create(2);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<List<Long>> taskA = () -> generateBatch(workerA, idsPerWorker);
            Callable<List<Long>> taskB = () -> generateBatch(workerB, idsPerWorker);
            List<Future<List<Long>>> futures = pool.invokeAll(List.of(taskA, taskB));
            List<Long> idsA = futures.get(0).get();
            List<Long> idsB = futures.get(1).get();

            assertMonotonicAndTagged(idsA, 1);
            assertMonotonicAndTagged(idsB, 2);

            Set<Long> combined = new HashSet<>(idsPerWorker * 2);
            combined.addAll(idsA);
            combined.addAll(idsB);
            assertThat(combined).hasSize(idsPerWorker * 2);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void simulatedImmediateProcessRestartsOnSameWorkerProduceZeroCollisions() {
        int restarts = 8;
        int idsPerRun = 2_000;
        Set<Long> all = new HashSet<>(restarts * idsPerRun);
        long previousMax = -1L;

        for (int run = 0; run < restarts; run++) {
            DistributedId.Generator restartedProcess = DistributedId.create(7);
            List<Long> batch = generateBatch(restartedProcess, idsPerRun);
            assertMonotonicAndTagged(batch, 7);
            assertThat(batch.getFirst()).isGreaterThan(previousMax);
            previousMax = batch.getLast();
            all.addAll(batch);
        }

        assertThat(all).hasSize(restarts * idsPerRun);
    }

    @Test
    void resolvesWorkerIdWithPropertyPrecedenceEnvAndDeterministicFallback() {
        Map<String, String> props = Map.of(DistributedId.WORKER_ID_PROPERTY, "12");
        Map<String, String> env = Map.of(DistributedId.WORKER_ID_ENV, "24");

        assertThat(DistributedId.resolveWorkerId(props::get, env::get, () -> "node-a"))
                .isEqualTo(12L);
        assertThat(DistributedId.resolveWorkerId(k -> null, env::get, () -> "node-a"))
                .isEqualTo(24L);

        long fallback1 = DistributedId.resolveWorkerId(k -> null, k -> null, () -> "host=trade-1|mac=aa:bb:cc");
        long fallback2 = DistributedId.resolveWorkerId(k -> null, k -> null, () -> "host=trade-1|mac=aa:bb:cc");
        long fallbackOther = DistributedId.resolveWorkerId(k -> null, k -> null, () -> "host=trade-2|mac=dd:ee:ff");
        assertThat(fallback1).isEqualTo(fallback2).isBetween(0L, DistributedId.MAX_WORKER_ID);
        assertThat(fallbackOther).isBetween(0L, DistributedId.MAX_WORKER_ID);

        assertThatThrownBy(() -> DistributedId.resolveWorkerId(k -> "999", k -> null, () -> "node"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(DistributedId.WORKER_ID_PROPERTY);
        assertThatThrownBy(() -> DistributedId.resolveWorkerId(k -> null, k -> "abc", () -> "node"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(DistributedId.WORKER_ID_ENV);
    }

    @Test
    void handlesSmallClockRollbackAndRejectsLargeClockRollback() {
        AtomicLong fakeClock = new AtomicLong(DistributedId.EPOCH_MILLIS + 100_000L);
        AtomicLong calls = new AtomicLong();
        DistributedId.Generator gen = DistributedId.create(3, () -> {
            long n = calls.incrementAndGet();
            if (n == 1) return fakeClock.get();              // constructor startup
            if (n == 2) return fakeClock.incrementAndGet();  // first ID at +1
            if (n == 3) return fakeClock.get() - 3;          // small rollback by 3ms
            return fakeClock.incrementAndGet();              // clock catches up
        });

        long first = gen.nextId();
        long second = gen.nextId();
        assertThat(second).isGreaterThan(first);

        AtomicLong jumpBackClock = new AtomicLong(DistributedId.EPOCH_MILLIS + 200_000L);
        AtomicLong jumpCalls = new AtomicLong();
        DistributedId.Generator rollbackGen = DistributedId.create(4, () -> {
            long n = jumpCalls.incrementAndGet();
            if (n == 1) return jumpBackClock.get();
            if (n == 2) return jumpBackClock.incrementAndGet();
            return jumpBackClock.get() - 10_000L; // > 5000ms backward jump
        });
        assertThat(rollbackGen.nextId()).isPositive();
        assertThatThrownBy(rollbackGen::nextId)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("backwards");
    }

    @Test
    void defaultStaticNextProducesMonotonicJsSafeIds() {
        long prev = -1L;
        for (int i = 0; i < 1_000; i++) {
            long id = DistributedId.next();
            assertThat(id).isGreaterThan(prev).isLessThanOrEqualTo(DistributedId.MAX_SAFE_JS_INTEGER);
            assertThat(DistributedId.extractWorkerId(id)).isEqualTo(DistributedId.workerId());
            prev = id;
        }
    }

    private static List<Long> generateBatch(DistributedId.Generator generator, int count) {
        List<Long> ids = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            ids.add(generator.nextId());
        }
        return ids;
    }

    private static void assertMonotonicAndTagged(List<Long> ids, long expectedWorkerId) {
        long prev = -1L;
        for (long id : ids) {
            assertThat(id)
                    .isPositive()
                    .isGreaterThan(prev)
                    .isLessThanOrEqualTo(DistributedId.MAX_SAFE_JS_INTEGER);
            assertThat(DistributedId.extractWorkerId(id)).isEqualTo(expectedWorkerId);
            prev = id;
        }
    }
}
