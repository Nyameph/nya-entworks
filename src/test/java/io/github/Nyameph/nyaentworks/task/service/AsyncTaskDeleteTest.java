package io.github.Nyameph.nyaentworks.task.service;

import io.github.Nyameph.nyaentworks.task.config.AsyncTaskProperties;
import io.github.Nyameph.nyaentworks.task.consts.AsyncTaskStatus;
import io.github.Nyameph.nyaentworks.task.entity.AsyncTask;
import io.github.Nyameph.nyaentworks.task.handler.AsyncTaskContext;
import io.github.Nyameph.nyaentworks.task.handler.AsyncTaskHandler;
import io.github.Nyameph.nyaentworks.task.handler.AsyncTaskRegistry;
import io.github.Nyameph.nyaentworks.task.mapper.AsyncTaskMapper;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.Serializable;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AsyncTaskDeleteTest {

    @Test
    void deletingPendingTaskCancelsItBeforeExecution() throws Exception {
        Map<Long, AsyncTask> store = new ConcurrentHashMap<>();
        AsyncTaskMapper mapper = mapper(store);
        AsyncTaskRegistry registry = mock(AsyncTaskRegistry.class);
        CountDownLatch blockingStarted = new CountDownLatch(1);
        CountDownLatch releaseBlocking = new CountDownLatch(1);
        CountDownLatch queuedRan = new CountDownLatch(1);
        when(registry.require("song.block")).thenReturn(handler("song.block", "song-q", () -> {
            blockingStarted.countDown();
            releaseBlocking.await(5, TimeUnit.SECONDS);
        }));
        when(registry.require("song.queued")).thenReturn(handler(
                "song.queued", "song-q", queuedRan::countDown));
        AsyncTaskService service = service(mapper, registry);

        Long blockingId = service.submit("song.block", null);
        assertTrue(blockingStarted.await(5, TimeUnit.SECONDS));
        Long queuedId = service.submit("song.queued", null);
        assertEquals(AsyncTaskStatus.PENDING, service.get(queuedId).status());

        assertEquals(1, service.delete(queuedId));
        releaseBlocking.countDown();
        awaitStatus(service, blockingId, AsyncTaskStatus.DONE);
        Thread.sleep(200);

        assertFalse(queuedRan.await(0, TimeUnit.MILLISECONDS), "排队任务删除后不应再执行");
        assertThrows(IllegalArgumentException.class, () -> service.get(queuedId));
    }

    @Test
    void deletingRunningTaskIsRejected() throws Exception {
        Map<Long, AsyncTask> store = new ConcurrentHashMap<>();
        AsyncTaskMapper mapper = mapper(store);
        AsyncTaskRegistry registry = mock(AsyncTaskRegistry.class);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(registry.require("song.block")).thenReturn(handler("song.block", "song-q", () -> {
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
        }));
        AsyncTaskService service = service(mapper, registry);

        Long id = service.submit("song.block", null);
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertEquals(AsyncTaskStatus.RUNNING, service.get(id).status());
        assertThrows(IllegalStateException.class, () -> service.delete(id));

        release.countDown();
        awaitStatus(service, id, AsyncTaskStatus.DONE);
        assertEquals(1, service.delete(id));
    }

    @Test
    void deletingPendingCoalescedTaskDropsRequestSoNextSubmitCreatesNewRow() throws Exception {
        Map<Long, AsyncTask> store = new ConcurrentHashMap<>();
        AsyncTaskMapper mapper = mapper(store);
        AsyncTaskRegistry registry = mock(AsyncTaskRegistry.class);
        CountDownLatch blockingStarted = new CountDownLatch(1);
        CountDownLatch releaseBlocking = new CountDownLatch(1);
        AtomicInteger coalescedRuns = new AtomicInteger();
        CountDownLatch coalescedDone = new CountDownLatch(1);
        when(registry.require("song.block")).thenReturn(handler("song.block", "song-q", () -> {
            blockingStarted.countDown();
            releaseBlocking.await(5, TimeUnit.SECONDS);
        }));
        when(registry.require("song.coalesced")).thenReturn(handler("song.coalesced", "song-q", () -> {
            if (coalescedRuns.incrementAndGet() == 1) {
                coalescedDone.countDown();
            }
        }));
        AsyncTaskService service = service(mapper, registry);

        service.submit("song.block", null);
        assertTrue(blockingStarted.await(5, TimeUnit.SECONDS));
        Long deletedId = service.submitCoalesced("song.coalesced", null, "v1");
        assertEquals(1, service.delete(deletedId));

        Long newId = service.submitCoalesced("song.coalesced", null, "v1");
        assertNotEquals(deletedId, newId);
        releaseBlocking.countDown();
        assertTrue(coalescedDone.await(5, TimeUnit.SECONDS));
        assertEquals(1, coalescedRuns.get());
        awaitStatus(service, newId, AsyncTaskStatus.DONE);
    }

    private static void awaitStatus(
            AsyncTaskService service,
            Long id,
            AsyncTaskStatus expected
    ) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (service.get(id).status() == expected) {
                    return;
                }
            } catch (IllegalArgumentException ignored) {
                // 行已被删除时继续等只会超时
            }
            Thread.sleep(20);
        }
        assertEquals(expected, service.get(id).status());
    }

    private static AsyncTaskService service(
            AsyncTaskMapper mapper,
            AsyncTaskRegistry registry
    ) {
        AsyncTaskProperties properties = new AsyncTaskProperties();
        properties.setFlushIntervalMs(1);
        return new AsyncTaskService(mapper, registry, properties, new ObjectMapper());
    }

    private static AsyncTaskMapper mapper(Map<Long, AsyncTask> store) {
        AsyncTaskMapper mapper = mock(AsyncTaskMapper.class);
        AtomicInteger ids = new AtomicInteger();
        when(mapper.insert(any(AsyncTask.class))).thenAnswer(invocation -> {
            AsyncTask row = invocation.getArgument(0);
            row.setId((long) ids.incrementAndGet());
            store.put(row.getId(), row);
            return 1;
        });
        when(mapper.selectById(any(Serializable.class))).thenAnswer(invocation -> {
            Object id = invocation.getArgument(0);
            return id instanceof Number number ? store.get(number.longValue()) : null;
        });
        when(mapper.updateById(any(AsyncTask.class))).thenAnswer(invocation -> {
            AsyncTask patch = invocation.getArgument(0);
            AsyncTask row = store.get(patch.getId());
            if (row == null) {
                return 0;
            }
            row.setStatus(patch.getStatus());
            row.setProgressDone(patch.getProgressDone());
            row.setProgressTotal(patch.getProgressTotal());
            row.setMessage(patch.getMessage());
            row.setStartTime(patch.getStartTime());
            row.setEndTime(patch.getEndTime());
            row.setLogs(patch.getLogs());
            row.setError(patch.getError());
            row.setResultJson(patch.getResultJson());
            row.setUpdateTime(patch.getUpdateTime());
            return 1;
        });
        when(mapper.deleteById(any(Serializable.class))).thenAnswer(invocation -> {
            Object id = invocation.getArgument(0);
            return id instanceof Number number && store.remove(number.longValue()) != null ? 1 : 0;
        });
        return mapper;
    }

    private static AsyncTaskHandler handler(String type, String queueKey, CheckedRunnable body) {
        return new AsyncTaskHandler() {
            @Override
            public String type() {
                return type;
            }

            @Override
            public String module() {
                return "song";
            }

            @Override
            public String queueKey() {
                return queueKey;
            }

            @Override
            public String taskName() {
                return type;
            }

            @Override
            public Class<?> paramType() {
                return Void.class;
            }

            @Override
            public Object run(Object params, AsyncTaskContext context) throws Exception {
                body.run();
                return null;
            }
        };
    }

    @FunctionalInterface
    private interface CheckedRunnable {
        void run() throws Exception;
    }
}
