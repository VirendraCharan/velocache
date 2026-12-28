package com.velocache.middleware.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CacheAsideServiceSingleFlightTest {
    private static final String TENANT = "tenant-a";
    private static final String ENDPOINT = "/item";
    private static final String KEY = "velocache:cache:" + TENANT + ":" + ENDPOINT;

    private CacheAsideService service;
    private ValueOperations<String, String> values;
    private OriginService origin;
    private TenantTrafficService traffic;
    private DemoOutageService outage;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        service = new CacheAsideService();
        CacheKeyBuilder keyBuilder = new CacheKeyBuilder();
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        values = mock(ValueOperations.class);
        origin = mock(OriginService.class);
        traffic = mock(TenantTrafficService.class);
        outage = mock(DemoOutageService.class);

        when(redis.opsForValue()).thenReturn(values);
        when(outage.isOutage(anyString())).thenReturn(false);
        ReflectionTestUtils.setField(service, "cacheKeyBuilder", keyBuilder);
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);
        ReflectionTestUtils.setField(service, "originService", origin);
        ReflectionTestUtils.setField(service, "trafficService", traffic);
        ReflectionTestUtils.setField(service, "demoOutageService", outage);
    }

    @Test
    void cacheHitReturnsCachedValueWithoutCallingOrigin() {
        when(values.get(KEY)).thenReturn("cached-value");

        assertEquals("cached-value", service.getOrLoad(TENANT, ENDPOINT));

        verify(origin, never()).fetch(TENANT, ENDPOINT);
        verify(traffic).recordCacheHit(TENANT);
    }

    @Test
    void concurrentSameKeyMissesShareOneOriginInvocation() throws Exception {
        CountDownLatch originEntered = new CountDownLatch(1);
        CountDownLatch releaseOrigin = new CountDownLatch(1);
        CountDownLatch followerInitialRead = new CountDownLatch(1);
        CountDownLatch releaseFollowerRead = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger originCalls = new AtomicInteger();
        AtomicInteger threadNumber = new AtomicInteger();
        AtomicReference<Thread> followerThread = new AtomicReference<>();
        when(values.get(KEY)).thenAnswer(invocation -> {
            int read = reads.incrementAndGet();
            if (read == 3) {
                followerInitialRead.countDown();
                assertTrue(releaseFollowerRead.await(2, TimeUnit.SECONDS));
            }
            return null;
        });
        when(origin.fetch(TENANT, ENDPOINT)).thenAnswer(invocation -> {
            originCalls.incrementAndGet();
            originEntered.countDown();
            assertTrue(releaseOrigin.await(2, TimeUnit.SECONDS));
            return "origin-value";
        });
        ExecutorService namedExecutor = Executors.newFixedThreadPool(2, task -> {
            Thread thread = new Thread(task, "single-flight-test-" + threadNumber.incrementAndGet());
            return thread;
        });

        try {
            Future<String> leader = namedExecutor.submit(() -> service.getOrLoad(TENANT, ENDPOINT));
            assertTrue(originEntered.await(2, TimeUnit.SECONDS));
            Future<String> follower = namedExecutor.submit(() -> {
                followerThread.set(Thread.currentThread());
                return service.getOrLoad(TENANT, ENDPOINT);
            });

            assertTrue(followerInitialRead.await(2, TimeUnit.SECONDS));
            releaseFollowerRead.countDown();
            awaitWaiting(followerThread);
            assertEquals(1, originCalls.get());
            releaseOrigin.countDown();

            assertEquals("origin-value", leader.get(2, TimeUnit.SECONDS));
            assertEquals("origin-value", follower.get(2, TimeUnit.SECONDS));
            assertEquals(1, originCalls.get());
        } finally {
            releaseFollowerRead.countDown();
            releaseOrigin.countDown();
            namedExecutor.shutdownNow();
            assertTrue(namedExecutor.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void oneHundredConcurrentColdRequestsJoinOneLoadAndWriteOnce() throws Exception {
        int requestCount = 100;
        CountDownLatch originEntered = new CountDownLatch(1);
        CountDownLatch releaseOrigin = new CountDownLatch(1);
        CountDownLatch followerInitialReads = new CountDownLatch(requestCount - 1);
        AtomicInteger redisReads = new AtomicInteger();
        AtomicInteger originCalls = new AtomicInteger();
        AtomicInteger cacheWrites = new AtomicInteger();
        AtomicReference<Thread> leaderThread = new AtomicReference<>();
        CopyOnWriteArrayList<Thread> poolThreads = new CopyOnWriteArrayList<>();
        when(values.get(KEY)).thenAnswer(invocation -> {
            int read = redisReads.incrementAndGet();
            if (read > 2) {
                followerInitialReads.countDown();
            }
            return null;
        });
        when(origin.fetch(TENANT, ENDPOINT)).thenAnswer(invocation -> {
            originCalls.incrementAndGet();
            leaderThread.set(Thread.currentThread());
            originEntered.countDown();
            assertTrue(releaseOrigin.await(5, TimeUnit.SECONDS));
            return "origin-value";
        });
        doAnswer(invocation -> {
            cacheWrites.incrementAndGet();
            return true;
        }).when(values).set(eq(KEY), eq("origin-value"), any(Duration.class));

        ExecutorService executor = Executors.newFixedThreadPool(requestCount, task -> {
            Thread thread = new Thread(task, "single-flight-acceptance-" + poolThreads.size());
            poolThreads.add(thread);
            return thread;
        });
        List<Future<String>> responses = new ArrayList<>(requestCount);
        try {
            responses.add(executor.submit(() -> service.getOrLoad(TENANT, ENDPOINT)));
            assertTrue(originEntered.await(5, TimeUnit.SECONDS));
            for (int i = 1; i < requestCount; i++) {
                responses.add(executor.submit(() -> service.getOrLoad(TENANT, ENDPOINT)));
            }

            assertTrue(followerInitialReads.await(5, TimeUnit.SECONDS));
            assertEquals(requestCount, poolThreads.size());
            assertEquals(requestCount - 1,
                    awaitSharedFutureWaiters(poolThreads, leaderThread.get(), requestCount - 1));
            assertEquals(1, originCalls.get());
            assertEquals(requestCount, responses.size());

            releaseOrigin.countDown();
            int successfulResponses = 0;
            for (Future<String> response : responses) {
                assertEquals("origin-value", response.get(5, TimeUnit.SECONDS));
                successfulResponses++;
            }
            assertEquals(requestCount, successfulResponses);
            assertEquals(1, originCalls.get());
            assertEquals(1, cacheWrites.get());
            verify(values, times(1)).set(eq(KEY), eq("origin-value"), any(Duration.class));
        } finally {
            releaseOrigin.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void differentCacheKeyCompletesWhileFirstKeyOriginIsBlocked() throws Exception {
        String otherEndpoint = "/other";
        CountDownLatch blockedOriginEntered = new CountDownLatch(1);
        CountDownLatch releaseBlockedOrigin = new CountDownLatch(1);
        AtomicInteger originCalls = new AtomicInteger();
        when(values.get(anyString())).thenReturn(null);
        when(origin.fetch(TENANT, ENDPOINT)).thenAnswer(invocation -> {
            originCalls.incrementAndGet();
            blockedOriginEntered.countDown();
            assertTrue(releaseBlockedOrigin.await(5, TimeUnit.SECONDS));
            return "blocked-value";
        });
        when(origin.fetch(TENANT, otherEndpoint)).thenAnswer(invocation -> {
            originCalls.incrementAndGet();
            return "other-value";
        });
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<String> blocked = executor.submit(() -> service.getOrLoad(TENANT, ENDPOINT));
            assertTrue(blockedOriginEntered.await(5, TimeUnit.SECONDS));
            Future<String> independent = executor.submit(() -> service.getOrLoad(TENANT, otherEndpoint));

            assertEquals("other-value", independent.get(5, TimeUnit.SECONDS));
            assertFalse(blocked.isDone());
            assertEquals(2, originCalls.get());

            releaseBlockedOrigin.countDown();
            assertEquals("blocked-value", blocked.get(5, TimeUnit.SECONDS));
        } finally {
            releaseBlockedOrigin.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void differentTenantsLoadSameEndpointIndependently() throws Exception {
        String otherTenant = "tenant-b";
        CountDownLatch originsEntered = new CountDownLatch(2);
        CountDownLatch releaseOrigins = new CountDownLatch(1);
        AtomicInteger originCalls = new AtomicInteger();
        when(values.get(anyString())).thenReturn(null);
        when(origin.fetch(anyString(), eq(ENDPOINT))).thenAnswer(invocation -> {
            String tenant = invocation.getArgument(0);
            originCalls.incrementAndGet();
            originsEntered.countDown();
            assertTrue(releaseOrigins.await(5, TimeUnit.SECONDS));
            return "origin-data-for-" + tenant + ENDPOINT;
        });
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<String> tenantA = executor.submit(() -> service.getOrLoad(TENANT, ENDPOINT));
            Future<String> tenantB = executor.submit(() -> service.getOrLoad(otherTenant, ENDPOINT));

            assertTrue(originsEntered.await(5, TimeUnit.SECONDS));
            assertEquals(2, originCalls.get());
            releaseOrigins.countDown();
            assertEquals("origin-data-for-" + TENANT + ENDPOINT, tenantA.get(5, TimeUnit.SECONDS));
            assertEquals("origin-data-for-" + otherTenant + ENDPOINT, tenantB.get(5, TimeUnit.SECONDS));
        } finally {
            releaseOrigins.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void leaderSecondReadCanReturnValueWithoutOriginCall() {
        when(values.get(KEY)).thenReturn(null, "warmed-value");

        assertEquals("warmed-value", service.getOrLoad(TENANT, ENDPOINT));

        verify(values, org.mockito.Mockito.times(2)).get(KEY);
        verify(origin, never()).fetch(TENANT, ENDPOINT);
    }

    @Test
    void originFailureIsSharedAndLaterRequestCanRetry() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch originEntered = new CountDownLatch(1);
        CountDownLatch releaseOrigin = new CountDownLatch(1);
        CountDownLatch followerInitialRead = new CountDownLatch(1);
        CountDownLatch releaseFollowerRead = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger originCalls = new AtomicInteger();
        AtomicReference<Thread> followerThread = new AtomicReference<>();
        when(values.get(KEY)).thenAnswer(invocation -> {
            int read = reads.incrementAndGet();
            if (read == 3) {
                followerInitialRead.countDown();
                assertTrue(releaseFollowerRead.await(2, TimeUnit.SECONDS));
            }
            return null;
        });
        when(origin.fetch(TENANT, ENDPOINT)).thenAnswer(invocation -> {
            if (originCalls.incrementAndGet() == 1) {
                originEntered.countDown();
                assertTrue(releaseOrigin.await(2, TimeUnit.SECONDS));
                throw new IllegalStateException("origin failed");
            }
            return "retry-value";
        });

        try {
            Future<String> leader = executor.submit(() -> service.getOrLoad(TENANT, ENDPOINT));
            assertTrue(originEntered.await(2, TimeUnit.SECONDS));
            Future<String> follower = executor.submit(() -> {
                followerThread.set(Thread.currentThread());
                return service.getOrLoad(TENANT, ENDPOINT);
            });
            assertTrue(followerInitialRead.await(2, TimeUnit.SECONDS));
            releaseFollowerRead.countDown();
            awaitWaiting(followerThread);
            releaseOrigin.countDown();

            assertFailure(leader);
            assertFailure(follower);
            assertEquals("retry-value", service.getOrLoad(TENANT, ENDPOINT));
            assertEquals(2, originCalls.get());
        } finally {
            releaseFollowerRead.countDown();
            releaseOrigin.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void redisWriteFailureStillReturnsOriginResponse() {
        when(values.get(KEY)).thenReturn(null);
        when(origin.fetch(TENANT, ENDPOINT)).thenReturn("origin-value");
        org.mockito.Mockito.doThrow(new IllegalStateException("redis write failed"))
                .when(values).set(eq(KEY), eq("origin-value"), any(Duration.class));

        assertEquals("origin-value", service.getOrLoad(TENANT, ENDPOINT));
        verify(values).set(eq(KEY), eq("origin-value"), any(Duration.class));
    }

    @Test
    void benchmarkBypassStillCallsOriginWithoutReadingOrWritingCache() {
        when(origin.fetch(TENANT, ENDPOINT)).thenReturn("bypass-value");

        assertEquals("bypass-value", service.getOrLoad(TENANT, ENDPOINT, true));

        verify(origin).fetch(TENANT, ENDPOINT);
        verify(values, never()).get(anyString());
        verify(values, never()).set(anyString(), anyString(), any(Duration.class));
        verify(traffic).recordCacheMiss(TENANT);
    }

    @Test
    void simulatedRedisOutageStillCallsOriginWithoutReadingOrWritingCache() {
        when(outage.isOutage(TENANT)).thenReturn(true);
        when(origin.fetch(TENANT, ENDPOINT)).thenReturn("outage-value");

        assertEquals("outage-value", service.getOrLoad(TENANT, ENDPOINT));

        verify(origin).fetch(TENANT, ENDPOINT);
        verify(values, never()).get(anyString());
        verify(values, never()).set(anyString(), anyString(), any(Duration.class));
        verify(traffic).recordCacheMiss(TENANT);
    }

    @Test
    void interruptedFollowerDoesNotCancelLeaderOrAnotherFollower() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(3);
        CountDownLatch originEntered = new CountDownLatch(1);
        CountDownLatch releaseOrigin = new CountDownLatch(1);
        CountDownLatch followerInitialReads = new CountDownLatch(2);
        CountDownLatch releaseFollowerRead = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger originCalls = new AtomicInteger();
        AtomicReference<Thread> interruptedFollowerThread = new AtomicReference<>();
        AtomicReference<Thread> remainingFollowerThread = new AtomicReference<>();
        when(values.get(KEY)).thenAnswer(invocation -> {
            int read = reads.incrementAndGet();
            if (read > 2) {
                followerInitialReads.countDown();
                assertTrue(releaseFollowerRead.await(2, TimeUnit.SECONDS));
            }
            return null;
        });
        when(origin.fetch(TENANT, ENDPOINT)).thenAnswer(invocation -> {
            originCalls.incrementAndGet();
            originEntered.countDown();
            assertTrue(releaseOrigin.await(2, TimeUnit.SECONDS));
            return "origin-value";
        });

        try {
            Future<String> leader = executor.submit(() -> service.getOrLoad(TENANT, ENDPOINT));
            assertTrue(originEntered.await(2, TimeUnit.SECONDS));
            Future<Boolean> interruptedFollower = executor.submit(() -> {
                interruptedFollowerThread.set(Thread.currentThread());
                try {
                    service.getOrLoad(TENANT, ENDPOINT);
                    return false;
                } catch (IllegalStateException expected) {
                    return Thread.currentThread().isInterrupted();
                }
            });
            Future<String> remainingFollower = executor.submit(() -> {
                remainingFollowerThread.set(Thread.currentThread());
                return service.getOrLoad(TENANT, ENDPOINT);
            });
            assertTrue(followerInitialReads.await(2, TimeUnit.SECONDS));
            releaseFollowerRead.countDown();
            awaitWaiting(interruptedFollowerThread);
            awaitWaiting(remainingFollowerThread);
            interruptedFollowerThread.get().interrupt();

            assertTrue(interruptedFollower.get(2, TimeUnit.SECONDS));
            assertFalse(leader.isDone());
            assertFalse(remainingFollower.isDone());
            assertEquals(1, originCalls.get());
            releaseOrigin.countDown();
            assertEquals("origin-value", leader.get(2, TimeUnit.SECONDS));
            assertEquals("origin-value", remainingFollower.get(2, TimeUnit.SECONDS));
            assertEquals(1, originCalls.get());
        } finally {
            releaseFollowerRead.countDown();
            releaseOrigin.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    private static void awaitWaiting(AtomicReference<Thread> thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (thread.get() == null || thread.get().getState() != Thread.State.WAITING) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("Follower did not reach its shared-future wait");
            }
            Thread.onSpinWait();
        }
    }

    private static int awaitSharedFutureWaiters(List<Thread> threads, Thread leader, int expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        int waitingFollowers;
        do {
            waitingFollowers = 0;
            for (Thread thread : threads) {
                if (thread != leader && isWaitingInsideCompletableFutureGet(thread)) {
                    waitingFollowers++;
                }
            }
            if (waitingFollowers == expected) {
                return waitingFollowers;
            }
            Thread.onSpinWait();
        } while (System.nanoTime() < deadline);

        throw new AssertionError("Expected " + expected + " followers in CompletableFuture.get(), found "
                + waitingFollowers);
    }

    private static boolean isWaitingInsideCompletableFutureGet(Thread thread) {
        if (thread.getState() != Thread.State.WAITING) {
            return false;
        }
        for (StackTraceElement frame : thread.getStackTrace()) {
            if ("java.util.concurrent.CompletableFuture".equals(frame.getClassName())
                    && "waitingGet".equals(frame.getMethodName())) {
                return true;
            }
        }
        return false;
    }

    private static void assertFailure(Future<String> future) throws Exception {
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> future.get(2, TimeUnit.SECONDS));
        assertTrue(failure.getCause() instanceof IllegalStateException);
        assertEquals("origin failed", failure.getCause().getMessage());
    }
}
