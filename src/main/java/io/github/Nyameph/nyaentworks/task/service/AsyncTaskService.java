package io.github.Nyameph.nyaentworks.task.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import io.github.Nyameph.nyaentworks.task.config.AsyncTaskProperties;
import io.github.Nyameph.nyaentworks.task.consts.AsyncTaskSource;
import io.github.Nyameph.nyaentworks.task.consts.AsyncTaskStatus;
import io.github.Nyameph.nyaentworks.task.entity.AsyncTask;
import io.github.Nyameph.nyaentworks.task.handler.AsyncTaskContext;
import io.github.Nyameph.nyaentworks.task.handler.AsyncTaskHandler;
import io.github.Nyameph.nyaentworks.task.handler.AsyncTaskRegistry;
import io.github.Nyameph.nyaentworks.task.mapper.AsyncTaskMapper;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import tools.jackson.databind.ObjectMapper;

/**
 * 异步任务的提交、执行、查询与重跑。
 *
 * <h2>内存是热态，库是落点</h2>
 * 运行中的任务在内存里维护进度（{@link Hot}），{@code progress()} 只改内存；按
 * {@link AsyncTaskProperties#getFlushIntervalMs()} 节流刷库，<b>状态跃迁则无条件刷</b>。
 * 压缩一本几百页的漫画会逐张报进度，逐次 UPDATE 会把库打爆。代价是任务跑崩时库里
 * 最多滞后一个刷新周期的进度数字 —— 而工作本身的结果在磁盘和库上，丢的只是进度条。
 *
 * <h2>每个模块一条单线程队列</h2>
 * 同模块串行，保住原先「不并发压缩 / 不同时往一个目录归档」的性质；跨模块并行，
 * 让歌曲同步不必排在一次分钟级的漫画压缩后面。
 *
 * <h2>被杀掉的任务不自动重跑</h2>
 * 见 {@link #recoverAndCleanup()}。
 */
@Service
@RequiredArgsConstructor
public class AsyncTaskService {

    private static final Logger log = LoggerFactory.getLogger(AsyncTaskService.class);

    private final AsyncTaskMapper taskMapper;
    private final AsyncTaskRegistry registry;
    private final AsyncTaskProperties properties;

    /**
     * 注入 Spring 自动配置的 Jackson 3 ObjectMapper，<b>不要自建</b>。
     * <p>{@code resultJson} 存进去再读出来要原样交给前端，而 HTTP 层就是这个 mapper
     * 序列化的 —— 两端同一个实例，往返才不走样。另见 {@code MangaStoreService} 的注释：
     * Boot 4 的默认 JSON 是 Jackson 3（{@code tools.jackson}），容器里<b>没有</b>
     * Jackson 2（{@code com.fasterxml}）的 ObjectMapper bean。
     */
    private final ObjectMapper objectMapper;

    /** 活跃任务（PENDING / RUNNING）的内存热态，终态即摘除 */
    private final Map<Long, Hot> hotTasks = new ConcurrentHashMap<>();

    /** module → 单线程队列，懒创建 */
    private final Map<String, ExecutorService> queues = new ConcurrentHashMap<>();

    /** task type → 正在进行的等价请求；版本变化时只留最后一次补跑。 */
    private final Map<String, CoalescedRequest> coalescedRequests = new HashMap<>();
    private final Object coalescingLock = new Object();

    private static final class CoalescedRequest {
        private final Long taskId;
        private String activeVersion;
        private String pendingVersion;

        private CoalescedRequest(Long taskId, String activeVersion) {
            this.taskId = taskId;
            this.activeVersion = activeVersion;
        }
    }

    // ------------------------------------------------------------------
    // 对外视图
    // ------------------------------------------------------------------

    /**
     * 一条任务的快照，前端轮询拿到的就是它。
     *
     * @param params 任务原始参数。任务页要继续处理「DONE 但还需人工确认」的结果时必须用它
     * @param result DONE 时的结果。<b>读成通用 Map / List 树，不还原成具体类型</b> ——
     *               泛型擦除会让「反序列化回 record」在嵌套集合上翻车，而前端只是按名字
     *               读几个字段，通用树完全够用
     */
    public record TaskView(Long id, String taskType, String module, String taskName,
                           AsyncTaskStatus status, int done, int total,
                           Long downloadBytesPerSecond,
                           String message, String error, Object params, Object result,
                           List<String> logs,
                           AsyncTaskSource source, Long rerunFromId, boolean rerunnable,
                           LocalDateTime startTime, LocalDateTime endTime,
                           LocalDateTime createTime) {
    }

    /** 某个模块的队列状况，给页面提示「还有几个排在前面」 */
    public record ModuleStat(String module, long pending, long running) {
    }

    // ------------------------------------------------------------------
    // 提交
    // ------------------------------------------------------------------

    /** 用 handler 声明的默认任务名提交 */
    public Long submit(String type, Object params) {
        return submit(type, params, null);
    }

    /**
     * 提交一个任务。
     *
     * @param taskName 覆盖 handler 的默认任务名，为空则用默认的。传具体一点的更有用
     *                 （「存储 3 本新漫画」比「存储新漫画」好认）
     * @return 任务 id，前端拿它轮询
     */
    public Long submit(String type, Object params, String taskName) {
        return submit(type, params, taskName, AsyncTaskSource.SUBMIT, null, null);
    }

    /**
     * 对同一 task type 的相同输入版本只保留一个活跃任务。运行期间若版本变化，
     * 只合并成一个补跑；页面拿到的仍是同一条任务 id。
     */
    public Long submitCoalesced(String type, Object params, String inputVersion) {
        if (StringUtils.isBlank(inputVersion)) {
            throw new IllegalArgumentException("缺少合并任务输入版本");
        }
        return submit(type, params, null, AsyncTaskSource.SUBMIT, null, inputVersion);
    }

    private Long submit(String type, Object params, String taskName,
                        AsyncTaskSource source, Long rerunFromId,
                        String coalescedVersion) {
        AsyncTaskHandler handler = registry.require(type);
        if (params != null && !handler.paramType().isInstance(params)) {
            throw new IllegalArgumentException("任务 " + type + " 的参数类型不对：期望 "
                    + handler.paramType().getSimpleName()
                    + "，实际 " + params.getClass().getSimpleName());
        }

        AsyncTask row;
        Hot hot;
        Long id;
        synchronized (coalescingLock) {
            if (coalescedVersion != null) {
                CoalescedRequest active = coalescedRequests.get(type);
                if (active != null) {
                    if (!coalescedVersion.equals(active.activeVersion)) {
                        active.pendingVersion = coalescedVersion;
                    }
                    return active.taskId;
                }
            }
            row = new AsyncTask();
            row.setTaskType(type);
            row.setModule(handler.module());
            row.setTaskName(StringUtils.defaultIfBlank(taskName, handler.taskName()));
            row.setStatus(AsyncTaskStatus.PENDING);
            row.setParamsJson(params == null ? null : objectMapper.writeValueAsString(params));
            row.setProgressDone(0);
            row.setProgressTotal(0);
            row.setMessage("排队中…");
            row.setSource(source);
            row.setRerunFromId(rerunFromId);
            taskMapper.insert(row);
            id = row.getId();
            if (coalescedVersion != null) {
                coalescedRequests.put(
                        type, new CoalescedRequest(id, coalescedVersion));
            }
            hot = new Hot(row);
            hotTasks.put(id, hot);
        }
        String coalescedKey = coalescedVersion == null ? null : type;
        queue(handler.queueKey()).submit(() -> execute(id, hot, handler, params, coalescedKey));
        log.info("任务已提交 #{} {} ({})", id, row.getTaskName(), type);
        return id;
    }

    /** 每个模块一条单线程队列。守护线程：正常退出时不拦着 JVM，残留任务靠启动恢复兜住 */
    private ExecutorService queue(String module) {
        return queues.computeIfAbsent(module, m -> Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "task-" + m);
            thread.setDaemon(true);
            return thread;
        }));
    }

    // ------------------------------------------------------------------
    // 执行
    // ------------------------------------------------------------------

    private void execute(
            Long id,
            Hot hot,
            AsyncTaskHandler handler,
            Object params,
            String coalescedKey
    ) {
        while (true) {
            synchronized (hot) {
                if (hot.cancelled) {
                    return;
                }
                hot.worker = Thread.currentThread();
                hot.resetForRun();
            }
            flush(hot, true);
            boolean interrupted = false;
            try {
                Object result = handler.run(params, hot);
                if (hot.interruptRequested) {
                    markInterrupted(hot);
                    interrupted = true;
                } else {
                    hot.status = AsyncTaskStatus.DONE;
                    hot.message = StringUtils.defaultIfBlank(handler.summarizeResult(result), "完成");
                    hot.resultJson = result == null ? null : objectMapper.writeValueAsString(result);
                }
            } catch (TaskInterruptedError e) {
                log.info("任务被中断 #{} {}", id, hot.taskName);
                markInterrupted(hot);
                interrupted = true;
            } catch (Exception | LinkageError e) {
                if (hot.interruptRequested) {
                    log.info("任务被中断 #{} {}", id, hot.taskName);
                    markInterrupted(hot);
                    interrupted = true;
                } else {
                    log.error("任务失败 #{} {}", id, hot.taskName, e);
                    hot.status = AsyncTaskStatus.FAILED;
                    hot.message = "失败";
                    hot.error = describe(e);
                }
            }
            if (!interrupted && coalescedKey != null
                    && takePendingCoalescedRun(coalescedKey, id)) {
                hot.message = "检测到新输入，合并补跑…";
                continue;
            }
            if (interrupted && coalescedKey != null) {
                synchronized (coalescingLock) {
                    dropCoalescedLocked(id);
                }
            }
            hot.endTime = LocalDateTime.now();
            flush(hot, true);
            hotTasks.remove(id);
            synchronized (hot) {
                hot.worker = null;
            }
            // 中断标志会留在池线程上，不清掉下一个任务一 sleep / waitFor 就立刻抛异常
            Thread.interrupted();
            return;
        }
    }

    private static void markInterrupted(Hot hot) {
        hot.status = AsyncTaskStatus.INTERRUPTED;
        hot.message = "已中断";
        hot.error = "已被手动中断。确认磁盘状态后可点「重新执行」从头再跑一遍";
        hot.endTime = LocalDateTime.now();
    }

    private boolean takePendingCoalescedRun(String type, Long taskId) {
        synchronized (coalescingLock) {
            CoalescedRequest state = coalescedRequests.get(type);
            if (state == null || !state.taskId.equals(taskId)) {
                return false;
            }
            if (state.pendingVersion == null) {
                coalescedRequests.remove(type);
                return false;
            }
            state.activeVersion = state.pendingVersion;
            state.pendingVersion = null;
            return true;
        }
    }

    private void execute(Long id, Hot hot, AsyncTaskHandler handler, Object params) {
        execute(id, hot, handler, params, null);
    }

    /**
     * 按 {@code GlobalExceptionHandler} 的同一套规则提取原因。
     * <p>后台线程抛的异常<b>不会</b>进 {@code @RestControllerAdvice}，所以那套「参数与状态
     * 问题原样透出、其余带上类名」的规则必须在这里再写一遍 —— 否则页面上看到的是堆栈类名。
     */
    private static String describe(Throwable e) {
        String message = StringUtils.defaultIfBlank(e.getMessage(), e.toString());
        if (e instanceof IllegalArgumentException || e instanceof IllegalStateException) {
            return message;
        }
        return e.getClass().getSimpleName() + ": " + message;
    }

    // ------------------------------------------------------------------
    // 刷库
    // ------------------------------------------------------------------

    /**
     * 把热态写回库。
     *
     * @param force true 表示状态跃迁，无条件写；false 则按节流间隔判，没到就跳过
     */
    private void flush(Hot hot, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - hot.lastFlushAt < properties.getFlushIntervalMs()) {
            return;
        }
        hot.lastFlushAt = now;
        try {
            AsyncTask row = new AsyncTask();
            row.setId(hot.id);
            row.setStatus(hot.status);
            row.setProgressDone(hot.done);
            row.setProgressTotal(hot.total);
            row.setMessage(StringUtils.abbreviate(hot.message, 500));
            row.setStartTime(hot.startTime);
            if (force) {
                // 日志整段落库只在跃迁点做：它是个不断变长的 MEDIUMTEXT，
                // 每两秒重写一遍纯属浪费
                row.setLogs(hot.joinLogs());
                row.setError(StringUtils.abbreviate(hot.error, 2000));
                row.setResultJson(hot.resultJson);
                row.setEndTime(hot.endTime);
            }
            taskMapper.updateById(row);
        } catch (Exception e) {
            // 刷库失败不能把任务本身带崩 —— 进度是附属品，工作还得往下跑
            log.warn("任务 #{} 进度刷库失败", hot.id, e);
        }
    }

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    /** 单条任务。活跃的读内存（进度实时），其余读库 */
    public TaskView get(Long id) {
        Hot hot = hotTasks.get(id);
        if (hot != null) {
            return hot.view();
        }
        AsyncTask row = taskMapper.selectById(id);
        if (row == null) {
            throw new IllegalArgumentException("任务不存在：" + id + "。它可能已被历史清理删掉");
        }
        return toView(row);
    }

    /**
     * 任务列表，新的在前。
     * <p>一次 DB 查询取最近若干条，再用内存热态<b>覆盖</b>其中活跃行的进度 ——
     * 既拿到持久化的历史，又拿到亚秒级的实时进度，不用维护两套拼装逻辑。
     */
    public List<TaskView> list(String module, AsyncTaskStatus status) {
        List<AsyncTask> rows = taskMapper.selectList(Wrappers.<AsyncTask>lambdaQuery()
                .eq(StringUtils.isNotBlank(module), AsyncTask::getModule, module)
                .eq(status != null, AsyncTask::getStatus, status)
                .orderByDesc(AsyncTask::getId)
                .last("limit " + properties.getListLimit()));
        List<TaskView> views = new ArrayList<>(rows.size());
        for (AsyncTask row : rows) {
            Hot hot = hotTasks.get(row.getId());
            views.add(hot != null ? hot.view() : toView(row));
        }
        return views;
    }

    /** 按模块的排队 / 运行条数。库里查而不是数热态：热态只有本进程的，库是全的 */
    public List<ModuleStat> summary() {
        List<AsyncTask> rows = taskMapper.selectList(Wrappers.<AsyncTask>lambdaQuery()
                .select(AsyncTask::getModule, AsyncTask::getStatus)
                .in(AsyncTask::getStatus, AsyncTaskStatus.PENDING, AsyncTaskStatus.RUNNING));
        Map<String, long[]> counts = new LinkedHashMap<>();
        for (AsyncTask row : rows) {
            long[] pair = counts.computeIfAbsent(row.getModule(), k -> new long[2]);
            if (row.getStatus() == AsyncTaskStatus.PENDING) {
                pair[0]++;
            } else {
                pair[1]++;
            }
        }
        return counts.entrySet().stream()
                .map(e -> new ModuleStat(e.getKey(), e.getValue()[0], e.getValue()[1]))
                .toList();
    }

    private TaskView toView(AsyncTask row) {
        Object params = readJson(row.getParamsJson(), row.getId(), "参数");
        Object result = readJson(row.getResultJson(), row.getId(), "结果");
        List<String> logs = StringUtils.isBlank(row.getLogs())
                ? List.of() : List.of(row.getLogs().split("\n"));
        return new TaskView(row.getId(), row.getTaskType(), row.getModule(), row.getTaskName(),
                row.getStatus(), orZero(row.getProgressDone()), orZero(row.getProgressTotal()),
                null,
                row.getMessage(), row.getError(), params, result, logs,
                row.getSource(), row.getRerunFromId(), rerunnable(row),
                row.getStartTime(), row.getEndTime(), row.getCreateTime());
    }

    private Object readJson(String json, Long id, String what) {
        if (StringUtils.isBlank(json)) {
            return null;
        }
        try {
            return objectMapper.readValue(json, Object.class);
        } catch (Exception e) {
            log.warn("任务 #{} 的{} JSON 读不回来", id, what, e);
            return null;
        }
    }

    private static int orZero(Integer value) {
        return value == null ? 0 : value;
    }

    /**
     * 能不能重跑。
     * <p>只有终态才给按钮（跑着的重跑没有意义），且这类任务的 handler 还得在
     * —— 旧版本留下的 type 现在可能已经没有实现了。
     */
    private boolean rerunnable(AsyncTask row) {
        if (row.getStatus() == null || !row.getStatus().isFinished()) {
            return false;
        }
        try {
            registry.require(row.getTaskType());
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 重跑
    // ------------------------------------------------------------------

    /**
     * 重新执行一条任务：<b>复用原行</b>，把它重置成 PENDING 再投进队列，不另起一行。
     * <p>这样任务列表里永远是同一条，这次跑成 DONE 就是解决了、又 FAILED 就是没解决，
     * 一眼能看出结果，也不会因为反复点「重新执行」攒出一串任务。
     * <p>「从头再跑」而不是断点续传：任务体里那些耗时的改名/压缩/搬家会按最新参数
     * 重新过一遍（参数可能在执行中被 {@code updateParams} 更新过）。
     *
     * @return 原任务的 id（没有变化）
     */
    public Long rerun(Long id) {
        AsyncTask row = taskMapper.selectById(id);
        if (row == null) {
            throw new IllegalArgumentException("任务不存在：" + id + "。它可能已被历史清理删掉");
        }
        if (row.getStatus() != null && !row.getStatus().isFinished()) {
            throw new IllegalStateException("任务 #" + id + " 还没结束（"
                    + row.getStatus() + "），不用重新执行");
        }
        AsyncTaskHandler handler = registry.require(row.getTaskType());

        Object params = null;
        if (StringUtils.isNotBlank(row.getParamsJson())) {
            try {
                params = objectMapper.readValue(row.getParamsJson(), handler.paramType());
            } catch (Exception e) {
                // 枚举加了新值、参数 record 改了组件，旧 JSON 就读不回来了。
                // 说清楚是「参数失效」而不是抛一个 Jackson 的内部异常
                throw new IllegalArgumentException("任务 #" + id + " 的参数已失效，无法重新执行："
                        + e.getMessage() + "。请回到原来的页面重新操作一次", e);
            }
        }

        final Object runParams = params;
        synchronized (coalescingLock) {
            // 原子重置：只在仍是终态时把它翻回 PENDING。并发连点时只有一条 UPDATE 能命中，
            // 另一条 affected=0，据此报「已经在重跑」——这是防重复提交的权威兜底。
            // LambdaUpdateWrapper 的 set 能写 null（生成 SET xx = NULL），
            // 用来清掉上次的结果/错误/日志/起止时间。
            // 与 delete(PENDING) 共用 coalescingLock：要么删除看见排队中的热态并取消，
            // 要么重跑看见行已不在。
            int updated = taskMapper.update(null, Wrappers.<AsyncTask>lambdaUpdate()
                    .eq(AsyncTask::getId, id)
                    .in(AsyncTask::getStatus, AsyncTaskStatus.DONE,
                            AsyncTaskStatus.FAILED, AsyncTaskStatus.INTERRUPTED)
                    .set(AsyncTask::getStatus, AsyncTaskStatus.PENDING)
                    .set(AsyncTask::getSource, AsyncTaskSource.RERUN)
                    .set(AsyncTask::getProgressDone, 0)
                    .set(AsyncTask::getProgressTotal, 0)
                    .set(AsyncTask::getMessage, "排队中…")
                    .set(AsyncTask::getError, null)
                    .set(AsyncTask::getResultJson, null)
                    .set(AsyncTask::getLogs, null)
                    .set(AsyncTask::getStartTime, null)
                    .set(AsyncTask::getEndTime, null)
                    .set(AsyncTask::getUpdateTime, LocalDateTime.now()));
            if (updated == 0) {
                throw new IllegalStateException("任务 #" + id + " 已经在重新执行，别重复点");
            }

            // 热态用重置后的行。params 已在上面反序列化（含执行中 updateParams 过的最新值）
            AsyncTask reset = new AsyncTask();
            reset.setId(id);
            reset.setTaskType(row.getTaskType());
            reset.setModule(row.getModule());
            reset.setTaskName(row.getTaskName());
            reset.setSource(AsyncTaskSource.RERUN);
            reset.setCreateTime(row.getCreateTime());
            Hot hot = new Hot(reset);
            hotTasks.put(id, hot);
            queue(handler.queueKey()).submit(() -> execute(id, hot, handler, runParams));
        }
        log.info("任务已重跑 #{} {} ({})", id, row.getTaskName(), row.getTaskType());
        return id;
    }

    /**
     * 任务完成后由业务继续动作刷新结果。
     *
     * <p>典型场景：合集压缩完成时返回「待确认」结果，用户切走页面后再从任务页继续，
     * 确认迁移成功后把同一条任务的结果换成最终结果。这样既保留任务历史，也不会让
     * 「继续确认」按钮永远挂着。
     */
    public void replaceResult(Long id, String expectedTaskType, Object result) {
        AsyncTask row = taskMapper.selectById(id);
        if (row == null) {
            throw new IllegalArgumentException("任务不存在：" + id);
        }
        if (!expectedTaskType.equals(row.getTaskType())) {
            throw new IllegalStateException("任务 #" + id + " 不是 " + expectedTaskType);
        }
        if (row.getStatus() != AsyncTaskStatus.DONE) {
            throw new IllegalStateException("任务 #" + id + " 尚未完成，不能更新后续结果");
        }
        AsyncTaskHandler handler = registry.require(row.getTaskType());
        String resultJson = result == null ? null : objectMapper.writeValueAsString(result);
        String message = StringUtils.defaultIfBlank(handler.summarizeResult(result), "完成");
        int updated = taskMapper.update(null, Wrappers.<AsyncTask>lambdaUpdate()
                .eq(AsyncTask::getId, id)
                .eq(AsyncTask::getTaskType, expectedTaskType)
                .eq(AsyncTask::getStatus, AsyncTaskStatus.DONE)
                .set(AsyncTask::getResultJson, resultJson)
                .set(AsyncTask::getMessage, StringUtils.abbreviate(message, 500))
                .set(AsyncTask::getUpdateTime, LocalDateTime.now()));
        if (updated == 0) {
            throw new IllegalStateException("任务 #" + id + " 的状态已变化，后续结果未保存");
        }
    }

    // ------------------------------------------------------------------
    // 删除
    // ------------------------------------------------------------------

    /**
     * 中断一条正在运行的任务。
     * <p>给执行线程发中断信号并置取消标记：阻塞在子进程等待上的任务会被立刻唤醒，
     * 子进程由各自的 runner 销毁；长循环在下次调 {@link AsyncTaskContext#message} /
     * {@code progress} / {@code log} 时抛出 {@link TaskInterruptedError} 退出。
     * 任务线程退出后落成 {@code INTERRUPTED}（不是 FAILED），之后可以「重新执行」或「删除」。
     * 排队中的任务不归这里管 —— 直接删除即可取消。
     *
     * @return 原任务 id
     */
    public Long interrupt(Long id) {
        AsyncTask row = taskMapper.selectById(id);
        if (row == null) {
            throw new IllegalArgumentException("任务不存在：" + id + "。它可能已被历史清理删掉");
        }
        Hot hot = hotTasks.get(id);
        if (hot == null) {
            throw new IllegalStateException("任务 #" + id + " 当前不在运行（" + row.getStatus()
                    + "），不能中断");
        }
        synchronized (hot) {
            if (hot.status == AsyncTaskStatus.PENDING) {
                throw new IllegalStateException("任务 #" + id + " 还在排队中，删除即可取消，不能中断");
            }
            if (hot.status != AsyncTaskStatus.RUNNING) {
                throw new IllegalStateException("任务 #" + id + " 当前不在运行（" + hot.status
                        + "），不能中断");
            }
            if (hot.interruptRequested) {
                return id;
            }
            hot.interruptRequested = true;
            hot.message = "正在中断…";
            if (hot.worker != null) {
                hot.worker.interrupt();
            }
        }
        log.info("任务 #{} 已请求中断", id);
        return id;
    }

    /**
     * 删除一条任务记录。
     * <p>终态（DONE / FAILED / INTERRUPTED）直接删记录。排队中（PENDING）的也允许删：
     * 先给内存热态打取消标记并从 {@link #hotTasks} 摘掉，队列里那个 runnable 轮到时
     * 看见取消标记直接退出、不会执行也不会刷库；同时清掉合并请求的登记，之后再提交
     * 同类 Coalesced 请求会新建一条而不是撞回已删除的 id。
     * <p>运行中（RUNNING）的仍不能删——任务体已经在动磁盘，删了记录也没法让工作停下，
     * 刷库还会扑空。
     *
     * @return 删除的条数（0 或 1）
     */
    public int delete(Long id) {
        synchronized (coalescingLock) {
            AsyncTask row = taskMapper.selectById(id);
            if (row == null) {
                throw new IllegalArgumentException("任务不存在：" + id + "。它可能已被历史清理删掉");
            }
            if (row.getStatus() == AsyncTaskStatus.PENDING) {
                Hot hot = hotTasks.get(id);
                if (hot != null) {
                    if (!hot.cancelIfPending()) {
                        throw new IllegalStateException("任务 #" + id + " 已经开始执行（RUNNING），"
                                + "不能删除，等它跑完再说");
                    }
                    hotTasks.remove(id);
                }
                dropCoalescedLocked(id);
                return taskMapper.deleteById(id);
            }
            if (row.getStatus() != null && !row.getStatus().isFinished()) {
                throw new IllegalStateException("任务 #" + id + " 还在执行（" + row.getStatus()
                        + "），不能删除，等它跑完再说");
            }
            dropCoalescedLocked(id);
            return taskMapper.deleteById(id);
        }
    }

    private void dropCoalescedLocked(Long id) {
        coalescedRequests.values().removeIf(state -> id.equals(state.taskId));
    }

    /**
     * 批量删除所有「已完成」（DONE）的任务。FAILED / INTERRUPTED 是重跑候选，留着。
     *
     * @return 删除的条数
     */
    public int deleteCompleted() {
        return taskMapper.delete(Wrappers.<AsyncTask>lambdaQuery()
                .eq(AsyncTask::getStatus, AsyncTaskStatus.DONE));
    }

    // ------------------------------------------------------------------
    // 启动恢复与历史清理
    // ------------------------------------------------------------------

    /**
     * 启动时调用：把上次残留的任务标成中断，再清一遍历史。
     *
     * <p><b>不自动重跑。</b>这些任务大多在动磁盘（NConvert 压缩、{@code Files.move} 搬目录、
     * 改归档目录名），进程被杀时停在哪一步无从得知，自动重跑可能在半成品状态上二次搬运。
     * 所以只标记，要不要重来由人在任务页上决定 —— 与「有一条 blockedReason 就整批不执行」
     * 是同一个立场。
     *
     * @return 被标成中断的条数
     */
    public int recoverAndCleanup() {
        int interrupted = taskMapper.update(null, Wrappers.<AsyncTask>lambdaUpdate()
                .set(AsyncTask::getStatus, AsyncTaskStatus.INTERRUPTED)
                .set(AsyncTask::getError, "进程重启，任务中断。确认磁盘状态后可点「重新执行」从头再跑一遍")
                .set(AsyncTask::getEndTime, LocalDateTime.now())
                // LambdaUpdateWrapper 的 set 不触发 MetaObjectHandler 的自动填充，
                // 不显式写的话 update_time 会停在插入那一刻
                .set(AsyncTask::getUpdateTime, LocalDateTime.now())
                .in(AsyncTask::getStatus, AsyncTaskStatus.PENDING, AsyncTaskStatus.RUNNING));
        if (interrupted > 0) {
            log.warn("上次退出时有 {} 个任务没跑完，已标记为中断（不自动重跑，请在任务页确认）", interrupted);
        }
        int cleaned = cleanup();
        if (cleaned > 0) {
            log.info("清理历史任务 {} 条", cleaned);
        }
        return interrupted;
    }

    /**
     * 清理历史。<b>时间与数量两个维度同时满足才删</b>：
     * 只按时间会让一天跑几百个任务的日子撑爆表，只按数量会在闲置一个月后把还想看的记录挤掉。
     */
    private int cleanup() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime doneBefore = now.minusDays(properties.getKeepDoneDays());
        LocalDateTime interruptedBefore = now.minusDays(properties.getKeepInterruptedDays());

        // 数量维度：终态行里第 keepMaxRows 新的那条的 id，比它旧的才够格被删
        List<AsyncTask> keep = taskMapper.selectList(Wrappers.<AsyncTask>lambdaQuery()
                .select(AsyncTask::getId)
                .in(AsyncTask::getStatus, AsyncTaskStatus.DONE,
                        AsyncTaskStatus.FAILED, AsyncTaskStatus.INTERRUPTED)
                .orderByDesc(AsyncTask::getId)
                .last("limit " + properties.getKeepMaxRows()));
        if (keep.size() < properties.getKeepMaxRows()) {
            // 总量还没到上限，两个维度不可能同时满足，不用删
            return 0;
        }
        Long oldestKeptId = keep.get(keep.size() - 1).getId();

        return taskMapper.delete(Wrappers.<AsyncTask>lambdaQuery()
                .lt(AsyncTask::getId, oldestKeptId)
                .and(w -> w
                        .nested(n -> n.in(AsyncTask::getStatus,
                                        AsyncTaskStatus.DONE, AsyncTaskStatus.FAILED)
                                .lt(AsyncTask::getCreateTime, doneBefore))
                        .or(o -> o.eq(AsyncTask::getStatus, AsyncTaskStatus.INTERRUPTED)
                                .lt(AsyncTask::getCreateTime, interruptedBefore))));
    }

    // ------------------------------------------------------------------
    // 内存热态
    // ------------------------------------------------------------------

    /**
     * 运行中任务的内存状态，同时充当交给任务体的 {@link AsyncTaskContext}。
     * <p>字段被后台线程改、被轮询线程读，所以是 volatile；{@code logs} 是普通 ArrayList，
     * 靠方法上的 synchronized 护住。
     */
    private final class Hot implements AsyncTaskContext {

        /** 提交时就定下、之后不会变的那些字段，带着走是为了让热态的视图也是完整的 */
        private final Long id;
        private final String taskType;
        private final String module;
        private final String taskName;
        private final AsyncTaskSource source;
        private final Long rerunFromId;
        private final LocalDateTime createTime;

        private final List<String> logs = new ArrayList<>();

        /** 排队中被删除时置位；execute 拿到热态对象后见到它就跳过执行 */
        private boolean cancelled;

        /** 手动中断请求；置位后上下文方法会抛 {@link TaskInterruptedError} */
        private volatile boolean interruptRequested;

        /** 正在执行这条任务的池线程，中断时用它发 interrupt() */
        private volatile Thread worker;

        private volatile AsyncTaskStatus status = AsyncTaskStatus.PENDING;
        private volatile int done;
        private volatile int total;
        private volatile Long downloadBytesPerSecond;
        private volatile String message = "排队中…";
        private volatile String error;
        private volatile String resultJson;
        private volatile LocalDateTime startTime;
        private volatile LocalDateTime endTime;
        private volatile long lastFlushAt;
        /** 日志超出上限后只记条数，不再往 list 里塞 */
        private volatile int droppedLogs;

        Hot(AsyncTask row) {
            this.id = row.getId();
            this.taskType = row.getTaskType();
            this.module = row.getModule();
            this.taskName = row.getTaskName();
            this.source = row.getSource();
            this.rerunFromId = row.getRerunFromId();
            this.createTime = row.getCreateTime();
        }

        /** 排队中的任务被删除时调用；已经开始执行（RUNNING）或已取消时返回 false */
        private synchronized boolean cancelIfPending() {
            if (cancelled || status != AsyncTaskStatus.PENDING) {
                return false;
            }
            cancelled = true;
            return true;
        }

        private synchronized void resetForRun() {
            status = AsyncTaskStatus.RUNNING;
            done = 0;
            total = 0;
            downloadBytesPerSecond = null;
            message = "准备中…";
            error = null;
            resultJson = null;
            interruptRequested = false;
            startTime = LocalDateTime.now();
            endTime = null;
            lastFlushAt = 0;
            logs.clear();
            droppedLogs = 0;
        }

        @Override
        public Long taskId() {
            return id;
        }

        private void checkInterrupt() {
            if (interruptRequested && Thread.currentThread() == worker) {
                throw new TaskInterruptedError(id);
            }
        }

        @Override
        public void progress(int done, int total, String message) {
            checkInterrupt();
            this.done = done;
            this.total = total;
            if (message != null) {
                this.message = message;
            }
            flush(this, false);
        }

        @Override
        public void message(String message) {
            checkInterrupt();
            this.message = message;
            flush(this, false);
        }

        @Override
        public void downloadBytesPerSecond(Long bytesPerSecond) {
            this.downloadBytesPerSecond = bytesPerSecond == null
                    ? null : Math.max(0L, bytesPerSecond);
        }

        @Override
        public synchronized void log(String line) {
            checkInterrupt();
            if (logs.size() >= properties.getMaxLogLines()) {
                // 掐中间：开头是参数与总数，结尾是失败明细，中间是流水账。
                // 直接停止记录会把最有用的失败明细丢掉，所以是丢中间不是丢末尾
                logs.remove(logs.size() / 2);
                droppedLogs++;
            }
            logs.add(line);
        }

        @Override
        public void updateParams(Object params) {
            checkInterrupt();
            try {
                AsyncTask update = new AsyncTask();
                update.setId(id);
                update.setParamsJson(params == null ? null : objectMapper.writeValueAsString(params));
                update.setUpdateTime(LocalDateTime.now());
                taskMapper.updateById(update);
            } catch (Exception e) {
                // 参数刷库失败不打断任务本身 —— 代价是断了之后重跑仍用旧参数，可接受
                log.warn("任务 #{} 更新参数落库失败", id, e);
            }
        }

        private synchronized List<String> snapshotLogs() {
            if (droppedLogs == 0) {
                return List.copyOf(logs);
            }
            List<String> copy = new ArrayList<>(logs);
            copy.add(logs.size() / 2, "…（省略中间 " + droppedLogs + " 行）");
            return copy;
        }

        private String joinLogs() {
            List<String> snapshot = snapshotLogs();
            return snapshot.isEmpty() ? null : String.join("\n", snapshot);
        }

        /**
         * 热态快照。{@code result} 恒为 null —— 有结果就意味着已经终态，
         * 而终态的那一刻热态就被摘掉了，查询会走库那条路。
         */
        private TaskView view() {
            return new TaskView(id, taskType, module, taskName, status, done, total,
                    downloadBytesPerSecond, message, error, null, null, snapshotLogs(),
                    source, rerunFromId, false, startTime, endTime, createTime);
        }
    }

    /**
     * 手动中断后由 {@link Hot#checkInterrupt()} 抛出。
     * <p>继承 {@link Error} 而不是 {@link RuntimeException}：各任务体里普遍有
     * {@code catch (Exception e)} 的逐项容错循环，继承 Exception 会被它们吞掉、
     * 循环继续跑下去；Error 会穿过这些 catch 直接退到 {@link #execute}。
     */
    private static final class TaskInterruptedError extends Error {
        private TaskInterruptedError(Long taskId) {
            super("任务 #" + taskId + " 已被手动中断");
        }
    }
}
