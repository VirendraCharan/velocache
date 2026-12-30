package com.velocache.middleware.service;

import com.velocache.middleware.dto.BenchmarkMetricsSnapshot;
import com.velocache.middleware.dto.BenchmarkMetricsSnapshot.Cache;
import com.velocache.middleware.dto.BenchmarkMetricsSnapshot.Origin;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static com.velocache.middleware.service.OriginSource.*;
import static org.junit.jupiter.api.Assertions.*;

class BenchmarkMetricsTest {
    private final BenchmarkMetrics metrics = new BenchmarkMetrics(true, "a,A");
    private final Cache cache = new Cache(0, 0);

    @Test
    void invalidAndAmbiguousListsFailClosed() {
        for (String list : new String[]{"", ",a", "a,", "a,,b", "a,a", " a", "a, b", "a:b", "a|b",
                "a/b", "a\nb", "_a", "a".repeat(65), "a,b,c,d,e,f,g,h,i,j,k,l,m,n,o,p,q"}) {
            assertThrows(IllegalArgumentException.class, () -> new BenchmarkMetrics(true, list), list);
        }
        assertTrue(new BenchmarkMetrics(true, "a,b,c,d,e,f,g,h,i,j,k,l,m,n,o,p").isAllowed("p"));
    }

    @Test
    void disabledAndUnlistedCallsDoNotRegisterTenants() {
        for (var registry : new BenchmarkMetrics[]{new BenchmarkMetrics(false, "other"), metrics}) {
            assertEquals("origin-data-for-other/x",
                    new OriginService(registry).fetch("other", "/x", REQUEST_BYPASS));
            registry.warmingStarted("other");
            registry.warmingFinished("other", true);
            assertFalse(registry.isAllowed("other"));
            assertThrows(IllegalArgumentException.class, () -> registry.snapshot("other", false, cache));
        }
    }

    @Test
    void tenantsSourcesAndSnapshotCopiesAreIndependent() {
        var origin = new OriginService(metrics);
        assertEquals("origin-data-for-a/x", origin.fetch("a", "/x", REQUEST_CACHE_ASIDE));
        var first = metrics.snapshot("a", false, cache);
        origin.fetch("A", "/x", PREDICTIVE);
        origin.fetch("a", "/x", REQUEST_OUTAGE);
        assertEquals(new Origin(1, 1, 0, 0), first.origin().get(REQUEST_CACHE_ASIDE));
        assertEquals(0, first.origin().get(REQUEST_OUTAGE).attempts());
        assertThrows(UnsupportedOperationException.class, () -> first.origin().clear());
        var lower = metrics.snapshot("a", false, cache);
        var upper = metrics.snapshot("A", true, cache);
        assertEquals(1, lower.origin().get(REQUEST_OUTAGE).successes());
        assertEquals(0, lower.origin().get(PREDICTIVE).attempts());
        assertEquals(1, upper.origin().get(PREDICTIVE).successes());
        assertEquals(0, upper.origin().get(REQUEST_CACHE_ASIDE).attempts());
        assertEquals(first.processId(), upper.processId());
        assertNotEquals(first.processId(), new BenchmarkMetrics(true, "a").snapshot("a", false, cache).processId());
    }

    @Test
    void exceptionalOriginExitPreservesFailure() {
        var failure = new IllegalStateException("origin unavailable");
        var origin = new OriginService(metrics) {
            @Override String simulateFetch(String tenant, String endpoint) { throw failure; }
        };
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> origin.fetch("a", "/x", REQUEST_CACHE_ASIDE)));
        assertEquals(new Origin(1, 0, 1, 0), metrics.snapshot("a", false, cache).origin().get(REQUEST_CACHE_ASIDE));
    }

    @Test
    void interruptionRestoresFlagAndCountsNormalReturn() {
        Thread.currentThread().interrupt();
        try {
            assertEquals("origin-data-for-a/x", new OriginService(metrics).fetch("a", "/x", REQUEST_BYPASS));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertEquals(new Origin(1, 1, 0, 0), metrics.snapshot("a", false, cache).origin().get(REQUEST_BYPASS));
    }

    @Test
    void concurrentSnapshotsRemainCoherentAndNoUpdatesAreLost() throws Exception {
        var pool = Executors.newFixedThreadPool(4);
        var started = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        try {
            var tasks = IntStream.range(0, 4).mapToObj(worker -> pool.submit(() -> {
                for (int i = 0; i < 1000; i++) {
                    metrics.warmingStarted("a");
                    metrics.originStarted("a", PREDICTIVE);
                    if (i == 0) {
                        started.countDown();
                        assertTrue(release.await(5, TimeUnit.SECONDS));
                    }
                    metrics.originFinished("a", PREDICTIVE, i % 2 == 0);
                    metrics.warmingFinished("a", i % 2 == 0);
                }
                return true;
            })).toList();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            var pending = metrics.snapshot("a", true, cache);
            assertEquals(4, pending.origin().get(PREDICTIVE).inFlight());
            assertEquals(4, pending.warming().inFlight());
            release.countDown();
            for (int i = 0; i < 1000; i++) {
                var snapshot = metrics.snapshot("a", true, cache);
                var o = snapshot.origin().get(PREDICTIVE);
                var w = snapshot.warming();
                assertEquals(o.attempts(), o.successes() + o.failures() + o.inFlight());
                assertEquals(w.attempts(), w.writeSuccesses() + w.failures() + w.inFlight());
                assertTrue(w.attempts() >= o.attempts() && w.writeSuccesses() <= o.successes());
                assertTrue(w.failures() <= o.failures() && w.inFlight() >= o.inFlight() && o.inFlight() >= 0);
            }
            for (var task : tasks) assertTrue(task.get(5, TimeUnit.SECONDS));
            var end = metrics.snapshot("a", true, cache);
            assertEquals(new Origin(4000, 2000, 2000, 0), end.origin().get(PREDICTIVE));
            assertEquals(new BenchmarkMetricsSnapshot.Warming(4000, 2000, 2000, 0), end.warming());
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
