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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AsyncTaskInterruptTest {

    @Test
    void interruptRunningTaskEndsAsInterruptedAndCanBeDeleted() throws Exception {
        Map<Long, AsyncTask> store = new ConcurrentHashMap<>();
        AsyncTaskMapper mapper = mapper(store);
        AsyncTaskRegistry registry = mock(AsyncTaskRegistry.class);
        CountDownLatch started = new CountDownLatch(1);
        AsyncTaskHandler handler = handler("song.interruptible", "song-q", context -> {
            started.countDown();
            while (true) {
                context.message("working");
                Thread.sleep(20);
            }
        });
        when(registry.require("song.interruptible")).thenReturn(handler);
        AsyncTaskService service = service(mapper, registry);

        Long id = service.submit("song.interruptible", null);
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertEquals(AsyncTaskStatus.RUNNING, service.get(id).status());

        assertEquals(id, service.interrupt(id));
        awaitStatus(service, id, AsyncTaskStatus.INTERRUPTED);

        AsyncTaskService.TaskView view = service.get(id);
        assertEquals(AsyncTaskStatus.INTERRUPTED, view.status());
        assertTrue(view.rerunnable(), "中断后的任务应可重新执行");
        assertTrue(view.error() != null && view.error().contains("中断"));
        assertEquals(1, service.delete(id));
        assertThrows(IllegalArgumentException.class, () -> service.get(id));
    }

    @Test
    void interruptBreaksOutOfExceptionCatchingLoopAndNextTaskStillRuns() throws Exception {
        Map<Long, AsyncTask> store = new ConcurrentHashMap<>();
        AsyncTaskMapper mapper = mapper(store);
        AsyncTaskRegistry registry = mock(AsyncTaskRegistry.class);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch nextRan = new CountDownLatch(1);
        AtomicInteger nextRuns = new AtomicInteger();
        AsyncTaskHandler looping = handler("song.loop", "song-q", context -> {
            started.countDown();
            while (true) {
                try {
                    context.message("tick");
                } catch (RuntimeException ignored) {
                    // 任务体里常见的逐项容错写法：中断信号不能被它吞掉
                }
                Thread.onSpinWait();
            }
        });
        AsyncTaskHandler next = handler("song.next", "song-q", context -> {
            // 如果中断标志留在池线程上，这里会立刻抛 InterruptedException 变成 FAILED
            Thread.sleep(20);
            nextRuns.incrementAndGet();
            nextRan.countDown();
        });
        when(registry.require("song.loop")).thenReturn(looping);
        when(registry.require("song.next")).thenReturn(next);
        AsyncTaskService service = service(mapper, registry);

        Long loopingId = service.submit("song.loop", null);
        assertTrue(started.await(5, TimeUnit.SECONDS));
        Long nextId = service.submit("song.next", null);

        service.interrupt(loopingId);
        awaitStatus(service, loopingId, AsyncTaskStatus.INTERRUPTED);
        assertTrue(nextRan.await(5, TimeUnit.SECONDS), "队列里的下一个任务应正常执行");
        awaitStatus(service, nextId, AsyncTaskStatus.DONE);
        assertEquals(1, nextRuns.get());
    }

    @Test
    void interruptRejectsPendingAndFinishedTasks() throws Exception {
        Map<Long, AsyncTask> store = new ConcurrentHashMap<>();
        AsyncTaskMapper mapper = mapper(store);
        AsyncTaskRegistry registry = mock(AsyncTaskRegistry.class);
        CountDownLatch blockingStarted = new CountDownLatch(1);
        CountDownLatch releaseBlocking = new CountDownLatch(1);
        CountDownLatch quickRan = new CountDownLatch(1);
        when(registry.require("song.block")).thenReturn(handler("song.block", "song-q", context -> {
            blockingStarted.countDown();
            releaseBlocking.await(5, TimeUnit.SECONDS);
        }));
        when(registry.require("song.quick")).thenReturn(handler(
                "song.quick", "song-check", context -> quickRan.countDown()));
        AsyncTaskService service = service(mapper, registry);

        service.submit("song.block", null);
        assertTrue(blockingStarted.await(5, TimeUnit.SECONDS));
        Long pendingId = service.submit("song.block", null);
        assertThrows(IllegalStateException.class, () -> service.interrupt(pendingId));
        releaseBlocking.countDown();
        awaitStatus(service, pendingId, AsyncTaskStatus.DONE);

        Long finishedId = service.submit("song.quick", null);
        assertTrue(quickRan.await(5, TimeUnit.SECONDS));
        awaitStatus(service, finishedId, AsyncTaskStatus.DONE);
        assertThrows(IllegalStateException.class, () -> service.interrupt(finishedId));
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

    private static AsyncTaskHandler handler(String type, String queueKey, ContextRunnable body) {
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
                body.run(context);
                return null;
            }
        };
    }

    @FunctionalInterface
    private interface ContextRunnable {
        void run(AsyncTaskContext context) throws Exception;
    }
}
