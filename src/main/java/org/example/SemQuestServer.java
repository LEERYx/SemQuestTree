package org.example;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * 问义树可视化服务（零依赖，JDK 内置 com.sun.net.httpserver）。
 *
 * <p>多表路由（一张表 = 一棵树）：
 * <pre>
 *   GET  /                    → viz.html（可视化页面；磁盘实时读，改完刷新即生效）
 *   GET  /api/tables          → 表清单 [{id,name,mode,note,createdAt,docCount}]
 *   POST /api/tables          → 新建表 {name, mode:"noul"|"choice", note?}：noul 多选分支并发命中，
 *                               choice 单选逐层下行；mode 建表时定死，新建为仅 ROOT 空树
 *   DELETE /api/tables?id=X   → 删除表（内存 + tables/&lt;id&gt;.json）
 *   PUT  /api/tables?id=X     → 改表名/备注 {name?, note?}，重名校验，零模型调用
 *   GET  /api/t/&lt;id&gt;          → 表详情（元信息 + metaMap）
 *   GET  /api/t/&lt;id&gt;/tree     → 全树结构 JSON（附表名/备注）
 *   GET  /api/t/&lt;id&gt;/leaf?name=X → 节点详情 JSON（路径 + 判据 + 落位正文；叶与内部节点共用视图）
 *   GET  /api/t/&lt;id&gt;/docs?node=X → 节点直取 JSON（子树全部叶的落位内容，零模型调用；limit 缺省 500）
 *   POST /api/t/&lt;id&gt;/node     → 增长判断节点 {parent,name,add}（yes 旧字段兼容）：补层挂靠，
 *                               父节点兜底存量逐条重判过落位门控迁入（choice 模式即新增选项）；报告回 JSON
 *   PUT  /api/t/&lt;id&gt;/node     → 修改节点 {name, newName?, add}：改名/改属性解释，零模型调用
 *   DELETE /api/t/&lt;id&gt;/node?name=X → 删除节点及其整个子树（含兜底叶），同步清理 grown/edits
 *   POST /api/t/&lt;id&gt;/gate     → 调参 {addGate}/{questGate}（落位/检索双门控，noulGate 旧字段兼容）/
 *                               {choiceGate}（choice 采纳线），落盘
 *   POST /api/t/&lt;id&gt;/add      → 落位 {content, id?}：一条语料按判据下行落叶，随快照落盘
 *   GET  /api/t/&lt;id&gt;/extend   → 节点延伸状态（viz 进度条轮询；phase: idle/running/done/error）
 *   POST /api/t/&lt;id&gt;/extend   → 手动触发 {node}：后台串行拆细该节点（与水位 growth.splitAt×
 *                               growth.splitFactor 自动触发同链路），不阻塞 add/quest
 *   POST /api/t/&lt;id&gt;/quest    → 查询 {query}：与节点名完全一致时直接返回该节点子树内容（零模型）；
 *                                  否则自然语言检索，返回命中叶 + 排序文档 + 判定轨迹
 *   GET  /api/models          → 决策模型列表 ?provider=mock|jev|openrouter|bailian（上游零 token 元数据；
 *                               失败/缺凭据回静态候选；openrouter 置顶补入配置里的决策模型）
 *   GET/POST /api/model       → 当前 provider/model / 热切换 {provider,model}（仅凭据校验，零推理）
 *   GET/POST /api/growth      → 自我生长开关/生成模型有效值与 openrouter chat 模型清单 /
 *                               运行时热改 {enabled?, model?}（内存覆盖，零推理，重启回 growth.* 配置值）
 *   GET/POST /api/params      → 参数控制台清单（params-doc.json 文档 + 当前值，磁盘实时读）/
 *                               调参 {updates:{k:v}}（白名单校验+保留注释写回 semquest.properties+立即
 *                               reload，树级重铺由 2s 热载 watcher 完成 ≤2s 生效；locked 项拒改）
 *   GET/POST /api/prompts     → 提示词控制台清单（prompts-doc.json 文档 + 各键指向文件内容与字数，
 *                               磁盘实时读）/ 改提示词 {updates:{k:content}}（白名单校验+tmp+move 写回
 *                               提示词文件+立即重铺：判定组重铺全部表、树级规则置换落盘，生成器组
 *                               构造时读盘即生效）
 *   GET  /api/archives?tid=X  → 该表存档清单 [{id,name,note,time}]（时间倒序，坏文件跳过）
 *   POST /api/archives        → 存当前表快照 {tid,name?,note?}：按 persistTable 同款全量结构打包至
 *                               archives/&lt;tid&gt;/&lt;aid&gt;.json（存档按表隔离，每表自己的存档集）
 *   PUT  /api/archives?tid=X&amp;id=A → 改存档备注 {note}
 *   DELETE /api/archives?tid=X&amp;id=A → 删除存档
 *   POST /api/archives/restore → 读档 {tid,id}：该表零模型回放重建整体替换（表名/备注一并回到快照时刻）
 * </pre>
 *
 * <p>多表持久化在 tables/（server.tables，每表一个 &lt;id&gt;.json：{id, name, mode, note, createdAt,
 * demo, schema{mode,addGate,questGate,choiceGate,ruleAdd,ruleSearch,root}, docs, grown, edits}）。重启零模型
 * 调用：先回放 grown 增长结构、edits 修改记录再挂正文。旧版单树（driver-intent-schema.json +
 * tree-data.json）在 tables/ 为空时首启自动迁移为 demo 表「司机意图」；--reseed 只重播 demo 表
 * （schema 重建干净树 + Demo.DOCS 重新下行落位，调模型），非 demo 表不动。全新安装（无 tables/
 * 且无旧版文件）启动为空表栏，零模型调用。
 *
 * <p>jev 上游被区域封锁时启动加：-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=7890
 */
public final class SemQuestServer {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** 延伸任务全局单工线程池（daemon）：延伸是重整理（分钟级），全局串行排队足够，多表任务不互抢资源。 */
    private static final ExecutorService EXTEND_POOL = Executors.newSingleThreadExecutor(new ThreadFactory() {
        public Thread newThread(Runnable r) {
            Thread th = new Thread(r, "semquest-extend");
            th.setDaemon(true);
            return th;
        }
    });

    /** 上次应用的判定提示词与树级规则（{@link #reloadPrompts} 变化检测基线；热载 watcher 与
     *  /api/prompts 保存共用，启动时在 main 里初始化为 fail-fast 装载结果）。 */
    private static final SemQuestTree.Prompts[] appliedPrompts = { null };
    private static final String[] appliedRules = { null, null };

    public static void main(String[] args) throws Exception {
        boolean reseed = false;
        for (String a : args) {
            if ("--reseed".equals(a)) reseed = true;
        }

        Config cfg = Config.load();
        int port = cfg.getInt("server.port", 8787);
        int timeoutMs = cfg.getInt("timeoutMs", 30000);
        double addGate = cfg.getDouble("addGate", cfg.getDouble("noulGate", 0.5));   // addGate 新键；noulGate 旧键兼容
        double questGate = cfg.getDouble("questGate", 0.3);
        double choiceGate = cfg.getDouble("choiceGate", 0.6);
        Path schema = Paths.get(cfg.get("schema", "driver-intent-schema.json"));
        Path dataFile = Paths.get(cfg.get("server.data", "tree-data.json"));
        Path vizFile = Paths.get(cfg.get("server.viz", "viz.html"));
        Path tablesDir = Paths.get(cfg.get("server.tables", "tables"));
        Path archivesDir = Paths.get(cfg.get("server.archives", "archives"));

        String provider = normalizeProvider(cfg.get("backend", "jev"));
        SwitchableBackend backend = new SwitchableBackend(Demo.createBackend(cfg, provider, timeoutMs));
        Selection sel = new Selection();
        sel.provider = provider;
        sel.model = currentModelOf(cfg, provider);
        final GrowthState gstate = new GrowthState();   // 生长运行时覆盖（viz 🌱 热改；null 回退 growth.* 配置值）
        // 运行时模型回放（零模型调用）：上次 viz 切换的决策/生成模型已落盘 runtime-model.json，启动即恢复——
        // UI 下拉、实际后端、启动横幅三处一致
        applyRuntimeModel(cfg, backend, sel, gstate);

        // 判定提示词装载（最早时机 fail-fast）：全部来自 prompt.* 键指向的提示词文件（PromptLoader 严格装载——
        // 路径未配置/文件不可读/内容空白即启动失败，代码零内置文本零默认回退），热载见 watcher；
        // 先于表装载——提示词不完备就不该发生任何表迁移/回放副作用
        final SemQuestTree.Prompts promptsInit = promptsOrFail(cfg);
        final String ruleAddInit = ruleOrFail(cfg, "prompt.rule.add");       // 树级规则建表默认值（提示词文件内容）
        final String ruleSearchInit = ruleOrFail(cfg, "prompt.rule.search");

        // 多表装载：tables/*.json 全部零模型调用回放；tables/ 为空且有旧版单树时自动迁移
        ConcurrentHashMap<String, Table> tables = new ConcurrentHashMap<String, Table>();
        loadTables(tables, tablesDir, backend);
        if (tables.isEmpty() && Files.exists(schema)) {
            Table t = migrateLegacy(schema, dataFile, backend, addGate, questGate, tablesDir);
            tables.put(t.id, t);
            System.out.println("旧版单树已迁移为 demo 表「" + t.name + "」→ " + t.file.getFileName());
        }
        if (reseed) {
            boolean anyDemo = false;
            for (Table t : tables.values()) {
                if (!t.demo) continue;
                anyDemo = true;
                reseedTable(t, backend, cfg);
            }
            if (!anyDemo && Files.exists(schema)) {
                Table t = migrateLegacy(schema, dataFile, backend, addGate, questGate, tablesDir);
                tables.put(t.id, t);
                reseedTable(t, backend, cfg);
            } else if (!anyDemo) {
                System.out.println("[reseed] 没有 demo 表可重播（tables/ 与旧版 schema 均为空）");
            }
        }
        for (Table t : tables.values()) {
            System.out.println("表「" + t.name + "」(" + (t.tree.choiceMode() ? "choice" : "noul")
                    + ") 就绪：" + t.tree.docCount() + " 条落位 · 增长 " + t.grown.size()
                    + " · 修改 " + t.edits.size() + " · " + t.file.getFileName());
        }
        // 树级运行时配置统一重铺到全部表（缓存容量/双门控/docFilter/catScope/dimReduce/dimMatrix；
        // 热载 watcher 只在配置变化时触发，初始值这里铺一次；回退/重播重建树走同款方法防静默失效）
        for (Table t : tables.values()) {
            synchronized (t) {
                applyTreeRuntime(cfg, t.tree);
                if (t.tree.autoZoneIfNeeded()) {   // 载入自动分区：开主语且第一层挂着判据 → 直接重组，不靠手动按钮
                    persistTable(t);
                    System.out.println("[载入] 表「" + t.name + "」第一层自动重组为主语分区");
                }
            }
        }
        // 判定提示词铺到全部表（装载已在上文 fail-fast 完成），并记为热载/保存重铺的变化检测基线
        for (Table t : tables.values()) {
            synchronized (t) {
                t.tree.setPrompts(promptsInit);
            }
        }
        appliedPrompts[0] = promptsInit;
        appliedRules[0] = ruleAddInit;
        appliedRules[1] = ruleSearchInit;

        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", new StaticHandler(vizFile));
        server.createContext("/api/tables", new TablesHandler(tables, cfg, backend, tablesDir, archivesDir));
        server.createContext("/api/t/", new TableRouter(tables, cfg, backend, gstate));
        server.createContext("/api/models", new ModelsHandler(cfg, sel, timeoutMs));
        server.createContext("/api/model", new ModelHandler(cfg, backend, sel, gstate));
        server.createContext("/api/growth", new GrowthHandler(cfg, gstate, sel, timeoutMs));
        server.createContext("/api/params", new ParamsHandler(cfg));
        server.createContext("/api/prompts", new PromptsHandler(cfg, tables));
        server.createContext("/api/trace", new TraceToggleHandler(tables));
        server.createContext("/api/archives", new ArchiveHandler(tables, cfg, backend, archivesDir));
        // 动作流默认开关：trace.enabled 配置项（默认开），运行时仍可在 viz 🔎 热切换，重启回到本配置
        Trace.setEnabled(!"false".equalsIgnoreCase(cfg.get("trace.enabled", "true").trim()));
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.start();
        System.out.println("问义树可视化服务已启动: http://localhost:" + port
                + "   （后端 " + backend.name() + " · 模型 " + sel.model + " · 落位门控 " + addGate
                + " · 检索门控 " + questGate + " · 采纳线 " + choiceGate + " · 表 " + tables.size() + " 张）");

        // 配置热载：2s 轮询 properties mtime，保存即生效（双门控/查询缓存容量/判定提示词/树级规则/超时/凭据/模型清单/各后端 url·model）。
        // gate 应用到全部 noul 表，choiceGate 应用到全部 choice 表，questCacheSize 与 prompt.* 应用到全部表
        // （提示词热载同时清空各表查询缓存；prompt.rule.* 仅置换规则仍等于上次应用文本的表，自定义文本不动，置换落盘）。
        // 不热载（重启生效）：server.port / server.data / server.viz / server.tables / server.archives、schema、backend 首选。
        final Path cfgPath = Paths.get(System.getProperty("semquest.config", Config.DEFAULT_FILE));
        final long[] lastMtime = { cfgPath.toFile().lastModified() };
        Thread watcher = new Thread(new Runnable() {
            public void run() {
                while (true) {
                    try {
                        Thread.sleep(2000);
                        long m = cfgPath.toFile().lastModified();
                        if (m == 0 || m == lastMtime[0]) continue;
                        lastMtime[0] = m;
                        if (!cfg.reload()) {
                            System.out.println("[热载] 配置读取失败，保留旧配置");
                            continue;
                        }
                        double ag = cfg.getDouble("addGate", cfg.getDouble("noulGate", 0.5));
                        if (ag > 0 && ag <= 1) {
                            for (Table t : tables.values()) {
                                if (t.tree.choiceMode() || ag == t.tree.addGate()) continue;
                                synchronized (t) {       // 与 /api/t 请求共用表锁，别绕开树
                                    t.tree.setAddGate(ag);
                                    persistTable(t);
                                }
                                System.out.println("[热载] 表「" + t.name + "」落位门控 → " + ag);
                            }
                        }
                        double qg = cfg.getDouble("questGate", 0.3);
                        if (qg > 0 && qg <= 1) {
                            for (Table t : tables.values()) {
                                if (t.tree.choiceMode() || qg == t.tree.questGate()) continue;
                                synchronized (t) {
                                    t.tree.setQuestGate(qg);
                                    persistTable(t);
                                }
                                System.out.println("[热载] 表「" + t.name + "」检索门控 → " + qg);
                            }
                        }
                        double cg = cfg.getDouble("choiceGate", 0.6);
                        if (cg > 0 && cg <= 1) {
                            for (Table t : tables.values()) {
                                if (!t.tree.choiceMode() || cg == t.tree.choiceGate()) continue;
                                synchronized (t) {
                                    t.tree.setChoiceGate(cg);
                                    persistTable(t);
                                }
                                System.out.println("[热载] 表「" + t.name + "」采纳线 → " + cg);
                            }
                        }
                        int qc = Math.max(0, cfg.getInt("questCacheSize", 256));
                        for (Table t : tables.values()) {
                            if (t.tree.questCacheCap() == qc) continue;
                            synchronized (t) {
                                t.tree.setQuestCacheCap(qc);
                            }
                            System.out.println("[热载] 表「" + t.name + "」查询缓存容量 → "
                                    + (qc == 0 ? "关闭" : qc));
                        }
                        // doc 过滤组热载（on/批次/门控/截断/总量上限；setDocFilter 值变化时内部清查询缓存）
                        for (Table t : tables.values()) {
                            synchronized (t) {
                                if (applyDocFilter(cfg, t.tree)) {
                                    System.out.println("[热载] 表「" + t.name + "」doc 过滤配置 → 已更新");
                                }
                                if (applyCatScope(cfg, t.tree)) {
                                    System.out.println("[热载] 表「" + t.name + "」类目意图截断配置 → 已更新");
                                }
                                applyDimReduce(cfg, t.tree);
                                applyDimMatrix(cfg, t.tree);
                                applySubject(cfg, t.tree);
                                if (t.tree.autoZoneIfNeeded()) {   // 主语组热载开启后的自动分区（同载入口径）
                                    persistTable(t);
                                    System.out.println("[热载] 表「" + t.name + "」第一层自动重组为主语分区");
                                }
                            }
                        }
                        // 提示词热载：全部来自提示词文件；装载失败（路径未配置/文件不可读/空白）即保留旧值
                        reloadPrompts(cfg, tables);
                        DecisionBackend nb = createBackendWithModel(cfg, sel.provider, sel.model,
                                cfg.getInt("timeoutMs", 30000));
                        if (nb != null && nb.hasKey()) {
                            backend.switchTo(nb);
                            System.out.println("[热载] 后端 " + sel.provider + " 已按新配置重建（模型 " + sel.model + "）");
                        } else {
                            System.out.println("[热载] " + sel.provider + " 缺凭据，保留原后端");
                        }
                    } catch (InterruptedException e) {
                        return;
                    } catch (Exception e) {
                        System.out.println("[热载] 失败，保留旧配置: " + e.getMessage());
                    }
                }
            }
        }, "config-hot-reload");
        watcher.setDaemon(true);
        watcher.start();
    }

    // ── 多表持久化 ──────────────────────────────────────────────────

    /** 启动 fail-fast 装载判定提示词：prompt.* 键指向的提示词文件经 PromptLoader 严格装载，
     *  路径未配置/不可读/空白即打印并退出（代码零内置文本，不给默认值兜底）。 */
    private static SemQuestTree.Prompts promptsOrFail(Config cfg) {
        try {
            return PromptLoader.of(cfg);
        } catch (IllegalStateException e) {
            System.err.println("[启动失败] " + e.getMessage());
            System.exit(1);
            throw e;   // 不可达：使编译器认可返回值 definite assignment
        }
    }

    /** 启动 fail-fast 装载树级规则（prompt.rule.* 提示词文件内容），语义同 {@link #promptsOrFail}。 */
    private static String ruleOrFail(Config cfg, String key) {
        try {
            return PromptLoader.rule(cfg, key);
        } catch (IllegalStateException e) {
            System.err.println("[启动失败] " + e.getMessage());
            System.exit(1);
            throw e;
        }
    }

    /** 提示词装载+重铺共享入口（热载 watcher 与 /api/prompts 保存共用）：PromptLoader 严格装载判定组
     *  与树级规则，装载失败（路径未配置/文件不可读/空白）保留旧值；有变化才铺——判定组 setPrompts
     *  全部表（内部清查询缓存），树级规则 swapDefaultRules 仅置换仍等于上次应用文本的表（自定义过
     *  的树不动）并落盘。生成器组提示词构造时读盘，不在此铺。 */
    private static void reloadPrompts(Config cfg, Map<String, Table> tables) throws IOException {
        SemQuestTree.Prompts np;
        String nra, nrs;
        try {
            np = PromptLoader.of(cfg);
            nra = PromptLoader.rule(cfg, "prompt.rule.add");
            nrs = PromptLoader.rule(cfg, "prompt.rule.search");
        } catch (IllegalStateException e) {
            System.out.println("[热载] 提示词装载失败，保留旧值: " + e.getMessage());
            return;
        }
        if (!np.equals(appliedPrompts[0])) {
            for (Table t : tables.values()) {
                synchronized (t) {
                    t.tree.setPrompts(np);
                }
            }
            System.out.println("[热载] 判定提示词已更新（prompt.* 键指向的提示词文件内容）");
            appliedPrompts[0] = np;
        }
        if (!nra.equals(appliedRules[0]) || !nrs.equals(appliedRules[1])) {
            for (Table t : tables.values()) {
                synchronized (t) {
                    // 仅置换规则仍等于上次应用文本的表（自定义过的树不动）；置换落盘
                    if (t.tree.swapDefaultRules(appliedRules[0], nra, appliedRules[1], nrs)) {
                        persistTable(t);
                        System.out.println("[热载] 表「" + t.name + "」树级规则已按 prompt.rule.* 更新");
                    }
                }
            }
            appliedRules[0] = nra;
            appliedRules[1] = nrs;
        }
    }

    /** 回退快照：变更会话开始前的全表状态（seq 关联会话，json 为 persistTable 同款全量结构）。 */
    private static final class RollbackSnap {
        final long seq;
        final String json;
        RollbackSnap(long seq, String json) {
            this.seq = seq;
            this.json = json;
        }
    }

    /** 一张表 = 一棵树：内存态 + 磁盘文件（tables/&lt;id&gt;.json）+ 增长/修改回放记录。 */
    private static final class Table {
        final String id;
        String name;      // 可改名（PUT /api/tables）
        String note;      // 可改备注
        final long createdAt;
        final boolean demo;
        final Path file;
        final List<Map<String, Object>> grown;
        final List<Map<String, Object>> edits;
        volatile SemQuestTree tree;   // --reseed 时 schema 重建整体替换
        final ExtendStatus extend = new ExtendStatus();   // 延伸任务状态（内存态不落盘，viz 进度条轮询）
        /** 回退快照栈（同步落盘 tables/&lt;id&gt;.json.snaps，重启回灌）：每次变更会话（add/addBatch/手动延伸）开始前压入，只能回退栈顶。 */
        final ArrayDeque<RollbackSnap> rollbackSnaps = new ArrayDeque<RollbackSnap>();

        Table(String id, String name, String note, long createdAt, boolean demo,
              SemQuestTree tree, Path file,
              List<Map<String, Object>> grown, List<Map<String, Object>> edits) {
            this.id = id;
            this.name = name;
            this.note = note;
            this.createdAt = createdAt;
            this.demo = demo;
            this.tree = tree;
            this.file = file;
            this.grown = grown;
            this.edits = edits;
            if (tree != null) tree.setTraceTag(id);   // 动作流归属回填（viz 🔎 按表过滤）
        }

        /** 延伸任务状态（内存态，不落盘，重启归零）：viz 进度条轮询用。phase: idle/running/done/error。 */
        static final class ExtendStatus {
            volatile String phase = "idle";
            volatile String node;
            volatile int round;          // 已完成轮数（每轮长出一个收编子枝）
            volatile int maxRounds;      // growth.extend.maxNew
            volatile int rejudged;       // 全程累计已重判条数（进度分子，多轮单调）
            volatile int totalDocs;      // 全程累计待整理存量（进度分母，各轮快照累加）
            volatile int keptBranches;   // 累计收编新枝数
            volatile int movedDocs;      // 累计迁入新枝的存量条数
            volatile int rolledBack;     // 累计回滚枝数
            volatile String current = "";  // 当前动作文案
            volatile String result;        // 结束原因 / 错误信息
            volatile long startedAt;
            volatile long finishedAt;
            volatile int genIn;          // 累计生成 tokens in（延伸各轮生成调用）
            volatile int genOut;         // 累计生成 tokens out

            LinkedHashMap<String, Object> snapshot() {
                LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("phase", phase);
                m.put("node", node);
                m.put("round", round);
                m.put("maxRounds", maxRounds);
                m.put("rejudged", rejudged);
                m.put("totalDocs", totalDocs);
                m.put("keptBranches", keptBranches);
                m.put("movedDocs", movedDocs);
                m.put("rolledBack", rolledBack);
                m.put("current", current);
                m.put("result", result);
                m.put("genIn", genIn);
                m.put("genOut", genOut);
                m.put("startedAt", startedAt);
                m.put("finishedAt", finishedAt);
                return m;
            }
        }
    }

    /** 载入 tables/ 下全部 &lt;id&gt;.json（按 createdAt 排序），零模型调用回放；坏文件跳过不拦启动。 */
    private static void loadTables(ConcurrentHashMap<String, Table> tables, Path dir,
                                   DecisionBackend backend) throws IOException {
        if (!Files.isDirectory(dir)) return;
        List<Path> files = new ArrayList<Path>();
        DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.json");
        try {
            for (Path p : ds) files.add(p);
        } finally {
            ds.close();
        }
        List<Table> loaded = new ArrayList<Table>();
        for (Path f : files) {
            try {
                Map<String, Object> m = Json.parseObject(new String(Files.readAllBytes(f), UTF8));
                Table tb = loadTable(m, backend, f);
                loadRollbackSnaps(tb);   // 启动回灌快照栈：重启不清回退点
                loadMatrix(tb);          // 启动回灌相关度矩阵：重启不清打分缓存（坏损静默跳过退纯维度兜底）
                loaded.add(tb);
            } catch (Exception e) {
                System.out.println("[载入] 跳过坏表文件 " + f.getFileName() + ": " + e.getMessage());
            }
        }
        Collections.sort(loaded, new Comparator<Table>() {
            public int compare(Table a, Table b) {
                int c = Long.compare(a.createdAt, b.createdAt);
                return c != 0 ? c : a.name.compareTo(b.name);
            }
        });
        for (Table t : loaded) tables.put(t.id, t);
    }

    /** 单表装载：meta + 内嵌 schema 建树 → 回放 grown/edits → 补兜底叶 → 挂正文。 */
    private static Table loadTable(Map<String, Object> m, DecisionBackend backend, Path file)
            throws IOException {
        Object idv = m.get("id");
        String id = idv instanceof String && !((String) idv).trim().isEmpty()
                ? (String) idv : file.getFileName().toString().replaceAll("\\.json$", "");
        Object nv = m.get("name");
        String name = nv instanceof String && !((String) nv).trim().isEmpty() ? (String) nv : id;
        String note = m.get("note") instanceof String ? (String) m.get("note") : "";
        long createdAt = m.get("createdAt") instanceof Number ? ((Number) m.get("createdAt")).longValue() : 0L;
        boolean demo = Boolean.TRUE.equals(m.get("demo"));
        if (!(m.get("schema") instanceof Map)) {
            throw new IOException("缺 schema: " + file.getFileName());
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> schema = (Map<String, Object>) m.get("schema");
        SemQuestTree tree = SemQuestTree.fromMap(schema, backend);
        List<Map<String, Object>> grown = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> edits = new ArrayList<Map<String, Object>>();
        int docs = replayTableData(tree, m, grown, edits);
        // 悬空一致性校验（自愈）：doc.leaves 指向已不存在节点的指针摘除——异常中断固化中间态 / 回放静默跳过的遗留
        List<SemQuestTree.DanglingLeaf> dangling = tree.detachDanglingLeaves();
        if (!dangling.isEmpty()) {
            System.out.println("[载入] 「" + name + "」摘除悬空落位指针 " + dangling.size()
                    + " 条（如 " + dangling.get(0).docId + " → " + dangling.get(0).leaf + "）");
        }
        System.out.println("[载入] " + file.getFileName() + "「" + name + "」"
                + (tree.choiceMode() ? "choice" : "noul") + "：落位 " + docs
                + " · 增长 " + grown.size() + " · 修改 " + edits.size() + "（零模型调用）");
        Table t = new Table(id, name, note, createdAt, demo, tree, file, grown, edits);
        if (!dangling.isEmpty()) persistTable(t);   // 摘除悬空后立即落盘自愈（否则重启又会读回悬空）
        return t;
    }

    /**
     * 回放增长/修改记录并挂正文（零模型调用）：先 grown 建新叶（attachPersisted 的
     * resolveLeaf 才可达），再 edits 对齐改名/判据，补齐兜底叶后挂 docs。
     */
    private static int replayTableData(SemQuestTree tree, Map<String, Object> m,
                                       List<Map<String, Object>> grown, List<Map<String, Object>> edits) {
        // 主语系统回放（DESIGN-subject-node）：主语表 + 主语相关度矩阵随表文件 灌回（缺键=空表，旧文件兼容）
        if (m.get("subjectMatrix") instanceof String) {
            tree.loadSubjectMatrixJson((String) m.get("subjectMatrix"));
        }
        if (m.get("matrix") instanceof String) {
            tree.loadMatrixJson((String) m.get("matrix"));   // 节点相关度矩阵随存档灌回（表文件无此键走 .matrix 侧车；回灌内含旧口径键迁移）
        }
        if (m.get("subjects") instanceof List) {
            List<Map<String, Object>> subs = new ArrayList<Map<String, Object>>();
            for (Object so : (List<?>) m.get("subjects")) {
                if (so instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> sm = (Map<String, Object>) so;
                    subs.add(sm);
                }
            }
            tree.loadSubjects(subs);
        }
        if (m.get("grown") instanceof List) {
            for (Object o : (List<?>) m.get("grown")) {
                if (!(o instanceof Map)) continue;
                Map<?, ?> g = (Map<?, ?>) o;
                String parent = String.valueOf(g.get("parent"));
                String name = String.valueOf(g.get("name"));
                String nodeId = textVal(g.get("nodeId"), null);   // 新记录：节点 id 精确判重/找父（同名分区不串）
                String parentId = textVal(g.get("parentId"), null);
                // add = 属性解释（新记录键）；旧记录键 yes 兼容回退
                String add = textVal(g.get("add"), textVal(g.get("yes"), ""));
                if (nodeId != null && tree.nodeById(nodeId) != null) {
                    continue;   // schema 已含该节点：按 id 判重（同名跨分区不误跳）
                }
                SemQuestTree.SemNode parentObj = parentId != null ? tree.nodeById(parentId) : null;
                if (parentObj == null) {   // 旧记录无 parentId / id 失效：按名回退（含主语分区懒建）
                    if (!tree.hasNode(parent)) {
                        // parent 是主语分区（收编归位后 grown 指向分区名）：主语表已先行灌回，懒建分区再挂
                        if (tree.subjectOf(parent) != null) tree.ensureZone(parent);
                        if (!tree.hasNode(parent)) {
                            System.out.println("[回放] 跳过增长记录 " + name + "：父节点 " + parent + " 已不存在");
                            continue;
                        }
                    }
                    parentObj = tree.nodeOf(parent);
                }
                if (parentObj == null || tree.hasNodeUnder(parentObj, name)) {
                    // 多表快照的 schema 已含增长节点（persistTable 存活树全量），记录仅补建缺失者；
                    // 同名跨层/跨分区合法后按父层判重（全树判重会误跳同名新枝；旧记录无 id 走此处）
                    continue;
                }
                SemQuestTree.SemNode nodeObj = tree.addNode(parentObj, name, add);
                Object su = g.get("subject");   // 字面主语指针随记录恢复（主语表由 subjects 键独立回放，不重复登记）
                if (su instanceof String && !((String) su).trim().isEmpty()) {
                    tree.setNodeSubject(nodeObj, String.valueOf(su));
                }
                LinkedHashMap<String, Object> rec = new LinkedHashMap<String, Object>();
                rec.put("parent", parent);
                rec.put("name", name);
                rec.put("add", add);
                grown.add(rec);
            }
        }
        if (m.get("edits") instanceof List) {
            for (Object o : (List<?>) m.get("edits")) {
                if (!(o instanceof Map)) continue;
                Map<?, ?> e = (Map<?, ?>) o;
                String name = String.valueOf(e.get("name"));
                String nodeId = textVal(e.get("nodeId"), null);   // 新记录：按 id 精确定位（同名节点编辑不串）
                String newName = e.get("newName") == null ? null : String.valueOf(e.get("newName"));
                String add = e.get("add") == null ? (e.get("yes") == null ? null : String.valueOf(e.get("yes")))
                        : String.valueOf(e.get("add"));
                SemQuestTree.SemNode target = nodeId != null ? tree.nodeById(nodeId) : null;
                if (target == null && !tree.hasNode(name)) {
                    System.out.println("[回放] 跳过修改记录 " + name + "：节点已不存在");
                    continue;
                }
                if (target != null) {
                    tree.editNode(target, newName, add);   // 按 id 精确重演（改名 id 稳定，幂等）
                } else {
                    tree.editNode(name, newName, add);   // 旧记录按名回退
                }
                LinkedHashMap<String, Object> rec = new LinkedHashMap<String, Object>();
                rec.put("name", name);
                if (newName != null) rec.put("newName", newName);
                if (add != null) rec.put("add", add);
                edits.add(rec);
            }
        }
        tree.ensureOtherLeaves();   // 回放 addNode 建出的内部节点补齐兜底叶（幂等）
        int n = 0;
        if (m.get("docs") instanceof List) {
            for (Object o : (List<?>) m.get("docs")) {
                if (!(o instanceof Map)) continue;
                Map<?, ?> d = (Map<?, ?>) o;
                List<String> leafRefs = new ArrayList<String>();
                if (d.get("leafIds") instanceof List) {   // 新快照：按节点 id 精确挂载（同名叶无歧义）
                    for (Object l : (List<?>) d.get("leafIds")) {
                        leafRefs.add(String.valueOf(l));
                    }
                } else if (d.get("leaves") instanceof List) {   // 旧快照：按叶名回退（同名叶历史歧义，挂载后升级 id）
                    for (Object l : (List<?>) d.get("leaves")) {
                        leafRefs.add(String.valueOf(l));
                    }
                }
                long seq = d.get("seq") instanceof Number ? ((Number) d.get("seq")).longValue() : 0L;
                List<String> subjects = null;
                if (d.get("subjects") instanceof List) {
                    subjects = new ArrayList<String>();
                    for (Object s : (List<?>) d.get("subjects")) subjects.add(String.valueOf(s));
                }
                tree.attachPersisted(String.valueOf(d.get("id")), String.valueOf(d.get("content")),
                        seq, subjects, leafRefs);
                n++;
            }
        }
        return n;
    }

    /** 回放字段取值：Object → String，null/字面 "null" 归一为 dft（旧版 String.valueOf(null) 瑕疵兼容）。 */
    private static String textVal(Object o, String dft) {
        if (o == null) return dft;
        String s = String.valueOf(o);
        return "null".equals(s) ? dft : s;
    }

    /**
     * 旧版单树（driver-intent-schema.json + tree-data.json）迁移为 demo 表「司机意图」：
     * 纯结构迁移 + 快照回放，零模型调用；tree-data.json 缺失时为空表（可 --reseed 补种）。
     */
    private static Table migrateLegacy(Path schemaFile, Path dataFile, DecisionBackend backend,
                                       double addGateDefault, double questGateDefault, Path tablesDir) throws IOException {
        Map<String, Object> schema = Json.parseObject(new String(Files.readAllBytes(schemaFile), UTF8));
        if (!schema.containsKey("addGate") && !schema.containsKey("noulGate") && !schema.containsKey("gate")) {
            schema.put("addGate", addGateDefault);
            schema.put("questGate", questGateDefault);
        }
        SemQuestTree tree = SemQuestTree.fromMap(schema, backend);
        String id = newId(tablesDir);
        Path file = tablesDir.resolve(id + ".json");
        List<Map<String, Object>> grown = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> edits = new ArrayList<Map<String, Object>>();
        if (Files.exists(dataFile)) {
            Map<String, Object> data = Json.parseObject(new String(Files.readAllBytes(dataFile), UTF8));
            replayTableData(tree, data, grown, edits);
        }
        Table t = new Table(id, "司机意图", "", System.currentTimeMillis(), true, tree, file, grown, edits);
        persistTable(t);
        return t;
    }

    /** demo 表重播：schema 重建干净树（清增长/修改/落位）后 Demo.DOCS 重新下行（调模型）。 */
    private static void reseedTable(Table t, DecisionBackend backend, Config cfg) throws IOException {
        Map<String, Object> sm = t.tree.schemaMap();
        SemQuestTree fresh = SemQuestTree.fromMap(sm, backend);
        fresh.setPrompts(t.tree.prompts());   // 重播重建树同样注入提示词（下方 fresh.add 判定需要）
        applyTreeRuntime(cfg, fresh);   // 运行时配置重铺：同回退，快照不含树级运行时配置
        t.tree = fresh;
        t.grown.clear();
        t.edits.clear();
        for (String[] d : Demo.DOCS) {
            fresh.add(d[0], d[1]);
        }
        persistTable(t);
        System.out.println("[reseed] 表「" + t.name + "」种子重播完成（" + fresh.docCount() + " 条）");
        System.out.println(fresh.statsLine());
    }

    /** 新表 id：t-&lt;base36 时间戳&gt;，撞车则追加 nanoTime 尾巴。 */
    private static String newId(Path tablesDir) {
        String id = "t-" + Long.toString(System.currentTimeMillis(), 36);
        while (Files.exists(tablesDir.resolve(id + ".json"))) {
            id = "t-" + Long.toString(System.currentTimeMillis(), 36)
                    + "-" + Long.toString(System.nanoTime() % 1000000L, 36);
        }
        return id;
    }

    /** 表全量 JSON（meta+内嵌 schema+落位快照+主语+增长/修改记录）：persistTable 落盘与存档打包共用。 */
    private static LinkedHashMap<String, Object> tableJson(Table t) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", t.id);
        m.put("name", t.name);
        m.put("mode", t.tree.choiceMode() ? "choice" : "noul");
        m.put("note", t.note);
        m.put("createdAt", t.createdAt);
        m.put("demo", t.demo);
        m.put("schema", t.tree.schemaMap());
        m.put("docs", t.tree.docsSnapshot());
        m.put("subjects", t.tree.subjectsSnapshot());   // 主语表随表落盘（DESIGN-subject-node §8.3；旧文件无键回放为空表）
        m.put("subjectMatrix", t.tree.subjectMatrixJson());   // 主语相关度矩阵随表落盘
        m.put("grown", t.grown);
        m.put("edits", t.edits);
        return m;
    }

    /**
     * 表落盘：meta + 内嵌 schema + 落位快照 + 增长/修改记录。
     * 同表并发写以 file 对象互斥；先写 &lt;id&gt;.json.tmp 再原子 rename——写一半崩溃不损旧快照。
     */
    private static void persistTable(Table t) throws IOException {
        synchronized (t.file) {
            Files.createDirectories(t.file.getParent());
            LinkedHashMap<String, Object> m = tableJson(t);
            Path tmp = t.file.resolveSibling(t.file.getFileName() + ".tmp");
            Files.write(tmp, Json.write(m).getBytes(UTF8));
            try {
                Files.move(tmp, t.file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, t.file, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** 表清单/详情条目。 */
    private static Map<String, Object> tableMeta(Table t) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", t.id);
        m.put("name", t.name);
        m.put("mode", t.tree.choiceMode() ? "choice" : "noul");
        m.put("note", t.note);
        m.put("createdAt", t.createdAt);
        m.put("demo", t.demo);
        m.put("docCount", t.tree.docCount());
        return m;
    }

    // ── 处理器 ──────────────────────────────────────────────────────

    private static abstract class BaseHandler {

        final void send(HttpExchange ex, int status, String body, String contentType) throws IOException {
            byte[] b = body.getBytes(UTF8);
            ex.getResponseHeaders().set("Content-Type", contentType + "; charset=utf-8");
            ex.sendResponseHeaders(status, b.length);
            OutputStream os = ex.getResponseBody();
            os.write(b);
            os.close();
        }

        final void json(HttpExchange ex, int status, String body) throws IOException {
            send(ex, status, body, "application/json");
        }
    }

    /** GET / → viz.html（磁盘实时读，热改热生效）。 */
    private static final class StaticHandler extends BaseHandler implements HttpHandler {
        private final Path file;

        StaticHandler(Path file) {
            this.file = file;
        }

        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(405, -1);
                return;
            }
            if (!Files.exists(file)) {
                json(ex, 500, "{\"error\":" + Json.str("viz.html 不存在: " + file) + "}");
                return;
            }
            send(ex, 200, new String(Files.readAllBytes(file), UTF8), "text/html");
        }
    }

    /** GET /api/tables 表清单；POST 新建表 {name, mode, note?}；PUT ?id= 改名/备注 {name?, note?}；DELETE ?id= 删表（内存+文件）。 */
    private static final class TablesHandler extends BaseHandler implements HttpHandler {
        private final ConcurrentHashMap<String, Table> tables;
        private final Config cfg;
        private final SwitchableBackend backend;
        private final Path tablesDir;
        private final Path archivesDir;

        TablesHandler(ConcurrentHashMap<String, Table> tables, Config cfg,
                      SwitchableBackend backend, Path tablesDir, Path archivesDir) {
            this.tables = tables;
            this.cfg = cfg;
            this.backend = backend;
            this.tablesDir = tablesDir;
            this.archivesDir = archivesDir;
        }

        public void handle(HttpExchange ex) throws IOException {
            if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
                List<Object> out = new ArrayList<Object>();
                for (Table t : tables.values()) {
                    out.add(tableMeta(t));
                }
                json(ex, 200, Json.write(out));
                return;
            }
            if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
                try {
                    Map<String, Object> req = Json.parseObject(readBody(ex));
                    String name = text(req, "name").trim();
                    Object mv = req.get("mode");
                    String mode = mv instanceof String ? ((String) mv).trim().toLowerCase() : "";
                    if (!"noul".equals(mode) && !"choice".equals(mode)) {
                        throw new IllegalArgumentException("mode 须为 noul 或 choice（建表时定死，不可后改）");
                    }
                    for (Table t : tables.values()) {
                        if (t.name.equals(name)) throw new IllegalArgumentException("表名已存在: " + name);
                    }
                    String note = req.get("note") instanceof String ? ((String) req.get("note")).trim() : "";
                    String id = newId(tablesDir);
                    SemQuestTree tree = SemQuestTree.createEmpty(backend, "choice".equals(mode),
                            cfg.getDouble("addGate", cfg.getDouble("noulGate", 0.5)),
                            cfg.getDouble("questGate", 0.3), cfg.getDouble("choiceGate", 0.6),
                            PromptLoader.rule(cfg, "prompt.rule.add"),
                            PromptLoader.rule(cfg, "prompt.rule.search"));
                    applyTreeRuntime(cfg, tree);
                    tree.setPrompts(PromptLoader.of(cfg));
                    Table t = new Table(id, name, note, System.currentTimeMillis(), false, tree,
                            tablesDir.resolve(id + ".json"),
                            new ArrayList<Map<String, Object>>(), new ArrayList<Map<String, Object>>());
                    persistTable(t);
                    tables.put(id, t);
                    System.out.println("[建表] 「" + name + "」(" + mode + ") → " + t.file.getFileName());
                    json(ex, 200, Json.write(tableMeta(t)));
                } catch (IllegalArgumentException | IllegalStateException e) {
                    json(ex, 400, "{\"error\":" + Json.str(e.getMessage() == null ? "非法请求" : e.getMessage()) + "}");
                }
                return;
            }
            if ("PUT".equalsIgnoreCase(ex.getRequestMethod())) {
                String id = param(ex, "id");
                Table t = id == null ? null : tables.get(id);
                if (t == null) {
                    json(ex, 404, "{\"error\":" + Json.str("未知表: " + id) + "}");
                    return;
                }
                synchronized (t) {   // 改名/备注与 /api/t 各动作共用表锁
                try {
                    Map<String, Object> req = Json.parseObject(readBody(ex));
                    boolean changed = false;
                    if (req.get("name") instanceof String) {
                        String name = ((String) req.get("name")).trim();
                        if (name.isEmpty()) throw new IllegalArgumentException("表名不可为空");
                        if (!name.equals(t.name)) {
                            for (Table o : tables.values()) {
                                if (o != t && o.name.equals(name)) {
                                    throw new IllegalArgumentException("表名已存在: " + name);
                                }
                            }
                            System.out.println("[改表] 「" + t.name + "」→「" + name + "」(" + id + ")");
                            t.name = name;
                            changed = true;
                        }
                    }
                    if (req.get("note") instanceof String) {
                        String note = ((String) req.get("note")).trim();
                        if (!note.equals(t.note)) {
                            t.note = note;
                            changed = true;
                        }
                    }
                    if (changed) persistTable(t);   // 名字/备注进 tables/<id>.json，重启保留
                    json(ex, 200, Json.write(tableMeta(t)));
                } catch (IllegalArgumentException e) {
                    json(ex, 400, "{\"error\":" + Json.str(e.getMessage() == null ? "非法请求" : e.getMessage()) + "}");
                }
                }
                return;
            }
            if ("DELETE".equalsIgnoreCase(ex.getRequestMethod())) {
                String id = param(ex, "id");
                Table t = id == null ? null : tables.remove(id);
                if (t == null) {
                    json(ex, 404, "{\"error\":" + Json.str("未知表: " + id) + "}");
                    return;
                }
                synchronized (t) {   // 等在途动作出锁再删文件，防删后回写复活
                    deleteTableFiles(t);
                }
                deleteArchiveDir(archivesDir, id);   // 存档随表走：该表存档目录一并清掉，不留孤儿
                System.out.println("[删表] 「" + t.name + "」(" + id + ")");
                json(ex, 200, "{\"ok\":true,\"id\":" + Json.str(id) + "}");
                return;
            }
            ex.sendResponseHeaders(405, -1);
        }
    }

    /** 表相关磁盘文件清理：主 JSON + 回退快照栈 + 相关度矩阵（删表与读档重建共用）。 */
    private static void deleteTableFiles(Table t) throws IOException {
        Files.deleteIfExists(t.file);
        Files.deleteIfExists(Paths.get(t.file.toString() + ".snaps"));   // 快照栈一并清掉，防残留旧快照回灌鬼表
        Files.deleteIfExists(Paths.get(t.file.toString() + ".matrix"));   // 相关度矩阵文件一并清掉
    }

    /** 存档目录清理：archives/&lt;tid&gt;/ 下全部存档文件 + 目录（删表联动，存档随表走）。 */
    private static void deleteArchiveDir(Path archivesDir, String tid) throws IOException {
        Path dir = archivesDir.resolve(tid);
        if (!Files.isDirectory(dir)) return;
        DirectoryStream<Path> ds = Files.newDirectoryStream(dir);
        try {
            for (Path p : ds) Files.deleteIfExists(p);
        } finally {
            ds.close();
        }
        Files.deleteIfExists(dir);
    }

    /** 存档默认名：存档-yyyyMMdd-HHmm（前端留空时兜底）。 */
    private static String defaultArchiveName() {
        return "存档-" + new SimpleDateFormat("yyyyMMdd-HHmm").format(new Date());
    }

    /** GET /api/archives?tid= 该表存档清单；POST {tid,name?,note?} 存当前表快照；PUT ?tid=&amp;id= 改备注；
     *  DELETE ?tid=&amp;id= 删存档；POST /api/archives/restore {tid,id} 读档恢复该表（存档按表隔离）。 */
    private static final class ArchiveHandler extends BaseHandler implements HttpHandler {
        private static final String PREFIX = "/api/archives";
        private final ConcurrentHashMap<String, Table> tables;
        private final Config cfg;
        private final SwitchableBackend backend;
        private final Path archivesDir;

        ArchiveHandler(ConcurrentHashMap<String, Table> tables, Config cfg,
                       SwitchableBackend backend, Path archivesDir) {
            this.tables = tables;
            this.cfg = cfg;
            this.backend = backend;
            this.archivesDir = archivesDir;
        }

        public void handle(HttpExchange ex) throws IOException {
            String p = ex.getRequestURI().getPath();
            String rest = p.startsWith(PREFIX) ? p.substring(PREFIX.length()) : p;
            if (rest.equals("/restore")) {
                if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                    ex.sendResponseHeaders(405, -1);
                    return;
                }
                doRestore(ex);
                return;
            }
            if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
                doList(ex);
                return;
            }
            if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
                doCreate(ex);
                return;
            }
            if ("PUT".equalsIgnoreCase(ex.getRequestMethod())) {
                doNote(ex);
                return;
            }
            if ("DELETE".equalsIgnoreCase(ex.getRequestMethod())) {
                doDelete(ex);
                return;
            }
            ex.sendResponseHeaders(405, -1);
        }

        /** 存档清单（?tid=）：archives/&lt;tid&gt;/*.json 解析元数据，按时间倒序，坏文件跳过。 */
        private void doList(HttpExchange ex) throws IOException {
            String tid = param(ex, "tid");
            if (tid == null || tid.trim().isEmpty()) {
                json(ex, 400, "{\"error\":" + Json.str("缺参数: tid") + "}");
                return;
            }
            Path dir = archivesDir.resolve(tid.trim());
            List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
            if (Files.isDirectory(dir)) {
                List<Path> files = new ArrayList<Path>();
                DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.json");
                try {
                    for (Path fp : ds) files.add(fp);
                } finally {
                    ds.close();
                }
                for (Path fp : files) {
                    try {
                        Map<String, Object> m = Json.parseObject(new String(Files.readAllBytes(fp), UTF8));
                        LinkedHashMap<String, Object> item = new LinkedHashMap<String, Object>();
                        item.put("id", textVal(m.get("id"), ""));
                        item.put("name", textVal(m.get("name"), ""));
                        item.put("note", textVal(m.get("note"), ""));
                        item.put("time", m.get("time") instanceof Number ? ((Number) m.get("time")).longValue() : 0L);
                        out.add(item);
                    } catch (Exception e) {
                        System.out.println("[存档] 跳过坏存档文件 " + fp.getFileName() + ": " + e.getMessage());
                    }
                }
            }
            Collections.sort(out, new Comparator<Map<String, Object>>() {
                public int compare(Map<String, Object> a, Map<String, Object> b) {
                    return Long.compare(((Number) b.get("time")).longValue(), ((Number) a.get("time")).longValue());
                }
            });
            json(ex, 200, Json.write(out));
        }

        /** 存当前表快照（{tid,name?,note?}）：archives/&lt;tid&gt;/&lt;aid&gt;.json tmp+move 原子落盘。 */
        private void doCreate(HttpExchange ex) throws IOException {
            try {
                Map<String, Object> req = Json.parseObject(readBody(ex));
                String tid = textVal(req.get("tid"), "").trim();
                Table t = tables.get(tid);
                if (t == null) throw new IllegalArgumentException("未知表: " + tid);
                String name = textVal(req.get("name"), "").trim();   // 空名宽容兜底为默认名（与 viz 默认填充同语义）
                if (name.isEmpty()) name = defaultArchiveName();
                String note = textVal(req.get("note"), "").trim();
                json(ex, 200, Json.write(snapshotOne(t, name, note)));
            } catch (IllegalArgumentException e) {
                json(ex, 400, "{\"error\":" + Json.str(e.getMessage() == null ? "非法请求" : e.getMessage()) + "}");
            }
        }

        private LinkedHashMap<String, Object> snapshotOne(Table t, String name, String note) throws IOException {
            LinkedHashMap<String, Object> table;
            synchronized (t) {   // 表级锁下打包，与 /api/t 各动作互斥，快照=完 整一致状态
                table = tableJson(t);
                table.put("matrix", t.tree.matrixJson());   // 节点相关度矩阵随存档（表文件无此键走 .matrix 侧车，仅存档内嵌）
            }
            Path dir = archivesDir.resolve(t.id);
            String id = "a-" + Long.toString(System.currentTimeMillis(), 36);
            while (Files.exists(dir.resolve(id + ".json"))) {
                id = "a-" + Long.toString(System.currentTimeMillis(), 36)
                        + "-" + Long.toString(System.nanoTime() % 1000000L, 36);
            }
            Path file = dir.resolve(id + ".json");
            LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", id);
            m.put("tid", t.id);
            m.put("name", name);
            m.put("note", note);
            m.put("time", System.currentTimeMillis());
            m.put("table", table);
            writeArchive(file, m);
            System.out.println("[存档] 表「" + t.name + "」快照「" + name + "」→ " + t.id + "/" + file.getFileName());
            LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("id", id);
            out.put("name", name);
            out.put("note", note);
            out.put("time", m.get("time"));
            out.put("tables", 1);
            return out;
        }

        /** 存档文件原子写：先 tmp 再 move（同 persistTable，写一半崩溃不损旧文件）。 */
        private void writeArchive(Path file, Map<String, Object> m) throws IOException {
            synchronized (file) {
                Files.createDirectories(file.getParent());
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Files.write(tmp, Json.write(m).getBytes(UTF8));
                try {
                    Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }

        /** 改存档备注（PUT ?tid=&amp;id= {note}）：只换文件内 note 字段，快照正文不动。 */
        private void doNote(HttpExchange ex) throws IOException {
            try {
                String tid = param(ex, "tid");
                String id = param(ex, "id");
                Path file = snapFile(tid, id);
                if (file == null) throw new IllegalArgumentException("缺参数: tid, id");
                if (!Files.exists(file)) throw new IllegalArgumentException("存档不存在: " + id);
                Map<String, Object> req = Json.parseObject(readBody(ex));
                String note = textVal(req.get("note"), "").trim();
                Map<String, Object> m = Json.parseObject(new String(Files.readAllBytes(file), UTF8));
                m.put("note", note);
                writeArchive(file, m);
                json(ex, 200, "{\"ok\":true}");
            } catch (IllegalArgumentException e) {
                json(ex, 400, "{\"error\":" + Json.str(e.getMessage() == null ? "非法请求" : e.getMessage()) + "}");
            }
        }

        /** 删存档（DELETE ?tid=&amp;id=）：只删该存档文件，表不动。 */
        private void doDelete(HttpExchange ex) throws IOException {
            try {
                String tid = param(ex, "tid");
                String id = param(ex, "id");
                Path file = snapFile(tid, id);
                if (file == null) throw new IllegalArgumentException("缺参数: tid, id");
                if (!Files.exists(file)) throw new IllegalArgumentException("存档不存在: " + id);
                Files.deleteIfExists(file);
                System.out.println("[存档] 已删除 " + tid + "/" + file.getFileName());
                json(ex, 200, "{\"ok\":true}");
            } catch (IllegalArgumentException e) {
                json(ex, 400, "{\"error\":" + Json.str(e.getMessage() == null ? "非法请求" : e.getMessage()) + "}");
            }
        }

        /** 存档文件路径：缺 tid/id 任一参数返回 null。 */
        private Path snapFile(String tid, String id) {
            if (tid == null || tid.trim().isEmpty() || id == null || id.trim().isEmpty()) return null;
            return archivesDir.resolve(tid.trim()).resolve(id.trim() + ".json");
        }

        /** 读档（{tid,id}）：该表零模型回放重建整体替换（表名/备注一并回到快照时刻），其余表不动。 */
        private void doRestore(HttpExchange ex) throws IOException {
            try {
                Map<String, Object> req = Json.parseObject(readBody(ex));
                String tid = text(req, "tid").trim();
                String id = text(req, "id").trim();
                json(ex, 200, Json.write(restoreArchive(tid, id)));
            } catch (IllegalArgumentException e) {
                json(ex, 400, "{\"error\":" + Json.str(e.getMessage() == null ? "非法请求" : e.getMessage()) + "}");
            }
        }

        private LinkedHashMap<String, Object> restoreArchive(String tid, String id) throws IOException {
            Table old = tables.get(tid);
            if (old == null) throw new IllegalArgumentException("未知表: " + tid);
            Path file = archivesDir.resolve(tid).resolve(id + ".json");
            if (!Files.exists(file)) throw new IllegalArgumentException("存档不存在: " + id);
            Map<String, Object> m = Json.parseObject(new String(Files.readAllBytes(file), UTF8));
            if (!(m.get("table") instanceof Map)) {
                throw new IllegalArgumentException("存档缺 table: " + file.getFileName());
            }
            String name = textVal(m.get("name"), id);
            @SuppressWarnings("unchecked")
            Map<String, Object> tm = (Map<String, Object>) m.get("table");
            Table nt;
            synchronized (old) {   // 等在途动作出锁再动文件，防删后回写复活（同删表）
                deleteTableFiles(old);   // 旧文件三件套清掉（.snaps/.matrix 属旧树，回灌即脏），恢复后回退栈清空
                nt = loadTable(tm, backend, old.file);   // 快照同 ID 零模型回放重建（与启动装载同一路径）
                synchronized (nt) {
                    applyTreeRuntime(cfg, nt.tree);   // 运行时配置重铺（快照不含树级运行时配置，同回退/重播）
                    nt.tree.setPrompts(appliedPrompts[0]);
                    if (nt.tree.autoZoneIfNeeded()) persistTable(nt);
                }
                tables.put(tid, nt);   // 内存替换（同 ID，其余表不动）
                persistTable(nt);      // 回放重建后立即落盘，保证磁盘=内存
                if (tm.containsKey("matrix")) {
                    persistMatrix(nt);   // 存档携带的矩阵已灌回：立即落盘（.matrix 已随旧树清掉，不落盘重启即丢）
                }
            }
            System.out.println("[读档] 表「" + nt.name + "」已恢复存档「" + name + "」");
            LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", true);
            out.put("name", name);
            out.put("restored", 1);
            return out;
        }
    }

    /** /api/t/&lt;id&gt;/&lt;action&gt; 分发：meta(缺省)/tree/leaf/node/gate/quest/add/addBatch。 */
    private static final class TableRouter extends BaseHandler implements HttpHandler {
        private static final String PREFIX = "/api/t/";
        private final ConcurrentHashMap<String, Table> tables;
        private final Config cfg;               // 生长编排（growth.*）实时读取
        private final SwitchableBackend backend;
        private final GrowthState gstate;       // 生长开关/生成模型运行时覆盖（viz 🌱）

        TableRouter(ConcurrentHashMap<String, Table> tables, Config cfg, SwitchableBackend backend, GrowthState gstate) {
            this.tables = tables;
            this.cfg = cfg;
            this.backend = backend;
            this.gstate = gstate;
        }

        public void handle(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            String rest = path.startsWith(PREFIX) ? path.substring(PREFIX.length()) : "";
            int slash = rest.indexOf('/');
            String id = slash < 0 ? rest : rest.substring(0, slash);
            String action = slash < 0 ? "" : rest.substring(slash + 1);
            Table t = id.isEmpty() ? null : tables.get(id);
            if (t == null || action.contains("/")) {
                json(ex, 404, "{\"error\":" + Json.str("未知表: " + id) + "}");
                return;
            }
            if ("trace".equals(action)) {
                // 只读全局 Trace 环形缓冲，不碰表树：不进表锁——否则会被同表进行中的 add/quest
                // 阻塞到响应结束，viz 等待进度圈的轮询全程拿不到增量事件
                new TraceHandler().handle(t, ex);
                return;
            }
            // 表级锁：同表所有动作（含判定与落盘）串行执行，不同表并行——树与统计计数非线程安全
            synchronized (t) {
                route(t, ex, action);
            }
        }

        private void route(Table t, HttpExchange ex, String action) throws IOException {
            try {
                dispatch(t, ex, action);
            } catch (RuntimeException e) {
                // 兜底转 500：异常直接冒泡会让 JDK HttpServer 无响应断连——Chrome 对「请求体已发完、
                // 响应前断连」的 POST 静默自动重发，同请求无限循环烧模型配额（trace-000059~094 实测）。
                // 有响应（哪怕 500）浏览器就停止重发；堆栈打 stdout 供定位抛点。
                java.io.StringWriter sw = new java.io.StringWriter();
                e.printStackTrace(new java.io.PrintWriter(sw));
                System.out.println("[异常] /" + action + " 处理失败: " + sw);
                Trace.record(t.id, "act.error", "请求处理异常（" + action + "）: " + e, null, null, null, 0, 0, 0);
                json(ex, 500, "{\"error\":" + Json.str("服务器内部错误: " + e) + "}");
            }
        }

        private void dispatch(Table t, HttpExchange ex, String action) throws IOException {
            if (action.isEmpty() || "meta".equals(action)) {
                if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                    ex.sendResponseHeaders(405, -1);
                    return;
                }
                LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>(tableMeta(t));
                out.put("meta", t.tree.metaMap());
                json(ex, 200, Json.write(out));
                return;
            }
            if ("tree".equals(action)) {
                new TreeHandler().handle(t, ex);
            } else if ("leaf".equals(action)) {
                new LeafHandler().handle(t, ex);
            } else if ("docs".equals(action)) {
                new DocsHandler().handle(t, ex);
            } else if ("node".equals(action)) {
                new NodeHandler().handle(t, ex);
            } else if ("matrix".equals(action)) {
                new MatrixHandler().handle(t, ex);
            } else if ("gate".equals(action)) {
                new GateHandler().handle(t, ex);
            } else if ("quest".equals(action)) {
                Trace.Session ts = Trace.beginSession(t.id, "quest", null);
                try {
                    new QuestHandler().handle(t, ex);
                } finally {
                    Trace.endSession(ts);
                }
            } else if ("add".equals(action)) {
                Trace.Session ts = Trace.beginSession(t.id, "add", null);
                try {
                    pushRollbackSnapshot(t, ts == null ? -1L : ts.seq);   // 回退快照：落位/生长变更前
                    new AddHandler(cfg, backend, gstate).handle(t, ex);
                } finally {
                    Trace.endSession(ts);
                }
            } else if ("addBatch".equals(action)) {
                Trace.Session ts = Trace.beginSession(t.id, "addBatch", null);
                try {
                    pushRollbackSnapshot(t, ts == null ? -1L : ts.seq);   // 回退快照：批量落位变更前
                    new AddBatchHandler(cfg, backend, gstate).handle(t, ex);
                } finally {
                    Trace.endSession(ts);
                }
            } else if ("rollback".equals(action)) {
                Trace.Session ts = Trace.beginSession(t.id, "rollback", null);
                try {
                    new RollbackHandler(cfg, backend).handle(t, ex);   // 回退不压快照（恢复的是历史快照，无可再撤点）
                } finally {
                    Trace.endSession(ts);
                }
            } else if ("extend".equals(action)) {
                new ExtendHandler(cfg, backend, gstate).handle(t, ex);   // session 开在异步任务线程内（extendTask）
            } else if ("subjects".equals(action)) {
                new SubjectsHandler().handle(t, ex);
            } else if ("subject-restructure".equals(action)) {
                if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                    ex.sendResponseHeaders(405, -1);
                    return;
                }
                Trace.Session ts = Trace.beginSession(t.id, "subject-restructure", null);
                try {
                    Map<String, Object> out = t.tree.restructureZones();   // 第一层重组为分区层（幂等）
                    persistTable(t);
                    Trace.record(t.id, "act.subject-restructure", "第一层重组为分区层", out, null, null, 0, 0, 0);
                    json(ex, 200, Json.write(out));
                } finally {
                    Trace.endSession(ts);
                }
            } else if ("doc".equals(action)) {
                new DocHandler().handle(t, ex);
            } else if ("clear".equals(action)) {
                if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                    ex.sendResponseHeaders(405, -1);
                    return;
                }
                Trace.Session ts = Trace.beginSession(t.id, "clear", null);
                try {
                    pushRollbackSnapshot(t, ts == null ? -1L : ts.seq);   // 回退快照：清空前（误清可撤销）
                    t.tree.clearAll();
                    t.grown.clear();
                    t.edits.clear();
                    persistTable(t);
                    Trace.record(t.id, "act.clear", "表已清空（仅保留空 ROOT）", null, null, null, 0, 0, 0);
                    json(ex, 200, "{\"ok\":true}");
                } finally {
                    Trace.endSession(ts);
                }
            } else {
                json(ex, 404, "{\"error\":" + Json.str("未知动作: " + action) + "}");
            }
        }
    }

    /**
     * /api/t/&lt;id&gt;/subjects → 主语表 viz 视图与人工编辑（DESIGN-subject-node §10 ⑤）：
     * GET → 清单（正名/画像/别名/doc 存量/窗口 pending/承载节点/矩阵行）；
     * POST {action:"profile", name, profile} → 人工画像编辑（直接写回，随本接口落盘）；
     * POST {action:"alias", name, text, remove?} → 别名登记/移除（正名不可移除）；
     * POST {action:"delete", name} → 删除主语（画像/别名/挂载节点指针/doc 归属/矩阵行列同步清除）。
     * 人工编辑为用户主动操作，直接生效（编辑动作记 act.subject-edit 随当前会话入流）。
     */
    private static final class SubjectsHandler extends BaseHandler {

        void handle(Table t, HttpExchange ex) throws IOException {
            if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
                LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("subjects", t.tree.subjectsView());
                out.put("count", t.tree.subjectCount());
                out.put("on", Boolean.valueOf(t.tree.subjectOn()));
                json(ex, 200, Json.write(out));
                return;
            }
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(405, -1);
                return;
            }
            Map<String, Object> req;
            try {
                req = Json.parseObject(readBody(ex));
            } catch (Exception e) {
                json(ex, 400, "{\"error\":" + Json.str("请求体不是合法 JSON") + "}");
                return;
            }
            String action = req.get("action") instanceof String ? (String) req.get("action") : "";
            String name = req.get("name") instanceof String ? ((String) req.get("name")).trim() : "";
            boolean ok = false;
            String msg;
            if ("profile".equals(action)) {
                String profile = req.get("profile") instanceof String ? (String) req.get("profile") : "";
                if (name.isEmpty() || profile.trim().isEmpty()) {
                    json(ex, 400, "{\"error\":" + Json.str("缺 name/profile") + "}");
                    return;
                }
                ok = t.tree.editSubjectProfile(name, profile);
                msg = ok ? "画像已更新 · " + name : "未知主语: " + name;
            } else if ("alias".equals(action)) {
                String text = req.get("text") instanceof String ? ((String) req.get("text")).trim() : "";
                boolean remove = Boolean.TRUE.equals(req.get("remove"));
                if (name.isEmpty() || text.isEmpty()) {
                    json(ex, 400, "{\"error\":" + Json.str("缺 name/text") + "}");
                    return;
                }
                ok = remove ? t.tree.aliasRemove(name, text) : t.tree.aliasAdd(name, text);
                msg = ok ? (remove ? "别名已移除 · " + text : "别名已登记 · " + text) : "未知主语: " + name;
            } else if ("delete".equals(action)) {
                if (name.isEmpty()) {
                    json(ex, 400, "{\"error\":" + Json.str("缺 name") + "}");
                    return;
                }
                ok = t.tree.subjectDelete(name);
                msg = ok ? "主语已删除 · " + name : "未知主语: " + name;
            } else {
                json(ex, 400, "{\"error\":" + Json.str("未知 action: " + action + "（profile/alias/delete）") + "}");
                return;
            }
            if (ok) {
                Map<String, Object> d = new LinkedHashMap<String, Object>();
                d.put("action", action);
                d.put("subject", name);
                if (req.get("text") instanceof String) d.put("text", req.get("text"));
                Trace.record(t.id, "act.subject-edit", msg, d, null, null, 0, 0, 0);
                persistTable(t);
                json(ex, 200, "{\"ok\":true}");
            } else {
                json(ex, 404, "{\"error\":" + Json.str(msg) + "}");
            }
        }
    }

    /** GET /api/t/&lt;id&gt;/tree → 全树结构（附表名/备注），全部展开用。 */
    private static final class TreeHandler extends BaseHandler {

        void handle(Table t, HttpExchange ex) throws IOException {
            LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>(t.tree.treeMap());
            out.put("tableId", t.id);
            out.put("name", t.name);
            out.put("note", t.note);
            json(ex, 200, Json.write(out));
        }
    }

    /** GET /api/t/&lt;id&gt;/leaf?name=X → 节点详情（叶与内部节点共用）；未知节点 404。 */
    private static final class LeafHandler extends BaseHandler {

        void handle(Table t, HttpExchange ex) throws IOException {
            String name = param(ex, "name");
            List<String> path = pathParam(ex, "path");   // 同名消歧主通道：path（祖先链 JSON）优先，name 兼容旧客户端
            Map<String, Object> info = path != null ? t.tree.leafInfo(t.tree.nodeAt(path))
                    : (name == null ? null : t.tree.leafInfo(name));
            if (info == null) {
                json(ex, 404, "{\"error\":" + Json.str("未知节点: " + (name == null ? "(缺 name 参数)" : name)) + "}");
                return;
            }
            json(ex, 200, Json.write(info));
        }
    }

    /** GET /api/t/&lt;id&gt;/docs?node=X → 节点直取：子树全部叶的落位内容（零模型调用）；limit 缺省 500、offset 缺省 0，超出给 truncated。 */
    private static final class DocsHandler extends BaseHandler {

        void handle(Table t, HttpExchange ex) throws IOException {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(405, -1);
                return;
            }
            String name = param(ex, "node");
            List<String> path = pathParam(ex, "path");   // 同名消歧主通道：path 优先，node 名兜底
            if ((name == null || name.trim().isEmpty()) && path == null) {
                json(ex, 400, "{\"error\":" + Json.str("缺 node 参数") + "}");
                return;
            }
            int limit = 500;
            String lim = param(ex, "limit");
            if (lim != null && !lim.trim().isEmpty()) {
                try {
                    limit = Integer.parseInt(lim.trim());
                } catch (NumberFormatException e) {
                    json(ex, 400, "{\"error\":" + Json.str("limit 须为整数") + "}");
                    return;
                }
                if (limit < 0) {
                    json(ex, 400, "{\"error\":" + Json.str("limit 不可为负") + "}");
                    return;
                }
            }
            int offset = 0;
            String off = param(ex, "offset");
            if (off != null && !off.trim().isEmpty()) {
                try {
                    offset = Integer.parseInt(off.trim());
                } catch (NumberFormatException e) {
                    json(ex, 400, "{\"error\":" + Json.str("offset 须为整数") + "}");
                    return;
                }
                if (offset < 0) {
                    json(ex, 400, "{\"error\":" + Json.str("offset 不可为负") + "}");
                    return;
                }
            }
            SemQuestTree.NodeDocs nd;
            try {
                nd = path != null ? t.tree.nodeDocs(t.tree.nodeAt(path), name)
                        : t.tree.nodeDocs(name.trim());
            } catch (IllegalArgumentException e) {
                json(ex, 400, "{\"error\":" + Json.str(e.getMessage() == null ? "未知节点" : e.getMessage()) + "}");
                return;
            }
            LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("node", nd.node);
            out.put("leaves", nd.leaves);
            out.put("total", nd.docs.size());
            List<Object> docs = new ArrayList<Object>();
            int from = Math.min(offset, nd.docs.size());
            int to = Math.min(from + limit, nd.docs.size());
            for (int i = from; i < to; i++) {
                SemQuestTree.NodeDoc d = nd.docs.get(i);
                LinkedHashMap<String, Object> dm = new LinkedHashMap<String, Object>();
                dm.put("id", d.id);
                dm.put("content", d.content);
                dm.put("viaLeaves", d.viaLeaves);
                docs.add(dm);
            }
            out.put("docs", docs);
            if (to < nd.docs.size()) out.put("truncated", true);
            json(ex, 200, Json.write(out));
        }
    }

    /** GET /api/t/&lt;id&gt;/node?name=X 单层展开；POST 增长；PUT 修改节点；DELETE 删除子树。 */
    private static final class NodeHandler extends BaseHandler {

        void handle(Table t, HttpExchange ex) throws IOException {
            if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
                String name = param(ex, "name");
                List<String> path = pathParam(ex, "path");   // 同名消歧主通道：path 优先，name 兜底（null=根层）
                Map<String, Object> node = path != null ? t.tree.nodeLevel(t.tree.nodeAt(path))
                        : t.tree.nodeLevel(name == null || name.isEmpty() ? null : name);
                if (node == null) {
                    json(ex, 404, "{\"error\":" + Json.str("未知节点: " + name) + "}");
                    return;
                }
                LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>(t.tree.metaMap());
                out.put("node", node);
                json(ex, 200, Json.write(out));
                return;
            }
            if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
                try {
                    Map<String, Object> req = Json.parseObject(readBody(ex));
                    String parent = text(req, "parent");
                    String name = text(req, "name");
                    // 属性解释 add 新字段（yes 旧字段兼容）；choice 模式选项描述可选（留空用选项名本身），
                    // noul 模式必填（空值由 growNode 统一抛错）
                    Object a = req.get("add") instanceof String ? req.get("add") : req.get("yes");
                    String add = t.tree.choiceMode()
                            ? (a instanceof String ? ((String) a).trim() : "")
                            : (a instanceof String ? (String) a : null);
                    List<String> parentPath = pathOf(req);   // 同名消歧主通道：父路径定位，parent 名兜底
                    SemQuestTree.GrowReport rep = parentPath != null
                            ? t.tree.growNode(t.tree.nodeAt(parentPath), name, add, null)
                            : t.tree.growNode(parent, name, add);
                    LinkedHashMap<String, Object> rec = new LinkedHashMap<String, Object>();
                    rec.put("parent", parent);
                    rec.put("name", name.trim());
                    rec.put("add", add == null ? "" : add.trim());
                    rec.put("parentId", rep.parentRef.id);   // 节点 id：回放按 id 精确找父/判重，同名分区不串
                    rec.put("nodeId", rep.nodeRef.id);
                    t.grown.add(rec);
                    persistTable(t);
                    scoreNewBranch(t, rep.parentRef, rep.nodeRef);   // 新分支创建打分钩子（失败不阻断加分支）
                    json(ex, 200, Json.write(reportMap(rep)));
                } catch (IllegalArgumentException e) {
                    json(ex, 400, "{\"error\":" + Json.str(e.getMessage() == null ? "非法请求" : e.getMessage()) + "}");
                } catch (IOException e) {
                    json(ex, 500, "{\"error\":" + Json.str("存量重判失败: " + e.getMessage()) + "}");
                }
                return;
            }
            if ("PUT".equalsIgnoreCase(ex.getRequestMethod())) {
                try {
                    Map<String, Object> req = Json.parseObject(readBody(ex));
                    String name = text(req, "name");
                    String newName = req.get("newName") instanceof String ? (String) req.get("newName") : null;
                    Object a = req.get("add") instanceof String ? req.get("add") : req.get("yes");   // add 新字段（yes 旧字段兼容）
                    String add = a instanceof String ? (String) a : null;
                    List<String> path = pathOf(req);   // 同名消歧主通道：路径定位，name 兜底
                    SemQuestTree.EditReport rep = path != null
                            ? t.tree.editNode(t.tree.nodeAt(path), newName, add)
                            : t.tree.editNode(name, newName, add);
                    LinkedHashMap<String, Object> rec = new LinkedHashMap<String, Object>();
                    rec.put("name", name.trim());
                    rec.put("nodeId", rep.id);   // 节点 id：回放按 id 精确重演，同名节点编辑不串
                    if (!rep.newName.equals(rep.oldName)) rec.put("newName", rep.newName);
                    rec.put("add", rep.add);
                    t.edits.add(rec);
                    persistTable(t);
                    LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>(t.tree.metaMap());
                    out.put("oldName", rep.oldName);
                    out.put("newName", rep.newName);
                    out.put("parent", rep.parent);
                    out.put("add", rep.add);
                    json(ex, 200, Json.write(out));
                } catch (IllegalArgumentException e) {
                    json(ex, 400, "{\"error\":" + Json.str(e.getMessage() == null ? "非法请求" : e.getMessage()) + "}");
                }
                return;
            }
            if ("DELETE".equalsIgnoreCase(ex.getRequestMethod())) {
                try {
                    String name = param(ex, "name");
                    List<String> path = pathParam(ex, "path");   // 同名消歧主通道：path 优先，name 兜底
                    SemQuestTree.RemoveReport rep = path != null
                            ? t.tree.removeNode(t.tree.nodeAt(path))
                            : t.tree.removeNode(name);
                    // 同步清掉增长/修改记录（子树内的节点都失效），否则重启回放会复活已删节点；
                    // 新记录按节点 id 精确匹配（同名不误删），旧记录无 id 按名兜底
                    java.util.Set<String> gone = new java.util.HashSet<String>(rep.removed);
                    java.util.Set<String> goneIds = new java.util.HashSet<String>(rep.removedIds);
                    for (java.util.Iterator<Map<String, Object>> it = t.grown.iterator(); it.hasNext(); ) {
                        Map<String, Object> g = it.next();
                        if (goneIds.contains(String.valueOf(g.get("parentId")))
                                || goneIds.contains(String.valueOf(g.get("nodeId")))
                                || gone.contains(String.valueOf(g.get("parent")))
                                || gone.contains(String.valueOf(g.get("name")))) {
                            it.remove();
                        }
                    }
                    for (java.util.Iterator<Map<String, Object>> it = t.edits.iterator(); it.hasNext(); ) {
                        Map<String, Object> e = it.next();
                        Object nn = e.get("newName");
                        if (goneIds.contains(String.valueOf(e.get("nodeId")))
                                || gone.contains(String.valueOf(e.get("name")))
                                || (nn != null && gone.contains(String.valueOf(nn)))) {
                            it.remove();
                        }
                    }
                    boolean matrixChanged = false;
                    for (String nm : rep.removed) {
                        if (t.tree.removeNodePairsAny(nm)) matrixChanged = true;   // 删节点同行清矩阵（含子树多层）
                    }
                    persistTable(t);
                    if (matrixChanged) persistMatrix(t);
                    LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>(t.tree.metaMap());
                    out.put("parent", rep.parent);
                    out.put("removed", rep.removed);
                    out.put("docsRemoved", rep.docsRemoved);
                    json(ex, 200, Json.write(out));
                } catch (IllegalArgumentException e) {
                    json(ex, 400, "{\"error\":" + Json.str(e.getMessage() == null ? "非法请求" : e.getMessage()) + "}");
                }
                return;
            }
            ex.sendResponseHeaders(405, -1);
        }
    }

    /** GET /api/t/&lt;id&gt;/matrix?name=节点名 → 本层相关度邻居排序（viz 节点详情面板展示）：
     *  已评对按期望分降序、未评对附后（score 缺省），附资格线（层内截尾均值）供前端配色。 */
    private static final class MatrixHandler extends BaseHandler {

        void handle(Table t, HttpExchange ex) throws IOException {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(405, -1);
                return;
            }
            String name = param(ex, "name");
            List<String> path = pathParam(ex, "path");   // 同名消歧主通道：path 优先，name 兼容旧客户端
            SemQuestTree.SemNode nodeObj = path != null ? t.tree.nodeAt(path)
                    : (name == null || name.trim().isEmpty() ? null : t.tree.nodeOf(name));
            if (nodeObj == null) {
                json(ex, 400, "{\"error\":" + Json.str("未知节点: " + (path != null ? path : name)) + "}");
                return;
            }
            String nm = nodeObj.name;
            int limit = 0;   // 缺省全量；详情首屏 3 条由前端显式传 limit=3（服务端只裁前 3 条已评），展开态不带参数/传 0 拿全量
            String lim = param(ex, "limit");
            if (lim != null && !lim.trim().isEmpty()) {
                try {
                    limit = Integer.parseInt(lim.trim());
                } catch (NumberFormatException e) {
                    json(ex, 400, "{\"error\":" + Json.str("limit 须为整数") + "}");
                    return;
                }
                if (limit < 0) {
                    json(ex, 400, "{\"error\":" + Json.str("limit 不可为负") + "}");
                    return;
                }
            }
            LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>(t.tree.metaMap());
            out.put("node", nm);
            out.put("matrixOn", t.tree.dimMatrixOn());
            out.put("pairReady", t.tree.dimPairReady());
            out.putAll(t.tree.matrixView(nodeObj, limit));   // 内含 parent=节点所在层（对象上溯，同名层安全）
            SemQuestTree.SemNode layerObj = t.tree.parentNodeOf(nodeObj);   // 详情节点宿主层=parent 同源
            if (layerObj != null) {
                out.put("trimGate", SemQuestTree.trimMean(new ArrayList<Double>(t.tree.matrixOf(layerObj).values())));
            }
            json(ex, 200, Json.write(out));
        }
    }

    /** POST /api/t/&lt;id&gt;/gate {addGate}/{questGate}（落位/检索双门控，noulGate 旧字段兼容）/
     *  {choiceGate}（choice 采纳线）→ 调参并落盘。 */
    private static final class GateHandler extends BaseHandler {

        void handle(Table t, HttpExchange ex) throws IOException {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(405, -1);
                return;
            }
            try {
                Map<String, Object> req = Json.parseObject(readBody(ex));
                Object g = req.get("addGate");
                if (!(g instanceof Number) && req.get("noulGate") instanceof Number) g = req.get("noulGate");
                Object qg = req.get("questGate");
                Object cg = req.get("choiceGate");
                if (!(g instanceof Number) && !(qg instanceof Number) && !(cg instanceof Number)) {
                    throw new IllegalArgumentException("缺 addGate / questGate / choiceGate 数值字段");
                }
                if (g instanceof Number) t.tree.setAddGate(((Number) g).doubleValue());
                if (qg instanceof Number) t.tree.setQuestGate(((Number) qg).doubleValue());
                if (cg instanceof Number) t.tree.setChoiceGate(((Number) cg).doubleValue());
                persistTable(t);
                json(ex, 200, Json.write(t.tree.metaMap()));
            } catch (IllegalArgumentException e) {
                json(ex, 400, "{\"error\":" + Json.str(e.getMessage() == null ? "非法请求" : e.getMessage()) + "}");
            }
        }
    }

    private static Map<String, Object> reportMap(SemQuestTree.GrowReport rep) {
        LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("parent", rep.parent);
        out.put("node", rep.node);
        List<Object> moves = new ArrayList<Object>();
        int moved = 0;
        for (SemQuestTree.Move mv : rep.moves) {
            LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("docId", mv.docId);
            m.put("prob", mv.prob);
            m.put("moved", mv.moved);
            moves.add(m);
            if (mv.moved) moved++;
        }
        out.put("moves", moves);
        out.put("judged", rep.moves.size());
        out.put("moved", moved);
        return out;
    }

    /** GET /api/models?provider=X → 决策模型列表（手动清单优先 > 上游零 token 元数据 > 静态候选）。 */
    private static final class ModelsHandler extends BaseHandler implements HttpHandler {
        private final Config cfg;
        private final Selection sel;
        private final int timeoutMs;

        ModelsHandler(Config cfg, Selection sel, int timeoutMs) {
            this.cfg = cfg;
            this.sel = sel;
            this.timeoutMs = timeoutMs;
        }

        public void handle(HttpExchange ex) throws IOException {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(405, -1);
                return;
            }
            String p = param(ex, "provider");
            String provider = p == null || p.trim().isEmpty() ? sel.provider : normalizeProvider(p);
            String cur = provider.equals(sel.provider) ? sel.model : currentModelOf(cfg, provider);

            List<Object> models;
            String source;
            List<Object> manual = manualModels(cfg, provider);
            if (!manual.isEmpty()) {
                // 手动清单优先生效：不请求上游，改 properties 保存即热载
                models = manual;
                source = "config";
            } else {
                DecisionBackend tmp = createBackendWithModel(cfg, provider, cur, 10_000);
                if (tmp == null || !tmp.hasKey()) {
                    models = staticModels(cfg, provider);
                    source = "fallback";
                } else {
                    models = tmp.listModels();
                    if (models == null) {
                        models = staticModels(cfg, provider);
                        source = "fallback";
                    } else {
                        source = "upstream";
                        if ("openrouter".equals(provider)) {
                            prependDecisionsModel(models, cfg.get("openrouter.model", "baseten/mammoth-1:free"));
                        } else if ("bailian".equals(provider)) {
                            prependDecisionsModel(models, cfg.get("bailian.model", "decision-model-preview"));
                        }
                    }
                }
            }

            LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("provider", provider);
            out.put("source", source);
            out.put("current", cur);
            out.put("models", models);
            json(ex, 200, Json.write(out));
        }
    }

    /** GET 当前 provider/model；POST 热切换 {provider,model}：仅凭据校验 + 替换委托，零推理调用。 */
    private static final class ModelHandler extends BaseHandler implements HttpHandler {
        private final Config cfg;
        private final SwitchableBackend switchable;
        private final Selection sel;
        private final GrowthState gstate;

        ModelHandler(Config cfg, SwitchableBackend switchable, Selection sel, GrowthState gstate) {
            this.cfg = cfg;
            this.switchable = switchable;
            this.sel = sel;
            this.gstate = gstate;
        }

        public void handle(HttpExchange ex) throws IOException {
            if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
                LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("backend", switchable.name());
                out.put("provider", sel.provider);
                out.put("model", sel.model);
                json(ex, 200, Json.write(out));
                return;
            }
            if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
                try {
                    Map<String, Object> req = Json.parseObject(readBody(ex));
                    String provider = normalizeProvider(text(req, "provider"));
                    String model = text(req, "model").trim();
                    DecisionBackend nb = createBackendWithModel(cfg, provider, model, cfg.getInt("timeoutMs", 30000));
                    if (nb == null) {
                        json(ex, 400, "{\"error\":" + Json.str("未知 provider: " + provider
                                + "（可选 mock | jev | openrouter | bailian）") + "}");
                        return;
                    }
                    if (!nb.hasKey()) {
                        json(ex, 400, "{\"error\":" + Json.str(provider
                                + " 缺凭据：请在 semquest.properties 配置 " + provider + ".apikey") + "}");
                        return;
                    }
                    switchable.switchTo(nb);
                    sel.provider = provider;
                    sel.model = model;
                    persistRuntimeModel(cfg, sel, gstate);   // 切换即落盘：重启回放，UI/实际/横幅一致
                    LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
                    out.put("backend", nb.name());
                    out.put("provider", provider);
                    out.put("model", model);
                    json(ex, 200, Json.write(out));
                } catch (IllegalArgumentException e) {
                    json(ex, 400, "{\"error\":" + Json.str(e.getMessage() == null ? "非法请求" : e.getMessage()) + "}");
                }
                return;
            }
            ex.sendResponseHeaders(405, -1);
        }
    }

    // ===== 运行时模型持久化：viz 切模型即写 runtime-model.json，启动时回放——UI 下拉、实际生效后端、
    // 启动横幅三处一致（路径键 server.runtime.model，默认工作目录 runtime-model.json）=====

    /** 决策 provider/model + 生成模型当前值原子落盘（tmp+move；失败仅记日志，不阻断本次切换）。 */
    private static void persistRuntimeModel(Config cfg, Selection sel, GrowthState gstate) {
        try {
            LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("provider", sel.provider);
            m.put("model", sel.model);
            m.put("growthModel", gstate.model);
            Path f = runtimeModelFile(cfg);
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            Files.write(tmp, Json.write(m).getBytes(UTF8));
            Files.move(tmp, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            System.out.println("[运行时模型] 持久化失败（忽略，不影响本次切换）: " + e.getMessage());
        }
    }

    /** 启动回放（零模型调用）：决策 provider/model 走 createBackendWithModel+switchTo 恢复，生成模型覆盖
     *  gstate.model；文件缺失/字段缺失/损坏静默沿用配置默认。 */
    private static void applyRuntimeModel(Config cfg, SwitchableBackend backend, Selection sel, GrowthState gstate) {
        Path f = runtimeModelFile(cfg);
        if (!Files.exists(f)) return;
        try {
            Map<String, Object> m = Json.parseObject(new String(Files.readAllBytes(f), UTF8));
            Object pv = m.get("provider");
            Object mv = m.get("model");
            Object gv = m.get("growthModel");
            String model = mv instanceof String ? ((String) mv).trim() : "";
            if (!model.isEmpty() && pv instanceof String && !((String) pv).trim().isEmpty()) {
                String provider = normalizeProvider((String) pv);
                DecisionBackend nb = createBackendWithModel(cfg, provider, model, cfg.getInt("timeoutMs", 30000));
                if (nb != null && nb.hasKey()) {
                    backend.switchTo(nb);
                    sel.provider = provider;
                    sel.model = model;
                    System.out.println("[运行时模型] 决策 → " + provider + " / " + model + "（runtime-model.json 回放）");
                }
            }
            String growthModel = gv instanceof String ? ((String) gv).trim() : "";
            if (!growthModel.isEmpty()) {
                gstate.model = growthModel;
                System.out.println("[运行时模型] 生成 → " + growthModel + "（runtime-model.json 回放）");
            }
        } catch (Exception e) {
            System.out.println("[运行时模型] 回放失败（沿用配置默认）: " + e.getMessage());
        }
    }

    private static Path runtimeModelFile(Config cfg) {
        return Paths.get(cfg.get("server.runtime.model", "runtime-model.json"));
    }

    /**
     * GET  /api/growth → 生长开关/生成模型有效值 + openrouter chat 模型清单（手动 growth.models 优先
     * > 上游 /api/v1/models 零 token 元数据 > 静态候选；免费款排前，当前生效模型缺席置顶补入）。
     * POST /api/growth {enabled?, model?} → 运行时热改（零推理；切换即持久化 runtime-model.json，重启回放）。
     */
    private static final class GrowthHandler extends BaseHandler implements HttpHandler {
        private final Config cfg;
        private final GrowthState gstate;
        private final Selection sel;
        private final int timeoutMs;

        GrowthHandler(Config cfg, GrowthState gstate, Selection sel, int timeoutMs) {
            this.cfg = cfg;
            this.gstate = gstate;
            this.sel = sel;
            this.timeoutMs = timeoutMs;
        }

        public void handle(HttpExchange ex) throws IOException {
            if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
                LinkedHashMap<String, Object> out = stateMap();
                putModelList(out);
                json(ex, 200, Json.write(out));
                return;
            }
            if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
                try {
                    Map<String, Object> req = Json.parseObject(readBody(ex));
                    boolean touched = false;
                    Object ev = req.get("enabled");
                    if (ev instanceof Boolean) {
                        gstate.enabled = (Boolean) ev;
                        touched = true;
                        System.out.println("[生长] 开关 → " + ev + "（viz 运行时覆盖，重启回 growth.enabled 配置值）");
                    }
                    Object mv0 = req.get("model");   // 可选字段：宽容读取（text() 对缺字段抛异常）
                    String mv = mv0 instanceof String ? ((String) mv0).trim() : "";
                    if (!mv.isEmpty()) {
                        gstate.model = mv;
                        touched = true;
                        System.out.println("[生长] 生成模型 → " + mv + "（已持久化，重启回放）");
                    }
                    if (!touched) {
                        json(ex, 400, "{\"error\":" + Json.str("缺 enabled / model 字段") + "}");
                        return;
                    }
                    persistRuntimeModel(cfg, sel, gstate);   // 切换即落盘：重启回放，UI/实际/横幅一致
                    json(ex, 200, Json.write(stateMap()));
                } catch (IllegalArgumentException e) {
                    json(ex, 400, "{\"error\":" + Json.str(e.getMessage() == null ? "非法请求" : e.getMessage()) + "}");
                }
                return;
            }
            ex.sendResponseHeaders(405, -1);
        }

        /** 生长有效值：viz 运行时覆盖优先，回退 semquest.properties 的 growth.*（热载）。 */
        private LinkedHashMap<String, Object> stateMap() {
            LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("enabled", Boolean.valueOf(growthEnabledOf(cfg, gstate)));
            out.put("model", growthModelOf(cfg, gstate));
            String key = cfg.get("openrouter.apikey", null);
            out.put("hasKey", Boolean.valueOf(key != null && !key.trim().isEmpty()));
            return out;
        }

        /** chat 模型清单挂到 out（growth.models 手动清单优先 > 上游零 token 元数据 > 静态候选）。 */
        private void putModelList(LinkedHashMap<String, Object> out) {
            String cur = growthModelOf(cfg, gstate);
            List<Object> models;
            String source;
            String raw = cfg.get("growth.models", "");
            if (!raw.trim().isEmpty()) {
                // 手动清单优先生效：不请求上游，改 properties 保存即热载
                models = new ArrayList<Object>();
                for (String id : raw.split("[,，]")) {
                    String v = id.trim();
                    if (v.isEmpty()) continue;
                    LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
                    m.put("id", v);
                    m.put("free", Boolean.valueOf(v.endsWith(":free")));
                    models.add(m);
                }
                source = "config";
            } else {
                String key = cfg.get("openrouter.apikey", null);
                try {
                    String body = Http.get("https://openrouter.ai/api/v1/models",
                            key == null || key.trim().isEmpty() ? null : key, Math.min(timeoutMs, 10_000));
                    models = parseChatModels(body);
                    if (models.isEmpty()) throw new IOException("上游清单为空");
                    source = "upstream";
                } catch (Exception e) {
                    models = staticGrowthModels(cur);
                    source = "fallback";
                }
            }
            // 当前生效模型缺席时置顶补入（决策模型清单同款约定）
            boolean has = false;
            for (Object o : models) {
                if (cur.equals(((Map<?, ?>) o).get("id"))) { has = true; break; }
            }
            if (!has) {
                LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("id", cur);
                m.put("free", Boolean.valueOf(cur.endsWith(":free")));
                models.add(0, m);
            }
            out.put("source", source);
            out.put("models", models);
        }
    }

    // ===== 参数控制台（GET/POST /api/params）：params-doc.json 是唯一参数文档源（磁盘实时读，
    // 改文档刷新即生效），页面读取渲染 + 悬停显示作用；保存写回 semquest.properties（保留注释与
    // 顺序，tmp+move 原子）并立即 cfg.reload()，树级重铺由 2s 热载 watcher 完成（≤2s 生效）；
    // locked 项（进程级参数）拒改，重启生效。路径键 server.params.doc。=====

    private static final class ParamsHandler extends BaseHandler implements HttpHandler {
        private final Config cfg;
        ParamsHandler(Config cfg) { this.cfg = cfg; }

        public void handle(HttpExchange ex) throws IOException {
            if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
                Path doc = Paths.get(cfg.get("server.params.doc", "params-doc.json"));
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("file", cfg.file());
                if (!Files.exists(doc)) {
                    out.put("note", "参数文档缺失：" + doc.getFileName() + "（新建后刷新页面）");
                    out.put("groups", new ArrayList<Object>());
                    json(ex, 200, Json.write(out));
                    return;
                }
                Map<String, Object> m = Json.parseObject(new String(Files.readAllBytes(doc), UTF8));
                out.put("note", m.get("note"));
                out.put("groups", injectValues(m.get("groups")));
                json(ex, 200, Json.write(out));
                return;
            }
            if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
                Map<String, Object> req = Json.parseObject(readBody(ex));
                Map<String, Object> body = castMap(req.get("updates"));
                Map<String, Object> doc = null;
                try {
                    doc = Json.parseObject(new String(Files.readAllBytes(
                            Paths.get(cfg.get("server.params.doc", "params-doc.json"))), UTF8));
                } catch (Exception ignore) { /* 文档缺失：全部拒改 */ }
                Map<String, String> updates = new LinkedHashMap<String, String>();
                List<Object> errors = new ArrayList<Object>();
                List<Object> updated = new ArrayList<Object>();
                if (body != null && doc != null) {
                    Map<String, Map<String, Object>> defs = itemIndex(doc);
                    for (Map.Entry<String, Object> e : body.entrySet()) {
                        String k = e.getKey();
                        Map<String, Object> it = defs.get(k);
                        if (it == null) { err(errors, k, "未知参数（不在文档清单内）"); continue; }
                        if (Boolean.TRUE.equals(it.get("locked"))) { err(errors, k, "进程级参数，重启生效不可在线修改"); continue; }
                        String v = String.valueOf(e.getValue()).trim();
                        String bad = validate(it, v);
                        if (bad != null) { err(errors, k, bad); continue; }
                        updates.put(k, "bool".equals(it.get("type"))
                                ? ("true".equalsIgnoreCase(v) || "1".equals(v) || "开".equals(v) ? "true" : "false") : v);
                    }
                }
                if (!updates.isEmpty()) {
                    writeProperties(Paths.get(System.getProperty("semquest.config", Config.DEFAULT_FILE)), updates);
                    cfg.reload();   // 立即生效；树级重铺（门控/docFilter/降维/主语组）由 2s watcher 完成并落盘
                }
                for (String k : updates.keySet()) updated.add(k);
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("updated", updated);
                out.put("errors", errors);
                out.put("reload", Boolean.valueOf(!updates.isEmpty()));
                json(ex, errors.isEmpty() ? 200 : 207, Json.write(out));
                return;
            }
            ex.sendResponseHeaders(405, -1);
        }

        /** 按类型校验待写值：null=通过，非 null=错误文案（number/int 范围、bool 布尔词、text 非空）。 */
        private String validate(Map<String, Object> it, String v) {
            String type = String.valueOf(it.get("type"));
            try {
                if ("bool".equals(type)) {
                    if (!(v.equalsIgnoreCase("true") || v.equalsIgnoreCase("false") || v.equals("1") || v.equals("0")
                            || v.equals("开") || v.equals("关"))) return "布尔值只接受 true/false";
                    return null;
                }
                if ("text".equals(type)) return v.isEmpty() ? "不能为空" : null;
                double num = Double.parseDouble(v);
                Double mn = it.get("min") instanceof Number ? ((Number) it.get("min")).doubleValue() : null;
                Double mx = it.get("max") instanceof Number ? ((Number) it.get("max")).doubleValue() : null;
                if (mn != null && num < mn) return "低于下限 " + mn;
                if (mx != null && num > mx) return "高于上限 " + mx;
                if ("int".equals(type) && (v.indexOf('.') >= 0 || Integer.parseInt(v) != (long) num))
                    return "须为整数";
                return null;
            } catch (NumberFormatException e) {
                return "非合法" + ("int".equals(type) ? "整数" : "数值");
            }
        }

        /** 文档清单注入当前值（value=cfg 实时读，缺省回 dft；原始字符串，前端按 type 渲染控件）。 */
        @SuppressWarnings("unchecked")
        private List<Object> injectValues(Object groups) {
            List<Object> out = new ArrayList<Object>();
            if (!(groups instanceof List)) return out;
            for (Object g : (List<Object>) groups) {
                Map<String, Object> gm = castMap(g);
                if (gm == null) continue;
                Map<String, Object> og = new LinkedHashMap<String, Object>(gm);
                List<Object> items = new ArrayList<Object>();
                if (gm.get("items") instanceof List) {
                    for (Object it : (List<Object>) gm.get("items")) {
                        Map<String, Object> im = castMap(it);
                        if (im == null) continue;
                        Map<String, Object> oi = new LinkedHashMap<String, Object>(im);
                        String key = String.valueOf(im.get("key"));
                        String dft = im.get("dft") == null ? "" : String.valueOf(im.get("dft"));
                        oi.put("value", cfg.get(key, dft));
                        items.add(oi);
                    }
                }
                og.put("items", items);
                out.add(og);
            }
            return out;
        }
    }

    /** semquest.properties 保留注释写回：逐行扫描仅替换目标键值行（注释/顺序/其余行原样保留，
     *  文件中未出现的键尾部追加），tmp+move 原子落盘，UTF-8。 */
    private static void writeProperties(Path file, Map<String, String> updates) throws IOException {
        List<String> lines = Files.exists(file) ? Files.readAllLines(file, UTF8) : new ArrayList<String>();
        Set<String> done = new LinkedHashSet<String>();
        List<String> out = new ArrayList<String>();
        for (String line : lines) {
            String t = line.trim();
            int eq = t.indexOf('=');
            String key = eq > 0 ? t.substring(0, eq).trim() : null;
            if (key != null && updates.containsKey(key)) {
                out.add(key + "=" + updates.get(key));
                done.add(key);
            } else out.add(line);
        }
        if (done.size() < updates.size()) {
            if (!out.isEmpty() && !out.get(out.size() - 1).trim().isEmpty()) out.add("");
            out.add("# ── 参数控制台新增（保存即热载）──");
            for (Map.Entry<String, String> e : updates.entrySet())
                if (!done.contains(e.getKey())) out.add(e.getKey() + "=" + e.getValue());
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, (String.join("\n", out) + "\n").getBytes(UTF8));
        Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    /** 文档 groups→items 平铺索引（key→item）；params/prompts 两控制台共用。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> itemIndex(Map<String, Object> doc) {
        Map<String, Map<String, Object>> idx = new LinkedHashMap<String, Map<String, Object>>();
        Object gs = doc.get("groups");
        if (!(gs instanceof List)) return idx;
        for (Object g : (List<Object>) gs) {
            Map<String, Object> gm = castMap(g);
            if (gm == null || !(gm.get("items") instanceof List)) continue;
            for (Object it : (List<Object>) gm.get("items")) {
                Map<String, Object> im = castMap(it);
                if (im != null && im.get("key") != null) idx.put(String.valueOf(im.get("key")), im);
            }
        }
        return idx;
    }

    /** 校验错误项收集（key+error 文案）；params/prompts 两控制台共用。 */
    private static void err(List<Object> errors, String key, String msg) {
        LinkedHashMap<String, Object> e = new LinkedHashMap<String, Object>();
        e.put("key", key); e.put("error", msg);
        errors.add(e);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    /** 提示词文件写回：整文件替换正文（UTF-8），tmp+move 原子落盘（目录不存在则补建）。 */
    private static void writeTextFile(Path file, String content) throws IOException {
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, content.getBytes(UTF8));
        Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    /** 提示词控制台：GET 拉提示词清单（prompts-doc.json 文档 + 各键配置指向文件的内容与字数，磁盘实时读）；
     *  POST {updates:{key:content}} 白名单校验（key 在文档内、内容 trim 非空——PromptLoader 严格装载
     *  空白文件会失败）→ 逐键写回该键当前配置指向的提示词文件（tmp+move 原子）→ 涉判定组/树级规则
     *  立即 reloadPrompts 重铺（判定组重铺全部表、规则置换落盘；生成器组构造时读盘天然即生效）。 */
    private static final class PromptsHandler extends BaseHandler implements HttpHandler {
        private final Config cfg;
        private final Map<String, Table> tables;
        PromptsHandler(Config cfg, Map<String, Table> tables) { this.cfg = cfg; this.tables = tables; }

        public void handle(HttpExchange ex) throws IOException {
            if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
                Path doc = Paths.get(cfg.get("server.prompts.doc", "prompts-doc.json"));
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("file", cfg.file());
                if (!Files.exists(doc)) {
                    out.put("note", "提示词文档缺失：" + doc.getFileName() + "（新建后刷新页面）");
                    out.put("groups", new ArrayList<Object>());
                    json(ex, 200, Json.write(out));
                    return;
                }
                Map<String, Object> m = Json.parseObject(new String(Files.readAllBytes(doc), UTF8));
                out.put("note", m.get("note"));
                out.put("groups", injectContent(m.get("groups")));
                json(ex, 200, Json.write(out));
                return;
            }
            if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
                Map<String, Object> req = Json.parseObject(readBody(ex));
                Map<String, Object> body = castMap(req.get("updates"));
                Map<String, Object> doc = null;
                try {
                    doc = Json.parseObject(new String(Files.readAllBytes(
                            Paths.get(cfg.get("server.prompts.doc", "prompts-doc.json"))), UTF8));
                } catch (Exception ignore) { /* 文档缺失：全部拒改 */ }
                Map<String, Map<String, Object>> defs = doc == null
                        ? new LinkedHashMap<String, Map<String, Object>>() : itemIndex(doc);
                Map<String, String> updates = new LinkedHashMap<String, String>();
                List<Object> errors = new ArrayList<Object>();
                if (body != null) {
                    for (Map.Entry<String, Object> e : body.entrySet()) {
                        String k = e.getKey();
                        Map<String, Object> it = defs.get(k);
                        if (it == null) { err(errors, k, "未知提示词（不在文档清单内）"); continue; }
                        String v = e.getValue() == null ? "" : String.valueOf(e.getValue());
                        if (v.trim().isEmpty()) { err(errors, k, "提示词内容不能为空（空白文件装载会失败）"); continue; }
                        updates.put(k, v);
                    }
                }
                List<Object> updated = new ArrayList<Object>();
                boolean needReload = false;
                for (Map.Entry<String, String> e : updates.entrySet()) {
                    Map<String, Object> it = defs.get(e.getKey());
                    String file = it != null && it.get("file") != null
                            ? String.valueOf(it.get("file")) : e.getKey() + ".txt";
                    try {
                        // 写回路径取该键当前配置值（键值可在 semquest.properties 里改指向别的文件）
                        writeTextFile(Paths.get(cfg.get(e.getKey(), file)), e.getValue());
                        updated.add(e.getKey());
                        String kind = it == null ? "" : String.valueOf(it.get("kind"));
                        if (kind.contains("tree") || kind.contains("rule")) needReload = true;   // gen 组构造时读盘天然生效
                    } catch (Exception we) {
                        err(errors, e.getKey(), "写回失败: " + we.getMessage());
                    }
                }
                if (needReload) reloadPrompts(cfg, tables);   // 判定组重铺全部表 + 树级规则置换落盘，立即生效
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("updated", updated);
                out.put("errors", errors);
                out.put("reload", Boolean.valueOf(needReload));
                json(ex, errors.isEmpty() ? 200 : 207, Json.write(out));
                return;
            }
            ex.sendResponseHeaders(405, -1);
        }

        /** 文档 items 注入当前文件内容：content=该键配置指向文件全文（缺文件/不可读回 null，前端显「文件不存在」），
         *  chars=字数，file=实际生效路径（键值配置优先，缺省回文档默认路径）。 */
        @SuppressWarnings("unchecked")
        private List<Object> injectContent(Object groups) {
            List<Object> out = new ArrayList<Object>();
            if (!(groups instanceof List)) return out;
            for (Object g : (List<Object>) groups) {
                Map<String, Object> gm = castMap(g);
                if (gm == null) continue;
                Map<String, Object> og = new LinkedHashMap<String, Object>(gm);
                List<Object> items = new ArrayList<Object>();
                if (gm.get("items") instanceof List) {
                    for (Object it : (List<Object>) gm.get("items")) {
                        Map<String, Object> im = castMap(it);
                        if (im == null) continue;
                        Map<String, Object> oi = new LinkedHashMap<String, Object>(im);
                        String key = String.valueOf(im.get("key"));
                        String file = im.get("file") == null ? "" : String.valueOf(im.get("file"));
                        String path = cfg.get(key, file);
                        String content = null;
                        try {
                            Path p = Paths.get(path.trim());
                            if (Files.isReadable(p)) content = new String(Files.readAllBytes(p), UTF8);
                        } catch (Exception ignore) { /* 读失败按缺失处理 */ }
                        oi.put("file", path);
                        oi.put("content", content);
                        oi.put("chars", content == null ? null : Integer.valueOf(content.length()));
                        items.add(oi);
                    }
                }
                og.put("items", items);
                out.add(og);
            }
            return out;
        }
    }

    // ── 数据驱动生长（add/addBatch 落兜底触发） ───────────────────────

    /**
     * 落兜底同步生长：add 落位全为兜底叶（或空树根叶）→ 树里没有能承接这条内容的类别，
     * 生成器按本条内容为断路层提出 ≤growth.maxNew 个新分支 → 逐个 growNode 入树（自带存量重判，
     * 从 GrowReport.moves 查本条是否收编）→ 收编后再过维度验收（子维度 > 父维度，不过 undoGrow 回滚）；
     * 任一通过验收即响应 leaves 换为新枝、记 grown auto（回放零模型）并挂 growthStep。
     * 生成语境带高分落选信号（本层未过落位门控但 P 值不低的分支判据，growth.nearMiss.gate）——
     * 零额外调用防相近分支。全程在表锁内（TableRouter 已 synchronized(t)）；生成模型 mock 判定链路走
     * MockGenerator（零 token），真实链路走 openrouter chat completions（growth.model，凭据复用
     * openrouter.apikey，生成提示词经 growth.prompt 键指向的提示词文件（构造时读取，缺失/空白记
     * growthStep.failed）；growth.maxTokens / growth.thinking 限住思考型模型的输出量，
     * 把本步的墙钟耗时从几十秒压到几秒）。失败原因也写进 growthStep。
     */
    private static void growOnFallback(Table t, String docId, String content,
                                        SemQuestTree.AddReport rep, Map<String, Object> out,
                                        Config cfg, SwitchableBackend backend, GrowthState gstate,
                                        Map<String, List<String[]>> dimTmp, SemQuestTree.SubjectAssign subj) throws IOException {
        if (!growthEnabledOf(cfg, gstate)) return;
        // 触发判定按主语分组（承接只挡同主语）：每个命中的主语各自看——组内全为兜底叶才在该主语
        // 的断路层生长；组内已有真实承接叶说明该主语已被树接住，跳过。多主语命中互不挡：
        // 用户组被真实叶接住不影响李瑞组落兜底触发生长；空树根叶视作无主语兜底组
        Map<String, Object> rootLv = t.tree.nodeLevel((String) null);   // 根层视图（显式转型：nodeLevel 已拆 String/SemNode 两版）
        String rootName = rootLv == null ? null : String.valueOf(rootLv.get("name"));
        boolean rootIsLeaf = rootLv != null && Boolean.TRUE.equals(rootLv.get("leaf"));
        LinkedHashMap<String, List<Integer>> bySubj = new LinkedHashMap<String, List<Integer>>();
        for (int li = 0; li < rep.leaves.size(); li++) {
            SemQuestTree.SemNode leafObj = li < rep.leafNodes.size() ? rep.leafNodes.get(li) : null;
            String key = leafObj != null ? t.tree.leafSubjectOf(leafObj) : t.tree.leafSubjectOf(rep.leaves.get(li));
            List<Integer> g = bySubj.get(key);
            if (g == null) { g = new ArrayList<Integer>(); bySubj.put(key, g); }
            g.add(li);
        }
        List<List<Object>> pending = new ArrayList<List<Object>>();   // 全兜底组：[fb名, parentObj, parent名, groupSubject]
        for (Map.Entry<String, List<Integer>> e : bySubj.entrySet()) {
            String fb = null, parent = null;
            SemQuestTree.SemNode parentObj = null;
            boolean hasReal = false;
            for (int li : e.getValue()) {
                String leaf = rep.leaves.get(li);
                SemQuestTree.SemNode leafObj = li < rep.leafNodes.size() ? rep.leafNodes.get(li) : null;
                if (leaf.endsWith(SemQuestTree.OTHER_SUFFIX)) {
                    fb = leaf;
                    parent = leaf.substring(0, leaf.length() - SemQuestTree.OTHER_SUFFIX.length());
                    parentObj = leafObj == null ? null : t.tree.parentNodeOf(leafObj);   // 兜底叶宿主=断路层（同名合法后按名定位有歧义）
                } else if (rootIsLeaf && leaf.equals(rootName)) {
                    fb = leaf;    // 空树根叶：内容落在了还没有分支的 ROOT 上
                    parent = leaf;
                    parentObj = leafObj;   // 根叶对象=ROOT 自身
                } else {
                    hasReal = true;   // 该主语已被真实叶承接
                }
            }
            if (fb == null) continue;   // 组内无兜底落位（纯真实承接），静默跳过
            if (hasReal) {
                Map<String, Object> sd = new LinkedHashMap<String, Object>();
                sd.put("subject", e.getKey());
                sd.put("fallback", fb);
                sd.put("docId", docId);
                Trace.record(t.id, "act.grow-skip", "主语「" + e.getKey() + "」组内已有真实承接叶，跳过生长", sd, null, null, 0, 0, 0);
                continue;
            }
            List<Object> one = new ArrayList<Object>();
            one.add(fb); one.add(parentObj); one.add(parent); one.add(e.getKey());
            pending.add(one);
        }
        if (pending.isEmpty()) return;
        // 生成器：mock 判定链路配 MockGenerator（零 token E2E）；真实链路 openrouter chat
        // （层满降维抽父共用同一生成器，故构造在层满检查前）——多组生长共用一个
        CriterionGenerator gen;
        String firstParent = (String) pending.get(0).get(2);   // 全兜底组元组：[fb名, parentObj, parent名, groupSubject]
        if ("mock".equals(backend.name())) {
            gen = new CriterionGenerator.MockGenerator();
        } else {
            String apiKey = cfg.get("openrouter.apikey", null);
            if (apiKey == null || apiKey.trim().isEmpty()) {
                growthStep(out, firstParent, 0, 0, 0, 0, null, null, "缺 openrouter 凭据，无法生成判据");
                return;
            }
            try {
                gen = new CriterionGenerator.OpenRouterGenerator(
                        cfg.get("growth.url", "https://openrouter.ai/api/v1/chat/completions"),
                        growthModelOf(cfg, gstate),
                        apiKey, cfg.getInt("timeoutMs", 30000), cfg.get("growth.prompt", null),
                        cfg.getInt("growth.maxTokens", 0), cfg.get("growth.thinking", null),
                        cfg.get("growth.extend.prompt", null),
                        t.id, cfg.get("prompt.dim.reduce", null), cfg.get("prompt.dim.fix", null),
                        cfg.get("prompt.subject.profile", null), cfg.get("growth.subject.rules", null),
                        cfg.getInt("subject.profile.maxChars", 500));
            } catch (IllegalStateException e) {
                // 提示词文件装载失败：不外抛，记入 growthStep.failed（与生成失败同路径）
                growthStep(out, firstParent, 0, 0, 0, 0, null, null, "生长提示词装载失败: " + e.getMessage());
                return;
            }
        }
        List<String> leaves = new ArrayList<String>(rep.leaves);   // 多组生长的落位替换链（收编新枝逐一换入）
        boolean grew = false, anySubjNewLeaf = false;
        for (List<Object> one : pending) {
            String fb = (String) one.get(0);
            SemQuestTree.SemNode parentObj = (SemQuestTree.SemNode) one.get(1);
            String parent = (String) one.get(2);
            String groupSubject = (String) one.get(3);
        List<String[]> siblings = t.tree.branchView(parentObj);
        if (siblings == null) continue;
        int maxBranches = cfg.getInt("growth.maxBranches", 20);
        if (siblings.size() >= maxBranches) {   // 护栏：层满先尝试降维腾名额，失败才拒绝（dimReduce=false 时降维通道整体关闭）
            if (!t.tree.dimReduceOn()) {
                growthStep(out, parent, 0, 0, 0, 0, null, null,
                        "该层分支已满（growth.maxBranches=" + maxBranches + "），降维开关关闭");
                continue;
            }
            Map<String, Object> rd = new LinkedHashMap<String, Object>();
            rd.put("parent", parent);
            rd.put("limit", maxBranches);
            rd.put("siblings", siblings.size());
            Trace.record(t.id, "act.reduce", "层满触发降维 @ " + parent
                    + "（" + siblings.size() + "/" + maxBranches + "）", rd, null, null, 0, 0, 0);
            boolean freed = false;
            try {
                freed = tryDimReduce(t, parentObj, parent, maxBranches, gen, dimTmp, out);
            } catch (Exception e) {
                growthStep(out, parent, 0, 0, 0, 0, null, null, "降维失败: " + e.getMessage());
            }
            if (!freed) {
                growthStep(out, parent, 0, 0, 0, 0, null, null,
                        "该层分支已满（growth.maxBranches=" + maxBranches + "），降维未腾出名额");
                continue;
            }
            siblings = t.tree.branchView(parentObj);   // 降维成功：层内名额已腾出，刷新兄弟清单照常生长
            if (siblings == null || siblings.size() >= maxBranches) {
                growthStep(out, parent, 0, 0, 0, 0, null, null, "降维后层内仍满，放弃生长");
                continue;
            }
        }
        // 高分落选信号：断路层本次判定里未过落位门控但 P 值 ≥ growth.nearMiss.gate 的分支（判据已有，零额外调用）
        List<String> nearMisses = collectNearMisses(t, rep, parent, cfg);
        String parentAdd = rootIsLeaf && parent.equals(rootName) ? "" : parentAddOf(t, parentObj);
        // 动作流：横向生长触发事件（后续 llm.gen / act.rejudge / act.dim-check / act.rollback 依次跟随）
        Map<String, Object> td = new LinkedHashMap<String, Object>();
        td.put("trigger", "add 落兜底");
        td.put("docId", docId);
        td.put("content", content.length() > 120 ? content.substring(0, 120) + "…" : content);
        td.put("parent", parent);
        td.put("fallbackLeaf", fb);
        td.put("parentAdd", parentAdd);
        td.put("nearMisses", nearMisses);
        Trace.record(t.id, "act.grow-h", "横向生长触发 @ " + parent, td, null, null, 0, 0, 0);
        CriterionGenerator.GrowthResult g;
        // 主语口径（生成端跟随判定面）：仅「有主语但未承接」时注入 subject 规则让生成模型抽字面；
        // 判定面判无主语或已承接都不注入（承接主语由登记段直接挂，抽取与判定两套口径不打架）
        boolean injectSubject = subj != null && subj.hasSubject && (subj.hits == null || subj.hits.isEmpty());
        try {
            g = gen.generate(parent, parentAdd, siblings, nearMisses,
                    java.util.Collections.singletonList(content),
                    cfg.getInt("growth.maxNew", 2), injectSubject);
        } catch (Exception e) {
            growthStep(out, parent, 0, 0, 0, 0, null, null, "判据生成失败: " + e.getMessage());
            continue;
        }
        if (g.branches.isEmpty()) {
            growthStep(out, parent, g.inputTokens, g.outputTokens, g.latencyMs, 0, null, null,
                    "生成器认为该层无值得生长的区分");
            continue;
        }
        // 逐分支验收（双测）：growNode 入树（本条在重判存量里）→ 收编判定 → 维度递进（子维度 > 父维度）→
        // 任一不过 undoGrow 原位回滚
        List<Object> kept = new ArrayList<Object>();
        List<Object> rolledBack = new ArrayList<Object>();
        String newLeaf = null;
        SemQuestTree.SemNode newLeafObj = null;   // 收编叶对象（同名合法后按名定位有歧义，收尾主语检查走引用）
        String newLeafAdd = null;
        for (String[] b : g.branches) {
            String name = b[0];
            SemQuestTree.GrowReport gr;
            try {
                // b=[name, add, subject]：候选主语随 growNode 入树即落指针，验收题面即带正确主语行（同名候选不再按名取错别人指针）
                gr = t.tree.growNode(parentObj, name, b[1], b.length > 2 ? b[2] : null);
            } catch (Exception eGrow) {
                // 入树失败可见化（原静默 continue 会伪装成「0 候选均未过验收」）；撞名检查已收缩为
                // 同级兄弟查重（跨层/跨分区允许同名，判据区分即可），同级撞名说明生成器与本层现状脱节，跳过该分支
                Map<String, Object> sd = new LinkedHashMap<String, Object>();
                sd.put("node", name);
                sd.put("parent", parent);
                sd.put("error", String.valueOf(eGrow.getMessage()));
                Trace.record(t.id, "act.grow-skip", "候选「" + name + "」入树失败，跳过该分支", sd, null, null, 0, 0, 0);
                continue;
            }
            double prob = 0;
            boolean hit = false;
            for (SemQuestTree.Move mv : gr.moves) {
                if (docId.equals(mv.docId)) {   // 本条即触发样本：收编与否看这次重判
                    hit = mv.moved;
                    prob = mv.prob;
                    break;
                }
            }
            // 维度验收（第二测）：维度 score 题随首条存量重判同请求发出（共用 state，零额外请求），
            // score 期望分即子判据维度分；父分读节点存档（收编时已 setDim），父未评降级放行
            Double childDim = null;
            if (hit && dimGateOn(cfg)) {
                if (gr.dimProb == null) {
                    System.out.println("[生长] 维度题缺席（choice 链/父判据空），降级放行: " + name);
                } else {
                    double pd = t.tree.dimOf(parentObj);   // 父存档分；未评（0）→ 放行
                    double cd = gr.dimProb;
                    boolean passed = !(pd > 0 && cd <= pd);   // 父未评或递进成立均放行
                    Map<String, Object> dd = new LinkedHashMap<String, Object>();
                    dd.put("node", name);
                    dd.put("add", b[1]);
                    dd.put("childDim", cd);
                    dd.put("parentDim", pd);
                    dd.put("result", passed ? "passed" : "rejected");
                    Trace.record(t.id, "act.dim-check",
                            passed ? "维度验收通过 · " + name + "（dim=" + cd + " > 父 " + pd + "）"
                                   : "维度验收未过 · " + name + "（dim=" + cd + " ≤ 父 " + pd + "）",
                            dd, null, null, 0, 0, 0);
                    if (!passed) {
                        hit = false;   // 维度未递进：视作未收编 → 走回滚
                        growthStepDimNote(name, cd, pd);
                    } else {
                        childDim = cd;
                    }
                }
            }
            if (hit) {
                LinkedHashMap<String, Object> rec = new LinkedHashMap<String, Object>();
                rec.put("parent", parent);
                rec.put("name", name);
                rec.put("add", b[1]);
                rec.put("parentId", gr.parentRef.id);   // 节点 id：回放按 id 精确找父/判重，同名分区不串
                rec.put("nodeId", gr.nodeRef.id);
                rec.put("auto", Boolean.TRUE);   // 生长来源标记：回放时零模型恢复，viz 可识别为自动长出
                t.grown.add(rec);
                // 主语口径（节点主语只由判定面决定，不由抽取模型决定）：承接 → 节点直接挂归属命中的主语
                //（零登记，主语表不动）；判定面有主语但未承接 → 字面登记（§3.3 主语创建唯一时机）；
                // 判定面判无主语 → 零动作（生成提示词也未注入 subject 规则，两端同源不打架）
                if (groupSubject != null) {   // 承接口径随组：新枝挂触发生长的组主语（多主语命中时各归各）
                    String owner = groupSubject;
                    t.tree.setNodeSubject(gr.nodeRef, owner);
                    rec.put("subject", owner);   // 回放重建指针用
                    Map<String, Object> sd = new LinkedHashMap<String, Object>();
                    sd.put("node", name);
                    sd.put("subject", owner);
                    Trace.record(t.id, "act.subject-node",
                            "判据节点承接主语 · " + owner + "（判据节点 " + name + "）", sd, null, null, 0, 0, 0);
                } else if (injectSubject) {
                    SemQuestTree.SubjectAttach sa = t.tree.attachSubject(gr.nodeRef, b[2], null);
                    if (sa != null) {
                        rec.put("subject", sa.name);   // 回放重建指针用（主语表由 subjects 键独立落盘）
                        Map<String, Object> sd = new LinkedHashMap<String, Object>();
                        sd.put("node", name);
                        sd.put("subject", sa.name);
                        sd.put("literal", sa.literal);
                        sd.put("created", Boolean.valueOf(sa.created));
                        Trace.record(t.id, sa.created ? "act.subject-node" : "act.subject-alias",
                                sa.created ? "新建主语节点 · " + sa.name + "（判据节点 " + name + "）"
                                        : "判据节点归入主语 · " + sa.name + "（" + sa.literal + "）",
                                sd, null, null, 0, 0, 0);
                        if (sa.created) {
                            subjectFirstProfile(t, gen, sa.name,
                                    java.util.Collections.singletonList(content), cfg);   // 新建即首抽（§5 慢启动起点）
                        }
                    }
                }
                // 新枝主语归位：归属未承接场景生长发生在落兜 parent（无主语分区/普通节点）下——
                // 登记主语后把新枝移入其主语分区（分区节点懒建，第一层）；grown parent 同步防重启回放复活错位
                String subjPtr = t.tree.nodeSubjectOf(gr.nodeRef);
                if (subjPtr != null) {
                    String zoneName = t.tree.moveToZone(parentObj, gr.nodeRef, subjPtr);
                    if (zoneName != null && !zoneName.equals(parent)) rec.put("parent", zoneName);
                }
                if (childDim != null) t.tree.setDim(gr.nodeRef, childDim);   // 维度分回存节点（下次作为父验收基准）
                LinkedHashMap<String, Object> br = new LinkedHashMap<String, Object>();
                br.put("name", name);
                br.put("add", b[1]);
                br.put("prob", prob);
                if (childDim != null) br.put("dim", childDim);   // 维度分（0~5 期望值，精确小数）
                kept.add(br);
                newLeaf = name;
                newLeafObj = gr.nodeRef;
                newLeafAdd = b[1];
                persistTable(t);
                scoreNewBranch(t, parentObj, gr.nodeRef);   // 新分支创建打分钩子（维度分已回存，预筛可用）
                break;   // 本条已收编：余下候选不再入树，免无效重判开销
            }
            try {
                t.tree.undoGrow(parentObj, gr.nodeRef);
            } catch (Exception ignore) {
                // 回滚失败极罕见（节点刚加进去）：留待人工清理
            }
            rolledBack.add(name);
        }
        if (newLeaf != null) {
            leaves.remove(fb);
            leaves.add(newLeaf);   // 本条已收编进新枝：落位替换链更新（外层统一写回响应）
            growthStep(out, parent, g.inputTokens, g.outputTokens, g.latencyMs, kept.size(), kept, null, null);
        } else {
            growthStep(out, parent, g.inputTokens, g.outputTokens, g.latencyMs, 0, null, rolledBack,
                    "验收未过：本条内容未收编进任何新枝（含维度递进未过），已全部回滚");
        }
        // 动作流：横向生长收尾（kept/rolledBack 汇总；过程中的 llm.gen、act.rejudge、act.dim-check、act.rollback 已分别入流）
        Map<String, Object> fd = new LinkedHashMap<String, Object>();
        fd.put("parent", parent);
        fd.put("docId", docId);
        fd.put("kept", kept);
        fd.put("rolledBack", rolledBack);
        fd.put("newLeaf", newLeaf);
        Trace.record(t.id, "act.grow-h", newLeaf != null
                ? "横向生长完成 · 收编「" + newLeaf + "」"
                : "横向生长全回滚（" + rolledBack.size() + " 候选均未过验收）",
                fd, null, null, 0, 0, 0);
        if (newLeaf != null) {
            grew = true;
            if (t.tree.nodeSubjectOf(newLeafObj) != null) anySubjNewLeaf = true;
        }
        }   // 多组生长循环（每组一个主语的断路层）
        if (grew && !leaves.equals(rep.leaves)) out.put("leaves", leaves);   // 有收编才换响应落位
        if (!grew) return;
        if (anySubjNewLeaf && !t.tree.zoned()) {
            // 未分区结构首次收编挂主语：全量分区化（新枝已由收编段 moveToZone 归位，规范化器幂等收敛）；
            // 已分区结构归位已在收编段就地完成，这里不再重复重组（省一次 bustQuestCache 全量扫描）
            t.tree.restructureZones();
            persistTable(t);
            Trace.record(t.id, "act.subject-zone", "第一层规范化重组为主语分区", null, null, null, 0, 0, 0);
        } else if (t.tree.autoZoneIfNeeded()) {   // 未挂主语收编：仅未分区结构触发自动分区
            persistTable(t);
            Trace.record(t.id, "act.subject-zone", "第一层自动重组为主语分区", null, null, null, 0, 0, 0);
        }
    }

    /**
     * 层满降维编排（主语隔离分簇驱动）：① 主语隔离分簇（dimBatches：先按分支主语指针分仓——
     * 主语优先占比大，不同主语不共簇不共父；各仓独立走矩阵路径=仓内截尾均值资格线+
     * 唯一 argmax 最强伙伴+分值降序落座，落单者不进批不点火；仓内 0 批只退化该仓纯维度 θ 断裂切批；
     * 分簇结果记 act.reduce）。② 逐批点火（用户拍板：分簇即定本层走向，批内不再逐个分流并入
     * 已有父）——整批 gen.reduce 抽公共上位父，然后全簇验收：contain 每轮簇内全部成员一次问一遍
     * （P ≥ dimContainGate）且新父判据维度真打分（dimScore，dimCheck 开关控制）小于簇内全部有分成员（父须更抽象）
     * 才整批 reparentUnder 挂入新父（净腾 批成员数-1 名额）——全过才过，不做局部挂入；未全过
     * 走判据修订（≤ max(2, floor(簇内节点数/2)) 轮，每轮修订后全簇重验），达上限仍不过整批弃置留层。
     * ③ 全层顺带收编（dimSweep 开且点火成功）：层内剩余合格节点一次批量 contain 扫描，过线
     * 全部挂入新父（每挂 1 个腾 1 名额）。返回 freed > 0（腾了部分也算有产出）；仍不足时调用方
     * 降维后仍满放弃生长，但已重挂结构保留。
     */
    private static boolean tryDimReduce(Table t, SemQuestTree.SemNode parentObj, String parent, int maxBranches,
                                        CriterionGenerator gen, Map<String, List<String[]>> dimTmp,
                                        Map<String, Object> out) throws IOException {
        if (!t.tree.dimAcceptReady()) {
            traceDim(t, parent, null, null, null, "no-template",
                    "验收题缺席（prompt.dim.reduce.contain 未配置），降维中止", 0, 0, 0);
            return false;
        }
        List<String[]> layer = t.tree.branchView(parentObj);   // 遍历快照：抽出的新父不在快照，不参与遍历（同名合法后层定位走对象引用）
        if (layer == null || layer.isEmpty()) return false;
        boolean zoneRoute = false;   // 分区路由层判定：children 里出现分区节点即路由层（分区化后 ROOT 的第一层）——
        for (String[] b : layer) {   // 分区节点是路由结构无判据，永不降维点火；主语分区自身的判据子层（children 全判据叶）不受影响，照常点火
            if (t.tree.isZoneNode(b[0])) { zoneRoute = true; break; }
        }
        if (zoneRoute) {
            traceDim(t, parent, null, null, null, "skip", "分区路由层不参与降维", 0, 0, 0);
            return false;
        }
        double containGate = t.tree.dimContainGate();
        int batchSize = t.tree.dimReduceBatch();
        boolean sweep = t.tree.dimSweepOn();
        String layerKey = t.tree.layerKey(parentObj);   // 同名层合法后降维缓存键走 layerKey（分区名/层名），同名层不互串
        List<String[]> tmp = dimTmp.get(layerKey);   // 本次 add 在本层已抽的降维父（防跨层/历史污染）
        if (tmp == null) dimTmp.put(layerKey, tmp = new ArrayList<String[]>());
        Set<String> tmpNames = new LinkedHashSet<String>();   // 已抽父不再作为待收拢节点遍历（第二次触发时快照会含它们）
        for (String[] p : tmp) tmpNames.add(p[0]);
        Set<String> absorbed = new LinkedHashSet<String>();   // 已挂入新父的节点：换爹后仍在快照里，遍历须跳过
        // ① 主语隔离分簇：先按分支主语指针分仓（主语优先），各仓独立走原有双信号分簇（结果已记事件）
        List<DimBatch> batches = dimBatches(t, parentObj, parent, layer, tmpNames, absorbed, batchSize);
        if (batches.isEmpty()) return false;
        int freed = 0;
        // ② 逐批点火：分簇即定本层走向（批内不再逐个分流并入已有父）；点火成功且 sweep
        // 开则同仓顺带收编
        for (DimBatch batch : batches) {
            String batchProfile = batch.subject == null ? null : t.tree.subjectProfileOf(batch.subject);   // 仓主语画像：抽父/修订题面 {profileLine} 行有画像才拼出
            List<String[]> batchNodes = batch.nodes;
            List<String[]> pend = new ArrayList<String[]>();
            for (String[] cur : batchNodes) {
                if (absorbed.contains(cur[0]) || tmpNames.contains(cur[0])) continue;   // 前批收编/点火已处理
                if (t.tree.isZoneNode(cur[0])) continue;   // 分区节点不收编（降维防护：路由层永不参与）
                pend.add(cur);
            }
        // 点火组（≥2 才抽公共父，防单节点复述式抽父；超 batch 截前段，尾部节点留层等收编）
        if (pend.size() < 2) {
            if (!pend.isEmpty())
                traceDim(t, parent, joinNames(pend), null, null, "skip",
                        "批内仅剩 " + pend.size() + " 个可点火分支，不足以抽公共父", 0, 0, 0);
            continue;
        }
        List<String[]> group = pend.size() > batchSize ? new ArrayList<String[]>(pend.subList(0, batchSize)) : pend;
        String newName = null;
        String newAdd = null;
        int genIn = 0, genOut = 0;
        long genLat = 0;
        for (int attempt = 1; attempt <= 2 && newName == null; attempt++) {
            CriterionGenerator.GrowthResult r;
            try {
                r = gen.reduce(parent, maxBranches, group, batch.subject, batchProfile);
            } catch (IllegalStateException e) {   // reduce 模板未配置：整个机制不可用，别再空转
                traceDim(t, parent, joinNames(group), null, null, "no-template", e.getMessage(), 0, 0, 0);
                return false;
            }
            genIn += r.inputTokens; genOut += r.outputTokens; genLat += r.latencyMs;
            if (r.branches.isEmpty()) {   // 生成方认为无法归纳：整批跳过（节点留层，收编/后续轮次再定）
                traceDim(t, parent, joinNames(group), null, null, "skip",
                        "生成方认为无法归纳公共上位父", r.inputTokens, r.outputTokens, r.latencyMs);
                break;
            }
            boolean clash = false;   // 与层内现有枝撞名（已抽父都在层内，一并覆盖）：重抽
            for (String[] s : t.tree.branchView(parentObj)) {
                if (s[0].equals(r.branches.get(0)[0])) { clash = true; break; }
            }
            if (clash) {
                traceDim(t, parent, joinNames(group), r.branches.get(0)[0], null, "spawn-rejected",
                        "新父名「" + r.branches.get(0)[0] + "」与层内现有分支撞名", r.inputTokens, r.outputTokens, r.latencyMs);
                continue;
            }
            newName = r.branches.get(0)[0];
            newAdd = r.branches.get(0)[1];
        }
        if (newName == null) continue;   // 无法归纳/撞名耗尽：本批节点留层等收编/后续轮次
        // 全簇验收 + 维度验收（用户拍板）：contain 每轮簇内全部成员一次问一遍（不只问上次未过的——
        // 修订改了父判据，此前过线者必须重验）；contain 全过且新父判据维度真打分（dimScore）小于
        // 簇内全部有分成员（父须更抽象）才整批挂入——全过才过，不做局部挂入；未全过走判据修订
        // （≤ max(2, floor(簇内节点数/2)) 轮），达上限仍不过整批弃置留层（等 sweep/后续轮次）
        int fixRounds = 0;
        int maxRounds = Math.max(2, group.size() / 2);   // 下限 2：小簇一轮不够覆盖 contain→维度两段修订（trace-000004 实测：3 节点簇 contain 修好维度炸了已无轮次）
        Map<String, Double> contains = new LinkedHashMap<String, Double>();
        Map<String, Double> dims = new LinkedHashMap<String, Double>();   // reduce-check 随批维度题分（key=dim）
        Double spawnDim = null;    // 新父维度分（真打分；打分失败不存假分，维度验收放行）
        boolean ok = false;
        String dimWhy = null;
        while (true) {
            contains = new LinkedHashMap<String, Double>();
            dims = new LinkedHashMap<String, Double>();
            List<String[]> passed = reduceAcceptCheck(t, newAdd, group, containGate, contains, dims);
            boolean allContain = passed.size() == group.size();
            dimWhy = null;
            if (allContain && t.tree.dimCheckOn()) {
                Double sd = dims.get("dim");   // 同请求随批维度分（零额外请求；dimCheck 关时题不发分不回）
                if (sd == null) {
                    try { sd = t.tree.dimScore(newAdd); } catch (IOException e) { sd = null; }   // 题缺席降级单独打分
                }
                if (sd == null) {
                    // 打分失败（调用异常）：不存假分（宁缺毋假），维度验收放行
                } else {
                    spawnDim = sd;
                    for (String[] c : group) {
                        double cd = t.tree.dimOf(c[0]);
                        if (cd > 0 && sd >= cd) {   // 维度越高粒度越细：父分须小于全部有分成员
                            dimWhy = "新父维度 " + sd + " ≥ 成员「" + c[0] + "」维度 " + cd + "（父须更抽象）";
                            break;
                        }
                    }
                }
            }
            if (allContain && dimWhy == null) { ok = true; break; }   // 全过
            if (fixRounds >= maxRounds) break;   // 达上限：整批弃置
            List<String[]> failsNow = new ArrayList<String[]>();
            for (String[] c : group) if (!passed.contains(c)) failsNow.add(c);   // 同引用子集
            String why;
            if (!allContain) {
                why = rejectWhy(contains, failsNow, containGate);
            } else {
                failsNow = group;   // 维度验收未过：父判据粒度问题，修订输入带上全簇
                why = dimWhy;
            }
            CriterionGenerator.GrowthResult fx;
            try {
                fx = gen.reduceFix(parent, maxBranches, newName, newAdd, failsNow, namesOf(group), why,
                        batch.subject, batchProfile);
            } catch (IllegalStateException e) {   // 修订提示词未配置（prompt.dim.fix 缺席）：达上限处置
                traceDim(t, parent, joinNames(group), newName, null, "fix-round",
                        "修订提示词未配置，跳过自修正: " + e.getMessage(), 0, 0, 0);
                break;
            } catch (IOException e) {   // 修订调用失败：达上限处置
                traceDim(t, parent, joinNames(group), newName, null, "fix-round",
                        "修订调用失败，跳过自修正: " + e.getMessage(), 0, 0, 0);
                break;
            }
            genIn += fx.inputTokens; genOut += fx.outputTokens; genLat += fx.latencyMs;
            if (fx.branches.isEmpty()) {   // 生成方认为判据无可修订：达上限处置
                traceDim(t, parent, joinNames(group), newName, null, "fix-round",
                        "生成方认为父判据无可修订", fx.inputTokens, fx.outputTokens, fx.latencyMs);
                break;
            }
            String fixName = fx.branches.get(0)[0];
            String fixAdd = fx.branches.get(0)[1];
            boolean clash = !fixName.equals(newName);   // 修订约定保持父名不变；改名须重新查撞名
            for (String[] s : t.tree.branchView(parentObj)) {
                if (s[0].equals(fixName)) { clash = true; break; }
            }
            if (clash) {
                traceDim(t, parent, joinNames(group), fixName, null, "fix-round",
                        "修订版父名「" + fixName + "」撞名/变更，弃用本轮修订", fx.inputTokens, fx.outputTokens, fx.latencyMs);
                break;
            }
            newName = fixName;
            newAdd = fixAdd;
            fixRounds++;
            traceDim(t, parent, joinNames(group), newName, contains, "fix-round",
                    "自修正第 " + fixRounds + "/" + maxRounds + " 轮 · 修订父判据后全簇重验 · " + why,
                    fx.inputTokens, fx.outputTokens, fx.latencyMs);
        }
        if (!ok) {
            traceDim(t, parent, joinNames(group), newName, contains, "spawn-rejected",
                    (fixRounds > 0 ? "自修正 " + fixRounds + " 轮后仍" : "")
                            + (dimWhy != null ? dimWhy : rejectWhy(contains, group, containGate))
                            + " · 整批留层", genIn, genOut, genLat);
            continue;
        }
        SemQuestTree.SemNode np = t.tree.reparentUnder(parentObj, newName, newAdd, namesOf(group));
        String pname = np.name;
        if (spawnDim != null) t.tree.setDim(np, spawnDim);   // 维度分真打分存档（不再 −1 推导）
        if (batch.subject != null) t.tree.setNodeSubject(np, batch.subject);   // 仓主语挂新父（隔离分簇：同仓同主语）
        for (String[] c : group) absorbed.add(c[0]);   // 整批挂入：后续遍历/收编跳过
        traceDim(t, parent, joinNames(group), newName, contains, "spawned",
                "全簇过验收 " + group.size() + "/" + group.size()
                        + (batch.subject != null ? " · 主语 " + batch.subject : "")
                        + (spawnDim != null ? " · 维度 " + spawnDim : " · 维度未评（打分失败放行）")
                        + (fixRounds > 0 ? " · 自修正 " + fixRounds + " 轮" : "")
                        + " · 净腾 " + (group.size() - 1) + " 名额",
                genIn, genOut, genLat);
        tmp.add(new String[]{pname, newAdd});   // 新父入本次降维列表（后续批可用）
        persistTable(t);
        persistMatrix(t);   // 簇内相关度已随迁新层（reparentUnder 内 moveNodePairs），同步落盘
        scoreNewBranch(t, parentObj, np);   // 抽出新父 d′ 视为新建分支：与同层剩余节点打分入阵（§7）
        freed += group.size() - 1;   // 节点出新父进：挂 k 个净腾 k-1
        String spawnedName = pname;
        String spawnedAdd = newAdd;
        // ③ 全层顺带收编（dimSweep 开且点火成功）：层内剩余合格节点一次批量 contain 兜聚类噪声，
        // 过线全部挂入新父（宽搜全层、严进挂入）——分错簇的节点在这里被救回
        if (spawnedName != null && sweep) {
            List<String[]> sweepCands = new ArrayList<String[]>();
            for (String[] n : layer) {
                if (n[1] == null || n[1].trim().isEmpty()) continue;
                if (tmpNames.contains(n[0]) || absorbed.contains(n[0])) continue;
                String ns = t.tree.nodeSubjectOf(n[0]);   // 同仓收编：跨主语不收（隔离语义贯穿）
                if (batch.subject == null ? ns != null : !batch.subject.equals(ns)) continue;
                sweepCands.add(n);
            }
            if (!sweepCands.isEmpty()) {
                Map<String, Double> sweepContains = new LinkedHashMap<String, Double>();
                List<String[]> swept = reduceAcceptCheck(t, spawnedAdd, sweepCands, containGate, sweepContains, null);
                if (!swept.isEmpty()) {
                    List<String> sweptNames = new ArrayList<String>();
                    for (String[] c : swept) sweptNames.add(c[0]);
                    t.tree.absorbUnder(parentObj, spawnedName, sweptNames);
                    for (String[] c : swept) absorbed.add(c[0]);
                    persistTable(t);
                    persistMatrix(t);   // sweep 收编后矩阵行已清，同步落盘
                    freed += swept.size();   // 挂进已有父：每挂 1 个腾 1 名额
                    traceDim(t, parent, joinNames(swept), spawnedName, sweepContains, "swept",
                            "顺带收编 " + swept.size() + "/" + sweepCands.size() + " · 净腾 " + swept.size() + " 名额", 0, 0, 0);
                }
            }
        }
        }
        return freed > 0;
    }

    /** 点火批（主语隔离分簇产物）：nodes=成员节点；subject=仓级主语（null=无主语仓，抽父不挂主语）。 */
    private static final class DimBatch {
        final List<String[]> nodes;
        final String subject;
        DimBatch(List<String[]> nodes, String subject) { this.nodes = nodes; this.subject = subject; }
    }

    /**
     * 全层分簇出点火批（降维编排第一步）：合格待收拢节点（有判据/未挂入/非已抽父）先按主语
     * 指针隔离分仓（用户拍板：主语优先占比大——不同主语的分支不共处一簇不共抽一父，各自抽出的
     * 新父挂对应主语），每仓独立走原有双路径——相关度矩阵就绪（dimMatrix 开 + prompt.dim.pair
     * 模板就位 + 本层矩阵非空）走 DESIGN-dim-matrix-cluster §5 argmax 落座分簇（matrixClusters，
     * 资格线限仓内对），否则纯维度现状逻辑；仓内矩阵 0 批只退化该仓。无主语节点刨除有主语者
     * 单独成仓同规则分簇，分不出落单不点火（1 个 1 组=不分）。分簇结果全量记 act.reduce
     * （groups=各点火批成员名单+仓主语标记）。返回点火批列表（每批 ≤ batchSize 且 ≥ 2；落单
     * 节点不进任何批——只有 ≥2 的簇才点火走自修正式父生成，落单者留层等 sweep/后续轮次）。
     */
    private static List<DimBatch> dimBatches(Table t, SemQuestTree.SemNode parentObj, String parent, List<String[]> layer,
                                             Set<String> tmpNames, Set<String> absorbed, int batchSize) {
        Map<String, List<String[]>> subjRanked = new LinkedHashMap<String, List<String[]>>();
        Map<String, List<String[]>> subjUnranked = new LinkedHashMap<String, List<String[]>>();
        List<String[]> freeRanked = new ArrayList<String[]>();
        List<String[]> freeUnranked = new ArrayList<String[]>();
        for (String[] n : layer) {
            if (n[1] == null || n[1].trim().isEmpty()) continue;   // 无判据节点不可评
            if (tmpNames.contains(n[0]) || absorbed.contains(n[0])) continue;
            String s = t.tree.nodeSubjectOf(n[0]);   // 主语指针=仓键（null=无主语仓）
            if (t.tree.dimOf(n[0]) > 0) {
                if (s == null) freeRanked.add(n);
                else {
                    List<String[]> b = subjRanked.get(s);
                    if (b == null) subjRanked.put(s, b = new ArrayList<String[]>());
                    b.add(n);
                }
            } else {
                if (s == null) freeUnranked.add(n);
                else {
                    List<String[]> b = subjUnranked.get(s);
                    if (b == null) subjUnranked.put(s, b = new ArrayList<String[]>());
                    b.add(n);
                }
            }
        }
        boolean matrix = t.tree.dimMatrixOn() && t.tree.dimPairReady() && !t.tree.matrixOf(parentObj).isEmpty();
        List<DimBatch> segs = new ArrayList<DimBatch>();
        for (Map.Entry<String, List<String[]>> e : subjRanked.entrySet()) {   // 有主语仓：逐仓隔离分簇
            List<String[]> ur = subjUnranked.get(e.getKey());
            segs.addAll(clusterSegs(t, parentObj, parent, e.getValue(),
                    ur == null ? new ArrayList<String[]>() : ur, e.getKey(), matrix, batchSize));
        }
        segs.addAll(clusterSegs(t, parentObj, parent, freeRanked, freeUnranked, null, matrix, batchSize));   // 无主语仓
        // 分簇结果全量记事件流（结果而非过程：各点火批成员名单+仓主语标记）
        List<Object> gs = new ArrayList<Object>();
        for (DimBatch b : segs) {
            List<String> names = new ArrayList<String>();
            for (String[] n : b.nodes) names.add(n[0]);
            LinkedHashMap<String, Object> g = new LinkedHashMap<String, Object>();
            g.put("names", names);
            if (b.subject != null) g.put("subject", b.subject);
            gs.add(g);
        }
        int buckets = subjRanked.size() + (freeRanked.size() + freeUnranked.size() > 0 ? 1 : 0);
        Map<String, Object> d = new LinkedHashMap<String, Object>();
        d.put("parent", parent);
        d.put("mode", matrix ? "dim-matrix" : "dim");
        d.put("buckets", buckets);
        d.put("groups", gs);
        d.put("batches", segs.size());
        Trace.record(t.id, "act.reduce", "主语隔离分簇 · " + buckets + " 仓 · "
                + segs.size() + " 个点火批" + (matrix ? "（仓内矩阵×维度）" : "（仓内纯维度）"),
                d, null, null, 0, 0, 0);
        return segs;
    }

    /** 单仓分簇（主语隔离后的原有双路径）：矩阵就绪走 argmax 落座（资格线限仓内对），仓内 0 批
     *  退化纯维度兜底；产出批携带仓主语（点火抽父后挂载用，null=无主语仓）。 */
    private static List<DimBatch> clusterSegs(Table t, SemQuestTree.SemNode parentObj, String parent, List<String[]> ranked,
                                              List<String[]> unranked, String subject, boolean matrix, int batchSize) {
        List<List<String[]>> segs = new ArrayList<List<String[]>>();
        boolean fallback = false;
        if (matrix) {
            List<String[]> qualified = new ArrayList<String[]>(ranked);
            qualified.addAll(unranked);   // 矩阵打分不要求维度分：未评维度节点同样参与分簇
            segs.addAll(matrixClusters(t, parentObj, parent, qualified, batchSize));
            if (segs.isEmpty()) fallback = true;   // 仓内矩阵无批：该仓退化纯维度路径兜底
        }
        if (!matrix || fallback) segs.addAll(dimOnlySegs(t, ranked, unranked, batchSize));
        List<DimBatch> out = new ArrayList<DimBatch>();
        for (List<String[]> seg : segs) out.add(new DimBatch(seg, subject));
        return out;
    }

    /** 纯维度分簇（现状逻辑）：升序 θ 断裂切簇 + 贪心切批 + 单元素修整 + 未评凑批。 */
    private static List<List<String[]>> dimOnlySegs(Table t, List<String[]> ranked,
                                                    List<String[]> unranked, int batchSize) {
        List<List<String[]>> segs = new ArrayList<List<String[]>>();
        if (ranked.size() >= 2) {
            Collections.sort(ranked, new Comparator<String[]>() {   // 升序：从抽象到具体
                public int compare(String[] a, String[] b) {
                    return Double.compare(t.tree.dimOf(a[0]), t.tree.dimOf(b[0]));
                }
            });
            segs.addAll(cutSegs(t, ranked, batchSize));
        } else if (ranked.size() == 1) {
            segs.add(new ArrayList<String[]>(ranked));   // 单个有分节点：进修整流程（并入邻段/丢弃）
        }
        tidyByDim(t, segs, batchSize);   // 修整：单元素段并入维度最近邻段，失败丢弃（节点留层）
        // 未评维度节点按层序凑批追加（≥2 才成批，不足者留层）
        for (int s = 0; s + 1 < unranked.size(); s += batchSize) {
            segs.add(new ArrayList<String[]>(unranked.subList(s, Math.min(unranked.size(), s + batchSize))));
        }
        return segs;
    }

    /**
     * 矩阵分簇（DESIGN-dim-matrix-cluster §5 argmax 落座版；唯一门槛=相对资格线，无绝对基线；
     * 主语隔离后只收单仓节点——资格线与 argmax 均限仓内对，跨仓不互选不共批）：
     * ① 资格线=仓内已打分对分数的截尾均值（两端各去 10%，稳健均值不被边界元素拉偏）；
     * ② 每节点取唯一最强伙伴 p(u)=argmax（平局按名字典序），首选分值过资格线才参与落座；
     * ③ 按首选分值降序落座：互为最强→建批；首选已入批且有空位→加入；否则落单——绝不看次选
     * （不硬分）。不变量：批内每个成员的首选必在本批。落单者留层不点火（等 sweep 收编/
     * 下轮重算首选，粒度孤点不硬塞）；全层 0 批时由 dimBatches 退化纯维度路径兜底。
     */
    private static List<List<String[]>> matrixClusters(Table t, SemQuestTree.SemNode parentObj, String parent, List<String[]> nodes,
                                                       int batchSize) {
        Map<String, Double> mat = t.tree.matrixOf(parentObj);
        // ① 资格线（限分簇节点集合内——主语隔离后=仓内对，跨仓对不参与本仓资格线）；
        // 仓内无已评对直接 0 批（该仓退化由调用方处理）
        Set<String> inSeg = new LinkedHashSet<String>();
        for (String[] node : nodes) inSeg.add(node[0]);
        List<Double> segVals = new ArrayList<Double>();
        for (Map.Entry<String, Double> e : mat.entrySet()) {
            int ix = e.getKey().indexOf('\u0001');
            if (ix < 0) continue;
            if (inSeg.contains(e.getKey().substring(0, ix)) && inSeg.contains(e.getKey().substring(ix + 1))) segVals.add(e.getValue());
        }
        if (segVals.isEmpty()) return new ArrayList<List<String[]>>();
        double trim = SemQuestTree.trimMean(segVals);
        // ② 每节点唯一最强伙伴：argmax（平局按名字典序），无已评对或首选不过资格线者不参与
        Map<String, String[]> byName = new LinkedHashMap<String, String[]>();
        for (String[] node : nodes) byName.put(node[0], node);
        Map<String, String> best = new LinkedHashMap<String, String>();
        Map<String, Double> bestScore = new LinkedHashMap<String, Double>();
        for (String u : byName.keySet()) {
            String bp = null;
            double bs = Double.NEGATIVE_INFINITY;
            for (String v : byName.keySet()) {
                if (v.equals(u)) continue;
                Double s = mat.get(SemQuestTree.pairKey(u, v));
                if (s == null) continue;
                if (bp == null || s > bs || (s == bs && v.compareTo(bp) < 0)) { bp = v; bs = s; }
            }
            if (bp != null && bs >= trim) { best.put(u, bp); bestScore.put(u, bs); }
        }
        // ③ 首选分值降序落座：互为最强建批 / 加入首选所在批（有空位）/ 否则落单——绝不看次选
        List<String> order = new ArrayList<String>(best.keySet());
        Collections.sort(order, new Comparator<String>() {
            public int compare(String a, String b) {
                int c = Double.compare(bestScore.get(b), bestScore.get(a));
                return c != 0 ? c : a.compareTo(b);
            }
        });
        List<List<String[]>> batches = new ArrayList<List<String[]>>();
        Map<String, Integer> where = new LinkedHashMap<String, Integer>();
        for (String u : order) {
            if (where.containsKey(u)) continue;
            String p = best.get(u);
            Integer bi = where.get(p);
            if (bi != null) {   // 首选已入批：有空位才加入，批满即落单（绝不退而求其次）
                if (batches.get(bi).size() < batchSize) {
                    batches.get(bi).add(byName.get(u));
                    where.put(u, bi);
                }
            } else if (u.equals(best.get(p))) {   // 互为最强：新建批
                List<String[]> b = new ArrayList<String[]>();
                b.add(byName.get(u));
                b.add(byName.get(p));
                batches.add(b);
                where.put(u, batches.size() - 1);
                where.put(p, batches.size() - 1);
            }
            // 其余落单：留层不点火，等 sweep 收编/下轮重算首选（粒度孤点不硬塞）
        }
        return batches;
    }

    /**
     * 段内切点火批（纯维度路径 dimOnlySegs 用）：输入已按维度升序的节点段，θ=mean+1σ 相对
     * 阈值断裂切簇（只依赖相对序与相对 gap——维度分跨请求漂移同向作用于整段，规避绝对门槛不可比；
     * 切过头或无断裂时全并一簇退化按序均分），贪心最大 gap 切批（反复在最大段内部相邻维度差最大处
     * 下刀，直到全段 ≤ batchSize，批内同质度最大）。
     */
    private static List<List<String[]>> cutSegs(Table t, List<String[]> rankedAsc, int batchSize) {
        int m = rankedAsc.size();
        double[] gaps = new double[m - 1];
        double sum = 0;
        for (int i = 0; i < m - 1; i++) {
            gaps[i] = t.tree.dimOf(rankedAsc.get(i + 1)[0]) - t.tree.dimOf(rankedAsc.get(i)[0]);
            sum += gaps[i];
        }
        double mean = sum / (m - 1);
        double sq = 0;
        for (double g : gaps) sq += (g - mean) * (g - mean);
        double theta = mean + Math.sqrt(sq / (m - 1));   // θ = mean + 1σ（相对统计量）
        // 断裂切簇：gap > θ 处下刀
        List<List<String[]>> clusters = new ArrayList<List<String[]>>();
        int cut = 0;
        for (int i = 0; i < m - 1; i++) {
            if (gaps[i] > theta) {
                clusters.add(new ArrayList<String[]>(rankedAsc.subList(cut, i + 1)));
                cut = i + 1;
            }
        }
        clusters.add(new ArrayList<String[]>(rankedAsc.subList(cut, m)));
        if (clusters.size() <= 1 || clusters.size() > m / 2) {   // 无断裂或切过头：全并一簇退化按序均分
            clusters = new ArrayList<List<String[]>>();
            clusters.add(rankedAsc);
        }
        // 贪心最大 gap 切点火批：反复在最大段内部相邻维度差最大处下刀，直到全段 ≤ batchSize
        List<List<String[]>> segs = new ArrayList<List<String[]>>();
        for (List<String[]> c : clusters) segs.add(new ArrayList<String[]>(c));
        boolean changed = true;
        while (changed) {
            changed = false;
            int bigIdx = -1, bigSize = 0;
            for (int i = 0; i < segs.size(); i++) {
                if (segs.get(i).size() > batchSize && segs.get(i).size() > bigSize) { bigIdx = i; bigSize = segs.get(i).size(); }
            }
            if (bigIdx < 0) break;
            List<String[]> seg = segs.remove(bigIdx);
            int at = 1;
            double bestGap = -1;
            for (int j = 1; j < seg.size(); j++) {
                double g = t.tree.dimOf(seg.get(j)[0]) - t.tree.dimOf(seg.get(j - 1)[0]);
                if (g > bestGap) { bestGap = g; at = j; }
            }
            segs.add(bigIdx, new ArrayList<String[]>(seg.subList(0, at)));
            segs.add(bigIdx + 1, new ArrayList<String[]>(seg.subList(at, seg.size())));
            changed = true;
        }
        return segs;
    }

    /** 单元素段并入维度最近的邻段（合并后 ≤ batchSize 才并），失败丢弃（节点留层，粒度孤点不点火）。 */
    private static void tidyByDim(Table t, List<List<String[]>> segs, int batchSize) {
        for (int i = segs.size() - 1; i >= 0; i--) {
            if (segs.get(i).size() != 1) continue;
            String[] solo = segs.get(i).get(0);
            double d = t.tree.dimOf(solo[0]);
            int tgt = -1;
            double bestDist = Double.MAX_VALUE;
            for (int j = 0; j < segs.size(); j++) {
                if (j == i || segs.get(j).size() + 1 > batchSize) continue;
                List<String[]> cand = segs.get(j);
                double mid = t.tree.dimOf(cand.get(cand.size() / 2)[0]);
                if (Math.abs(mid - d) < bestDist) { bestDist = Math.abs(mid - d); tgt = j; }
            }
            if (tgt >= 0) {
                segs.get(tgt).add(solo);
                segs.remove(i);
            } else {
                segs.remove(i);   // 并不进去：粒度孤点不点火，留层等收编/后续轮次
            }
        }
    }

    /** 组内名字串接（trace 展示用）：如「情感偏好/生理特征/职业身份」。 */
    private static String joinNames(List<String[]> group) {
        StringBuilder sb = new StringBuilder();
        for (String[] g : group) {
            if (sb.length() > 0) sb.append("/");
            sb.append(g[0]);
        }
        return sb.toString();
    }

    /** contain 验收拒绝原因（trace 展示+修订 why 用）：只列未过线子分支的 P 值——已过线者混入会误导修订
     *  （如 trace-000029 实测 0.967 < 0.85 的假矛盾）。 */
    private static String rejectWhy(Map<String, Double> contains, List<String[]> children, double gate) {
        StringBuilder sb = new StringBuilder("包含验收未过");
        for (String[] c : children) {
            Double p = contains.get(c[0]);
            if (p != null && p >= gate) continue;   // 已过线成员不进未过清单
            sb.append(" · ").append(c[0]).append("(P=").append(p == null ? "无判分" : p).append(" < ").append(gate).append(")");
        }
        return sb.toString();
    }

    /** 降维 contain 验收（noul 判定，与 add 判定同写法同标准）：父判据做 state，每个子一道父⊇子包含题，
     *  P(yes) ≥ gate 者进过线名单（分流单子过线即挂；抽父按批验收过线者挂入新父）。contains 回带每子
     *  包含分（trace 展示用）；dims 回带同请求随批维度题期望分（key=dim，用户拍板：dim 不单独发题；
     *  传 null 丢弃）；验收题缺席时返回空名单。 */
    private static List<String[]> reduceAcceptCheck(Table t, String parentAdd, List<String[]> children,
                                                    double containGate, Map<String, Double> contains,
                                                    Map<String, Double> dims)
            throws IOException {
        List<String[]> passed = new ArrayList<String[]>();
        Map<String, Double> acc = t.tree.reductionAccept(parentAdd, children);
        if (acc.isEmpty()) return passed;
        if (dims != null && acc.containsKey("dim")) dims.put("dim", acc.get("dim"));
        for (String[] c : children) {
            contains.put(c[0], acc.get(c[0]));
            Double p = acc.get(c[0]);
            if (p != null && p >= containGate) passed.add(c);
        }
        return passed;
    }

    /** 降维编排 trace（act.reduce）：节点/验收分/结果一览，viz 徽标 🌀。 */
    private static void traceDim(Table t, String parent, String nodeName, String otherName,
                                 Map<String, Double> contains,
                                 String result, String why, int inTok, int outTok, long latMs) {
        Map<String, Object> d = new LinkedHashMap<String, Object>();
        d.put("parent", parent);
        if (nodeName != null) d.put("node", nodeName);
        if (otherName != null) d.put("father", otherName);
        if (contains != null) d.put("contains", contains);
        d.put("result", result);
        if (why != null) d.put("why", why);
        String msg;
        if ("no-template".equals(result)) msg = "降维中止 · " + why;
        else if ("routed".equals(result)) msg = "分流通过 · 「" + nodeName + "」并入已有父「" + otherName + "」";
        else if ("route-rejected".equals(result)) msg = "分流验收未过 · 「" + nodeName + "」→「" + otherName + "」：" + (why == null ? "" : why);
        else if ("spawned".equals(result)) msg = "抽父通过 · 「" + nodeName + "」挂入新父「" + otherName + "」：" + (why == null ? "" : why);
        else if ("swept".equals(result)) msg = "顺带收编 · 「" + nodeName + "」并入已有父「" + otherName + "」：" + (why == null ? "" : why);
        else if ("spawn-rejected".equals(result)) msg = "抽父验收未过 · 「" + nodeName + "」：" + (why == null ? "" : why);
        else if ("fix-round".equals(result)) msg = "判据自修正 · 「" + nodeName + "」：" + (why == null ? "" : why);
        else if ("skip".equals(result)) msg = "跳过 · 「" + nodeName + "」：" + (why == null ? "" : why);
        else msg = "降维事件 · " + result;
        Trace.record(t.id, "act.reduce", msg, d, null, null, inTok, outTok, latMs);
    }

    /**
     * 新分支创建打分钩子（DESIGN-dim-matrix-cluster §4）：四个来源（手工加分支/生长/延伸/降维抽父）
     * 统一走此钩子——新分支与同层其他有判据节点两两打分入阵（一次请求全量打包，期望分 原值直接入阵）。
     * 候选漏斗：同层其他有判据节点 → 旧对已评跳过（上三角增量）→ 近邻上限保险丝（候选超 m 取维度
     * 最近 m 个；维度预筛已废除——粒度差大不代表不相关，窄范围新分支曾被窗隔离致 0 对入阵）。
     * 打分失败/开关关闭记 act.matrix-skip 后跳过（矩阵是分簇增强信号，失败退纯维度兜底不阻断业务）。
     * 调用方与树操作同请求线程串行，矩阵写不加锁（与生长/延伸钩子同语境）。
     */
    private static void scoreNewBranch(Table t, SemQuestTree.SemNode parentObj, SemQuestTree.SemNode newNodeObj) {
        String parent = parentObj == null ? null : parentObj.name;
        String newName = newNodeObj == null ? null : newNodeObj.name;
        if (!t.tree.dimMatrixOn() || !t.tree.dimPairReady()) {
            Map<String, Object> gd = new LinkedHashMap<String, Object>();
            gd.put("node", newName);
            gd.put("dimMatrixOn", Boolean.valueOf(t.tree.dimMatrixOn()));
            gd.put("dimPairReady", Boolean.valueOf(t.tree.dimPairReady()));
            Trace.record(t.id, "act.matrix-skip", "矩阵打分跳过 · 「" + newName + "」开关/模板未就位", gd, null, null, 0, 0, 0);
            return;
        }
        try {
            List<String[]> cands = new ArrayList<String[]>();
            double wd = t.tree.dimOf(newNodeObj);
            for (String[] n : t.tree.branchView(parentObj)) {
                if (n[0].equals(newName)) continue;
                if (n[1] == null || n[1].trim().isEmpty()) continue;   // 无判据节点无从对谈
                if (t.tree.pairOf(parentObj, newName, n[0]) != null) continue;   // 旧对已评：上三角增量
                cands.add(n);
            }
            if (cands.isEmpty()) {
                Map<String, Object> sd = new LinkedHashMap<String, Object>();
                sd.put("node", newName);
                sd.put("reason", "同层无候选（旧对已评/无判据节点）；维度预筛已废除");
                sd.put("newDim", Double.valueOf(wd));
                Trace.record(t.id, "act.matrix-skip", "矩阵打分跳过 · 「" + newName + "」无候选", sd, null, null, 0, 0, 0);
                return;
            }
            int mp = t.tree.dimMatrixMaxPairs();
            if (mp > 0 && cands.size() > mp) {   // 保险丝：超上限取维度最近的 m 个（维度未评排最后）
                final double wdF = wd;
                final Table tf = t;
                Collections.sort(cands, new Comparator<String[]>() {
                    public int compare(String[] a, String[] b) {
                        double da = wdF > 0 && tf.tree.dimOf(a[0]) > 0 ? Math.abs(wdF - tf.tree.dimOf(a[0])) : Double.MAX_VALUE;
                        double db = wdF > 0 && tf.tree.dimOf(b[0]) > 0 ? Math.abs(wdF - tf.tree.dimOf(b[0])) : Double.MAX_VALUE;
                        return Double.compare(da, db);
                    }
                });
                cands = new ArrayList<String[]>(cands.subList(0, mp));
            }
            int wrote = t.tree.scoreMatrixPairs(parentObj, newNodeObj, cands);
            if (wrote > 0) {
                persistMatrix(t);
                Map<String, Object> d = new LinkedHashMap<String, Object>();
                d.put("parent", parent);
                d.put("node", newName);
                d.put("pairs", wrote);
                d.put("candidates", cands.size());
                Trace.record(t.id, "act.matrix", "矩阵打分 · 「" + newName + "」与同层 " + wrote + " 对入阵", d, null, null, 0, 0, 0);
            }
        } catch (Exception e) {
            Map<String, Object> ed = new LinkedHashMap<String, Object>();
            ed.put("node", newName);
            ed.put("reason", String.valueOf(e.getMessage()));
            Trace.record(t.id, "act.matrix-skip", "矩阵打分跳过 · 「" + newName + "」异常", ed, null, null, 0, 0, 0);
            System.out.println("[矩阵] 打分跳过（" + parent + " ← " + newName + "）: " + e.getMessage());
        }
    }

    /** 名字清单（String[] 组 → 名列，自修正/挂入名单共用）。 */
    private static List<String> namesOf(List<String[]> group) {
        List<String> out = new ArrayList<String>();
        for (String[] c : group) out.add(c[0]);
        return out;
    }

    /** 父节点属性解释（生长语境包 {parentAdd}；无此节点/ROOT/未配置回 ""——生成模板按根层措辞）。 */
    private static String parentAddOf(Table t, SemQuestTree.SemNode parentObj) {
        String add = t.tree.nodeAdd(parentObj);
        return add == null ? "" : add.trim();
    }

    /** 高分落选信号采集：断路层最后一步判定 probs 里 P ∈ [nearMiss.gate, addGate) 的分支 → 「名字（P=x）：属性解释」行。 */
    private static List<String> collectNearMisses(Table t, SemQuestTree.AddReport rep,
                                                  String parent, Config cfg) {
        double gateLo = cfg.getDouble("growth.nearMiss.gate", 0.3);
        double gateHi = t.tree.addGate();
        SemQuestTree.Step last = null;
        for (SemQuestTree.Step s : rep.steps) {
            if (parent.equals(s.node)) last = s;
        }
        List<String[]> siblings = t.tree.branchView(parent);
        List<String> out = new ArrayList<String>();
        if (last == null || siblings == null) return out;
        List<Map.Entry<String, Double>> scored = new ArrayList<Map.Entry<String, Double>>(last.probs.entrySet());
        Collections.sort(scored, new Comparator<Map.Entry<String, Double>>() {
            public int compare(Map.Entry<String, Double> a, Map.Entry<String, Double> b) {
                return Double.compare(b.getValue(), a.getValue());
            }
        });
        int cap = 4;   // 取 top 4：语境包足够，又不撑提示词
        for (Map.Entry<String, Double> e : scored) {
            if (out.size() >= cap) break;
            double p = e.getValue();
            if (!(p >= gateLo && p < gateHi)) continue;
            String crit = "";
            for (String[] s : siblings) {
                if (s[0].equals(e.getKey())) { crit = s[1]; break; }
            }
            out.add(e.getKey() + "（P=" + String.format("%.2f", p) + "）：" + crit);
        }
        return out;
    }

    /** 维度递进未过的日志备注（回滚明细由调用方并入 rolledBack；仅留轨迹可见的调试输出）。 */
    private static void growthStepDimNote(String name, double child, double parent) {
        System.out.println("[生长] 维度递进未过: " + name + " dim=" + child + " ≤ 父 dim=" + parent + " → 回滚");
    }

    /** 维度递进验收开关（growth.dimGate，默认开）；mock 链路六档题全低 P→维度分 0→父未评放行，无需关。 */
    private static boolean dimGateOn(Config cfg) {
        return !"false".equalsIgnoreCase(cfg.get("growth.dimGate", "true"));
    }

    /** growthStep 组装进 out（聚合列表：一条内容可按主语多组生长，每组一条；branches=验收保留的新枝明细；
     *  failedBranches=已回滚的分支名；failed=放弃原因）。 */
    private static void growthStep(Map<String, Object> out, String parent,
                                   int inTok, int outTok, long ms, int keptCount,
                                   List<Object> kept, List<Object> failedBranches, String failed) {
        LinkedHashMap<String, Object> gs = new LinkedHashMap<String, Object>();
        gs.put("parent", parent);
        gs.put("genTokens", inTok + outTok);
        gs.put("genInTokens", inTok);
        gs.put("genOutTokens", outTok);
        gs.put("genMs", ms);
        gs.put("kept", keptCount);
        if (kept != null) gs.put("branches", kept);
        if (failedBranches != null) gs.put("failedBranches", failedBranches);
        if (failed != null) gs.put("failed", failed);
        List<Object> l = out.get("growthStep") instanceof List
                ? new ArrayList<Object>((List<?>) out.get("growthStep")) : new ArrayList<Object>();
        l.add(gs);   // 聚合列表：前端按数组渲染（多主语命中时各组生长各一张卡片）
        out.put("growthStep", l);
    }

    // ── 节点延伸（深度生长）：水位/手动双触发，后台单工串行闭环，不阻塞 add/quest ──

    /** 延伸开关有效值：生长总开关与 growth.extend（默认 true）都开才生效。 */
    private static boolean extendOnOf(Config cfg, GrowthState gstate) {
        return growthEnabledOf(cfg, gstate) && "true".equalsIgnoreCase(cfg.get("growth.extend", "true"));
    }

    /** 延伸生成器：mock 判定链路走 MockGenerator（零 token）；真实链路 openrouter chat——
     *  growth.extend.prompt 键指向的提示词文件构造时读取（缺失/空白即抛错，由 extendTask 记入任务状态）；缺凭据回 null。
     *  traceTag 传表 id：延伸生成的 llm.gen 动作流事件归属该表（viz 🔎 按表过滤）。 */
    private static CriterionGenerator buildExtendGenerator(Config cfg, SwitchableBackend backend, GrowthState gstate, Table t) {
        if ("mock".equals(backend.name())) return new CriterionGenerator.MockGenerator();
        String apiKey = cfg.get("openrouter.apikey", null);
        if (apiKey == null || apiKey.trim().isEmpty()) return null;
        return new CriterionGenerator.OpenRouterGenerator(
                cfg.get("growth.url", "https://openrouter.ai/api/v1/chat/completions"),
                growthModelOf(cfg, gstate),
                apiKey, cfg.getInt("timeoutMs", 30000), cfg.get("growth.prompt", null),
                cfg.getInt("growth.maxTokens", 0), cfg.get("growth.thinking", null),
                cfg.get("growth.extend.prompt", null),
                t.id, cfg.get("prompt.dim.reduce", null), cfg.get("prompt.dim.fix", null),
                cfg.get("prompt.subject.profile", null), cfg.get("growth.subject.rules", null),
                cfg.getInt("subject.profile.maxChars", 500));
    }

    /** 延伸水位：growth.splitAt × growth.splitFactor（默认 255×0.7=178），≤0 视为关闭水位触发。 */
    private static int extendWatermark(Config cfg) {
        return (int) Math.round(cfg.getInt("growth.splitAt", 255) * cfg.getDouble("growth.splitFactor", 0.7));
    }

    /** doc 过滤组配置读取并应用到树（代码默认关；另须 prompt.docfilter.criterion 模板就位才实际过滤）。返回是否发生变化。 */
    private static boolean applyDocFilter(Config cfg, SemQuestTree tree) {
        boolean on = "true".equalsIgnoreCase(cfg.get("docFilter", "false"));
        return tree.setDocFilter(on,
                cfg.getInt("docFilter.batch", 20),
                cfg.getDouble("docFilterGate", 0.6),
                cfg.getInt("docFilter.maxLen", 200),
                cfg.getInt("docFilter.maxDocs", 100));
    }

    /** 类目意图截断组配置读取并应用到树（代码默认关；另须 prompt.quest.catscope 模板就位才实际生效）。返回是否发生变化。 */
    private static boolean applyCatScope(Config cfg, SemQuestTree tree) {
        boolean on = "true".equalsIgnoreCase(cfg.get("questCatScope", "false"));
        return tree.setQuestCatScope(on,
                cfg.getDouble("questCatGate", 0.85),
                cfg.getInt("questCatScope.maxDocs", 200));
    }

    /** 降维组配置热载应用（on/父⊇子验收门/父维度验收开关/抽父批次；仅影响 add 侧编排，不清查询缓存）。 */
    private static void applyDimReduce(Config cfg, SemQuestTree tree) {
        boolean on = "true".equalsIgnoreCase(cfg.get("dimReduce", "false"));
        tree.setDimReduce(on,
                cfg.getDouble("dimContainGate", 0.8),
                "true".equalsIgnoreCase(cfg.get("dimCheck", "true")),
                cfg.getInt("dimReduceBatch", 3));
        tree.setDimSweep("true".equalsIgnoreCase(cfg.get("dimSweep", "false")));   // 顺带收编（键此前无读取点恒关，补齐——dimSweep=true 意图生效）
    }

    /** 相关度矩阵组配置热载应用（on/近邻上限保险丝；维度预筛窗口已废除；分簇资格线=层内截尾均值
     *  统计量现算，不落配置。另须 prompt.dim.pair 模板就位才实际打分，矩阵文件随打分/失效钩子落盘）。 */
    private static void applyDimMatrix(Config cfg, SemQuestTree tree) {
        tree.setDimMatrix(
                "true".equalsIgnoreCase(cfg.get("dimMatrix", "false")),
                cfg.getInt("dimMatrixMaxPairs", 0));
    }

    /** 主语系统组配置热载应用（on/前置与归属门/画像增量批次/撞阈值融合门/画像扫描窗口上限；
     *  另须 prompt.subject.{pre,criterion,profile,sim} 模板就位才实际判定，模板未配置时静默禁用）。 */
    private static void applySubject(Config cfg, SemQuestTree tree) {
        tree.setSubject(
                "true".equalsIgnoreCase(cfg.get("subject.on", "false")),
                cfg.getDouble("subject.gate", 0.5),
                cfg.getInt("subject.profile.batch", 32),
                cfg.getDouble("subject.simGate", 0.85),
                cfg.getInt("subject.maxDocs", 64));
        tree.setQuestSubjectGate(cfg.getDouble("quest.subjectGate", 0.6));   // quest 主语探测独立门控（宽语义「可能有关系」）
    }

    /** 树级运行时配置统一重铺（检索缓存容量/双门控/choice 门/docFilter/catScope/dimReduce/dimMatrix/主语组）：
     *  启动载表/新建表/回退重建/重播重建四处共用——回退与重播从快照重建全新树，而快照只存
     *  schema/docs/subjects/subjectMatrix/edits/matrix 不含这些运行时配置，漏铺则 docFilter/catScope/门控等机制静默失效
     *  （trace-000029 教训：回退后 quest 丢 doc 过滤与类目收编，无 __cat 双题）。表级 PUT 单独改过的
     *  gate 会被回退重置为全局基线（快照不含表级覆盖，可接受）。 */
    private static void applyTreeRuntime(Config cfg, SemQuestTree tree) {
        tree.setQuestCacheCap(Math.max(0, cfg.getInt("questCacheSize", 256)));
        if (!tree.choiceMode()) {
            tree.setAddGate(cfg.getDouble("addGate", cfg.getDouble("noulGate", 0.5)));
            tree.setQuestGate(cfg.getDouble("questGate", 0.3));
        }
        tree.setChoiceGate(cfg.getDouble("choiceGate", 0.6));
        applyDocFilter(cfg, tree);
        applyCatScope(cfg, tree);
        applyDimReduce(cfg, tree);
        applyDimMatrix(cfg, tree);
        applySubject(cfg, tree);
    }

    /**
     * 主语归属判定（只读，DESIGN-subject-node §4 ①②）：前置题 → 过线 → 主语表全表归属题。
     * 主语系统关闭或模板未配置返回 null；判定调用失败记动作流事件后返回 null——归属失败不阻塞
     * 落位（本条 doc 照常入库，无主语归属，失败路径按 §8.5 留痕）。
     */
    private static SemQuestTree.SubjectAssign subjectAssignOf(Table t, String content, String docId) {
        if (!t.tree.subjectOn()) return null;
        SemQuestTree.SubjectAssign assign;
        try {
            assign = t.tree.assignSubjects(content);   // 树内串行：subject-pre → 过线 → subject-assign @ SUBJECTS
        } catch (IOException e) {
            Map<String, Object> d = new LinkedHashMap<String, Object>();
            d.put("docId", docId);
            d.put("error", String.valueOf(e.getMessage()));
            Trace.record(t.id, "act.subject-assign", "主语归属判定失败 · " + docId, d, null, null, 0, 0, 0);
            return null;
        }
        // 判定即记事件（动作流时序 = 真实请求时序：subject-pre → subject-assign → add → …；
        // 提交在生长后解耦，见 commitSubjectAssign §8.4）
        Map<String, Object> pd = new LinkedHashMap<String, Object>();
        pd.put("docId", docId);
        pd.put("preProb", assign.preProb);
        pd.put("hasSubject", assign.hasSubject);
        Trace.record(t.id, "act.subject-pre",
                assign.hasSubject ? "主语前置过线 · " + docId : "无主体泛泛陈述 · " + docId, pd, null, null, 0, 0, 0);
        if (assign.hasSubject) {
            Map<String, Object> ad = new LinkedHashMap<String, Object>();
            ad.put("docId", docId);
            ad.put("hits", assign.hits);
            if (!assign.probs.isEmpty()) ad.put("probs", assign.probs);
            Trace.record(t.id, "act.subject-assign",
                    assign.hits.isEmpty() ? "归属判定无命中 · " + docId : "归属 → " + String.join("、", assign.hits),
                    ad, null, null, 0, 0, 0);
        }
        return assign;
    }

    /**
     * 主语归属延迟提交（§8.4）：落位与判据生成（growOnFallback）都成功后才写 doc.subjects 与
     * 主语表 docIds——归属结果在 growOnFallback 前用入库前主语表判定（pre/assign 事件已在判定时
     * 记入动作流），期间主语表可能被新生成判据改动，提交值始终以判定时的 hits 为准。响应体带
     * subjects 名列表（无命中/前置不过线为 null）。命中后接画像增量窗口检查（§5）与相似度
     * 扫描融合（§6）。
     */
    private static void commitSubjectAssign(Table t, String docId, SemQuestTree.AddReport rep, SemQuestTree.SubjectAssign assign,
                                            LinkedHashMap<String, Object> out,
                                            Config cfg, SwitchableBackend backend, GrowthState gstate) {
        if (assign == null) return;
        SemQuestTree.Doc doc = t.tree.docOf(docId);
        if (doc == null) return;
        doc.subjects = assign.hits.isEmpty() ? null : new ArrayList<String>(assign.hits);
        if (!assign.hits.isEmpty()) {
            if (rep != null && rep.leafNodes != null && !rep.leafNodes.isEmpty()) {
                for (SemQuestTree.SemNode lo : rep.leafNodes) t.tree.attachSubjectLeaf(lo, assign.hits);   // 对象版补指针：同名叶不再按名先序补错对象
            } else {
                t.tree.attachSubjectLeafIds(docId, assign.hits);   // 防御：报告缺失退按 doc 落位叶 id 反查叶对象
            }
            t.tree.attachSubjectDocs(docId, assign.hits);   // 主语表 docIds 挂载（§5 画像窗口 / §7 纵向水位数据源）
            subjectProfileCheck(t, cfg, backend, gstate, assign.hits);   // §5/§6 画像增量与融合
            for (String name : assign.hits) subjectExtendCheck(t, cfg, backend, gstate, name);   // §7 纵向生长水位
        }
        if (out != null) out.put("subjects", doc.subjects);
    }

    /**
     * 主语纵向生长水位检查（§7）：主语 docs 存量 &gt; subject.maxDocs → 找判据树中 subject 指针
     * 指向该主语的首个判据节点，复用 extendCore 水位链同步执行（携带主语画像作生成上下文增强）。
     * 无指针节点跳过（判据生成自然建指针后下次触发）；延伸 running 中幂等跳过。
     */
    private static void subjectExtendCheck(Table t, Config cfg, SwitchableBackend backend,
                                           GrowthState gstate, String name) {
        int docs = t.tree.subjectDocCount(name);
        if (docs <= t.tree.subjectMaxDocs()) return;
        List<String> nodes = t.tree.subjectNodeNames(name);
        if (nodes.isEmpty()) return;   // 判据树尚无该主语承载节点：判据生成自然建指针后下次触发
        String node = nodes.get(0);
        if (!resetExtendStatus(t, node)) return;   // 已有延伸在跑：本条留给下次
        Map<String, Object> d = new LinkedHashMap<String, Object>();
        d.put("subject", name);
        d.put("docs", docs);
        d.put("maxDocs", t.tree.subjectMaxDocs());
        d.put("node", node);
        Trace.record(t.id, "act.subject-node",
                "主语存量超限 → 纵向生长 · " + name + "（" + docs + " doc @ 判据节点 " + node + "）",
                d, null, null, 0, 0, 0);
        extendCore(t, t.tree.nodeOf(node), node, false, cfg, backend, gstate, t.extend);
    }

    /** 主语画像生成器（§5/§6）：mock 判定链路配 MockGenerator；真实链路 openrouter chat（同 grow 生成器，
     *  画像模板 prompt.subject.profile 未配置时 generateProfile 抛 IllegalStateException 由调用方捕获）。 */
    private static CriterionGenerator subjectGeneratorOf(Config cfg, SwitchableBackend backend, GrowthState gstate, Table t) {
        if ("mock".equals(backend.name())) return new CriterionGenerator.MockGenerator();
        String apiKey = cfg.get("openrouter.apikey", null);
        if (apiKey == null || apiKey.trim().isEmpty()) return null;
        return new CriterionGenerator.OpenRouterGenerator(
                cfg.get("growth.url", "https://openrouter.ai/api/v1/chat/completions"),
                growthModelOf(cfg, gstate),
                apiKey, cfg.getInt("timeoutMs", 30000), cfg.get("growth.prompt", null),
                cfg.getInt("growth.maxTokens", 0), cfg.get("growth.thinking", null),
                cfg.get("growth.extend.prompt", null),
                t.id, cfg.get("prompt.dim.reduce", null), cfg.get("prompt.dim.fix", null),
                cfg.get("prompt.subject.profile", null), cfg.get("growth.subject.rules", null),
                cfg.getInt("subject.profile.maxChars", 500));
    }

    /** 画像字数护栏：超出 subject.profile.maxChars（默认 500）按句末标点截断——提示词已约束概述风格与上限，护栏防 LLM 超标。 */
    private static String clampProfile(String profile, Config cfg) {
        if (profile == null) return null;
        int max = cfg.getInt("subject.profile.maxChars", 500);
        if (profile.length() <= max) return profile;
        String head = profile.substring(0, max);
        int cut = -1;
        for (int i = head.length() - 1; i >= 0; i--) {
            char ch = head.charAt(i);
            if (ch == '。' || ch == '！' || ch == '？' || ch == '\n' || ch == '；') { cut = i + 1; break; }
        }
        return cut > 0 ? head.substring(0, cut) : head;
    }

    /**
     * 主语画像增量窗口检查（§5）：任一命中主语 pending（seq &gt; lastProfileSeq）达到当前存量对应步长
     * （慢启动门控：存量≤10 步长 1，之后倍增封顶 subject.profile.batch）→ 构造画像生成器融合出新画像写回
     * （lastProfileSeq 同步推进），随后触发相似度扫描与融合（§6）。
     * 生成失败保持旧画像与旧游标留待下次窗口（§8.2 #4 原子性），trace 留痕；缺凭据静默禁用。
     */
    private static void subjectProfileCheck(Table t, Config cfg, SwitchableBackend backend,
                                            GrowthState gstate, List<String> hits) {
        List<String> due = new ArrayList<String>();
        for (String name : hits) {
            if (t.tree.subjectProfileDue(name)) due.add(name);   // §5 慢启动门控：存量≤10步长1，之后倍增到封顶
        }
        if (due.isEmpty()) return;
        CriterionGenerator gen = subjectGeneratorOf(cfg, backend, gstate, t);
        if (gen == null) return;
        for (String name : due) {
            List<String> pending = t.tree.pendingSubjectDocs(name);
            try {
                String profile = clampProfile(gen.generateProfile(name, t.tree.subjectProfileOf(name), pending), cfg);
                if (profile == null || profile.trim().isEmpty()) throw new IllegalStateException("画像生成为空");
                t.tree.applySubjectProfile(name, profile);
                Map<String, Object> d = new LinkedHashMap<String, Object>();
                d.put("subject", name);
                d.put("consumed", pending.size());
                d.put("profile", profile);
                Trace.record(t.id, "act.subject-profile",
                        "画像增量 · " + name + "（+" + pending.size() + " doc）", d, null, null, 0, 0, 0);
                subjectSimAndMerge(t, gen, name, cfg);
            } catch (Exception e) {
                Map<String, Object> d = new LinkedHashMap<String, Object>();
                d.put("subject", name);
                d.put("error", String.valueOf(e.getMessage()));
                Trace.record(t.id, "act.subject-profile",
                        "画像增量失败 · " + name + "（旧画像保持，留待下次窗口）", d, null, null, 0, 0, 0);
            }
        }
    }

    /**
     * 新建主语首次画像抽取（§5 慢启动起点）：判据生成建主语时以样本内容为首条语料立即抽一次——
     * 触发 doc 在归属判定时主语表还不存在（归属无命中挂不上 docIds），不在此首抽则慢启动门控
     * 永远等不到第一次。生成失败保持空画像，留待后续归属命中触发窗口重试（§8.2 #4 口径）。
     */
    private static void subjectFirstProfile(Table t, CriterionGenerator gen, String name, List<String> samples, Config cfg) {
        if (gen == null || samples == null || samples.isEmpty()) return;
        try {
            String profile = clampProfile(gen.generateProfile(name, "", samples), cfg);
            if (profile == null || profile.trim().isEmpty()) throw new IllegalStateException("画像生成为空");
            t.tree.applySubjectProfile(name, profile);
            Map<String, Object> d = new LinkedHashMap<String, Object>();
            d.put("subject", name);
            d.put("consumed", samples.size());
            d.put("profile", profile);
            Trace.record(t.id, "act.subject-profile",
                    "首抽画像 · " + name + "（新建主语，" + samples.size() + " 条样本）", d, null, null, 0, 0, 0);
            subjectSimAndMerge(t, gen, name, cfg);
        } catch (Exception e) {
            Map<String, Object> d = new LinkedHashMap<String, Object>();
            d.put("subject", name);
            d.put("error", String.valueOf(e.getMessage()));
            Trace.record(t.id, "act.subject-profile",
                    "首抽画像失败 · " + name + "（保持空画像，留待下次窗口）", d, null, null, 0, 0, 0);
        }
    }

    /**
     * 相似度扫描与融合（§6）：画像更新后对本主语对其余主语出 sim 题更新矩阵行，撞线（≥ subject.simGate）
     * 名单经连通分量展开（间接撞线成员并入）后 &gt;1 组 → 组内多画像一次性融合生成新画像，树侧
     * mergeSubjects 六步融合。融合在当前变更会话快照保护下（§8.3）；生成失败跳过融合（矩阵行已更新，下次窗口重试）。
     */
    private static void subjectSimAndMerge(Table t, CriterionGenerator gen, String name, Config cfg) {
        List<String> hitNames;
        try {
            hitNames = t.tree.subjectSimScan(name);
        } catch (IOException e) {
            Map<String, Object> d = new LinkedHashMap<String, Object>();
            d.put("subject", name);
            d.put("error", String.valueOf(e.getMessage()));
            Trace.record(t.id, "act.subject-sim", "相似度扫描失败 · " + name, d, null, null, 0, 0, 0);
            return;
        }
        Map<String, Object> sd = new LinkedHashMap<String, Object>();
        sd.put("subject", name);
        sd.put("hits", hitNames);
        Trace.record(t.id, "act.subject-sim",
                hitNames.isEmpty() ? "相似度扫描 · 无撞线" : "相似度撞线 · " + String.join("、", hitNames),
                sd, null, null, 0, 0, 0);
        if (hitNames.isEmpty()) return;
        List<String> comp = t.tree.subjectExpandComponent(hitNames);
        if (!comp.contains(name)) comp.add(name);
        if (comp.size() < 2) return;
        try {
            StringBuilder pb = new StringBuilder();   // 组内画像逐行列举作为「当前画像」输入（docs 空）
            for (String s : comp) pb.append("- ").append(s).append("：").append(t.tree.subjectProfileOf(s)).append('\n');
            String merged = clampProfile(gen.generateProfile(name, pb.toString(), new ArrayList<String>()), cfg);
            if (merged == null || merged.trim().isEmpty()) throw new IllegalStateException("融合画像生成为空");
            Map<String, Object> rep = t.tree.mergeSubjects(comp, merged);
            // grown 记录的 subject 字段同步正名迁移：否则重启回放 setNodeSubject 会把融合前的指针写回（分区错位）
            Object keepName = rep.get("keep");
            if (keepName instanceof String) {
                for (Map<String, Object> rec : t.grown) {
                    Object su = rec.get("subject");
                    if (su instanceof String && comp.contains(su) && !su.equals(keepName)) rec.put("subject", keepName);
                }
            }
            persistTable(t);   // 融合改动（主语表/树指针/别名/grown）立即落盘，防中途异常丢失
            Map<String, Object> d = new LinkedHashMap<String, Object>(rep);
            d.put("trigger", name);
            Trace.record(t.id, "act.subject-merge",
                    "主语融合 → " + rep.get("keep") + "（并入 " + rep.get("merged")
                            + "；迁移 doc " + rep.get("movedDocs") + "、判据节点 " + rep.get("movedNodes") + "）",
                    d, null, null, 0, 0, 0);
        } catch (Exception e) {
            Map<String, Object> d = new LinkedHashMap<String, Object>();
            d.put("subject", name);
            d.put("component", comp);
            d.put("error", String.valueOf(e.getMessage()));
            Trace.record(t.id, "act.subject-merge", "主语融合失败 · " + name + "（矩阵行已更新，下次窗口重试）", d, null, null, 0, 0, 0);
        }
    }

    /** 回退快照栈容量：只保最近 10 次变更会话的可回退点（栈同步落盘，重启不丢）。 */
    private static final int ROLLBACK_SNAP_CAP = 10;

    /**
     * 回退快照压栈（表锁内调用）：变更会话（add/addBatch/手动延伸）beginSession 后、任何变更前调用——
     * 快照 = persistTable 同款全量结构（schema+docs+grown+edits+matrix）的 JSON；追踪关闭时 seq 以 -1 占位
     * （viz 无会话列表不显按钮，API 仍可按栈顶回退）。栈满淘汰最旧。
     */
    private static void pushRollbackSnapshot(Table t, long seq) {
        synchronized (t) {
            LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("schema", t.tree.schemaMap());
            m.put("docs", t.tree.docsSnapshot());
            m.put("grown", t.grown);
            m.put("edits", t.edits);
            m.put("matrix", t.tree.matrixJson());   // 矩阵随快照：回退=完整回到上一状态，相关度不丢
            m.put("subjects", t.tree.subjectsSnapshot());   // 主语表随快照（§8.3）：回退完整恢复
            m.put("subjectMatrix", t.tree.subjectMatrixJson());   // 主语相关度矩阵随快照（§8.3）
            t.rollbackSnaps.addLast(new RollbackSnap(seq, Json.write(m)));
            while (t.rollbackSnaps.size() > ROLLBACK_SNAP_CAP) t.rollbackSnaps.pollFirst();
            try {
                persistRollbackSnaps(t);
            } catch (IOException e) {
                // 落盘失败不回滚压栈：快照仍在内存栈里，本次会话照常可退，只是重启后丢失
                System.out.println("[回退快照] 表「" + t.name + "」落盘失败: " + e.getMessage());
            }
        }
    }

    /**
     * 快照栈整栈落盘（表锁内调用）：tables/&lt;id&gt;.json.snaps（后缀避开 *.json 表扫描 glob），
     * 压入/弹出后同步重写——回退能力与进程生命周期解耦，重启不丢回退点。
     */
    private static void persistRollbackSnaps(Table t) throws IOException {
        List<Map<String, Object>> arr = new ArrayList<Map<String, Object>>();
        for (RollbackSnap s : t.rollbackSnaps) {   // 迭代序=最旧→最新（与压栈顺序一致）
            Map<String, Object> o = new LinkedHashMap<String, Object>();
            o.put("seq", s.seq);
            o.put("json", Json.parseObject(s.json));   // 快照 json 原样嵌对象，避免二次转义膨胀
            arr.add(o);
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("snaps", arr);
        Files.write(Paths.get(t.file.toString() + ".snaps"), Json.write(out).getBytes(UTF8));
    }

    /** 启动回灌快照栈：文件缺失/坏损均静默跳过（快照丢了只是不能回退，不影响表可用）。 */
    private static void loadRollbackSnaps(Table t) {
        Path p = Paths.get(t.file.toString() + ".snaps");
        if (!Files.exists(p)) return;
        try {
            Map<String, Object> m = Json.parseObject(new String(Files.readAllBytes(p), UTF8));
            if (m.get("snaps") instanceof List) {
                for (Object o : (List<?>) m.get("snaps")) {
                    if (!(o instanceof Map)) continue;
                    Map<String, Object> e = (Map<String, Object>) o;
                    Object seq = e.get("seq"), js = e.get("json");
                    if (seq instanceof Number && js instanceof Map) {
                        t.rollbackSnaps.addLast(new RollbackSnap(((Number) seq).longValue(), Json.write(js)));
                    }
                }
            }
            if (!t.rollbackSnaps.isEmpty()) {
                System.out.println("[载入] 表「" + t.name + "」回灌 " + t.rollbackSnaps.size() + " 个回退快照");
            }
        } catch (Exception e) {
            System.out.println("[载入] 跳过坏快照文件 " + p.getFileName() + ": " + e.getMessage());
        }
    }

    /** 相关度矩阵落盘（tables/&lt;id&gt;.json.matrix，后缀避开 *.json 表扫描 glob）：全量重写，幂等无害。 */
    private static void persistMatrix(Table t) throws IOException {
        Files.write(Paths.get(t.file.toString() + ".matrix"), t.tree.matrixJson().getBytes(UTF8));
    }

    /** 启动回灌相关度矩阵：文件缺失/坏损均静默跳过（矩阵丢了退纯维度兜底，不影 响表可用）；
     *  旧口径键回灌时一次性迁移（loadMatrixJson 内），迁移后立即落盘一次。 */
    private static void loadMatrix(Table t) {
        Path p = Paths.get(t.file.toString() + ".matrix");
        if (!Files.exists(p)) return;
        try {
            if (t.tree.loadMatrixJson(new String(Files.readAllBytes(p), UTF8))) {
                try {
                    persistMatrix(t);   // 旧键已升格：立即落盘（下次启动不再重复迁移）
                } catch (Exception pe) {
                    System.out.println("[矩阵迁移] 落盘失败 " + p.getFileName() + ": " + pe.getMessage());
                }
            }
        } catch (Exception e) {
            System.out.println("[载入] 跳过坏矩阵文件 " + p.getFileName() + ": " + e.getMessage());
        }
    }

    /**
     * 水位触发（add/addBatch 落位后、表锁内同步执行）：落位叶（兜底叶则上溯其父节点）存量超过水位 →
     * 当场跑完延伸（多轮生成/验收/重判迁移直到存量收编完或撞终止），请求在延伸结束后才返回——一次 add
     * = 判定落位 + 纵向生长的完整动作流（trace 同会话），期间同表其他请求在表锁上排队，感知为一次行动。
     * 手动触发仍走 submitExtend 后台异步（进度条可视）。
     */
    private static void maybeExtendOnWatermark(Table t, SemQuestTree.AddReport rep,
                                               Config cfg, SwitchableBackend backend, GrowthState gstate) {
        if (!extendOnOf(cfg, gstate)) return;
        int watermark = extendWatermark(cfg);
        if (watermark <= 0) return;
        for (int li = 0; li < rep.leaves.size(); li++) {
            String leaf = rep.leaves.get(li);
            String target = leaf.endsWith(SemQuestTree.OTHER_SUFFIX)
                    ? leaf.substring(0, leaf.length() - SemQuestTree.OTHER_SUFFIX.length()) : leaf;
            SemQuestTree.SemNode targetObj;
            if (li < rep.leafNodes.size() && rep.leafNodes.get(li) != null) {
                targetObj = leaf.endsWith(SemQuestTree.OTHER_SUFFIX)
                        ? t.tree.parentNodeOf(rep.leafNodes.get(li)) : rep.leafNodes.get(li);   // 兜底叶上溯宿主；真实叶即目标
            } else {
                targetObj = t.tree.nodeOf(target);   // 防御：leafNodes 缺失退按名（同名歧义低概率接受）
            }
            if (targetObj != null && t.tree.extendDocCount(targetObj) > watermark) {
                if (!resetExtendStatus(t, target)) return;   // 已有延伸在跑：本条留给下一轮
                extendCore(t, targetObj, target, false, cfg, backend, gstate, t.extend);   // 表锁内同步执行（synchronized 可重入；画像由 extendCore 内部按节点主语指针取）
                return;   // 一次落位最多触发一个，其余超水位叶由下次落位再触发
            }
        }
    }

    /** 提交延伸任务（表锁内调用）：running 中幂等忽略；重置状态后交后台单工池。manual=手动触发（强制拆细，不受水位限制）。 */
    private static void submitExtend(Table t, String node, boolean manual, Config cfg, SwitchableBackend backend, GrowthState gstate) {
        submitExtend(t, t.tree.nodeOf(node), node, manual, cfg, backend, gstate);   // 按名防御入口：viz 手动走路径版对象入口
    }

    /** 对象版提交：同名合法后按名定位有歧义，延伸入口一律传对象引用。 */
    private static void submitExtend(Table t, SemQuestTree.SemNode nodeObj, String node, boolean manual, Config cfg, SwitchableBackend backend, GrowthState gstate) {
        if (nodeObj == null) return;   // 节点已不存在：幂等忽略（不动延伸状态）
        if (!resetExtendStatus(t, node)) return;
        EXTEND_POOL.execute(new Runnable() {
            public void run() {
                extendTask(t, nodeObj, node, cfg, backend, gstate);
            }
        });
    }

    /** 延伸状态重置（表锁内调用）：running 中不重置返回 false。 */
    private static boolean resetExtendStatus(Table t, String node) {
        Table.ExtendStatus st = t.extend;
        if ("running".equals(st.phase)) return false;
        st.phase = "running";
        st.node = node;
        st.current = "排队中…";
        st.result = null;
        st.round = 0;
        st.maxRounds = 0;
        st.rejudged = 0;
        st.totalDocs = 0;
        st.keptBranches = 0;
        st.movedDocs = 0;
        st.rolledBack = 0;
        st.genIn = 0;
        st.genOut = 0;
        st.startedAt = System.currentTimeMillis();
        st.finishedAt = 0;
        return true;
    }

    /** 异步手动延伸任务：后台单工线程 + 独立 extend 会话（进度条可视）；水位触发改走同步 extendCore（事件并入 add 会话）。 */
    private static void extendTask(Table t, SemQuestTree.SemNode nodeObj, String node, Config cfg, SwitchableBackend backend, GrowthState gstate) {
        Trace.Session ts = Trace.beginSession(t.id, "extend", "纵向生长 @ " + node);   // session 开在任务线程（异步）；endSession 由任务体 finally 兜底
        try {
            pushRollbackSnapshot(t, ts == null ? -1L : ts.seq);   // 回退快照：延伸变更前
            extendCore(t, nodeObj, node, true, cfg, backend, gstate, t.extend);
        } finally {
            Trace.endSession(ts);
        }
    }

    /**
     * 延伸核心执行体（同步调用，两种触发共用）：
     * ① 水位触发——在 add 请求线程 + 表锁内直跑（synchronized 可重入），判定落位与纵向生长合成一次完整
     *    add：动作流并入当前 add 会话，期间同表其他 add/quest 在表锁上排队，响应在延伸结束后才返回；
     * ② 手动触发——后台单工线程跑（extendTask 包独立 extend 会话，进度条可视）。
     * 串行闭环——每轮「锁内快照(planExtend) → 锁外生成 1 个更细子类 → 锁内入树 → 逐条锁外重判 +
     * 锁内短临界区移动 → 轮末落盘」。自动触发的终止：存量收编完（plan.totalDocs≤0，理想态兜底清空）/
     * 生成器返回空（无更细区分）/ 达 growth.extend.maxNew / 撞名 / 层满 / 维度未递进 / 轮内零收编
     * （undoGrow 零模型回滚）；手动强制拆细不受水位限制（存量不足 2 条停）。全程可递复用于任意深度。
     */
    private static void extendCore(Table t, SemQuestTree.SemNode nodeObj, String node, boolean manual, Config cfg, SwitchableBackend backend, GrowthState gstate, Table.ExtendStatus st) {
        // 动作流：纵向生长（节点延伸）入口
        {
            Map<String, Object> ed = new LinkedHashMap<String, Object>();
            ed.put("node", node);
            ed.put("manual", manual);
            ed.put("maxRounds", cfg.getInt("growth.extend.maxNew", 8));
            Trace.record(t.id, "act.grow-v", "纵向生长入口 @ " + node + (manual ? "（手动触发）" : "（水位触发·同步）"),
                    ed, null, null, 0, 0, 0);
        }
        try {
            int maxRounds = cfg.getInt("growth.extend.maxNew", 8);
            int sampleN = cfg.getInt("growth.extend.samples", 40);
            st.maxRounds = maxRounds;
            CriterionGenerator gen = buildExtendGenerator(cfg, backend, gstate, t);
            if (gen == null) {
                st.phase = "error";
                st.result = "缺 openrouter 凭据，无法生成判据";
                st.finishedAt = System.currentTimeMillis();
                return;
            }
            int rounds = 0, movedAll = 0, rolled = 0;
            String stop = null;
            while (rounds < maxRounds) {
                if (!growthEnabledOf(cfg, gstate)) {
                    stop = "生长开关已关闭";
                    break;
                }
                SemQuestTree.ExtendPlan plan;
                synchronized (t) {
                    plan = t.tree.planExtend(nodeObj, sampleN);
                    int maxBranches = cfg.getInt("growth.maxBranches", 20);
                    if (plan.siblings.size() >= maxBranches) {
                        stop = "该层分支已满（growth.maxBranches=" + maxBranches + "）";
                        break;
                    }
                }
                if (manual) {
                    if (plan.totalDocs < 2) {   // 手动强制：不限水位，但单条已无拆细空间
                        stop = "存量不足 2 条，已无可拆细的空间";
                        break;
                    }
                } else if (plan.totalDocs <= 0) {
                    stop = "存量已全部收编（兜底清空）";   // 水位只决定触发起点，进入后跑到收编完为止
                    break;
                }
                int judgedBase = st.rejudged;   // 进度全程累计口径：多轮百分比单调不回跳
                st.totalDocs += plan.totalDocs;
                st.current = "生成更细的子类判据…";
                // 主语口径（延伸链跟随父节点指针）：父层有主语 → 子分支继承、生成端不抽 subject、题面拼画像行；
                // 父层无 → 注入 subject 规则由生成模型抽字面（登记段同开关二分支），画像行整行不出现防污染注意力
                String parentSubject;
                String profile;
                boolean extendInject;
                synchronized (t) {
                    parentSubject = t.tree.nodeSubjectOf(nodeObj);
                    profile = parentSubject == null || parentSubject.trim().isEmpty()
                            ? null : t.tree.subjectProfileOf(parentSubject);
                    extendInject = parentSubject == null || parentSubject.trim().isEmpty();
                }
                CriterionGenerator.GrowthResult g = gen.generateExtend(node, plan.parentAdd,
                        plan.totalDocs, plan.siblings, plan.samples, parentSubject, profile, extendInject);
                st.genIn += g.inputTokens;   // 生成账单：与重判账单（judgeOne 累加进 stats）口径互补
                st.genOut += g.outputTokens;
                if (g.branches.isEmpty()) {
                    stop = "生成器认为现有子分支已能覆盖，无更细的区分";
                    break;
                }
                String[] b = g.branches.get(0);
                // 维度验收（生长同款第二测）：延伸无重判可并 → 一次决策请求两道 score 题（父/子判据各一题，
                // 共用 state 无 rule），child > parent 由代码比较；打分失败降级放行
                Double childDim = null;
                double pcPd = 0.0d;   // 延伸验收现场打的父维度分（入树后同步存档，供横向链后续验收）
                if (dimGateOn(cfg)) {
                    st.current = "维度打分…";
                    try {
                        double[] pc = t.tree.judgeDimPair(plan.parentAdd, b[1]);
                        double pd = pc[0];
                        double cd = pc[1];
                        boolean passed = !(pd > 0 && cd <= pd);
                        Map<String, Object> dd = new LinkedHashMap<String, Object>();
                        dd.put("node", b[0]);
                        dd.put("add", b[1]);
                        dd.put("childDim", cd);
                        dd.put("parentDim", pd);
                        dd.put("result", passed ? "passed" : "rejected");
                        Trace.record(t.id, "act.dim-check",
                                passed ? "维度验收通过 · " + b[0] + "（dim=" + cd + " > 父 " + pd + "）"
                                       : "维度验收未过 · " + b[0] + "（dim=" + cd + " ≤ 父 " + pd + "）",
                                dd, null, null, 0, 0, 0);
                        if (!passed) {
                            growthStepDimNote(b[0], cd, pd);
                            rolled++;
                            stop = "维度未递进（" + b[0] + " dim=" + cd + " ≤ 父 dim=" + pd + "），已放弃";
                            break;   // 树未变，无需落盘
                        }
                        childDim = cd;
                        pcPd = pd;   // 记录父分（addNode 后同步存档）
                    } catch (Exception de) {
                        System.out.println("[延伸] 维度打分失败（降级放行）: " + b[0] + " - " + de.getMessage());
                    }
                }
                SemQuestTree.SubjectAttach subjAttach = null;
                LinkedHashMap<String, Object> rec = new LinkedHashMap<String, Object>();
                SemQuestTree.SemNode bObj = null;   // 新分支对象（同名合法后延伸链一律走对象引用）
                synchronized (t) {
                    try {
                        bObj = t.tree.addNode(nodeObj, b[0], b[1]);
                    } catch (IllegalArgumentException e) {
                        rolled++;
                        stop = "新分支撞名: " + b[0];
                        break;   // 树未变，无需落盘
                    }
                    if (childDim != null) t.tree.setDim(bObj, childDim);   // 子维度回存节点（重启回放零模型恢复）
                    if (pcPd > 0) t.tree.setDim(nodeObj, pcPd);   // 父维度同步存档（横向链后续验收基准）
                    rec.put("parent", node);
                    rec.put("name", b[0]);
                    rec.put("add", b[1]);
                    rec.put("auto", Boolean.TRUE);
                    rec.put("extend", Boolean.TRUE);   // 延伸来源标记：与落兜底生长区分
                    t.grown.add(rec);
                    // 主语口径（延伸链）：父层有主语 → 子分支继承指针（生成端也未抽 subject；指针随节点，
                    // 轮内回滚 undoGrow 拆节点时一并消失）；父层无 → 字面登记（§3.3，随 undoGrow 撤销 §8.2）
                    if (!extendInject) {
                        t.tree.setNodeSubject(bObj, parentSubject);
                        rec.put("subject", parentSubject);   // 回放重建指针用
                        Map<String, Object> sd = new LinkedHashMap<String, Object>();
                        sd.put("node", b[0]);
                        sd.put("subject", parentSubject);
                        Trace.record(t.id, "act.subject-node",
                                "子分支继承主语 · " + parentSubject + "（判据节点 " + b[0] + "）", sd, null, null, 0, 0, 0);
                    } else {
                        subjAttach = t.tree.attachSubject(bObj, b[2]);
                    }
                    if (subjAttach != null) {
                        rec.put("subject", subjAttach.name);   // 回放重建指针用（主语表由 subjects 键独立落盘）
                        Map<String, Object> sd = new LinkedHashMap<String, Object>();
                        sd.put("node", b[0]);
                        sd.put("subject", subjAttach.name);
                        sd.put("literal", subjAttach.literal);
                        sd.put("created", Boolean.valueOf(subjAttach.created));
                        Trace.record(t.id, subjAttach.created ? "act.subject-node" : "act.subject-alias",
                                subjAttach.created ? "新建主语节点 · " + subjAttach.name + "（判据节点 " + b[0] + "）"
                                        : "判据节点归入主语 · " + subjAttach.name + "（" + subjAttach.literal + "）",
                                sd, null, null, 0, 0, 0);
                    }
                    persistTable(t);
                }
                scoreNewBranch(t, nodeObj, bObj);   // 新分支创建打分钩子（锁外：内含模型请求；维度分已回存）
                st.round = rounds + 1;
                int movedThis = 0, judged = 0;
                for (String[] d : plan.affected) {
                    st.current = "存量重判 " + judged + "/" + plan.affected.size();
                    double prob;
                    try {
                        prob = t.tree.judgeOne(d[1], bObj, b[1], null).prob;   // 锁外调模型（对象指针取主语行，指针已在上方主语登记段落好）；no 不存储、由 no 模板现场推导；迁移重判不带维度题（验收已单独判过）
                    } catch (IOException e) {
                        judged++;   // 单条判定失败视作不过门：留在原位
                        continue;
                    }
                    judged++;
                    boolean mv;
                    synchronized (t) {
                        mv = t.tree.moveJudged(nodeObj, d[0], bObj, prob);   // 锁内短临界区移动
                    }
                    if (mv) movedThis++;
                    st.rejudged = judgedBase + judged;
                    st.movedDocs = movedAll + movedThis;
                }
                synchronized (t) {
                    if (movedThis == 0) {   // 验收未过：整枝回滚（undoGrow 零模型，存量原位还原）
                        try {
                            t.tree.undoGrow(nodeObj, bObj);
                        } catch (Exception ignore) {
                            // 回滚失败极罕见（节点刚加进去）：留待人工清理
                        }
                        t.tree.detachSubject(subjAttach);   // 主语登记随验收失败一并回滚（§8.2 #1/#2）
                        t.grown.remove(rec);
                        rolled++;
                    } else {
                        t.tree.bustQuestCache();   // 落位变了，查询缓存作废
                    }
                    persistTable(t);
                }
                if (movedThis == 0) {
                    st.rolledBack = rolled;
                    stop = "验收未过：存量无一收编进「" + b[0] + "」，已回滚";
                    break;
                }
                if (subjAttach != null && subjAttach.created) {
                    subjectFirstProfile(t, gen, subjAttach.name, plan.samples, cfg);   // 新建即首抽（验收已过，锁外）
                }
                rounds++;
                movedAll += movedThis;
                st.keptBranches = rounds;
                st.movedDocs = movedAll;
                // 动作流：本轮收编完成（llm.gen 生成、act.rejudge 逐条重判已分别入流）
                Map<String, Object> rd = new LinkedHashMap<String, Object>();
                rd.put("node", node);
                rd.put("branch", b[0]);
                rd.put("add", b[1]);
                if (childDim != null) rd.put("dim", childDim);   // 维度分（0~5 期望值，精确小数）
                rd.put("round", rounds);
                rd.put("judged", judged);
                rd.put("moved", movedThis);
                Trace.record(t.id, "act.grow-v", "纵向生长轮 " + rounds + " · 收编「" + b[0] + "」（迁入 " + movedThis + " 条）",
                        rd, null, null, 0, 0, 0);
            }
            st.current = "";
            st.result = stop != null ? stop : ("完成：" + rounds + " 个新枝 · 迁入 " + movedAll + " 条存量");
            st.phase = "done";
            st.finishedAt = System.currentTimeMillis();
            // 动作流：纵向生长收尾
            {
                Map<String, Object> vd = new LinkedHashMap<String, Object>();
                vd.put("node", node);
                vd.put("rounds", rounds);
                vd.put("movedAll", movedAll);
                vd.put("rolled", rolled);
                vd.put("stop", stop);
                Trace.record(t.id, "act.grow-v", "纵向生长结束 @ " + node
                        + " · " + rounds + " 枝 · 迁入 " + movedAll + " 条" + (stop != null ? "（" + stop + "）" : ""),
                        vd, null, null, 0, 0, 0);
            }
        } catch (Exception e) {
            st.phase = "error";
            st.result = e.getMessage() == null ? e.toString() : e.getMessage();
            st.finishedAt = System.currentTimeMillis();
        }
    }

    /**
     * GET /api/t/&lt;id&gt;/extend → 延伸状态（viz 进度条轮询）；
     * POST {node} → 手动触发对该节点的延伸（后台执行；与水位触发同链路，running 中幂等返回现状态）。
     */
    private static final class ExtendHandler extends BaseHandler {
        private final Config cfg;
        private final SwitchableBackend backend;
        private final GrowthState gstate;

        ExtendHandler(Config cfg, SwitchableBackend backend, GrowthState gstate) {
            this.cfg = cfg;
            this.backend = backend;
            this.gstate = gstate;
        }

        void handle(Table t, HttpExchange ex) throws IOException {
            if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
                LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("tableId", t.id);
                out.putAll(t.extend.snapshot());
                json(ex, 200, Json.write(out));
                return;
            }
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(405, -1);
                return;
            }
            Map<String, Object> req;
            try {
                req = Json.parseObject(readBody(ex));
            } catch (Exception e) {
                json(ex, 400, "{\"error\":" + Json.str("请求体不是合法 JSON") + "}");
                return;
            }
            Object nv = req.get("node");
            if (!(nv instanceof String) || ((String) nv).trim().isEmpty()) {
                json(ex, 400, "{\"error\":" + Json.str("缺 node 节点名") + "}");
                return;
            }
            String node = ((String) nv).trim();
            List<String> path = pathOf(req);   // 同名消歧主通道：路径定位，node 名兜底
            SemQuestTree.SemNode nodeObj = path != null ? t.tree.nodeAt(path) : t.tree.nodeOf(node);
            SemQuestTree.ExtendPlan pre;
            try {
                pre = t.tree.planExtend(nodeObj, 1);   // 预检：不存在/兜底叶/choice 表在这里快速报错
            } catch (Exception e) {
                json(ex, 400, "{\"error\":" + Json.str(e.getMessage()) + "}");
                return;
            }
            if (pre.totalDocs == 0) {
                json(ex, 400, "{\"error\":" + Json.str("节点「" + node + "」没有存量内容，无可延伸") + "}");
                return;
            }
            boolean already = "running".equals(t.extend.phase);
            if (!already) submitExtend(t, nodeObj, node, true, cfg, backend, gstate);   // 手动=强制拆细，水位只管自动触发
            LinkedHashMap<String, Object> out = t.extend.snapshot();
            out.put("alreadyRunning", Boolean.valueOf(already));
            json(ex, already ? 200 : 202, Json.write(out));
        }
    }

    /**
     * POST /api/t/&lt;id&gt;/rollback {seq} → 回退到该变更会话开始前的全表状态（仅栈顶快照可回退）：
     * 零模型恢复 schema+docs+grown+edits，落盘后标记该 trace 会话「已回退」（viz 徽章+按钮消失）。
     * 快照栈是内存态，重启清空——重启后无可回退点；延伸 running 中拒绝（防写冲突）。
     */
    private static final class RollbackHandler extends BaseHandler {
        private final Config cfg;
        private final SwitchableBackend backend;

        RollbackHandler(Config cfg, SwitchableBackend backend) {
            this.cfg = cfg;
            this.backend = backend;
        }

        @SuppressWarnings("unchecked")
        void handle(Table t, HttpExchange ex) throws IOException {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(405, -1);
                return;
            }
            Map<String, Object> req;
            try {
                req = Json.parseObject(readBody(ex));
            } catch (Exception e) {
                json(ex, 400, "{\"error\":" + Json.str("请求体不是合法 JSON") + "}");
                return;
            }
            Object sv = req.get("seq");
            if (!(sv instanceof Number)) {
                json(ex, 400, "{\"error\":" + Json.str("缺 seq 会话序号") + "}");
                return;
            }
            long seq = ((Number) sv).longValue();
            synchronized (t) {
                if ("running".equals(t.extend.phase)) {
                    json(ex, 409, "{\"error\":" + Json.str("延伸任务进行中，结束后再回退") + "}");
                    return;
                }
                RollbackSnap top = t.rollbackSnaps.peekLast();
                if (top == null) {
                    json(ex, 400, "{\"error\":" + Json.str("无可回退的快照") + "}");
                    return;
                }
                if (top.seq != seq) {
                    json(ex, 400, "{\"error\":" + Json.str("只能回退最新一次变更（当前可回退 seq=" + top.seq + "）") + "}");
                    return;
                }
                int docs;
                try {
                    Map<String, Object> m = Json.parseObject(top.json);
                    Map<String, Object> schema = (Map<String, Object>) m.get("schema");
                    SemQuestTree fresh = SemQuestTree.fromMap(schema, backend);
                    // 挂回落位正文（grown/edits 回放传空收集器丢弃——schema 已含节点时回放会跳过收集）；
                    // grown/edits 日志直接从快照深拷贝恢复，保住历史来源标记不被回退抹掉
                    docs = replayTableData(fresh, m, new ArrayList<Map<String, Object>>(), new ArrayList<Map<String, Object>>());
                    List<Map<String, Object>> grown = m.get("grown") instanceof List
                            ? (List<Map<String, Object>>) m.get("grown") : new ArrayList<Map<String, Object>>();
                    List<Map<String, Object>> edits = m.get("edits") instanceof List
                            ? (List<Map<String, Object>>) m.get("edits") : new ArrayList<Map<String, Object>>();
                    Object mx = m.get("matrix");
                    if (mx instanceof String) fresh.loadMatrixJson((String) mx);   // 矩阵随快照灌回（旧快照无此字段=空矩阵，纯维度兜底）
                    if (m.get("subjectMatrix") instanceof String) fresh.loadSubjectMatrixJson((String) m.get("subjectMatrix"));   // 主语矩阵随快照灌回（旧快照无键=空矩阵）
                    if (m.get("subjects") instanceof List) {
                        List<Map<String, Object>> subs = new ArrayList<Map<String, Object>>();
                        for (Object so : (List<?>) m.get("subjects")) {
                            if (so instanceof Map) {
                                @SuppressWarnings("unchecked")
                                Map<String, Object> sm = (Map<String, Object>) so;
                                subs.add(sm);
                            }
                        }
                        fresh.loadSubjects(subs);
                    }
                    fresh.setPrompts(t.tree.prompts());   // 同步注入判定提示词：否则后续 add/quest 第一行 promptsOrThrow 抛 IllegalStateException（非 IOException）断连
                    applyTreeRuntime(cfg, fresh);   // 运行时配置重铺：快照不含 docFilter/catScope/门控/缓存容量/降维组，漏铺则这些机制静默失效（trace-000029 实测回退后 quest 丢 doc 过滤与类目收编）
                    t.tree = fresh;
                    t.grown.clear();
                    t.grown.addAll(grown);
                    t.edits.clear();
                    t.edits.addAll(edits);
                    persistTable(t);
                    persistMatrix(t);   // 回退=完整回到上一状态：矩阵已随快照灌回，落盘同步（不再清空重打）
                } catch (Exception e) {
                    json(ex, 500, "{\"error\":" + Json.str("恢复快照失败: " + e.getMessage()) + "}");
                    return;
                }
                t.rollbackSnaps.pollLast();   // 弹出即防重：同一快照不可二次回退
                try {
                    persistRollbackSnaps(t);   // 弹出后同步落盘（回退已成功，落盘失败只影响下次重启）
                } catch (IOException e) {
                    System.out.println("[回退快照] 表「" + t.name + "」回退后落盘失败: " + e.getMessage());
                }
                Trace.markRolledBackBySeq(seq);
                Map<String, Object> rd = new LinkedHashMap<String, Object>();
                rd.put("seq", seq);
                rd.put("docs", docs);
                Trace.record(t.id, "act.rollback", "回退完成 · 恢复到会话 " + seq + " 之前的状态", rd, null, null, 0, 0, 0);
                System.out.println("[回退] 表「" + t.name + "」恢复到会话 " + seq + " 之前的状态（落位 " + docs + " 条）");
                LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("ok", true);
                out.put("seq", seq);
                out.put("docs", docs);
                json(ex, 200, Json.write(out));
            }
        }
    }

    /** POST /api/t/&lt;id&gt;/add {content, id?} → 一条语料按判据下行落叶；id 缺省自动生成，落位随快照落盘。 */
    private static final class AddHandler extends BaseHandler {
        private final Config cfg;
        private final SwitchableBackend backend;
        private final GrowthState gstate;

        AddHandler(Config cfg, SwitchableBackend backend, GrowthState gstate) {
            this.cfg = cfg;
            this.backend = backend;
            this.gstate = gstate;
        }

        void handle(Table t, HttpExchange ex) throws IOException {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(405, -1);
                return;
            }
            Map<String, Object> req;
            try {
                req = Json.parseObject(readBody(ex));
            } catch (Exception e) {
                json(ex, 400, "{\"error\":" + Json.str("请求体不是合法 JSON") + "}");
                return;
            }
            Object cv = req.get("content");
            if (!(cv instanceof String) || ((String) cv).trim().isEmpty()) {
                json(ex, 400, "{\"error\":" + Json.str("缺 content 正文") + "}");
                return;
            }
            Object iv = req.get("id");
            String id = iv instanceof String && !((String) iv).trim().isEmpty()
                    ? ((String) iv).trim() : "U-" + Long.toString(System.currentTimeMillis(), 36);
            try {
                // 判定面顺序（§4）：① 主语判定面（subject-pre → subject-assign @ SUBJECTS）→ ② 判据树语义面
                // （add @ ROOT 起）——归属判定用入库前主语表（只读），事件随判定即时入流
                SemQuestTree.SubjectAssign subj = subjectAssignOf(t, ((String) cv).trim(), id);
                SemQuestTree.AddReport rep = t.tree.add(id, ((String) cv).trim(), subj);   // 主语判定随行（分区表分区路由）
                LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>(t.tree.metaMap());
                out.put("id", id);
                out.put("leaves", new ArrayList<Object>(rep.leaves));
                out.put("steps", stepsJson(rep.steps));
                // 动作流：落位事件（leaves/steps 概括；若触发横向生长，后续事件依次跟随）
                Map<String, Object> ad = new LinkedHashMap<String, Object>();
                ad.put("docId", id);
                ad.put("leaves", rep.leaves);
                ad.put("steps", stepsJson(rep.steps));
                Trace.record(t.id, "act.add", "落位 → " + String.join("、", rep.leaves), ad, null, null, 0, 0, 0);
                // ③ 数据驱动生长：落位全为兜底叶（或空树根叶）→ 树里没有能承接这条内容的类别，
                // 同步生成判据长新枝并收编本条（成功后 out.leaves 换为新枝、挂 growthStep）
                growOnFallback(t, id, ((String) cv).trim(), rep, out, cfg, backend, gstate,
                                            new LinkedHashMap<String, List<String[]>>(), subj);
                // ④ 延迟提交（§8.4）：doc.subjects / 主语表 docIds + 画像窗口与纵向水位检查
                commitSubjectAssign(t, id, rep, subj, out, cfg, backend, gstate);
                maybeExtendOnWatermark(t, rep, cfg, backend, gstate);   // 水位触发：落位叶堆积超限 → 后台延伸（不阻塞本请求）
                out.put("stats", t.tree.statsLine());   // stats 后置：含生长重判与生成器的 token
                persistTable(t);
                json(ex, 200, Json.write(out));
            } catch (IOException e) {
                // 动作流：落位失败（决策调用异常已记 llm.decision 失败事件，这里补动作级结果）
                Map<String, Object> ad = new LinkedHashMap<String, Object>();
                ad.put("docId", id);
                ad.put("error", String.valueOf(e.getMessage()));
                Trace.record(t.id, "act.add", "落位失败 · " + id, ad, null, null, 0, 0, 0);
                json(ex, 502, "{\"error\":" + Json.str("落位失败: " + e.getMessage()) + "}");
            }
        }
    }

    /** 批量导入上限：一次请求最多语料条数。 */
    private static final int ADD_BATCH_CAP = 500;

    /**
     * POST /api/t/&lt;id&gt;/addBatch {docs:[{id?, content}…]} → 批量导入：
     * 逐条落位互不牵连（单条失败记入 failed 继续），全部结束后统一落盘一次。
     */
    private static final class AddBatchHandler extends BaseHandler {
        private final Config cfg;
        private final SwitchableBackend backend;
        private final GrowthState gstate;

        AddBatchHandler(Config cfg, SwitchableBackend backend, GrowthState gstate) {
            this.cfg = cfg;
            this.backend = backend;
            this.gstate = gstate;
        }

        @SuppressWarnings("unchecked")
        void handle(Table t, HttpExchange ex) throws IOException {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(405, -1);
                return;
            }
            Map<String, Object> req;
            try {
                req = Json.parseObject(readBody(ex));
            } catch (Exception e) {
                json(ex, 400, "{\"error\":" + Json.str("请求体不是合法 JSON") + "}");
                return;
            }
            if (!(req.get("docs") instanceof List)) {
                json(ex, 400, "{\"error\":" + Json.str("缺 docs 数组（每项 {id?, content}）") + "}");
                return;
            }
            List<Object> docs = (List<Object>) req.get("docs");
            if (docs.isEmpty()) {
                json(ex, 400, "{\"error\":" + Json.str("docs 为空") + "}");
                return;
            }
            if (docs.size() > ADD_BATCH_CAP) {
                json(ex, 400, "{\"error\":" + Json.str("单次最多 " + ADD_BATCH_CAP + " 条，当前 "
                        + docs.size() + " 条——请分批导入") + "}");
                return;
            }
            List<Object> results = new ArrayList<Object>();
            List<Object> failed = new ArrayList<Object>();
            int added = 0;
            Map<String, List<String[]>> dimTmp = new LinkedHashMap<String, List<String[]>>();   // 本批次顺序分流降维的父列表（按层分桶，请求级共享）
            for (int i = 0; i < docs.size(); i++) {
                Object o = docs.get(i);
                if (!(o instanceof Map)) {
                    failed.add(batchFail(i, null, "条目不是对象"));
                    continue;
                }
                Map<?, ?> d = (Map<?, ?>) o;
                Object cv = d.get("content");
                if (!(cv instanceof String) || ((String) cv).trim().isEmpty()) {
                    failed.add(batchFail(i, d.get("id"), "缺 content 正文"));
                    continue;
                }
                Object iv = d.get("id");
                String id = iv instanceof String && !((String) iv).trim().isEmpty()
                        ? ((String) iv).trim() : "U-" + Long.toString(System.currentTimeMillis(), 36) + "-" + i;
                try {
                    SemQuestTree.SubjectAssign subj = subjectAssignOf(t, ((String) cv).trim(), id);   // ① 主语判定面（前置→归属，只读）
                    SemQuestTree.AddReport rep = t.tree.add(id, ((String) cv).trim(), subj);          // ② 判据树语义面（分区表分区路由）
                    LinkedHashMap<String, Object> r = new LinkedHashMap<String, Object>();
                    r.put("id", id);
                    r.put("leaves", new ArrayList<Object>(rep.leaves));
                    r.put("steps", stepsJson(rep.steps));
                    // ③ 数据驱动生长：本条落位全为兜底叶（或空树根叶）→ 同步长新枝并收编（成功后本条 leaves 换新枝）
                    growOnFallback(t, id, ((String) cv).trim(), rep, r, cfg, backend, gstate, dimTmp, subj);
                    // ④ 延迟提交（§8.4）：doc.subjects / 主语表 docIds + 画像窗口与纵向水位检查
                    commitSubjectAssign(t, id, rep, subj, r, cfg, backend, gstate);
                    maybeExtendOnWatermark(t, rep, cfg, backend, gstate);   // 水位触发：单线程池排队，本请求不等
                    results.add(r);
                    added++;
                } catch (IOException e) {
                    failed.add(batchFail(i, id, "落位失败: " + e.getMessage()));
                }
            }
            persistTable(t);   // 批次结束统一落盘一次（含失败项之前的成功落位）
            LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>(t.tree.metaMap());
            out.put("total", docs.size());
            out.put("added", added);
            out.put("failed", failed);
            out.put("results", results);
            out.put("stats", t.tree.statsLine());
            json(ex, 200, Json.write(out));
        }

        private LinkedHashMap<String, Object> batchFail(int index, Object id, String error) {
            LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("index", index);
            if (id instanceof String) m.put("id", id);
            m.put("error", error);
            return m;
        }
    }

    /** DELETE /api/t/&lt;id&gt;/doc?name=X → 删除一条落位（零模型调用）：从全部落位叶上摘下并移出索引；未知 id 400。 */
    private static final class DocHandler extends BaseHandler {

        void handle(Table t, HttpExchange ex) throws IOException {
            if (!"DELETE".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(405, -1);
                return;
            }
            String name = param(ex, "name");
            if (name == null || name.trim().isEmpty()) {
                json(ex, 400, "{\"error\":" + Json.str("缺 name 参数（文档 id）") + "}");
                return;
            }
            try {
                List<String> removedLeaves = t.tree.removeDoc(name.trim());
                LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>(t.tree.metaMap());
                out.put("id", name.trim());
                out.put("removedLeaves", removedLeaves);
                out.put("stats", t.tree.statsLine());
                persistTable(t);
                json(ex, 200, Json.write(out));
            } catch (IllegalArgumentException e) {
                json(ex, 400, "{\"error\":" + Json.str(e.getMessage()) + "}");
            }
        }
    }

    /** POST /api/t/&lt;id&gt;/quest {query} → 自然语言检索（纯读：按现有结构下行，查不到就是查不到）。 */
    private static final class QuestHandler extends BaseHandler {

        void handle(Table t, HttpExchange ex) throws IOException {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(405, -1);
                return;
            }
            Map<String, Object> req;
            try {
                req = Json.parseObject(readBody(ex));
            } catch (Exception e) {
                json(ex, 400, "{\"error\":" + Json.str("请求体不是合法 JSON") + "}");
                return;
            }
            Object qv = req.get("query");
            if (!(qv instanceof String) || ((String) qv).trim().isEmpty()) {
                json(ex, 400, "{\"error\":" + Json.str("缺 query 字段") + "}");
                return;
            }
            String query = ((String) qv).trim();
            // confirm（可选，默认 false）：doc 过滤超量时控制是否跳过确认直接执行（confirmRequired 流程第二步）
            boolean confirm = Boolean.TRUE.equals(req.get("confirm"));
            // doc 直取：query 为 doc id 或 doc 原文（trim 精确一致）→ 直接返回该 doc 的落位（零模型调用）
            try {
                json(ex, 200, Json.write(docQuestMap(t.tree.locateDocs(query), query)));
                traceQuest(t, query, "doc 直取（零模型）", null);
                return;
            } catch (IllegalArgumentException notDoc) {
                // 非 doc id/原文 → 节点名直取 / 自然语言检索
            }
            // 节点名直取：查询与节点名完全一致 → 直接返回该节点子树内容（零模型调用，复用节点直取逻辑）
            try {
                json(ex, 200, Json.write(nodeQuestMap(t.tree.nodeDocs(query))));
                traceQuest(t, query, "节点直取（零模型）", null);
                return;
            } catch (IllegalArgumentException notNode) {
                // 非节点名 → 走自然语言检索
            }
            try {
                SemQuestTree.QuestReport rep = t.tree.quest(query, confirm);
                Map<String, Object> out = questMap(t.tree, rep);
                // 纯读：检索只按现有结构下行，查不到就是查不到——不为查询改树（生长在 add/addBatch 触发）
                json(ex, 200, Json.write(out));
                traceQuest(t, query, "自然语言检索", out);
            } catch (IOException e) {
                // 动作流：检索失败（决策调用异常已记 llm.decision 失败事件，这里补动作级结果）
                Map<String, Object> qd = new LinkedHashMap<String, Object>();
                qd.put("query", query);
                qd.put("error", String.valueOf(e.getMessage()));
                Trace.record(t.id, "act.quest", "检索失败", qd, null, null, 0, 0, 0);
                json(ex, 500, "{\"error\":" + Json.str("查询判定失败: " + e.getMessage()) + "}");
            }
        }
    }

    /** 动作流：检索事件（act.quest）——路径与命中叶概括，query 截断防单条过大。 */
    private static void traceQuest(Table t, String query, String path, Map<String, Object> out) {
        Map<String, Object> qd = new LinkedHashMap<String, Object>();
        qd.put("query", query.length() > 120 ? query.substring(0, 120) + "…" : query);
        qd.put("path", path);
        if (out != null) {
            qd.put("matchedLeaves", out.get("matchedLeaves"));
            if (out.containsKey("elapsedMs")) qd.put("elapsedMs", out.get("elapsedMs"));   // 全程耗时（自然语言检索有；直取路径无）
        }
        Trace.record(t.id, "act.quest", "检索（" + path + "）", qd, null, null, 0, 0, 0);
    }

    /**
     * GET /api/t/&lt;id&gt;/trace?since=N → 增量动作流（seq &gt; N 且属于该表的事件，旧→新）；
     * since 缺省取 0（最近 CAP 条全量）。响应 {enabled, maxSeq, events:[…]}——
     * enabled 供 viz 开关状态对齐（全局内存态，重启回关）。
     */
    private static final class TraceHandler extends BaseHandler {

        void handle(Table t, HttpExchange ex) throws IOException {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(405, -1);
                return;
            }
            long since = 0;
            String s = param(ex, "since");
            if (s != null && !s.trim().isEmpty()) {
                try {
                    since = Long.parseLong(s.trim());
                } catch (NumberFormatException ignore) {
                    // 非法游标按 0 处理（全量）
                }
            }
            List<Map<String, Object>> events = new ArrayList<Map<String, Object>>();
            for (Trace.Event e : Trace.since(t.id, since)) {
                events.add(e.toMap());
            }
            LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("enabled", Trace.isEnabled());
            out.put("maxSeq", Trace.maxSeq());
            out.put("events", events);
            json(ex, 200, Json.write(out));
        }
    }

    /**
     * GET /api/trace → 全局追踪开关状态 + 按请求分组的动作流会话列表（内存索引 + traces/ 存档
     * 归并，旧→新；会话元数据不含事件体）；GET /api/trace?file=xxx → 单开一个会话的完整动作流
     * （重启后仍可从存档读回）；POST {enabled} → 开/关（内存态，重启回关，已落盘会话保留）。
     * 开启后：每次 add/addBatch/quest/extend 请求产生一个独立会话，结束时整段写入 traces/ 目录
     * 下独立 JSON 文件（一请求一文件）。
     */
    private static final class TraceToggleHandler extends BaseHandler implements HttpHandler {

        private final ConcurrentHashMap<String, Table> tables;

        TraceToggleHandler(ConcurrentHashMap<String, Table> tables) {
            this.tables = tables;
        }

        public void handle(HttpExchange ex) throws IOException {
            if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
                String file = param(ex, "file");
                if (file != null && !file.trim().isEmpty()) {
                    Map<String, Object> s = Trace.readSession(file.trim());
                    if (s == null) {
                        json(ex, 404, "{\"error\":" + Json.str("会话不存在: " + file.trim()) + "}");
                    } else {
                        json(ex, 200, Json.write(s));
                    }
                    return;
                }
                LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("enabled", Trace.isEnabled());
                out.put("maxSeq", Trace.maxSeq());
                // 各表快照栈顶 seq（回退按钮只认它）：rollback 只认对应表栈顶，非栈顶/他表会话一律不可退
                java.util.Map<String, Long> rbTops = new LinkedHashMap<String, Long>();
                for (Table tb : tables.values()) {
                    RollbackSnap rb = tb.rollbackSnaps.peekLast();
                    if (rb != null) rbTops.put(tb.id, rb.seq);
                }
                List<Object> sess = new ArrayList<Object>();
                java.util.HashSet<String> have = new java.util.HashSet<String>();
                for (Trace.Session s : Trace.sessions()) {
                    Map<String, Object> meta = s.metaMap();
                    markRollbackable(meta, rbTops);
                    sess.add(meta);
                    if (s.file != null) have.add(s.file);
                }
                for (Map<String, Object> m : Trace.archivedSessions()) {
                    if (!have.contains(String.valueOf(m.get("file")))) {   // 内存已有则不重复
                        markRollbackable(m, rbTops);
                        sess.add(m);
                    }
                }
                out.put("sessions", sess);
                json(ex, 200, Json.write(out));
                return;
            }
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(405, -1);
                return;
            }
            boolean enabled;
            try {
                Object v = Json.parseObject(readBody(ex)).get("enabled");
                enabled = Boolean.TRUE.equals(v) || "true".equals(v);
            } catch (Exception e) {
                json(ex, 400, "{\"error\":" + Json.str("请求体不是合法 JSON") + "}");
                return;
            }
            Trace.setEnabled(enabled);
            LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("enabled", Trace.isEnabled());
            out.put("maxSeq", Trace.maxSeq());
            json(ex, 200, Json.write(out));
        }

        /** 会话元数据标 rollbackable（= 其所属表的快照栈顶 seq）：回退按钮只认本表栈顶，
         *  与后端 rollback 只认对应表栈顶的校验严格对齐；无表归属或栈空的会话一律不可退。 */
        private static void markRollbackable(Map<String, Object> meta, java.util.Map<String, Long> rbTops) {
            Object sv = meta.get("seq");
            Object tid = meta.get("tableId");
            Long top = tid == null ? null : rbTops.get(String.valueOf(tid));
            meta.put("rollbackable", top != null && sv instanceof Number
                    && ((Number) sv).longValue() == top.longValue());
        }
    }

    /**
     * 节点名直取 → quest 形响应：matchedLeaves=子树叶名、ranked=子树落位内容
     * （score=文档在子树内的落位叶数，多叶文档排前）、steps 空、fastPath=true。
     */
    private static Map<String, Object> nodeQuestMap(SemQuestTree.NodeDocs nd) {
        HashSet<String> sub = new HashSet<String>(nd.leaves);
        LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("query", nd.node);
        out.put("fastPath", Boolean.TRUE);
        out.put("matchedLeaves", new ArrayList<Object>(nd.leaves));
        List<Object> ranked = new ArrayList<Object>();
        for (SemQuestTree.NodeDoc d : nd.docs) {
            LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("docId", d.id);
            int inSub = 0;
            for (String v : d.viaLeaves) {
                if (sub.contains(v)) inSub++;
            }
            m.put("score", (double) inSub);
            m.put("viaLeaves", d.viaLeaves);
            m.put("content", d.content);
            ranked.add(m);
        }
        out.put("ranked", ranked);
        out.put("steps", new ArrayList<Object>());
        out.put("stats", "节点直取 · " + nd.docs.size() + " 条 · 零模型调用");
        return out;
    }

    /** doc 直取 → quest 形响应：ranked=命中 doc（viaLeaves=落位叶，score=落位叶数）、steps 空、fastPath=true。
     *  locate=id/content 标记命中方式；同原文多 doc 全部返回，按 id 排序稳定展示。 */
    private static Map<String, Object> docQuestMap(SemQuestTree.LocateReport lr, String query) {
        Set<String> allLeaves = new LinkedHashSet<String>();
        List<SemQuestTree.LocatedDoc> sorted = new ArrayList<SemQuestTree.LocatedDoc>(lr.docs);
        Collections.sort(sorted, new Comparator<SemQuestTree.LocatedDoc>() {
            public int compare(SemQuestTree.LocatedDoc a, SemQuestTree.LocatedDoc b) {
                return a.id.compareTo(b.id);
            }
        });
        List<Object> ranked = new ArrayList<Object>();
        for (SemQuestTree.LocatedDoc d : sorted) {
            allLeaves.addAll(d.leaves);
            LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("docId", d.id);
            m.put("score", (double) d.leaves.size());
            m.put("viaLeaves", d.leaves);
            m.put("content", d.content);
            ranked.add(m);
        }
        LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("query", query);
        out.put("fastPath", Boolean.TRUE);
        out.put("locate", lr.mode);
        out.put("matchedLeaves", new ArrayList<Object>(allLeaves));
        out.put("ranked", ranked);
        out.put("steps", new ArrayList<Object>());
        out.put("stats", "doc 直取（" + ("id".equals(lr.mode) ? "id 精确" : "原文精确") + "） · "
                + sorted.size() + " 条 · 零模型调用");
        return out;
    }

    // ── provider/model 辅助 ─────────────────────────────────────────

    /** 当前 provider/model 选择（volatile，热切换线程安全）。 */
    private static final class Selection {
        volatile String provider;
        volatile String model;
    }

    /** 生长运行时覆盖（viz 🌱 开关与生成模型下拉，volatile 热改）：null = 未覆盖，回退 growth.* 配置值。 */
    private static final class GrowthState {
        volatile Boolean enabled;
        volatile String model;
    }

    /** 生长开关有效值：viz 运行时覆盖优先，回退 growth.enabled 配置（热载）。 */
    private static boolean growthEnabledOf(Config cfg, GrowthState g) {
        if (g.enabled != null) return g.enabled.booleanValue();
        return "true".equalsIgnoreCase(cfg.get("growth.enabled", "false"));
    }

    /** 生长生成模型有效值：viz 运行时覆盖优先，回退 growth.model 配置（热载）。 */
    private static String growthModelOf(Config cfg, GrowthState g) {
        if (g.model != null && !g.model.trim().isEmpty()) return g.model;
        return cfg.get("growth.model", "xingchen-agi/xing4.0-29b-a4b:free");
    }

    /** provider 别名归一：mammoth → openrouter（OpenRouterBackend 类更名后的旧称兼容）。 */
    private static String normalizeProvider(String p) {
        String v = p == null ? "" : p.trim().toLowerCase();
        return "mammoth".equals(v) ? "openrouter" : v;
    }

    private static String currentModelOf(Config cfg, String provider) {
        if ("jev".equals(provider)) return cfg.get("jev.model", "jev-1.13.0");
        if ("openrouter".equals(provider)) return cfg.get("openrouter.model", "baseten/mammoth-1:free");
        if ("bailian".equals(provider)) return cfg.get("bailian.model", "decision-model-preview");
        if ("mock".equals(provider)) return cfg.get("mock.model", "keyword-match");
        return "";
    }

    /** 按 provider 建后端并应用模型 id（仅构造与凭据校验，不发推理）；未知 provider 返回 null。 */
    private static DecisionBackend createBackendWithModel(Config cfg, String provider, String model, int timeoutMs) {
        DecisionBackend b;
        if ("jev".equals(provider)) b = new JevBackend(cfg, timeoutMs);
        else if ("openrouter".equals(provider)) b = new OpenRouterBackend(cfg, timeoutMs);
        else if ("bailian".equals(provider)) b = new BailianBackend(cfg, timeoutMs);
        else if ("mock".equals(provider)) b = new MockBackend();
        else return null;
        b.useModel(model);
        return b;
    }

    /** 手动模型清单（provider.models，逗号/中文逗号分隔）：配置即清单，优先生效；空则回上游拉取。 */
    private static List<Object> manualModels(Config cfg, String provider) {
        String raw = cfg.get(provider + ".models", "");
        if (raw.trim().isEmpty()) return new ArrayList<Object>();
        List<Object> out = new ArrayList<Object>();
        for (String id : raw.split("[,，]")) {
            String v = id.trim();
            if (v.isEmpty()) continue;
            LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", v);
            m.put("decisions", Boolean.TRUE);
            out.add(m);
        }
        return out;
    }

    /** 静态候选：上游列表不可得或缺凭据时的兜底（仅配置里的决策模型）。 */
    private static List<Object> staticModels(Config cfg, String provider) {
        List<Object> out = new ArrayList<Object>();
        if ("jev".equals(provider)) {
            out.add(modelEntry(cfg.get("jev.model", "jev-1.13.0")));
            out.add(modelEntry("jev-latest"));
        } else if ("openrouter".equals(provider)) {
            // 官方决策模型目录快照（/api/v1/models?output_modalities=decisions，2026-10-28）：
            // 免费款置顶，其余按厂商归组；上游实时清单不可达/超时时使用
            String[] fallback = {
                "baseten/mammoth-1:free", "baseten/elephant-1:free",
                "respan/span-01-lite:free", "respan/span-01-lite",
                "liquid/d1.1", "liquid/d1", "liquid/d1-ultra", "~liquid/d1-latest", "~liquid/d1-ultra-latest",
                "typesafe/jev-1.14", "typesafe/jev-1.13", "~typesafe/jev-latest",
                "perplexity/pplx-decider-v1.2", "perplexity/pplx-decider-flash-v1.2",
                "~perplexity/pplx-decider-latest", "~perplexity/pplx-decider-flash-latest",
                "nace-ai/drex-max", "nace-ai/drex-v2.0", "nace-ai/drex-v1.5",
                "microsoft/microsoft-decision-1", "scaledown/classify-1",
                "openai/gpt-6-luna-decisions", "inception/mercury-decide",
                "cloudflare/clef-omni", "cloudflare/clef", "cloudflare/clef-flash",
                "upstage/solar-decide", "upstage/solar-decide-flash",
                "togethercomputer/tev1-4b-experimental", "jaredpalmer/kev-4b",
                "respan/span-02", "respan/span-01",
            };
            for (String id : fallback) out.add(modelEntry(id));
            prependDecisionsModel(out, cfg.get("openrouter.model", "baseten/mammoth-1:free"));
        } else if ("bailian".equals(provider)) {
            out.add(modelEntry(cfg.get("bailian.model", "decision-model-preview")));
        } else if ("mock".equals(provider)) {
            out.add(modelEntry(cfg.get("mock.model", "keyword-match")));
        }
        return out;
    }

    /** 决策端点模型不在公开目录里——配置中的 openrouter 决策模型缺席时置顶补入。 */
    private static void prependDecisionsModel(List<Object> models, String decisionsModel) {
        for (Object o : models) {
            if (o instanceof Map && decisionsModel.equals(((Map<?, ?>) o).get("id"))) return;
        }
        models.add(0, modelEntry(decisionsModel));
    }

    private static Object modelEntry(String id) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        m.put("decisions", Boolean.TRUE);
        return m;
    }

    /** openrouter /api/v1/models → chat 模型条目 {id, name, free}（免费款排前，组内按 id 字母序）。 */
    private static List<Object> parseChatModels(String body) throws IOException {
        Map<String, Object> m = Json.parseObject(body);
        if (!(m.get("data") instanceof List)) throw new IOException("上游响应无 data 字段");
        List<Object[]> rows = new ArrayList<Object[]>();   // {free, id, name}
        for (Object o : (List<?>) m.get("data")) {
            if (!(o instanceof Map)) continue;
            Map<?, ?> e = (Map<?, ?>) o;
            boolean free = false;
            Object pr = e.get("pricing");
            if (pr instanceof Map) {
                Object p = ((Map<?, ?>) pr).get("prompt");
                Object c = ((Map<?, ?>) pr).get("completion");
                free = "0".equals(String.valueOf(p)) && "0".equals(String.valueOf(c));
            }
            rows.add(new Object[]{Boolean.valueOf(free), String.valueOf(e.get("id")), e.get("name")});
        }
        Collections.sort(rows, new Comparator<Object[]>() {
            public int compare(Object[] a, Object[] b) {
                boolean fa = (Boolean) a[0], fb = (Boolean) b[0];
                if (fa != fb) return fa ? -1 : 1;   // 免费款排前
                return ((String) a[1]).compareTo((String) b[1]);
            }
        });
        List<Object> out = new ArrayList<Object>();
        for (Object[] r : rows) {
            LinkedHashMap<String, Object> em = new LinkedHashMap<String, Object>();
            em.put("id", r[1]);
            em.put("name", r[2]);
            em.put("free", r[0]);
            out.add(em);
        }
        return out;
    }

    /** 生长生成模型静态兜底清单（上游不可达/缺凭据时）：当前生效模型置顶，`:free` 款自动标免费。 */
    private static List<Object> staticGrowthModels(String current) {
        java.util.Set<String> ids = new java.util.LinkedHashSet<String>();
        ids.add(current);
        String[] fallback = {
                "meta-llama/llama-3.3-70b-instruct:free", "deepseek/deepseek-chat-v3.1:free",
                "google/gemma-3-27b-it:free", "qwen/qwen3-coder:free",
        };
        for (String id : fallback) ids.add(id);
        List<Object> out = new ArrayList<Object>();
        for (String id : ids) {
            LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", id);
            m.put("free", Boolean.valueOf(id.endsWith(":free")));
            out.add(m);
        }
        return out;
    }

    /** 判定轨迹步骤 → JSON（choice 模式额外带胜出选项与置信度）。 */
    private static List<Object> stepsJson(List<SemQuestTree.Step> steps) {
        List<Object> out = new ArrayList<Object>();
        for (SemQuestTree.Step s : steps) {
            LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("node", s.node);
            m.put("probs", s.probs);
            if (s.choice != null) {
                m.put("choice", s.choice);
                m.put("confidence", s.confidence);
            }
            m.put("latencyMs", s.latencyMs);
            m.put("inputTokens", s.inputTokens);
            m.put("outputTokens", s.outputTokens);
            out.add(m);
        }
        return out;
    }

    /** quest 响应组装：命中叶 + 排序文档（补正文）+ doc 过滤摘要 + 判定轨迹 + 统计行。 */
    private static Map<String, Object> questMap(SemQuestTree tree, SemQuestTree.QuestReport rep) {
        Map<String, String> contents = new LinkedHashMap<String, String>();
        for (Object o : tree.docsSnapshot()) {
            if (o instanceof Map) {
                Object id = ((Map<?, ?>) o).get("id");
                Object c = ((Map<?, ?>) o).get("content");
                if (id != null && c != null) contents.put(String.valueOf(id), String.valueOf(c));
            }
        }
        LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("query", rep.query);
        out.put("fastPath", rep.fast);   // true = 查询缓存直出（同款查询零模型返回，steps 为首次慢路轨迹复放）
        out.put("elapsedMs", Long.valueOf(rep.elapsedMs));   // 全程耗时 ms（并发下探+doc 过滤计时，事件流同源）
        out.put("matchedLeaves", new ArrayList<Object>(rep.matchedLeaves));
        List<Object> ranked = new ArrayList<Object>();
        for (SemQuestTree.RankedDoc rd : rep.ranked) {
            LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("docId", rd.docId);
            m.put("score", rd.score);
            m.put("viaLeaves", rd.viaLeaves);
            m.put("content", contents.get(rd.docId));
            m.put("docP", rd.docP);   // doc 过滤 P(相关)；未过滤恒 1.0
            ranked.add(m);
        }
        out.put("ranked", ranked);
        LinkedHashMap<String, Object> df = new LinkedHashMap<String, Object>();
        df.put("total", rep.docFilterTotal);           // 去重待过滤 doc 总数（未执行=0）
        df.put("kept", rep.docFilterKept);             // 过滤后保留数（未执行=0）
        df.put("calls", rep.docFilterCalls);           // 过滤判定批次数
        df.put("confirmRequired", rep.confirmRequired); // true=总量超上限且未确认：ranked 为未过滤全量，带 confirm=true 重发执行
        out.put("docFilter", df);
        if (rep.catScopeNode != null) {
            out.put("catScope", rep.catScopeNode);       // 类目意图命中节点（null=未命中，正常下行）
            out.put("catScopeDocs", rep.catScopeDocs);   // 命中节点子树全量 doc 数（未过滤直接全量返回）
        }
        out.put("steps", questStepsJson(tree, rep.steps, contents));
        out.put("stats", tree.statsLine());
        return out;
    }

    /** quest 轨迹 JSON：通用字段同 stepsJson；DOC_FILTER 步骤另附每条 doc 的原文与判定详情
     *  （content=doc 原文、p=判定 P(相关)、kept=是否过 docFilterGate 采纳线——viz 点击展开逐条查看，
     *  含被滤掉的 doc：ranked 只露过门内容，被判掉的只在轨迹详情可见）。 */
    private static List<Object> questStepsJson(SemQuestTree tree, List<SemQuestTree.Step> steps,
                                               Map<String, String> contents) {
        double gate = tree.docFilterGate();
        List<Object> out = new ArrayList<Object>();
        for (SemQuestTree.Step s : steps) {
            LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("node", s.node);
            m.put("probs", s.probs);
            if (s.choice != null) {
                m.put("choice", s.choice);
                m.put("confidence", s.confidence);
            }
            m.put("latencyMs", s.latencyMs);
            m.put("inputTokens", s.inputTokens);
            m.put("outputTokens", s.outputTokens);
            if ("DOC_FILTER".equals(s.node) && s.probs != null && !s.probs.isEmpty()) {
                List<Object> docs = new ArrayList<Object>();
                for (Map.Entry<String, Double> e : s.probs.entrySet()) {
                    LinkedHashMap<String, Object> d = new LinkedHashMap<String, Object>();
                    d.put("docId", e.getKey());
                    d.put("content", contents.get(e.getKey()));
                    d.put("p", e.getValue());
                    d.put("kept", Boolean.valueOf(e.getValue() != null && e.getValue() >= gate));
                    docs.add(d);
                }
                m.put("docs", docs);
            }
            out.add(m);
        }
        return out;
    }

    private static String text(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (!(v instanceof String) || ((String) v).trim().isEmpty()) {
            throw new IllegalArgumentException("缺必填字段: " + key);
        }
        return (String) v;
    }

    /** Java 8 无 InputStream.readAllBytes，手读请求体。 */
    private static String readBody(HttpExchange ex) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        InputStream in = ex.getRequestBody();
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), UTF8);
    }

    private static String param(HttpExchange ex, String key) throws IOException {
        String q = ex.getRequestURI().getRawQuery();
        if (q == null) return null;
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) continue;
            if (URLDecoder.decode(pair.substring(0, eq), "UTF-8").equals(key)) {
                return URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
            }
        }
        return null;
    }

    /** 路径参数解析（同名消歧主通道）：JSON 数组字符串 → 祖先名列表（不含 ROOT）；非法/缺失返回 null。 */
    private static List<String> pathParam(HttpExchange ex, String key) throws IOException {
        String v = param(ex, key);
        if (v == null || v.trim().isEmpty()) return null;
        return parsePath(v);
    }

    /** 请求体路径解析：path 键为 JSON 字符串数组。 */
    private static List<String> pathOf(Map<String, Object> req) {
        Object p = req.get("path");
        if (!(p instanceof String) || ((String) p).trim().isEmpty()) return null;
        return parsePath((String) p);
    }

    private static List<String> parsePath(String json) {
        try {
            Object o = Json.parse(json);
            if (!(o instanceof List)) return null;
            List<String> out = new ArrayList<String>();
            for (Object seg : (List<?>) o) {
                if (!(seg instanceof String) || ((String) seg).trim().isEmpty()) return null;
                out.add(((String) seg).trim());
            }
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            return null;   // 非法 path 回退按名（旧客户端兼容）
        }
    }

    private SemQuestServer() {
    }
}
