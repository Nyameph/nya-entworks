/**
 * 未归档页（原「归档打分」，文档 8.4）。F:\NetdiskDownload\#已压缩歌曲\歌曲 下待打分的歌。
 *
 * 列表形式（不是原来的一屏一组）：走 /merged-staging，同作者+曲名+原曲的多个版本
 * 合并成一行。打分的动作是「听一遍、给个分」，所以：
 *   - 行上「播放」打开浮层，浮层内的改评分就是归档；
 *   - 行上「归档」直接开编辑弹窗（评分 + 标签）；
 *   - 「随机播放」生成纯前端的播放队列，打分成功后自动从队列移除并切下一首。
 *
 * 「已压缩歌曲不需要入库」是明确需求，所以这一层没有任何库记录 —— 每次进页现扫。
 * 打分就是把整组文件搬进 F:\歌曲\成品-歌曲\#<评分><评语>，搬完它就不在这一层了。
 *
 * 喊麦自成一个模块（原先它是这一页的一个页签），见 shoutscore.js。
 */
const SongScorePage = (() => {

    let currentHost = null;
    let rows = [];
    let partitions = [];
    let roots = null;
    let keyword = '';
    let page = 1;
    // 随机播放队列，纯内存：打分后从队列移除并自动切下一首；切页/刷新即失
    let randomList = null;
    let randomIndex = 0;

    async function render(host, params) {
        currentHost = host;
        host.innerHTML = UI.spinner();
        // 原曲页/作者页点「待打分」跳转：把该原曲名/作者当关键词预填
        if (params && params.originalTitle) {
            keyword = params.originalTitle;
        } else if (params && params.artist) {
            keyword = params.artist;
        }
        await reload(host);
    }

    async function reload(host) {
        host.innerHTML = UI.spinner('扫磁盘…');
        try {
            roots = await Api.get('/api/song/roots');
            // 分区列的是**目标根**（成品-歌曲）的分区，不是待打分根的 —— 打分是搬过去
            partitions = await Api.get('/api/song/partitions');
            rows = await Api.get('/api/song/merged-staging'
                + '?keyword=' + encodeURIComponent(keyword));
        } catch (e) {
            host.innerHTML = '<div class="hint hint-err">' + UI.esc(e.message) + '</div>';
            return;
        }
        page = 1;
        draw(host);
    }

    function draw(host) {
        let html = '';
        if (!roots.stagingRootExists) {
            html += '<div class="hint hint-err">待打分目录 <span class="mono">'
                + UI.esc(roots.stagingRoot) + '</span> 不存在，所以下面是空的。'
                + '外挂盘没挂上，或者这个子目录还没建。</div>';
        }
        if (!roots.archivedRootExists) {
            // 目标根不在时打分必然失败，与其让人打完才报错，不如先说
            html += '<div class="hint hint-err">目标根 <span class="mono">'
                + UI.esc(roots.archivedRoot) + '</span> 不存在，<strong>现在打分会失败</strong>：'
                + '打分就是把文件搬进它下面的分区目录。</div>';
        }
        html += '<div class="card">'
            + '<div class="row" style="justify-content:space-between">'
            + '<h2 style="margin:0">未归档 <span class="muted small" id="staging-count"></span></h2>'
            + '<div class="row">'
            + '<input type="text" id="f-keyword" placeholder="搜作者 / 曲名 / 原曲名 / 文件名" value="'
            + UI.esc(keyword) + '">'
            + '<button id="f-clear" title="清空搜索条件">清空</button>'
            + '<button class="btn-primary" id="f-go">查询</button>'
            + '<button id="shuffle">随机播放</button>'
            + '<button id="nav-refresh">重新扫描</button>'
            + '<button id="import-files" class="btn-primary" title="多选（或粘贴路径）一组文件，'
            + '重排文件名后迁移到未归档或直接归档">添加文件</button>'
            + '</div></div>'
            + '<div id="staging-list">' + UI.spinner() + '</div>'
            + '<div class="pager" id="staging-pager"></div>'
            + '</div>';
        host.innerHTML = html;
        bind(host);
        host.querySelector('#import-files').onclick = () => openImportDialog(host);

        const list = host.querySelector('#staging-list');
        const pager = host.querySelector('#staging-pager');
        host.querySelector('#staging-count').textContent = rows.length + ' 条';
        if (!rows.length) {
            list.innerHTML = UI.empty(roots.stagingRootExists
                ? '没有待打分的了。压缩好的歌放进 ' + roots.stagingRoot + ' 就会出现在这里。'
                : '目录不存在，扫不到东西。');
            pager.innerHTML = '';
            return;
        }
        const pageRows = SongActions.pageRows(rows, page);
        list.innerHTML = table(pageRows);
        bindRows(host);
        SongActions.pagerBar(pager, rows.length, page, (p) => {
            page = p;
            draw(host);
        });
    }

    function table(pageRows) {
        let html = '<table><thead><tr>'
            + '<th style="width:42%">作者 / 曲名（原曲）</th>'
            + '<th style="width:13%">文件</th><th style="width:7%">倍速</th><th></th>'
            + '</tr></thead><tbody>';
        for (const r of pageRows) {
            html += row(r);
        }
        return html + '</tbody></table>';
    }

    function row(r) {
        const v0 = r.variants[0];
        const originalState = originalStateOf(r);
        const originalChip = originalState === 'CONFIRMED'
            ? '<span class="tag tag-ok" title="文件名里已有显式原曲括号，视为人工确认">原曲已标注</span>'
            : originalState === 'PARTIAL'
                ? '<span class="tag tag-warn" title="同一行有的版本写了原曲括号、有的没写">原曲部分确认</span>'
                : '<span class="tag tag-warn" title="当前原曲名只是从曲名推出来的，尚未人工确认">原曲待确认</span>';
        const recognizeButton = r.parsed && originalState !== 'CONFIRMED'
            ? '<button class="act-recognize" title="只识别当前这一组歌曲的原曲">识曲</button>'
            : '<button class="act-recognize" disabled title="'
                + (r.parsed ? '文件名已有显式原曲，无需识曲' : '文件名解析失败，先修正作者与曲名')
                + '">识曲</button>';
        let nameCell;
        if (r.parsed) {
            nameCell = '<td>' + UI.esc((r.artists || []).join(' & ')) + ' － ' + UI.esc(r.title)
                + (r.originalTitle && r.originalTitle !== r.title
                    ? '<span class="muted small">（' + UI.esc(r.originalTitle) + '）</span>' : '')
                + ' ' + originalChip
                + '</td>';
        } else {
            // 解析失败：显示原文件名 + 原因，归档后可在歌曲页用批量规范化收拾
            nameCell = '<td class="mono small">' + UI.esc(v0.mainName) + '</td>'
                + '<div class="muted small"><span class="tag tag-err">解析失败</span> '
                + UI.esc(r.parseFailedReason || '') + '</div>';
        }

        return '<tr data-key="' + UI.esc(r.mergeKey) + '">'
            + nameCell
            + '<td>' + SongActions.fileBadges(r) + '</td>'
            + '<td class="mono small">' + (v0.defaultRate ? Number(v0.defaultRate) + '×'
                : '<span class="muted">—</span>') + '</td>'
            + '<td class="row">'
            + '<button class="btn-primary act-play">播放</button>'
            + recognizeButton
            + '<button class="act-score">归档</button>'
            + '<button class="btn-danger act-delete">删除</button>'
            + '</td></tr>';
    }

    function bind(host) {
        const go = () => {
            keyword = host.querySelector('#f-keyword').value.trim();
            reload(host);
        };
        host.querySelector('#f-keyword').onkeydown = (e) => {
            if (e.key === 'Enter') {
                go();
            }
        };
        host.querySelector('#f-go').onclick = go;
        host.querySelector('#f-clear').onclick = () => {
            keyword = '';
            reload(host);
        };
        host.querySelector('#nav-refresh').onclick = () => reload(host);
        host.querySelector('#shuffle').onclick = shuffleStaging;
    }

    function originalStateOf(row) {
        const variants = row.variants || [];
        const confirmed = variants.filter(v => v.originalExplicit === true).length;
        if (confirmed === variants.length && confirmed > 0) {
            return 'CONFIRMED';
        }
        return confirmed > 0 ? 'PARTIAL' : 'UNCONFIRMED';
    }

    function bindRows(host) {
        const find = (btn) => rows.find(r => r.mergeKey === btn.closest('tr').dataset.key);
        host.querySelectorAll('.act-play').forEach(btn => btn.onclick = () => {
            const r = find(btn);
            SongPlayer.open(r, {
                list: rows,
                // 浮层内的「修改」也走编辑弹窗，归档闸门的口径跟着传下去
                requireTags: roots.requireTagsBeforeArchive,
                // 随机播放时打分成功切下一首；普通列表时从当前列表移除
                onScored: (row) => afterScored(host, row, true)
            });
        });
        host.querySelectorAll('.act-score').forEach(btn => btn.onclick = () => {
            const r = find(btn);
            SongActions.edit(r, {
                partitions,
                // 归档前是否强制打标签 —— 后端下发的口径，前端只照着画
                requireTags: roots.requireTagsBeforeArchive,
                onDone: (result, info) => {
                    // 评分了（搬走）从列表移除；只改名（行还在待打分）整页重扫
                    if (info.scored) {
                        afterScored(host, r, false);
                    } else {
                        reload(host);
                    }
                }
            });
        });
        host.querySelectorAll('.act-delete').forEach(btn => btn.onclick = () => {
            const r = find(btn);
            SongActions.remove(r, {onDone: () => afterScored(host, r, false)});
        });
        host.querySelectorAll('.act-recognize:not([disabled])').forEach(btn => btn.onclick = () => {
            recognizeOriginal(host, find(btn));
        });
    }

    // ------------------------------------------------------------------
    // 自动识别原曲
    // ------------------------------------------------------------------

    /**
     * 只把当前这一组的未确认 variant 交给后端。结果全是候选，点击一个候选只会预填现有归档表单；
     * 用户保存后文件名出现显式原曲括号，下一轮才会变成「原曲已标注」。
     */
    async function recognizeOriginal(host, row) {
        if (!row || !row.parsed) {
            return;
        }
        const target = (row.variants || []).find(v => v.originalExplicit !== true);
        if (!target) {
            UI.ok('这一组已经显式标注原曲');
            return;
        }

        const m = UI.modal('<div class="modal modal-wide">'
            + '<div class="modal-head"><span>识曲：' + UI.esc(row.title || target.mainName) + '</span>'
            + '<button class="modal-close" type="button">×</button></div>'
            + '<div class="modal-body">' + UI.spinner('准备音频指纹…') + '</div>'
            + '<div class="modal-foot"><button type="button" class="btn-plain" id="rec-close">关闭</button>'
            + '</div></div>');
        m.box.querySelector('.modal-close').onclick = () => m.close();
        m.box.querySelector('#rec-close').onclick = () => m.close();
        const body = m.box.querySelector('.modal-body');

        let taskId;
        try {
            taskId = await Api.post('/api/song/recognize-originals', {mainName: target.mainName});
        } catch (e) {
            body.innerHTML = '<div class="hint hint-err">' + UI.esc(e.message) + '</div>';
            return;
        }
        TaskPoll.wait(taskId, {
            onTick: (task) => {
                body.innerHTML = TaskPoll.renderTask(task);
            },
            onResult: async (result) => {
                renderRecognitionResults(m, result, host, row);
                return true;
            },
            onFail: (error) => {
                body.innerHTML = '<div class="hint hint-err">' + UI.esc(error) + '</div>';
            }
        });
    }

    function renderRecognitionResults(m, result, host, currentRow) {
        const body = m.box.querySelector('.modal-body');
        const items = result.items || [];
        let html = '<p class="muted small">索引 ' + (result.indexedOriginals || 0)
            + ' 首本地原曲，本次只分析当前这一组。'
            + '候选不会自动写入，点「用此候选归档」后仍要检查并保存。</p>';
        if (result.warnings && result.warnings.length) {
            html += '<details class="hint"><summary>有 ' + result.warnings.length
                + ' 条未能处理或索引警告</summary><div class="small">'
                + result.warnings.map(UI.esc).join('<br>') + '</div></details>';
        }
        if (!items.length) {
            html += UI.empty(result.skippedConfirmed
                ? '这一组已经显式标注原曲。'
                : '这一组没有找到可用候选。');
            body.innerHTML = html;
            return;
        }

        for (const item of items) {
            const row = currentRow || rows.find(r => (r.variants || [])
                .some(v => v.mainName === item.mainName));
            html += '<section style="margin-top:14px;padding-top:12px;border-top:1px solid var(--border)">'
                + '<div class="row" style="justify-content:space-between;align-items:flex-start">'
                + '<div><strong>' + UI.esc(item.mainName) + '</strong>'
                + '<div class="muted small">曲名：' + UI.esc(item.title || '')
                + '；当前只把「' + UI.esc(item.assumedOriginalTitle || '')
                + '」当推定值</div></div></div>';
            if (!item.candidates || !item.candidates.length) {
                html += '<p class="muted small">没有找到可用候选。原曲可能不在本地，或换过伴奏。</p>';
            } else {
                html += '<div style="display:grid;gap:6px;margin-top:8px">';
                for (const candidate of item.candidates) {
                    html += candidateRow(item, candidate, row);
                }
                html += '</div>';
            }
            html += '</section>';
        }
        body.innerHTML = html;

        body.querySelectorAll('.rec-use').forEach(btn => {
            btn.onclick = () => {
                const item = items.find(x => x.mainName === btn.dataset.mainName);
                const candidate = item && item.candidates.find(
                    x => String(x.originalId) === btn.dataset.originalId);
                if (!item || !candidate) {
                    return;
                }
                m.close();
                const row = rows.find(r => (r.variants || [])
                    .some(v => v.mainName === item.mainName));
                if (!row) {
                    UI.err('这一行已经不在当前未归档列表里，请刷新后重试');
                    return;
                }
                SongActions.edit(row, {
                    partitions,
                    requireTags: roots.requireTagsBeforeArchive,
                    initialOriginalTitle: candidate.originalTitle,
                    initialOriginalArtist: candidate.originalArtist,
                    onDone: (operationResult, info) => {
                        if (info.scored) {
                            afterScored(host, row, false);
                        } else {
                            reload(host);
                        }
                    }
                });
            };
        });
    }

    function candidateRow(item, candidate, row) {
        const confidence = candidate.confidence === 'HIGH'
            ? '<span class="tag tag-ok">高可信</span>'
            : candidate.confidence === 'MEDIUM'
                ? '<span class="tag tag-warn">中可信</span>'
                : '<span class="tag">低可信</span>';
        const sourceLabel = {
            accompaniment: '伴奏', original: '原曲', demo: '样例'
        }[candidate.sourceType] || candidate.sourceType;
        const button = row
            ? '<button class="btn-primary rec-use" data-main-name="'
                + UI.esc(item.mainName) + '" data-original-id="' + candidate.originalId
                + '">用此候选归档</button>'
            : '';
        return '<div class="row" style="justify-content:space-between;align-items:center;'
            + 'padding:8px 10px;border:1px solid var(--border);border-radius:var(--radius);'
            + 'background:var(--panel-2)">'
            + '<div><strong>' + UI.esc(candidate.originalTitle || '') + '</strong> '
            + (candidate.originalArtist
                ? '<span class="muted small">' + UI.esc(candidate.originalArtist) + '</span>' : '')
            + '<div class="muted small">' + confidence
            + ' 覆盖率 ' + (Number(candidate.coverage || 0) * 100).toFixed(1) + '%'
            + ' · ' + candidate.votes + ' 票 · 对齐偏移 '
            + Number(candidate.offsetSeconds || 0).toFixed(2) + ' 秒 · 比对素材 '
            + UI.esc(sourceLabel) + '：' + UI.esc(candidate.sourceFile || '') + '</div></div>'
            + button + '</div>';
    }

    /**
     * 一行处理完（打分搬走或删掉）之后。
     *
     * 从内存里摘掉这一行而不是整页重扫：重扫要几百毫秒，而打分是连着做几十组的动作，
     * 每组都等一次很难受。若正在随机播放，还要从随机队列移除，免得切到已搬走的文件 404。
     *
     * @param fromPlayer true 表示是播放浮层里打分触发的：随机播放时自动切下一首
     */
    function afterScored(host, row, fromPlayer) {
        rows = rows.filter(x => x.mergeKey !== row.mergeKey);
        // 只有真的从随机队列里摘掉了才推进：同一首打分成功若触发两次回调，
        // 第二次在队列里已经找不到它，再「切下一首」就是白跳一首
        let advanced = false;
        if (randomList) {
            const i = randomList.findIndex(x => x.mergeKey === row.mergeKey);
            if (i >= 0) {
                randomList.splice(i, 1);
                advanced = true;
            }
        }
        if (fromPlayer && randomList && advanced) {
            if (!randomList.length) {
                randomList = null;
                SongPlayer.close(true);
                UI.ok('随机列表放完了');
            } else {
                randomIndex = Math.min(randomIndex, randomList.length - 1);
                openRandom();
            }
        }
        if (page > Math.max(1, Math.ceil(rows.length / SongActions.PAGE_SIZE))) {
            page = Math.max(1, Math.ceil(rows.length / SongActions.PAGE_SIZE));
        }
        // 随机播放时列表被浮层盖着，重画看不出代价；但它保证浮层一关、底下不留
        // 已经搬走的行 —— 那种行点「播放」时 find() 找不到数据，表现就是点了没反应
        draw(host);
    }

    // ------------------------------------------------------------------
    // 随机播放（未归档层）
    // ------------------------------------------------------------------

    /**
     * 随机播放：把当前这一层（歌曲）的待打分歌洗成纯内存播放队列。
     * 打分成功后自动从队列移除并切下一首。
     */
    function shuffleStaging() {
        if (!rows.length) {
            UI.err('还没有待打分的歌');
            return;
        }
        // Fisher–Yates 洗牌。不弹窗问来源：这一页只有歌曲那一层，没什么可勾的
        const list = [];
        const src = rows.slice();
        while (src.length) {
            const j = Math.floor(Math.random() * src.length);
            list.push(src.splice(j, 1)[0]);
        }
        randomList = list;
        randomIndex = 0;
        openRandom();
    }

    function openRandom() {
        const r = randomList[randomIndex];
        SongPlayer.open(r, {
            list: randomList,
            random: true,
            requireTags: roots.requireTagsBeforeArchive,
            onScored: (row) => afterScored(currentHost, row, true)
        });
    }

    // ------------------------------------------------------------------
    // 添加文件（添加歌曲设计文档 ①：手动导入一组文件 → 未归档 / 直接归档）
    // ------------------------------------------------------------------

    /**
     * 「添加文件」直接开表单（2026-09-23 用户定：选文件的动作移进表单里，
     * 点按钮不再先弹文件框）。文件的选择 / 联动展开 / 默认目录记忆都在 SongForm 的
     * canAdd 模式里；本页只负责开表单和收尾刷新。
     *
     * <p>按钮与弹窗标题都叫「添加文件」（2026-09-29 起，原先叫「添加歌曲」）——
     * 喊麦那一份同名的功能只能这么叫（它不解析、也不是「歌」），两边对齐。
     */
    async function openImportDialog(host) {
        SongForm.open({
            files: [],
            canAdd: true,
            compressImport: true,
            removable: true,
            initial: {artists: '', title: '', originalTitle: ''},
            partitions,
            // 导入侧的档位是「新文件落到哪儿」，缺档后端直接拦（不自动建）——
            // 只列真在盘上的，免得画一个按下去必然报错的按钮（songform.js 的 strictPartitions）
            strictPartitions: true,
            score: null,
            tags: [],
            requireTags: roots.requireTagsBeforeArchive,
            showTags: true,
            title: '添加文件',
            hint: '点「＋ 添加文件」选择文件；非 mp3 音频会先压成 mp3，视频会先压成 mp4，'
                + '整组完成后才加入。作者 / 曲名 / 原曲名填好后按两个按钮之一提交。',
            buttons: [
                {
                    id: 'migrate',
                    label: '迁移到未归档',
                    need: 'import-migrate',
                    // 与「归档」同级（同为默认样式），不设 primary
                    run: async (v) => {
                        // 评分不保留（未归档层没有评分分区）；标签是 DB-only、按合并键挂，
                        // 迁移后跟着走 —— 提醒文案如实写
                        if (v.selScore != null || (v.tagsChanged && v.tags.length)) {
                            const ok = await UI.confirm(
                                '已选的评分不会保留（未归档文件夹没有评分分区）；'
                                + '已打的标签会随歌曲保留。确定迁移吗？',
                                {title: '迁移到未归档', okText: '确定迁移', danger: false});
                            if (!ok) {
                                return null;   // SongForm 对 null 静默处理，回到表单
                            }
                        }
                        return Api.post('/api/song/import-plan', importBody(v, 'staging', null));
                    },
                    submit: (v) => Api.post('/api/song/import', importBody(v, 'staging', null))
                },
                {
                    id: 'archive',
                    label: '归档',
                    need: 'import-archive',
                    run: (v) => Api.post('/api/song/import-plan', importBody(v, v.selDir, v.selScore)),
                    submit: (v) => Api.post('/api/song/import', importBody(v, v.selDir, v.selScore))
                }
            ],
            onDone: (result, values, b) => {
                // 迁移：重扫未归档列表；归档：跳歌曲页看刚归档的那批
                if (b.id === 'archive') {
                    App.navigate('song-list');
                } else {
                    reload(host);
                }
            }
        });
    }

    /** ① 的请求体：源路径 + 逐文件编号 + 表单值；目标与评分由按钮定（staging 时 score 必须为 null） */
    function importBody(v, target, score) {
        return {
            files: v.files.map(f => ({
                sourcePath: f.path,
                version: (f.version || '').trim() || null
            })),
            artists: v.artists.trim(),
            title: v.title.trim(),
            originalTitle: v.originalTitle.trim(),
            rename: v.rename,
            target,
            score,
            tags: v.tags.length ? v.tags : null
        };
    }

    return {render};
})();
