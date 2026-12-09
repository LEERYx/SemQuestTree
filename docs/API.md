# SemQuestTree HTTP API

可视化服务（`org.example.SemQuestServer`）同时就是一套完整的 REST API：建表、管树、落位、检索全部走 HTTP，任何语言的后端都能直接调用。Java 后端可参考自带客户端示例 `org.example.SemQuestClient`（零依赖，拷走即用）。

## 通用约定

- Base URL：`http://localhost:8787`（`server.port` 可改）；所有请求/响应均为 UTF-8 JSON
- 认证：无，且服务监听全部网卡（局域网内可直接访问）。仅本机自用无所谓；要对外/跨网段暴露，请在前面加网关做鉴权
- 并发模型：**同一张表的所有请求按表级锁串行执行**（不同表并行），客户端无需自己加锁；同表长判定会排队，慢模型下高并发请按表分片
- 错误统一为 `{"error":"原因"}`，状态码：400 参数非法 / 404 资源不存在 / 405 方法不对 / 500·502 判定调用失败
- 花费标注：**[模型]** 会发起决策模型请求（当前后端计费），**[免费]** 零模型调用
- `mode`（noul 多选分支 / choice 单选逐层）建表时定死，之后不可改

---

## 一、表管理 `/api/tables`

### GET /api/tables [免费]

列出全部表。

**出参**：数组，每项

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | string | 表 ID（tables/&lt;id&gt;.json） |
| `name` | string | 表名（全局唯一） |
| `mode` | string | `noul` \| `choice` |
| `note` | string | 备注 |
| `createdAt` | number | 创建时间毫秒 |
| `demo` | boolean | 是否 demo 表（`--reseed` 会重播） |
| `docCount` | number | 落位条数 |

### POST /api/tables [免费]

建表。**入参** `{name, mode, note?}`：`mode` 必填 `noul` 或 `choice`；`note` 可选。

**出参**：同上单条 tableMeta。

**错误**：400 缺 name / mode 非法 / 表名已存在。

### PUT /api/tables?id=X [免费]

改表名与备注（mode 改不了）。**入参** `{name?, note?}`，只发要改的字段。

**出参**：改后 tableMeta。**错误**：404 未知表；400 空名 / 与其他表重名。

### DELETE /api/tables?id=X [免费]

删表：内存移除 + 删除 `tables/<id>.json`（整棵树与落位数据）。

**出参**：`{"ok":true,"id":"..."}`。**错误**：404 未知表。

### 存档与读档 `/api/archives` [免费]

**按表隔离**的全表快照：存档把**当前表**的完整信息（结构判据、落位内容、主语、增长/修改记录）按表持久化同款全量结构打包为 `archives/<tid>/<aid>.json`（tmp+move 原子落盘）；读档把该表零模型回放重建整体替换（表名/备注一并回到快照时刻），**其余表不动**。删表时该表的存档目录一并清掉（存档随表走）。

### GET /api/archives?tid=&lt;id&gt; [免费]

该表存档清单，按时间倒序（坏存档文件跳过）。**出参**：数组，每项

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | string | 存档 ID（`archives/<tid>/<id>.json`） |
| `name` | string | 存档名称 |
| `note` | string | 存档备注（可为空） |
| `time` | number | 存档时间毫秒 |

### POST /api/archives [免费]

存当前表快照。**入参** `{tid, name?, note?}`：名称可自定义，留空用默认（`存档-yyyyMMdd-HHmm`）；备注可选。

**出参**：`{id, name, note, time, tables}`（tables 恒为 1）。**错误**：400 未知表 / 缺参数。

### PUT /api/archives?tid=&lt;id&gt;&amp;id=&lt;aid&gt; [免费]

改存档备注。**入参** `{note}`：只换文件内 note 字段，快照正文不动。**出参**：`{"ok":true}`。

### DELETE /api/archives?tid=&lt;id&gt;&amp;id=&lt;aid&gt; [免费]

删除存档（只删该存档文件，表不动）。**出参**：`{"ok":true}`。**错误**：400 缺参数 / 存档不存在。

### POST /api/archives/restore [免费]

读档恢复该表。**入参** `{tid, id}`。

**出参**：`{"ok":true,"name":"...","restored":1}`。**错误**：400 未知表 / 存档不存在 / 存档文件缺 table。

**注意**：读档把该表整体覆盖回快照时刻（表名/备注一并回退）且不可撤销（viz 页面在读档前有二次确认）；恢复走零模型回放重建，与重启装载同一路径，恢复后回退快照栈清空。

---

## 二、结构与节点 `/api/t/<id>/…`

节点对象统一形态：`{name, leaf(是否叶), other(是否兜底叶), yes?(正向判据), no?(反向判据), docCount(本节点落位条数)}`。兜底叶（`X_OTHER`）没有判据字段。

### GET /api/t/&lt;id&gt;/meta [免费]

表元信息。**出参**：tableMeta 全字段 + `meta`：`{backend, mode, noulGate, choiceGate, docCount}`。

### GET /api/t/&lt;id&gt;/tree [免费]

全树结构（不含正文，正文走 leaf）。**出参**：`meta` 同上 + `root`（节点对象递归含 `children`，兜底叶排在子节点末位）+ `tableId` / `name` / `note`。

### GET /api/t/&lt;id&gt;/node?name=X [免费]

单层展开（viz 左键一层就是它）。`name` 缺省取 ROOT。

**出参**：`meta` + `node`：节点对象 + `children`（只含直接子节点，不带孙）。

**错误**：404 未知节点。

### GET /api/t/&lt;id&gt;/leaf?name=X [免费]

节点详情（叶与内部节点共用）。

**出参**：`{name, leaf, other, path(根到此的节点名数组), yes?, no?, docs:[{id,content}]}`；内部节点另有 `children` 与 `docTotal`（子树落位去重合计——一 Doc 落多叶只计一次，与各叶直加不同）。

**错误**：404 未知节点 / 缺 name。

### GET /api/t/&lt;id&gt;/docs?node=X [免费]

节点直取：指定节点（叶或内部节点）返回其子树内全部叶的落位内容，零模型调用。`limit` 可选（默认 500）、`offset` 可选（默认 0，翻页用），返回 docs[offset, offset+limit) 区间，未取完给 `truncated:true`。

**出参**：`{node, leaves:[子树叶名 DFS 序（含兜底叶）], total(去重总数), docs:[{id, content, viaLeaves:[该文档全部落位叶名]}], truncated?}`——文档按叶 DFS 顺序去重（一 Doc 多叶只出一次）；兜底叶内容包含在内，viaLeaves 露出 `X_OTHER` 后缀可辨。

**错误**：400 未知节点 / 缺 node / limit 非法；405 非 GET。

### POST /api/t/&lt;id&gt;/node [模型]

增长节点 = 补层挂靠。**入参** `{parent, name, yes, no}`：

- noul 表：`yes`（正向判据）必填，`no` 留空自动生成否定侧
- choice 表：`yes`（选项描述）可空，留空用选项名本身

创建后父节点存量逐条重判回填：过门/胜出迁入新叶并挪出兜底叶。父为内部节点=补层（挂新叶+兜底叶）；父为叶=分化。首个分支创建时自动生成该层兜底叶。

**出参**：`{parent, node(新节点名), moves:[{docId, prob, moved}], judged(重判条数), moved(迁入条数)}`。

**错误**：400 缺字段 / 未知父节点 / 节点名已存在。**花费**：每条存量 1 次判定请求（新节点本身不判）。

### PUT /api/t/&lt;id&gt;/node [免费]

修改节点（改名/改判据），零模型调用、不重判已落位。**入参** `{name, newName?, yes, no}`（`newName` 不发=不改名；改 yes/no 传新文本）。

**出参**：`meta` + `{oldName, newName, parent, yes, no}`。改名连带更新落位指针与兜底叶名，修改记录随快照持久化、重启自动回放。

**错误**：400 未知节点 / 重名 / 根节点改名等。

### DELETE /api/t/&lt;id&gt;/node?name=X [免费]

删除节点整个子树（含各级兜底叶），清理相关落位指针，孤儿正文从索引移除；增长/修改记录同步过滤。

**出参**：`meta` + `{parent, removed(被删节点名数组), docsRemoved(随之移除的正文 ID)}`。

**错误**：400 根节点与兜底叶不可直接删 / 末位分支受兜底落位护栏保护。

### DELETE /api/t/&lt;id&gt;/doc?name=X [免费]

删除一条落位（零模型调用）：从其全部落位叶上摘下并移出索引，此后不再被任何检索命中；树结构不动。

**入参**：`name` = 文档 ID（add 时自带的或自动生成的 `U-…`）。

**出参**：`meta` + `{id, removedLeaves(原落位叶名), stats}`。

**错误**：400 缺 name / 未知 ID；405 非 DELETE。

---

## 三、判定 `/api/t/<id>/…`

### POST /api/t/&lt;id&gt;/add [模型]

落位：一条语料沿判据树下行落进叶。**入参** `{content, id?}`：`id` 缺省自动生成 `U-<36进制时间戳>`；**同 id 重落 = 替换旧落位**（先摘旧指针再落位）。

**数据驱动生长**（`growth.enabled=true` 时）：本条落位全为兜底（树里没有能承接这条内容的类别，含空树根叶）→ 服务端按**本条内容**调生成模型提出 ≤`growth.maxNew` 个新分支逐个验收入树；任一收编即响应 `leaves` 换为新枝、记 grown（auto 标记，重启零模型回放）并挂 `growthStep`；全部未收编则分支当场回滚、本条留在原兜底叶数据不丢。生成模型经 `growth.model` 配置、生长提示词经 `growth.prompt`（键值=提示词文件路径，`prompts/` 目录一文件一提示词，构造时读取；缺失/空白 → 本步放弃，原因写进 `growthStep.failed`，均可热载、装载失败保留旧值）；思考型模型可用 `growth.thinking`（none/low/medium/high）+ `growth.maxTokens` 压住输出量——该次生成占 add 总耗时九成以上，实测 qwen3.7-flash 由 38.6s 降到 5.7s（生成 3066 → 122 token）。失败原因（该层分支已满 / 缺 openrouter 凭据 / 生长提示词装载失败 / 生成调用失败）也写进 `growthStep.failed`。

**节点延伸（深度生长）**：落位叶存量超过水位（`growth.splitAt × growth.splitFactor`，默认 255×0.7=178）时自动提交后台延伸任务——把拥挤叶串行拆细出下一层（不阻塞本请求），详见下方 `/extend`。

**出参**：`meta` + `{id, leaves(生长收编后为新枝), steps, growthStep?, stats}`。`growthStep`：`{parent, genTokens, genInTokens, genOutTokens, genMs, kept(收编保留数), branches:[{name, yes, prob(验收 P)}], failedBranches(已回滚分支), failed(放弃原因)}`。

**错误**：400 缺 content / JSON 非法；502 判定调用失败（超时、上游报错）。

### POST /api/t/&lt;id&gt;/addBatch [模型]

批量导入：`docs` 里每条独立落位，**单条失败不牵连整批**，全部结束后统一落盘一次。**入参** `{docs:[{id?, content}…]}`，单次上限 500 条（超出 400）；条目缺 `content` 记入 `failed` 继续。

**出参**：`meta` + `{total, added, failed:[{index, id?, error}], results:[{id, leaves, steps, growthStep?}], stats}`——每条独立触发数据驱动生长（同 add，卡片挂在该条行下）。

**错误**：400 缺 docs / docs 空 / 超 500 条；单条判定失败进 `failed` 而非整体报错。

### GET /api/t/&lt;id&gt;/extend [免费]

节点延伸状态（viz 进度条轮询）。**出参** `{tableId, phase(idle/running/done/error), node, round, maxRounds, rejudged, totalDocs(进度=rejudged/totalDocs，全程累计口径，多轮单调不回跳), keptBranches, movedDocs, rolledBack, genIn(累计生成 tokens in), genOut(累计生成 tokens out), current(当前动作文案), result(结束原因/错误), startedAt, finishedAt}`。仅内存态不落盘，重启归 idle。

### POST /api/t/&lt;id&gt;/extend [模型]

手动触发节点延伸：`{node}` 对该节点后台串行拆细——**手动触发即强制拆细，不受水位限制**（水位仅作用于自动触发）；每轮「快照 → 生成 1 个更细子类 （层级无关模板 `growth.extend.prompt`，`{parentYes}` 约束子类比父类细一层）→ 入 树 → 该节点存量逐条重判过门迁入 → 基于最新树状态下一轮」，直至存量不足 2 条 / 生成器 返回空（无更细区分）/ 达 `growth.extend.maxNew`；轮内零收编整枝回滚（undoGrow 零模型）。全程后台单工执行（模型调用不持表锁），add/quest 照常并行；`growth.enabled` 或 `growth.extend` 关闭时任务即停。仅 noul 表（choice 表 400）；对兜底叶触发 400（请对其父节点触发）；节点无存量 400。提示词层级无关：不写死「第几层」，2、3、4…层同一模板递 复用。

**出参**：202 `状态快照 + alreadyRunning:false`（已受理）；200 `alreadyRunning:true`（已在跑，幂等）。**错误**：400 缺 node / 节点不存在 / 兜底叶 / 节点无存量 / choice 表。

### POST /api/t/&lt;id&gt;/quest [模型]

检索（纯读）：自然语言查询沿判据树语义下行，命中叶上的文档按分排序返回——查不到就是查不到，**不为查询改树**（生长只在 add/addBatch 落兜底时触发）。**doc 直取**：查询与某条 doc 的 id 或原文（trim 后精确一致）完全一致时不调模型，直接返回该 doc 的落位（`fastPath:true`、`locate`="id"|"content" 标记命中方式、同原文多 doc 全返回、score=落位叶数、stats 标「doc 直取 · N 条 · 零模型调用」）。**节点名直取**：查询与节点名完全一致时不调模型，直接返回该节点子树全部叶的落位内容（复用节点直取；`fastPath:true`、`steps` 空数组、`matchedLeaves`=子树叶名、score=文档在子树内的落位叶数、stats 标「节点直取 · N 条 · 零模型调用」）。noul 检索与落位同条件镜像：某层零分支过门即命中该层兜底叶（`X_OTHER`），其存量文档照常返回；choice 单路径，途中胜出兜底项即无命中。查询结果缓存：同一条查询（原文完全一致）再次检索时直接返回上次结果（`fastPath:true`，零模型调用，`steps` 为首次慢路轨迹的原样复放），noul / choice 均生效。缓存按命中次数排序淘汰（调用最多的条目最不易淘汰，次数最少的先出局），容量 `questCacheSize` 在 semquest.properties 配置（默认 256，0=关闭），保存配置热载；**任何表变更（落位 / 加改删节点 / 调门控 / 提示词热载）即清空该表全部缓存**，缓存仅内存不落盘。

**入参** `{query, confirm?}`（confirm 默认 false：doc 过滤待过滤总量超 `docFilter.maxDocs` 时须置 true 才执行，见下）。

**出参**：

| 字段 | 说明 |
| --- | --- |
| `query` | 原查询 |
| `fastPath` | true = 缓存直出 / doc·节点直取（零模型调用，结果与首次判定一致） |
| `locate` | 仅 doc 直取："id"\|"content" 命中方式 |
| `matchedLeaves` | 命中叶名（noul：过门分支，某层零分支过门时含该层兜底叶；choice：单路径末叶） |
| `ranked` | `[{docId, score, viaLeaves(该文档命中的叶), content, docP}]`；score：noul=命中叶数，choice=路径各层胜出概率连乘；docP=doc 过滤判定的 P(相关)（未执行过滤恒 1.0） |
| `docFilter` | doc 过滤摘要 `{total(去重待过滤数), kept(过滤后保留数), calls(判定批次数), confirmRequired}`；未开启/未执行时 total/kept/calls 为 0 |
| `steps` | 判定轨迹（缓存直出时为首次慢路轨迹的复放；doc 过滤每批一条 `node=DOC_FILTER` 的轨迹，见下） |
| `stats` | 本次会话累计账单文本行（缓存直出零调用，不计入） |

**doc 过滤（confirmRequired 流程）**：`docFilter=true` 开启后（semquest.properties 热载），查询下行命中叶后对叶内内容逐条判定「与查询相关」，P(相关) ≥ `docFilterGate` 才进 `ranked`——层判定只保证叶子相关（「车」叶），doc 过滤补齐判定链最后一环（只放行「火车」）。跨命中叶去重后按 `docFilter.batch` 分批打包判定（判据模板 `prompt.docfilter.criterion`，doc 原文按 `docFilter.maxLen` 截断）；待过滤总量超过 `docFilter.maxDocs` 且 `confirm=false` 时返回 `confirmRequired:true`（`ranked` 保持未过滤全量、结果不入缓存），客户端向用户确认花销后带 `confirm:true` 重发才执行。

**错误**：400 缺 query；500 判定调用失败。

### `steps` 判定轨迹（add/quest 共用）

每层一个元素：`{node(层节点名), probs:{节点名: P(yes) 或各项概率}, latencyMs, inputTokens, outputTokens}`；choice 模式额外带 `choice(胜出选项)` 与 `confidence(置信度)`。

quest 的 doc 过滤批次轨迹（`node=DOC_FILTER`，probs key=docId）另附 `docs` 逐条详情：`[{docId, content(doc 原文), p(P(相关)), kept(是否过 docFilterGate 采纳线)}]`——viz 轨迹里可点击展开逐条查看；**被滤掉的 doc 不进 `ranked`，只在轨迹详情可见**。

### POST /api/t/&lt;id&gt;/gate [免费]

调门控，随表落盘，只影响其后的判定、不重排已落位。**入参**：noul 表 `{noulGate: 0.5~1}`；choice 表 `{choiceGate: 0~1}`（发错键 400）。

**出参**：`meta`（新门控值在内）。

---

## 四、模型后端（全局，跨表生效）

### GET /api/models?provider=X [免费]

决策模型列表。`provider` 缺省=当前后端。

**出参**：`{provider, source, current, models:[...]}`。`source`：`config`（properties 手动清单优先）> `upstream`（上游实时拉取，openrouter 按决策模态过滤）> `fallback`（内置 32 款快照）。models 条目：`{id, name?, free?, decisions?}`（`decisions:true` 表示决策端点模型）。

> 注意：**「目录在列 ≠ 端点活着」**，免费款会上下线，切换后真正调用才验证。

### GET /api/model [免费]

当前后端：`{backend, provider, model}`。

### POST /api/model [免费]

热切换 `{provider, model}`：仅校验凭据非空并替换通道，不发推理。provider 可选 `mock | jev | openrouter | bailian`（mock 零凭据关键词匹配，体验/测试用）。

**出参**：`{backend, provider, model}`。**错误**：400 未知 provider / 缺凭据（key 是否有效在真正判定时才暴露，401=key 错、403=无额度）。

### GET /api/growth [免费]

自我生长开关/生成模型有效值 + openrouter chat 模型清单（生成模型目前仅支持 openrouter）：`{enabled, model, hasKey, source, models}`。有效值 = viz 🌱 运行时覆盖优先，回退 `growth.enabled` / `growth.model` 配置（热载）；`hasKey` = openrouter 凭据是否已配。models 清单：`growth.models` 手动清单（`config`）> 上游 `/api/v1/models` 零 token 公开元数据（`upstream`，免费款排前）> 静态候选（`fallback`）；当前生效模型缺席时置顶补入，条目 `{id, name?, free}`。

### POST /api/growth [免费]

运行时热改 `{enabled?, model?}`（至少一项）：替换内存覆盖，零推理，立即生效；重启回 `growth.*` 配置值。两字段均可选，仅出现的字段被覆盖（enabled 须为布尔，字符串等错型报 400）。

**出参**：`{enabled, model, hasKey}`。**错误**：400 两字段全缺 / enabled 非布尔。

---

## 调用示例（curl）

```bash
# 建表 → 加分支 → 批量导入 → 检索（同款查询第二次起缓存直出，零模型调用）
curl -s http://localhost:8787/api/tables -d '{"name":"售后问题","mode":"noul","note":"演示"}'
curl -s http://localhost:8787/api/t/<id>/node -d '{"parent":"ROOT","name":"退款","yes":"用户明确要求退钱退款"}'
curl -s http://localhost:8787/api/t/<id>/addBatch -d '{"docs":[{"id":"Z-001","content":"我要退钱，不然投诉你们"},{"content":"物流十天下单还没发货"}]}'
curl -s http://localhost:8787/api/t/<id>/quest -d '{"query":"有没有人要求退款的"}'
```

零依赖 Java 调用见 [`org.example.SemQuestClient`](../src/main/java/org/example/SemQuestClient.java)（连同 `Json.java` 两个文件拷进你的后端即可），`main()` 里有从建表到检索的完整演示。
