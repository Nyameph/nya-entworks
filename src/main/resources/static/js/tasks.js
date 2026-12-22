/**
 * 异步任务的通用轮询与渲染。
 *
 * 后端约定：耗时端点现在返回 task id（不再是业务结果），前端轮询 GET /api/tasks/{id}
 * 直到终态，再从 task.result 里拿业务结果接着走。任务落库、跨会话保留，所以
 * 「刷新会丢进度」这句话已经不成立了。
 *
 * manganew.js 原先的 pollTask / renderTask 就是这一套，抽到这里供三个模块共用。
 */
const TaskPoll = (() => {

    const TERMINAL = new Set(['DONE', 'FAILED', 'INTERRUPTED']);

    /**
     * 轮询一个任务直到终态。
     *
     * opts:
     *   pollMs   轮询间隔，默认 1000
     *   onTick(task)      每次拉到的任务快照（含 RUNNING 那几次）
     *   onResult(result)  终态为 DONE 时调用；返回 true 表示已处理（比如弹了二次确认），
     *                     跳过默认的「处理完成」提示
     *   onFail(error)     终态为 FAILED / INTERRUPTED 时调用
     *
     * 返回一个 stop()，页面切走时调用可停掉轮询。
     */
    function wait(taskId, opts = {}) {
        const {pollMs = 1000, onTick, onResult, onFail} = opts;

        let stopped = false;
        let timer = null;
        // 上一次 tick 的请求还没回来，别再发一次：否则同一个终态会被处理两遍
        let ticking = false;
        // 终态已经交给 onResult 了（它可能 await 很久，期间不许再来一遍）
        let finished = false;

        const tick = async () => {
            if (stopped || ticking || finished) {
                return;
            }
            ticking = true;
            let task;
            try {
                task = await Api.get('/api/tasks/' + taskId);
            } catch (e) {
                ticking = false;
                if (stopped || finished) {
                    return;
                }
                if (onTick) {
                    onTick({status: 'FAILED', error: e.message});
                }
                stop();
                if (onFail) {
                    onFail(e.message);
                }
                return;
            }
            ticking = false;
            // 请求飞着的这段时间里可能已经 stop（切页）或被前一个 tick 处理过终态，
            // 这里必须重新判一次，否则 onResult 会重复执行
            if (stopped || finished) {
                return;
            }
            if (onTick) {
                onTick(task);
            }
            if (!TERMINAL.has(task.status)) {
                return;
            }
            finished = true;
            stop();
            if (task.status === 'DONE') {
                const handled = onResult ? (await onResult(task.result) === true) : false;
                if (!handled) {
                    UI.ok('处理完成');
                }
            } else if (onFail) {
                onFail(task.error || ('任务未完成：' + task.status));
            }
        };

        const stop = () => {
            stopped = true;
            if (timer) {
                clearInterval(timer);
                timer = null;
            }
        };

        tick();
        timer = setInterval(() => {
            if (stopped) {
                stop();
            } else {
                tick();
            }
        }, pollMs);
        return stop;
    }

    /**
     * 提交 + 轮询一体。submitFn 应返回 taskId（通常是 Api.post 的返回值）。
     * 其余 opts 同 {@link #wait}。
     */
    async function submitAndWait(submitFn, opts = {}) {
        const taskId = await submitFn();
        return wait(taskId, opts);
    }

    function formatSpeed(bytesPerSecond) {
        if (bytesPerSecond === null || bytesPerSecond === undefined) {
            return '';
        }
        const value = Number(bytesPerSecond);
        if (!Number.isFinite(value) || value < 0) {
            return '';
        }
        if (value < 1024) {
            return Math.round(value) + ' B/s';
        }
        if (value < 1024 * 1024) {
            return (value / 1024).toFixed(1) + ' KB/s';
        }
        return (value / 1048576).toFixed(2) + ' MB/s';
    }

    /**
     * 渲染任务卡（进度条 + 消息 + 日志），复用于各页面的内嵌进度区。
     */
    function renderTask(task) {
        const pct = task.total ? Math.round(task.done * 100 / task.total) : 0;
        const statusText = {
            PENDING: '排队中', RUNNING: '进行中', DONE: '已完成',
            FAILED: '失败', INTERRUPTED: '已中断'
        }[task.status] || task.status;
        let html = '<div class="card"><h2>' + UI.esc(task.taskName || task.name)
            + ' <span class="muted small">' + UI.esc(statusText) + '</span></h2>'
            + '<div class="progress"><div style="width:' + pct + '%"></div></div>'
            + '<p class="small muted">' + UI.esc(task.message || '')
            + (task.total ? '（' + task.done + '/' + task.total + '）' : '') + '</p>';
        if (task.error) {
            html += '<div class="hint hint-err">' + UI.esc(task.error) + '</div>';
        }
        const speed = formatSpeed(task.downloadBytesPerSecond);
        if (speed) {
            html += '<p class="small muted">↓ 近5秒下载 ' + UI.esc(speed) + '</p>';
        }
        if (task.logs && task.logs.length) {
            html += '<div class="task-logs">' + task.logs.map(UI.esc).join('\n') + '</div>';
        }
        return html + '</div>';
    }

    return {wait, submitAndWait, renderTask, formatSpeed};
})();
