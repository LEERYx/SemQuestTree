package org.example;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicLong;
import org.example.SubjectRouting.Mode;

/**
 * 问义树（SemQuestTree）：预制判据树当索引、noul 多选下行取代哈希定位的语义检索器。
 *
 * <p>存储规则（对表范式的替换）：节点 = 判据 + 子指针，叶 = 指针集（正文单存于 Doc），
 * 一叶可多枝（noul 多选落位）。判定推迟到查询时——add 是内容下行，quest 是查询下行，
 * 读写同构，同一套路由代码，仅 V2 规则文本不同。
 *
 * <p>每层固定一个「都不相关」兜底叶（name + {@value #OTHER_SUFFIX}）：noul 判定请求只含真实子判据
 * （兜底不出题）；choice 判定每层显式含兜底选项（归一化逃逸口）。落位与检索同条件镜像——
 * add 时该层无真实子判据过门即落兜底叶（保证必落位），quest 时该层无真实子判据过门即命中兜底叶；
 * choice 检索单路径，胜出兜底项即止（不命中兜底叶）。
 *
 * <p>层级分支由 schema JSON 预制（类似 MySQL 建表的字段声明）。
 * 判据语言随子树：节点可自带 ruleAdd/ruleSearch 覆盖本子树的规则文本，缺省继承全局；
 * 节点只存单份属性解释（add 字段，语义域的抽象描述句），判定时由两侧模板各投影一次：
 * add 判据（内容与该含义是否有关，落位门控）与 search 判据（查询与该抽象哪怕一丝关联，检索门控）；
 * no 判据由 no 模板现场推导（"并非…"），不存储。双门控分离：addGate 从严、questGate 从松。
 * 兜底叶不设判据（choice 以 prompt.choice.other 提示词文件文案作其选项描述）。
 *
 * <pre>
 *   SemQuestTree tree = SemQuestTree.load(Path.of("driver-intent-schema.json"), new JevBackend(cfg, 30000), 0.5, 0.3);
 *   AddReport  a = tree.add("T-0317", "This order only pays 1,200… bump it to 1,500, or I'll only load 8 tons… don't blame me when the delivery runs late.");
 *   QuestReport q = tree.quest("Find drivers who ask for a higher rate and also want to load less.");
 * </pre>
 */
public final class SemQuestTree {

    /** 兜底叶后缀：节点 PRICE 的兜底叶名为 PRICE_OTHER。 */
    public static final String OTHER_SUFFIX = "_OTHER";

    /** 分区层无主语容器节点名（路由层节点：无判据不参与判定，无主语内容落其下；落位懒创建/重组建齐）。 */
    public static final String NO_SUBJECT_NODE = "无主语节点";

    /** 判定任务侧别：取 add（落位/回填）还是 search（检索）那套提示词模板。 */
    public enum Task { ADD, SEARCH }

    // ── 判定提示词（系统侧组装文案，semquest.properties 热载）───────

    /**
     * 系统侧判定提示词：结构化判定方言里由服务组装的文案。判据属性解释与规则文本归树（节点数据），不在这里。
     * 占位符：{name}=分支名、{node}=层节点名、{add}=节点属性解释（包裹后判据文本）。全部字段必填（null/空白即抛
     * IllegalArgumentException）——正文一律来自 semquest.properties 的 prompt.* 键指向的提示词文件
     * （PromptLoader 装载），代码零内置文本、零默认回退。
     * 必列键：prompt.rule.{add,search}、prompt.noul.add.instructions、prompt.noul.add.criterion、
     * prompt.noul.search.criterion、prompt.noul.search.query、prompt.choice.{add.root,add.node,other}、
     * prompt.noul.no.{han,latin}；另 3 个可选分野键（prompt.noul.search.instructions、
     * prompt.choice.search.{root,node}）未配置即继承 add 侧同键（PromptLoader 解析）。
     * 判据本体是节点上的单份属性解释，判定前由两侧模板各投影一次：落位侧 addCriterion（add 判据：内容与该含义是否有关）、
     * 检索侧 searchCriterion（search 判据：查询与该抽象哪怕一丝关联）——add 归类、search 求关联，两侧语义分野由模板措辞保证；
     * no 判据由 prompt.noul.no.{han,latin} 模板对包裹后判据现场推导（"并非…"），节点不存储 no 侧文本。
     * questQuery
     * 包裹检索请求原文（{query}=查询原文）——两侧框架配套，给判据框架里的「该查询」提供指代源，
     * 使「所有悲伤的话」这类泛查询能过机制描述型判据——框架落在模型真正读的字段里。
     * 两对框架 noul 与 choice 检索共用（choice 的 content=questQuery 包裹、选项描述=criterion 检索框架）。
     * noul instructions 仅 jev / respan 方言下发；openrouter（非 respan）与百炼下发的是判据文本（含包裹），此模板不影响它们。
     */
    public static final class Prompts {

        /** noul 判据包裹模板（{add}=属性解释、{name}=分支名）：落位侧 addCriterion（add 判据模板）、检索侧 searchCriterion（search 判据模板）。
         *  判据本体是单份属性解释，两侧模板各投影一次——add 侧正常判定姿态，search 侧寻找可能提供部分证据的分支；no 判据由 no 模板对包裹后判据现场推导。 */
        public final String noulSearchCriterion;
        /** noul 落位判据包裹模板（{add}=属性解释、{name}=分支名）：把属性解释转成落位判定任务；choice 落位不套用。 */
        public final String noulAddCriterion;
        /** 检索请求包裹模板（{query}=查询原文；noul 与 choice 检索共用）：给 criterion 检索框架里的「该查询」提供指代源。 */
        public final String noulSearchQuery;
        /** choice 根层问句。 */
        public final String choiceAddRoot;
        /** choice 子层问句模板（{node}=层节点名）。 */
        public final String choiceAddNode;
        public final String choiceSearchRoot;
        public final String choiceSearchNode;
        /** choice 兜底选项描述（criteria 里 X_OTHER 的文案）。 */
        public final String choiceOtherOption;
        /** no 侧自动生成模板（{add}=包裹后判据文本；NoulSpec.autoNo 用）：noulNoHan=判据含汉字时、noulNoLatin=纯西文时。 */
        public final String noulNoHan;
        public final String noulNoLatin;

        public final String docFilterCriterion;

        /** 类目意图题模板（{query}=检索原文、{criterion}=节点属性解释；prompt.quest.catscope 文件内容；null=禁用）。 */
        public final String catScopeCriterion;

        /** 主语归属判定题模板（{profile}=主语画像、{content}=doc 原文；prompt.subject.criterion 文件内容；null=禁用）。
         *  按画像判定该内容谈论的主体是否为此主语。 */
        public final String subjectCriterion;
        /** 主语画像增量抽取模板（{profile}=当前画像、{docs}=增量 doc；prompt.subject.profile 文件内容；null=禁用画像更新）。
         *  生成任务（走生成器非判定 backend）：当前画像+增量 doc → 新画像。 */
        public final String subjectProfileTemplate;
        /** 主语同一对象判定题模板（{profileA}/{profileB}=两画像；prompt.subject.sim 文件内容；null=禁用融合扫描）。
         *  两个画像是否描述同一对象（偏置宁可 no）。 */
        public final String subjectSimTemplate;
        /** quest 主语探测题模板（{subject}=正名、{aliases}=别名前5、{profile}=画像或字面、{query}=检索句；
         *  prompt.quest.subjects 文件内容；null=quest 主语探测环节禁用，分区检索只跑无主语节点）。 */
        public final String questSubjectsTemplate;

        /** 父⊇子包含验收题模板（{parentAdd}=父判据、{criterion}=子判据；prompt.dim.reduce.contain 文件内容；
         * null=禁用降维验收）。 */
        public final String reduceContainTemplate;

        /** 相关度 pair 题模板（首行=instructions 含 {b}=对照侧「节点名：判据」标注文本；基准判据走 state.content，
         * 后续 3 行=三档档位原文（索引 0/1/2），全文随 state.rule 共用、题内只留「：」前短标签；
         * prompt.dim.pair 文件内容；null=矩阵打分禁用）。 */
        public final String dimPairTemplate;

        /** 维度题模板（首行=instructions 含 {judge}=判据文本，后续 6 行=六档 criteria 选项描述；
         * growth.dim.question 文件内容，必配）。 */
        public final String dimTemplate;

        /**
         * 全字段必填（来自提示词文件内容，分野键继承已由 PromptLoader 完成）。
         * @param noulNoHan   no 侧模板（判据含汉字时；prompt.noul.no.han 文件内容）
         * @param noulNoLatin no 侧模板（纯西文判据时；prompt.noul.no.latin 文件内容）
         * @param docFilterCriterion doc 过滤判据模板（prompt.docfilter.criterion 文件内容；null=禁用 doc 过滤）
         * @param catScopeCriterion 类目意图题模板（prompt.quest.catscope 文件内容；null=禁用类目截断）
         * @param dimTemplate 维度题模板（growth.dim.question 文件内容；首行 instructions、后续 6 行档位描述，
         *                    score 题六档各一选项一次打分，响应期望分即维度分；不传父节点/递进约束，
         *                    child > parent 由调用方比较）
         */
        public Prompts(String noulSearchCriterion, String noulAddCriterion, String noulSearchQuery,
                       String choiceAddRoot, String choiceAddNode,
                       String choiceSearchRoot, String choiceSearchNode,
                       String choiceOtherOption, String noulNoHan, String noulNoLatin,
                       String docFilterCriterion, String dimTemplate, String catScopeCriterion,
                       String reduceContainTemplate, String dimPairTemplate,
                       String subjectCriterion,
                       String subjectProfileTemplate, String subjectSimTemplate,
                       String questSubjectsTemplate) {
            this.noulSearchCriterion = req(noulSearchCriterion, "prompt.noul.search.criterion");
            this.noulAddCriterion = req(noulAddCriterion, "prompt.noul.add.criterion");
            this.noulSearchQuery = req(noulSearchQuery, "prompt.noul.search.query");
            this.choiceAddRoot = req(choiceAddRoot, "prompt.choice.add.root");
            this.choiceAddNode = req(choiceAddNode, "prompt.choice.add.node");
            this.choiceSearchRoot = req(choiceSearchRoot, "prompt.choice.search.root");
            this.choiceSearchNode = req(choiceSearchNode, "prompt.choice.search.node");
            this.choiceOtherOption = req(choiceOtherOption, "prompt.choice.other");
            this.noulNoHan = req(noulNoHan, "prompt.noul.no.han");
            this.noulNoLatin = req(noulNoLatin, "prompt.noul.no.latin");
            this.docFilterCriterion = docFilterCriterion == null || docFilterCriterion.trim().isEmpty()
                    ? null : docFilterCriterion.trim();
            this.catScopeCriterion = catScopeCriterion == null || catScopeCriterion.trim().isEmpty()
                    ? null : catScopeCriterion.trim();
            this.reduceContainTemplate = reduceContainTemplate == null || reduceContainTemplate.trim().isEmpty()
                    ? null : reduceContainTemplate.trim();
            this.dimPairTemplate = dimPairTemplate == null || dimPairTemplate.trim().isEmpty()
                    ? null : dimPairTemplate.trim();
            this.subjectCriterion = subjectCriterion == null || subjectCriterion.trim().isEmpty()
                    ? null : subjectCriterion.trim();
            this.subjectProfileTemplate = subjectProfileTemplate == null || subjectProfileTemplate.trim().isEmpty()
                    ? null : subjectProfileTemplate.trim();
            this.subjectSimTemplate = subjectSimTemplate == null || subjectSimTemplate.trim().isEmpty()
                    ? null : subjectSimTemplate.trim();
            this.questSubjectsTemplate = questSubjectsTemplate == null || questSubjectsTemplate.trim().isEmpty()
                    ? null : questSubjectsTemplate.trim();
            this.dimTemplate = req(dimTemplate, "growth.dim.question");
        }

        /** 类目意图题（{query}=检索原文、{criterion}=节点属性解释包裹进题面）；模板未配置时调用方不应发起题。 */
        public String catScopeCriterion(String query, String criterion) {
            return catScopeCriterion
                    .replace("{query}", query == null ? "" : query)
                    .replace("{criterion}", criterion == null ? "" : criterion);
        }

        /** 主语归属判定题（{subject}=正名、{aliases}=别名前5、{profile}=主语画像、{content}=doc 原文）；模板未配置时调用方不应发起题。 */
        public String subjectCriterion(String subject, String aliases, String profile, String content) {
            return subjectQuestion(subjectCriterion, subject, aliases, profile, content);
        }

        private static String subjectQuestion(String template, String subject, String aliases, String profile, String content) {
            return template
                    .replace("{subject}", subject == null ? "" : subject)
                    .replace("{aliases}", aliases == null ? "" : aliases)
                    .replace("{profile}", profile == null ? "" : profile)
                    .replace("{content}", content == null ? "" : content);
        }

        /** quest 主语探测题（{subject}=正名、{aliases}=别名前5、{profile}=画像或字面、{query}=检索句）；
         *  模板未配置时调用方不应发起探测。 */
        public String questSubjects(String subject, String aliases, String profile, String query) {
            return questSubjectsTemplate
                    .replace("{subject}", subject == null ? "" : subject)
                    .replace("{aliases}", aliases == null ? "" : aliases)
                    .replace("{profile}", profile == null ? "" : profile)
                    .replace("{query}", query == null ? "" : query);
        }

        /** 主语画像增量抽取（{profile}=当前画像、{docs}=增量 doc 正文清单）；生成任务，模板未配置时调用方不应发起。 */
        public String subjectProfile(String profile, String docs) {
            return subjectProfileTemplate
                    .replace("{profile}", profile == null ? "" : profile)
                    .replace("{docs}", docs == null ? "" : docs);
        }

        /** 主语同一对象判定题（{profileA}/{profileB}=两画像）；模板未配置时调用方不应发起题。 */
        public String subjectSim(String profileA, String profileB) {
            return subjectSimTemplate
                    .replace("{profileA}", profileA == null ? "" : profileA)
                    .replace("{profileB}", profileB == null ? "" : profileB);
        }

        /** 单字段严格校验：代码零内置文本，任一提示词缺失即拒绝构造。 */
        private static String req(String s, String key) {
            if (s == null || s.trim().isEmpty())
                throw new IllegalArgumentException("判定提示词缺失: " + key + "（须指向提示词文件）");
            return s.trim();
        }

        /** noul 落位判据包裹：属性解释 → add 判据任务（{add}/{name} 可用；choice 不套用）。 */
        public String addCriterion(String add, String name) {
            return noulAddCriterion.replace("{add}", add == null ? "" : add).replace("{name}", name);
        }

        /** 存量重判判据包裹：addCriterion 模板中的「这条内容」替换为「」框起来的被判内容原文
         * （重判请求无 state，rule/content 均省略，内容随题走）；模板无该短语时内容前置。 */
        public String rejudgeCriterion(String add, String name, String content) {
            String base = addCriterion(add, name);
            String c = content == null ? "" : content.trim();
            String wrapped = "「" + c + "」";
            int at = base.indexOf("这条内容");
            return at < 0 ? wrapped + base : base.substring(0, at) + wrapped + base.substring(at + "这条内容".length());
        }

        /** 判据文本（choice 选项共用）：落位侧恒等属性解释直下；检索侧包 search 判据模板（{add}/{name} 替换）。 */
        public String criterion(Task task, String add, String name) {
            if (task == Task.ADD) return add == null ? "" : add;
            return noulSearchCriterion.replace("{add}", add == null ? "" : add).replace("{name}", name);
        }

        /** 检索请求文本：包裹模板 {query} 替换查询原文（仅检索侧，add 内容原文直下；noul 与 choice 共用）。 */
        public String questQuery(String query) {
            return noulSearchQuery.replace("{query}", query == null ? "" : query);
        }

        /** doc 过滤判据包裹（{yes}=doc 原文截断后）；docFilterCriterion 为 null 时调用方不应发起过滤。 */
        public String docFilterCriterion(String docText) {
            return docFilterCriterion.replace("{yes}", docText == null ? "" : docText);
        }

        /** choice 问句：根层用 root 问句，子层模板 {node} 替换层节点名。 */
        public String choiceQuestion(Task task, String node) {
            if ("ROOT".equals(node)) return task == Task.ADD ? choiceAddRoot : choiceSearchRoot;
            String tpl = task == Task.ADD ? choiceAddNode : choiceSearchNode;
            return tpl.replace("{node}", node);
        }

        /**
         * 维度 score 题组装：首行为题目指令（{judge} 替换判据文本），后续 6 行为六档选项描述（criteria 数组，
         * 索引即档位值）——一道 score 题六档各打分，响应期望分即维度分（方向一致：分数越高粒度越细）。
         */
        public NoulSpec dimSpec(String judge) {
            String j = judge == null ? "" : judge.trim();
            List<String> criteria = dimCriteria();
            return NoulSpec.score(dimTemplate.split("\n", 2)[0].replace("{judge}", j), criteria);
        }

        /** 维度题六档选项描述（模板非首行部分），须恰好 6 行（索引=档位值 0~5）。 */
        public List<String> dimCriteria() {
            List<String> out = new ArrayList<String>();
            String[] lines = dimTemplate.split("\n");
            for (int i = 1; i < lines.length; i++) {
                if (!lines[i].trim().isEmpty()) out.add(lines[i].trim());
            }
            if (out.size() != 6)
                throw new IllegalArgumentException("growth.dim.question 须首行 instructions + 6 行档位描述，当前描述 " + out.size() + " 行");
            return out;
        }

        /** 父⊇子包含验收题（{parentAdd}=父判据、{criterion}=子判据）；模板未配置时调用方不应发起题。 */
        public String reduceContain(String parentAdd, String criterion) {
            return reduceContainTemplate
                    .replace("{parentAdd}", parentAdd == null ? "" : parentAdd)
                    .replace("{criterion}", criterion == null ? "" : criterion);
        }

        /** 相关度 pair 题 instructions：{b}=对照侧「节点名：判据」标注、{same}=是否同主语 bool、{sim}=同主语时附加的「；主语名：清单」片段（否则空串）（基准判据在 state.content，调用方先截断超长判据）。 */
        public String dimPairInstructions(String b, String same, String sim) {
            return dimPairTemplate.split("\n", 2)[0]
                    .replace("{b}", b == null ? "" : b)
                    .replace("{same}", same == null ? "" : same)
                    .replace("{sim}", sim == null ? "" : sim);
        }

        /** 相关度 pair 题三档锚点原文（模板非首行部分），须恰 3 行（索引=分值锚点 0/1/2，响应期望分直接入阵）。 */
        public List<String> dimPairCriteria() {
            List<String> out = new ArrayList<String>();
            String[] lines = dimPairTemplate.split("\n");
            for (int i = 1; i < lines.length; i++) {
                if (!lines[i].trim().isEmpty()) out.add(lines[i].trim());
            }
            if (out.size() != 3)
                throw new IllegalArgumentException("prompt.dim.pair 须首行 instructions + 3 行档位描述，当前描述 " + out.size() + " 行");
            return out;
        }

        /** 逐题 criteria 短标签：取三档原文「：」前部分（共用判档标准走 state.rule，题内只需锚点标签）。 */
        public List<String> dimPairLabels() {
            List<String> out = new ArrayList<String>();
            for (String line : dimPairCriteria()) {
                int at = line.indexOf('：');
                out.add(at > 0 ? line.substring(0, at).trim() : line);
            }
            return out;
        }

        /** 共用判档标准（dim-pair 请求 state.rule）：三档原文按行拼接，一次请求只下发一份。 */
        public String dimPairRubric() {
            StringBuilder sb = new StringBuilder();
            for (String line : dimPairCriteria()) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
            return sb.toString();
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Prompts)) return false;
            Prompts p = (Prompts) o;
            return noulSearchCriterion.equals(p.noulSearchCriterion)
                    && noulAddCriterion.equals(p.noulAddCriterion)
                    && noulSearchQuery.equals(p.noulSearchQuery)
                    && choiceAddRoot.equals(p.choiceAddRoot)
                    && choiceAddNode.equals(p.choiceAddNode)
                    && choiceSearchRoot.equals(p.choiceSearchRoot)
                    && choiceSearchNode.equals(p.choiceSearchNode)
                    && choiceOtherOption.equals(p.choiceOtherOption)
                    && noulNoHan.equals(p.noulNoHan)
                    && noulNoLatin.equals(p.noulNoLatin)
                    && (docFilterCriterion == null ? p.docFilterCriterion == null
                        : docFilterCriterion.equals(p.docFilterCriterion))
                    && (catScopeCriterion == null ? p.catScopeCriterion == null
                        : catScopeCriterion.equals(p.catScopeCriterion))
                    && (subjectCriterion == null ? p.subjectCriterion == null
                        : subjectCriterion.equals(p.subjectCriterion))
                    && (subjectProfileTemplate == null ? p.subjectProfileTemplate == null
                        : subjectProfileTemplate.equals(p.subjectProfileTemplate))
                    && (subjectSimTemplate == null ? p.subjectSimTemplate == null
                        : subjectSimTemplate.equals(p.subjectSimTemplate))
                    && (questSubjectsTemplate == null ? p.questSubjectsTemplate == null
                        : questSubjectsTemplate.equals(p.questSubjectsTemplate))
                    && java.util.Objects.equals(dimPairTemplate, p.dimPairTemplate)
                    && dimTemplate.equals(p.dimTemplate)
                    && (reduceContainTemplate == null ? p.reduceContainTemplate == null
                        : reduceContainTemplate.equals(p.reduceContainTemplate));
        }

        @Override
        public int hashCode() {
            int h = noulSearchCriterion.hashCode();
            h = h * 31 + java.util.Objects.hashCode(dimPairTemplate);
            h = h * 31 + noulAddCriterion.hashCode();
            h = h * 31 + noulSearchQuery.hashCode();
            h = h * 31 + choiceAddRoot.hashCode();
            h = h * 31 + choiceAddNode.hashCode();
            h = h * 31 + choiceSearchRoot.hashCode();
            h = h * 31 + choiceSearchNode.hashCode();
            h = h * 31 + choiceOtherOption.hashCode();
            h = h * 31 + noulNoHan.hashCode();
            h = h * 31 + noulNoLatin.hashCode();
            return h * 31 + (docFilterCriterion == null ? 0 : docFilterCriterion.hashCode()) * 31
                    + (catScopeCriterion == null ? 0 : catScopeCriterion.hashCode())
                    + (reduceContainTemplate == null ? 0 : reduceContainTemplate.hashCode())
                    + (subjectCriterion == null ? 0 : subjectCriterion.hashCode())
                    + (subjectProfileTemplate == null ? 0 : subjectProfileTemplate.hashCode())
                    + (subjectSimTemplate == null ? 0 : subjectSimTemplate.hashCode());
        }
    }

    /** 当前判定提示词（全表共用一份；服务启动时从提示词文件装载注入，未注入不可判定——代码零内置文本）。 */
    private volatile Prompts prompts;
    // 启动和回退时矩阵可能先于提示词装载。
    private String matrixTemplate;

    /** 判定提示词取用：未注入即抛错（fail-fast，不静默回退任何内置文本）。 */
    private Prompts promptsOrThrow() {
        Prompts ps = prompts;
        if (ps == null)
            throw new IllegalStateException("判定提示词未注入：应经 setPrompts(PromptLoader.of(cfg)) 在服务启动时装载");
        return ps;
    }

    public Prompts prompts() {
        return prompts;
    }

    public void setPrompts(Prompts p) {
        if (p != null) {
            if (!java.util.Objects.equals(matrixTemplate, p.dimPairTemplate))
                dimMatrix.clear();
            matrixTemplate = p.dimPairTemplate;
            if (prompts != null && !java.util.Objects.equals(prompts.subjectSimTemplate, p.subjectSimTemplate))
                subjectMatrix.clear();
            this.prompts = p;
            bustQuestCache();   // 判定语义变了，缓存里的旧报告全部作废
        }
    }

    // ── 结构 ────────────────────────────────────────────────────────

    /** Optional, leaf-only second decision. The original add rule remains the routing rule. */
    static final class Admission {
        final String criterion;
        final double gate;

        Admission(String criterion, double gate) {
            if (criterion==null || criterion.trim().isEmpty())
                throw new IllegalArgumentException("收编判据不能为空");
            if (!(gate>0 && gate<=1))
                throw new IllegalArgumentException("收编门槛须大于 0 且不超过 1");
            this.criterion=criterion.trim();
            this.gate=gate;
        }

        void writeTo(Map<String,Object> out) {
            out.put("admission",criterion);
            out.put("admissionGate",gate);
        }
    }

    /** 树节点：children 为空即叶（叶挂 Doc 指针）；internal 懒挂一个兜底叶。 */
    public static final class SemNode {
        public String name;           // 非 final：右键「修改节点」可改名（连带兜底叶）
        /** 节点稳定 id（落位指针 doc.leaves 的持久化引用）：改名/主语融合改名/分区重组都不影响，
         *  跨重启随 schema 快照恢复（parseNode 读快照 id 覆写）；新节点 id 基数取当前毫秒，与历史快照天然不撞。 */
        public String id = newNodeId();
        public String add;            // 属性解释：该节点语义域的抽象描述句（add/search 双模板投影的本体；
                                      // 判定时由模板包裹成 add 判据与 search 判据，no 判据由 no 模板现场推导——不存储）
        public double dim;            // 维度分 0~5（0=未评）：判据的语义粒度，越低越宽泛越高越细致；
                                      // 生长验收时由维度打分写入，硬约束：子节点维度 > 父节点维度
        public final boolean other;   // 是否兜底叶
        public final String ruleAdd;    // 子树规则覆盖（如中文子树四层全中文）；null 继承上层规则
        public final String ruleSearch;
        /** 归属主语指针（可 null=无主语判据）：可解引用取主语画像/别名；判定题面组装时动态拼「主语：… 判据 …」（§2.2）。 */
        public String subject;
        public final List<SemNode> children;
        public final List<Doc> docs = new ArrayList<Doc>();   // 仅叶使用
        Admission admission;
        boolean checksAdmission() { return admission!=null && isLeaf() && !other && add!=null; }
        SemNode existingOther() { return otherLeaf; }
        private SemNode otherLeaf;                            // 仅内部节点懒创建

        SemNode(String name, String add, boolean other, List<SemNode> children) {
            this(name, add, other, children, null, null);
        }

        SemNode(String name, String add, boolean other, List<SemNode> children,
                String ruleAdd, String ruleSearch) {
            this.name = name;
            this.add = add;
            this.other = other;
            this.children = children;
            this.ruleAdd = ruleAdd;
            this.ruleSearch = ruleSearch;
        }

        // 仅保留最近 32 次实际下探的子节点 ID，不保存查询正文。层结构变化后重新采样。
        private final List<Set<String>> routes = new ArrayList<>();
        private List<String> routeChildren;

        private synchronized void rememberRoute(List<SemNode> hits) {
            List<String> current = new ArrayList<>();
            for (SemNode child : children) current.add(child.id);
            if (!current.equals(routeChildren)) {
                routes.clear();
                routeChildren = current;
            }
            Set<String> ids = new LinkedHashSet<>();
            for (SemNode hit : hits) ids.add(hit.id);
            if (routes.size() == 32) routes.remove(0);
            routes.add(ids);
        }

        // 保持召回时，旧路径中至少一个成员被访问的比例是新父放行率的下界。
        // 用判据字符数估计相对开销，忽略请求固定开销，只有乐观估算仍无收益才拒绝。
        synchronized boolean noRoutingSavings(List<String[]> members, String parentAdd) {
            if (routes.size() < 8) return false;
            List<String> current = new ArrayList<>();
            for (SemNode child : children) current.add(child.id);
            if (!current.equals(routeChildren)) return false;
            Set<String> ids = new LinkedHashSet<>();
            int size = 0;
            for (String[] member : members) {
                ids.add(childIn(this, member[0]).id);
                size += member[1].length();
            }
            int visits = 0;
            for (Set<String> route : routes) if (!Collections.disjoint(route, ids)) visits++;
            return size * (1.0 - (double) visits / routes.size()) <= parentAdd.length();
        }

        boolean isLeaf() {
            return children.isEmpty();
        }
    }

    /** 节点 id 生成器：基数取类加载时刻毫秒——同进程递增唯一，跨重启新 id 仍大于全部历史快照 id（无需校准）。 */
    private static final AtomicLong NODE_ID = new AtomicLong(System.currentTimeMillis());

    private static String newNodeId() {
        return "n-" + NODE_ID.incrementAndGet();
    }

    /** 正文单存：叶里只放 Doc 指针；leaves 记录落位叶节点 id（一 Doc 可多叶）——同名叶按名持久化有歧义，
     *  指针一律存 id：快照 leaves 键存反查名（人读），leafIds 键存 id（回放真源）。
     *  seq=全局自增时间索引（画像增量窗口按 seq 区间取增量）；subjects=归属主语名集（null=暂无归属）。 */
    public static final class Doc {
        public final String id;
        public final String content;
        public final long seq;
        public List<String> subjects;   // 可 null：无主语归属
        final LinkedHashSet<String> leaves = new LinkedHashSet<String>();   // 落位叶节点 id（SemNode.id）

        Doc(String id, String content, long seq) {
            this.id = id;
            this.content = content;
            this.seq = seq;
        }
    }

    // ── 过程报告 ────────────────────────────────────────────────────

    /** 一次批量判定的轨迹：发生在哪个节点、每题 P(yes)、延迟与 token。choice 题型另记选中项与置信度。 */
    public static final class Step {
        public String supplement;
        public final Double upstreamCostUsd;
        public final String requestId;
        public final String node;
        public final Map<String, Double> probs;
        public final long latencyMs;
        public final int inputTokens;
        public final int outputTokens;
        public final String choice;      // choice 题型：选中项；noul 为 null
        public final double confidence;  // choice 题型：置信度；noul 为 0

        Step(String node, NoulReply r) {
            this.node = node;
            this.upstreamCostUsd = r.costReported ? r.cost : null;
            this.requestId = r.requestId;
            this.probs = r.probs;
            this.latencyMs = r.latencyMs;
            this.inputTokens = r.inputTokens;
            this.outputTokens = r.outputTokens;
            this.choice = r.choice;
            this.confidence = r.confidence;
        }
    }

    /** add 返回：落位叶 + 全程判定轨迹。 */
    public static final class AddReport {
        private boolean extraAttempted;
        Step extraStep;
        private final List<SemNode> admissionFallbacks = new ArrayList<>();
        boolean rejectedFallback(SemNode n) { return admissionFallbacks.contains(n); }
        private final Map<SemNode,Step> routing = new java.util.IdentityHashMap<>();

        Step routingStep(SemNode node) { return routing.get(node); }
        public final String docId;
        public final List<Step> steps = new ArrayList<Step>();
        public final List<String> leaves = new ArrayList<String>();
        public final List<SemNode> leafNodes = new ArrayList<SemNode>();   // 落位叶对象（与 leaves 平行）：同名节点合法后按名定位有歧义，生长/延伸编排一律走引用

        AddReport(String docId) {
            this.docId = docId;
        }
    }

    /** quest 返回：命中叶 + 排序文档。choice 模式 pathScore = 路径各层胜出概率连乘（排序分）。 */
    public static final class QuestReport {
        public Map<String,Object> subjectRoute;
        public final String query;
        public final List<Step> steps = new ArrayList<Step>();
        public final List<String> matchedLeaves = new ArrayList<String>();
        public final List<RankedDoc> ranked = new ArrayList<RankedDoc>();
        /** true = 查询缓存直出（零模型调用，steps 为首次慢路轨迹的原样复放）；粘性——条目命中即置位。 */
        public boolean fast = false;
        public double pathScore = 1.0d;
        // doc 过滤摘要：total=去重待过滤数；kept=过滤后保留数（未执行=0）；calls=判定批次数；
        // confirmRequired=true 时 ranked 保持未过滤全量、结果不入缓存，等客户端确认后带 confirm 重发
        public boolean confirmRequired = false;
        public int docFilterTotal = 0;
        public int docFilterKept = 0;
        public int docFilterCalls = 0;
        public int reviewTotal, reviewRemoved, borderTotal, borderRecovered;
        public int emptyReviewTotal, emptyRecovered;
        public int fallbackTotal, fallbackKept;
        public String fallbackReason;
        private boolean compactRoute;
        private boolean subjectProbeIncomplete;
        private volatile boolean categoryReviewFailed;
        private boolean allowCategory = true;
        private String listFilter;
        private final List<SemNode> skippedGroups = Collections.synchronizedList(new ArrayList<SemNode>());
        private final Set<String> listExtras = new LinkedHashSet<>();
        private final Set<String> categoryDocIds = Collections.synchronizedSet(new LinkedHashSet<String>());
        private final List<SemNode> pathFallbacks = Collections.synchronizedList(new ArrayList<SemNode>());
        private final Map<String,List<SemNode>> subjectBranches = new LinkedHashMap<>();
        final Set<String> subjectFallbackIds = new LinkedHashSet<>();
        public int pathFallbackTotal, pathFallbackKept;
        public String pathFallbackReason;
        private SemNode nearLeaf;
        public double nearScore;
        public String nearReason;
        public int nearTotal, nearKept;
        // 类目意图命中：catScopeNode=命中节点名（null=未命中，正常下行）；catScopeDocs=该节点子树全量 doc 数。
        // 命中时 matched 即子树全部真实叶（含兜底叶），docFilter 跳过——内容全量直接返回
        public String catScopeNode = null;
        public int catScopeDocs = 0;
        /** 本次检索全程耗时 ms（含并发下探与 doc 过滤；缓存直出时保留首次值）——事件流/响应同源展示。 */
        public long elapsedMs = 0;

        QuestReport(String query) {
            this.query = query;
        }
    }

    /** 命中文档：score = noul 模式为命中叶数；choice 模式为路径各层胜出概率连乘。docP = doc 过滤判定 P(相关)（未过滤恒 1.0）。 */
    public static final class RankedDoc {
        public final String docId;
        public final double score;
        public final List<String> viaLeaves;
        public final double docP;

        RankedDoc(String docId, double score, LinkedHashSet<String> viaLeaves, double docP) {
            this.docId = docId;
            this.score = score;
            this.viaLeaves = new ArrayList<String>(viaLeaves);
            this.docP = docP;
        }
    }

    // ── 状态 ────────────────────────────────────────────────────────

    private final SemNode root;
    private final DecisionBackend backend;
    /** 落位门控（add 侧）：判据为正常判定姿态（内容与属性解释是否有关），门槛从严。 */
    private volatile double addGate;
    /** 检索门控（search 侧）：按分支提供证据的可能性下探，再由 docFilter 筛选具体文档。 */
    private volatile double questGate;
    /** choice 模式采纳线（SDK 官方语义：confidence ≥ 采纳线才认选中项，否则落兜底）。 */
    private volatile double choiceGate;
    /** 动作流归属表 id（viz 🔎 追踪按表过滤；Table 创建时回填，CLI/Demo 下为 null 不过滤）。 */
    private volatile String traceTag;
    /** true = choice 单选路由树（每层一题归一化选一支）；false = noul 多选树（默认）。 */
    private final boolean choiceMode;
    // 树级规则非 final：prompt.rule.* 热载可置换仍等于旧默认文本的表（自定义文本不动）
    private volatile String ruleAdd;
    private volatile String ruleSearch;
    private final Map<String, Doc> docIndex = new LinkedHashMap<String, Doc>();

    // ── 主语系统状态（DESIGN-subject-node）：主语表 + 主语相关度矩阵 + doc seq 游标 ──
    /** 主语表：正名 → 主语节点（LinkedHashMap 保插入序）。 */
    private final Map<String, SubjectNode> subjectIndex = new LinkedHashMap<String, SubjectNode>();
    /** 主语相关度矩阵：主语名 → 主语名 → 画像相似度 P 值；画像更新后重算该主语一行（§6 融合信号）。 */
    private final Map<String, Map<String, Double>> subjectMatrix = new LinkedHashMap<String, Map<String, Double>>();
    /** doc 全局自增 seq（时间维度索引；持久化回放后由最大 seq 校准）。 */
    private long docSeq = 0;
    /** 主语系统开关：开且归属题模板就位才实际判定（applySubject 热载应用）。 */
    private volatile boolean subjectOn = false;
    private volatile boolean subjectNameFilter = true;
    private volatile SubjectRouting subjectRouting = SubjectRouting.DEFAULT;
    private volatile String questSubjectScope, questSubjectIntent;
    private volatile String subjectImplicitTemplate;
    private volatile String subjectImplicitReviewTemplate;
    private volatile double subjectImplicitStrong;
    private volatile int subjectImplicitMaxOwners = SubjectCandidates.DEFAULT_MAX_OWNERS;
    private volatile int subjectRephrases = SubjectProfile.DEFAULT_REPHRASES;
    private volatile String subjectRephraseReviewTemplate;
    private volatile String subjectHistoryTemplate;
    private volatile String subjectHistoryRoleTemplate;
    private volatile double subjectHistoryGate;
    /** 仅在首判遇到共享称谓时替换题面。 */
    private volatile String subjectSharedTemplate;
    private volatile String subjectReviewTemplate;
    private volatile double subjectReviewMin;
    /** 已有主语归属采纳线（subject.gate）。 */
    private volatile double subjectGate = 0.5;
    /** 画像抽取步长封顶（条）：慢启动期（存量≤10）步长 1，之后 2→4→8→16 倍增过渡到本封顶（§5）。 */
    private volatile int subjectProfileBatch = 32;
    private volatile boolean adaptiveProfiles = true;
    private volatile int subjectSharedBatch = SubjectWindow.DEFAULT_SHARED_BATCH;
    private volatile int subjectSimMaxPeers = SubjectPeers.DEFAULT_LIMIT;
    private volatile String subjectRelatedTemplate;
    /** 融合相似度阈值（偏高宁缺毋错，§6）。 */
    private volatile double subjectSimGate = 0.85;
    /** 纵向生长水位：主语节点 doc 存量超限拆判据节点（§7）。 */
    private volatile int subjectMaxDocs = 64;
    /** quest 主语探测采纳线（quest.subjectGate；独立于 subject.gate——quest 是「可能有关系」的宽语义）。 */
    private volatile double questSubjectGate = 0.6;
    /** 分区首层使用完整画像。更深层默认只保留主语名和检索句。 */
    private volatile boolean questRepeatSubjectProfile;
    private static final java.util.regex.Pattern MULTI_REQUEST = java.util.regex.Pattern.compile(
            "[和与及或、，,；;]|分别|同时|以及|还有|并且|\\b(?:and|or)\\b", java.util.regex.Pattern.CASE_INSENSITIVE);
    private volatile boolean compactNamedSubject;
    void setCompactNamedSubject(boolean enabled) {
        if (compactNamedSubject != enabled) {
            compactNamedSubject = enabled;
            bustQuestCache();
        }
    }

    private int requests = 0;
    private long totalIn = 0, totalOut = 0, totalLatency = 0;
    private double totalCost = 0.0;

    // ── 查询结果缓存（LFU）：同款查询零模型直返 ─────────────────────

    /** 查询原文 → 慢路产出的完整报告。accessOrder=true：迭代序=最久未用在前，淘汰时同频取最旧。 */
    private final LinkedHashMap<String, QuestReport> questCache =
            new LinkedHashMap<String, QuestReport>(64, 0.75f, true);
    /** 各条目命中次数：调用最多越不易淘汰；新条目记 1。 */
    private final Map<String, Integer> questCacheHits = new LinkedHashMap<String, Integer>();
    /** 容量上限（0=关闭）；semquest.properties 的 questCacheSize 热载应用。仅内存，重启从零攒。 */
    private volatile int questCacheCap = 0;

    /** doc 过滤组配置（quest 命中叶后的相关性出检；semquest.properties 热载应用，见 setDocFilter）。 */
    private volatile boolean docFilterOn = false;      // 另须 prompt.docfilter.criterion 模板就位（Prompts）才实际生效
    private volatile int docFilterBatch = 20;          // 单次打包判定条数
    private volatile double docFilterGate = 0.6;       // P(相关) 采纳线
    private volatile int docFilterMaxLen = 200;        // 判据里 doc 原文截断上限
    private volatile boolean fallbackOn;
    private volatile double nearMargin;
    private volatile boolean pathFallbackOn;
    private volatile int subjectFallbackLimit = 2;
    private volatile int fallbackLimit = 10;
    private volatile int docFilterMaxDocs = 100;       // 单次 quest 待过滤 总量上限（跨命中叶去重；超过需 confirm 确认）

    // ── 类目意图截断（quest cat-scope）：每层每个子节点双题同请求（关系+完全包含），yes 直接收编子树 ──
    /** 完全包含判定题 key 前缀（__cat.<子节点名>）；同请求多题区分，响应 probs 里按前缀取回。 */
    private static final String CAT_PREFIX = "__cat.";
    private volatile boolean catScopeOn = false;
    private volatile double questCatGate = 0.85d;      // 类目意图采纳线（宁缺勿滥：假阳性代价是返回全子树）
    private volatile int catScopeMaxDocs = 200;        // 类目命中子树 doc 数上限：超过需 confirm 确认后才全量返回

    // ── 层满降维（dim-reduce）：层满时同层节点顺序分流进本次新抽的降维父分支，腾出层内名额 ──
    private volatile boolean dimReduceOn = false;
    private volatile double dimContainGate = 0.8d;     // 降维验收：父⊇子包含题采纳线
    private volatile boolean dimCheckOn = true;        // 降维时随批记录父维度，仅供观察
    private volatile int dimReduceBatch = 3;           // 抽父批次：一次给决策模型几个待收拢分支抽公共上位父
    private volatile boolean dimSweepOn = false;       // 顺带收编：抽父验收后全层扫一遍 contain，过线者并入新父
    private volatile boolean dimMatrixOn = false;      // 相关度矩阵打分开关（新分支创建时与同层预筛候选两两打分）
    private volatile int dimMatrixMaxPairs = 0;        // 近邻上限 m 保险丝：候选对超此值取维度最近的 m 个（0=不限）

    /** 相关度矩阵（DESIGN-dim-matrix-cluster）：层 parent → 对 key（按名字典序 a\u0001b）→ score 题期望分
     *  原值 0.0~2.0 连续分数（不做离散化；分簇资格线=层内截尾均值，分簇时现算）。每层一份，生命周期随表。 */
    private final Map<String, Map<String, Double>> dimMatrix = new LinkedHashMap<String, Map<String, Double>>();

    private SemQuestTree(SemNode root, DecisionBackend backend, double addGate,
                         double questGate, String ruleAdd, String ruleSearch) {
        this(root, backend, addGate, questGate, ruleAdd, ruleSearch, false, 0.6d);
    }

    private SemQuestTree(SemNode root, DecisionBackend backend, double addGate,
                         double questGate, String ruleAdd, String ruleSearch,
                         boolean choiceMode, double choiceGate) {
        this.root = root;
        this.backend = backend;
        this.addGate = addGate;
        this.questGate = questGate;
        this.choiceGate = choiceGate;
        this.choiceMode = choiceMode;
        this.ruleAdd = ruleAdd;
        this.ruleSearch = ruleSearch;
    }

    // ── schema 装载 ─────────────────────────────────────────────────

    /**
     * 从 schema JSON 装载预制树。字段：mode("noul"|"choice") / addGate / questGate / choiceGate / ruleAdd / ruleSearch /
     * root{name, children:[{name, add, dim?, ruleAdd?, ruleSearch?, children:[…]}]}——children 缺省即叶；
     * 节点可选自带 ruleAdd/ruleSearch 覆盖本子树的规则文本（如中文子树四层全中文），缺省继承全局。
     * 兼容旧键：节点 add 回退读 yes；树级 addGate 回退读 noulGate / gate（questGate 缺省继承 addGate）。
     * 兜底叶由系统懒创建；noul 模式不参与判定请求，choice 模式作为显式选项参与。
     */
    public static SemQuestTree load(Path schemaFile, DecisionBackend backend, double addGateDefault,
                                    double questGateDefault)
            throws IOException {
        Map<String, Object> m = Json.parseObject(
                new String(Files.readAllBytes(schemaFile), Charset.forName("UTF-8")));
        return fromMap(m, backend, addGateDefault, questGateDefault, schemaFile.toString());
    }

    /** 从表文件内嵌的 schema Map 装载（多表持久化用）。 */
    public static SemQuestTree fromMap(Map<String, Object> m, DecisionBackend backend) throws IOException {
        return fromMap(m, backend, 0.7d, 0.3d, "(table)");
    }

    private static SemQuestTree fromMap(Map<String, Object> m, DecisionBackend backend,
                                        double addGateDefault, double questGateDefault,
                                        String source) throws IOException {
        // addGate 新键；noulGate / gate 为改名前旧表文件的兼容回退
        double addGate = m.get("addGate") instanceof Number ? ((Number) m.get("addGate")).doubleValue()
                : (m.get("noulGate") instanceof Number ? ((Number) m.get("noulGate")).doubleValue()
                : (m.get("gate") instanceof Number ? ((Number) m.get("gate")).doubleValue() : addGateDefault));
        // questGate 新键；缺省继承 addGate（旧表单门控语义：两侧同门槛）
        double questGate = m.get("questGate") instanceof Number ? ((Number) m.get("questGate")).doubleValue() : addGate;
        double choiceGate = m.get("choiceGate") instanceof Number ? ((Number) m.get("choiceGate")).doubleValue() : 0.6d;
        String ruleAdd = optText(m, "ruleAdd");      // null 合法：建表时由 server 显式传入规则文件内容，schema 可选自带覆盖
        String ruleSearch = optText(m, "ruleSearch");
        if (!(m.get("root") instanceof Map)) {
            throw new IOException("schema 缺 root 节点: " + source);
        }
        SemNode root = parseNode((Map<?, ?>) m.get("root"));
        boolean choice = "choice".equals(m.get("mode"));
        SemQuestTree tree = new SemQuestTree(root, backend, addGate, questGate, ruleAdd, ruleSearch, choice, choiceGate);
        return tree;
    }

    /** 新建空表树：只有 ROOT 节点（建树用右键加节点；choice 模式加子节点=加选项）。 */
    public static SemQuestTree createEmpty(DecisionBackend backend, boolean choiceMode,
                                           double addGate, double questGate, double choiceGate,
                                           String ruleAdd, String ruleSearch) {
        SemNode root = new SemNode("ROOT", null, false, new ArrayList<SemNode>(),
                null, null);
        return new SemQuestTree(root, backend, addGate, questGate, ruleAdd, ruleSearch, choiceMode, choiceGate);
    }

    @SuppressWarnings("unchecked")
    private static SemNode parseNode(Map<?, ?> m) {
        String name = (String) m.get("name");
        if (name == null || name.trim().isEmpty()) throw new IllegalArgumentException("schema 节点缺 name");
        // add = 属性解释（判据本体）；旧表文件兼容回退读 yes。no 侧不存储——判定时由 no 模板现场推导
        String add = m.get("add") instanceof String ? (String) m.get("add")
                : (m.get("yes") instanceof String ? (String) m.get("yes") : null);
        double dim = m.get("dim") instanceof Number ? ((Number) m.get("dim")).doubleValue() : 0.0d;
        String ruleAdd = optText(m, "ruleAdd");
        String ruleSearch = optText(m, "ruleSearch");
        String subject = optText(m, "subject");   // 主语指针（可 null）
        List<SemNode> children = new ArrayList<SemNode>();
        if (m.get("children") instanceof List) {
            for (Object o : (List<Object>) m.get("children")) {
                if (o instanceof Map) children.add(parseNode((Map<?, ?>) o));
            }
        }
        SemNode node = new SemNode(name, add, false, children, ruleAdd, ruleSearch);
        String admission = optText(m,"admission");
        if (admission!=null) {
            Object gate=m.get("admissionGate");
            if (gate!=null && !(gate instanceof Number)) throw new IllegalArgumentException("收编门槛必须为数字");
            node.admission=new Admission(admission,gate==null ? .85 : ((Number)gate).doubleValue());
        }
        node.dim = dim;
        node.subject = subject;
        String nid = optText(m, "id");
        if (nid != null) node.id = nid;   // 快照恢复稳定 id（落位指针 leafIds 回放的前提）；旧 schema 无 id 保持自动生成
        String otherId = optText(m, "otherId");
        if (otherId != null) {
            node.otherLeaf = new SemNode(name + OTHER_SUFFIX, null, true, new ArrayList<SemNode>());
            node.otherLeaf.id = otherId;
        }
        return node;
    }

    /** 可选字符串字段：存在且非空白才返回，否则 null。 */
    private static String optText(Map<?, ?> m, String key) {
        Object v = m.get(key);
        return v instanceof String && !((String) v).trim().isEmpty() ? (String) v : null;
    }

    // ── add：内容下行落位 ───────────────────────────────────────────

    /** 直接写入时，在分区路由之前统一判断已有主语。 */
    public AddReport add(String docId, String content) throws IOException {
        return add(docId, content, usesSubjectZones() ? assignSubjects(content, docId) : null);
    }

    private boolean usesSubjectZones() {
        return !choiceMode && subjectOn && (zoned() || (root.children.isEmpty() && root.docs.isEmpty()));
    }

    /**
     * 使用编排层已取得的归属结果落位。null 表示归属关闭或调用失败，不重复请求。
     * 命中多个主语时分别下探，未命中先走无主语分区。非分区表保持原判据路由。
     */
    public AddReport add(String docId, String content, SubjectAssign subj) throws IOException {
        bustQuestCache();   // 落位变了，查询缓存全部作废
        AddReport rep = new AddReport(docId);
        if (choiceMode) {
            descendAddChoice(root, content, rep, ruleAdd);
        } else if (usesSubjectZones()) {
            repairMixedRoot();
            if (subj != null) rep.steps.addAll(subj.steps);
            if (subj == null || subj.hits.isEmpty()) {
                descendAdd(noSubjectZone(true), content, rep, ruleAdd);
            } else {
                for (String hit : subj.hits) descendAdd(zoneNodeOf(hit, true), content, rep, ruleAdd);
            }
        } else {
            descendAdd(root, content, rep, ruleAdd);
        }
        if (!choiceMode) checkCrossBranch(content,rep);
        // 全部路径判定成功后再替换旧落位。后续分支请求失败时，不留下幽灵文档或丢掉旧版本。
        Doc prev = docIndex.get(docId);
        if (prev != null) {
            sweepDoc(root, prev);
            detachSubjectDocs(Collections.singleton(docId));
        }
        Doc doc = new Doc(docId, content, nextDocSeq());
        for (SemNode leaf : rep.leafNodes) {
            if (doc.leaves.add(leaf.id)) leaf.docs.add(doc);
        }
        docIndex.put(docId, doc);
        return rep;
    }

    SemNode placementRoot() { return root; }
    Collection<Doc> placementDocs() { return Collections.unmodifiableCollection(docIndex.values()); }

    Map<String,Double> placementScores(SemNode parent, Doc doc, String strict, List<Step> steps)
            throws IOException {
        Prompts ps = promptsOrThrow();
        LinkedHashMap<String,NoulSpec> qs = new LinkedHashMap<>();
        for (SemNode c : parent.children) {
            if (c.add == null || isZoneNode(c)) throw new IllegalArgumentException("不复核主语分区层");
            String add = withSubject(c.subject, c.add);
            String yes = strict == null ? ps.addCriterion(add,c.name)
                    : strict.replace("{add}",add).replace("{name}",c.name);
            qs.put(c.name,new NoulSpec(null,yes,c.add,ps.noulNoHan,ps.noulNoLatin));
        }
        NoulReply reply = ask(strict == null ? "落位复查" : "落位二次验收",parent.name,
                doc.content,effectiveRuleOf(parent),qs,steps);
        for (String name : qs.keySet()) {
            Double score = reply.probs.get(name);
            if (score == null || !(score >= 0 && score <= 1)) throw new IOException("落位评分缺失或无效");
        }
        return reply.probs;
    }

    /** 删除一条落位（零模型调用）：从全部落位叶上摘下并移出索引；返回原落位叶名（节点 id 反查）；未知 id 抛 400。 */
    public List<String> removeDoc(String docId) {
        Doc d = docIndex.remove(docId);
        if (d == null) throw new IllegalArgumentException("未知文档: " + docId);
        Map<String, String> idNames = new LinkedHashMap<String, String>();
        collectIdNames(root, idNames);   // viz 删除提示/叶行刷新按名消费，返回前反查展示名
        List<String> names = new ArrayList<String>();
        for (String nid : d.leaves) {
            String nm = idNames.get(nid);
            names.add(nm == null ? nid : nm);
        }
        sweepDoc(root, d);   // 全树扫描摘除：同名节点合法后按名定位有歧义，直接按对象摘
        detachSubjectDocs(Collections.singleton(docId));
        bustQuestCache();   // 落位变了，查询缓存全部作废
        return names;
    }

    /** 删除、覆盖和删掉最后一个承载叶时，一并撤回对应证据。 */
    private void detachSubjectDocs(Set<String> ids) {
        for (SubjectNode s : subjectIndex.values()) {
            if (s.docIds.removeAll(ids)) {
                s.window.remove(ids);
                s.routing = null;
            }
            if (!s.history.isEmpty()) s.history.values().removeIf(h -> ids.contains(h.first) || ids.contains(h.second));
        }
    }

    private String extraPath;
    private double extraStrong, extraReject;

    void configureExtra(String path, double strong, double reject) {
        extraPath = reject > 0 && reject < strong && strong <= 1 ? path : null;
        extraStrong = strong;
        extraReject = reject;
    }

    // At most one extra batch per document. Strong paths never enter the veto set.
    private void checkExtra(SemNode parent, List<SemNode> passing, Map<String,Double> first,
                            String content, String rule, AddReport report) {
        if (extraPath == null || report.extraAttempted || passing.size() < 2 || addGate >= extraStrong) return;
        List<SemNode> marginal = new ArrayList<>();
        boolean strong=false;
        for (SemNode n : passing) {
            double score = first.get(n.name);
            if (score >= extraStrong) strong=true;
            if (!(score >= 0 && score <= 1)) return;
            if (score < extraStrong && !n.checksAdmission()) marginal.add(n);
        }
        if (!strong || marginal.isEmpty() || marginal.size() > 3) return;
        report.extraAttempted = true;
        Prompts ps = promptsOrThrow();
        try {
            String template = PromptLoader.read("prompt.placement.extra", extraPath);
            if (!template.contains("{add}") || template.equals(ps.noulAddCriterion)) return;
            LinkedHashMap<String,NoulSpec> qs = new LinkedHashMap<>();
            for (SemNode n : marginal) {
                String yes = template.replace("{name}",n.name).replace("{add}",withSubject(n.subject,n.add));
                qs.put(n.name,new NoulSpec(null,yes,n.add,ps.noulNoHan,ps.noulNoLatin));
            }
            NoulReply reply = ask("多挂复核",parent.name,content,rule,qs,report.steps);
            report.extraStep = report.steps.get(report.steps.size()-1);
            List<SemNode> rejected = new ArrayList<>();
            for (SemNode n : marginal) {
                Double score = reply.probs.get(n.name);
                if (score == null || !(score >= 0 && score <= 1)) return;
                if (score < Math.min(extraReject,addGate)) rejected.add(n);
            }
            passing.removeAll(rejected);
            List<String> removed = new ArrayList<>();
            for (SemNode n : rejected) removed.add(n.name);
            String result = removed.isEmpty() ? "保留原路径" : "排除 " + String.join("、",removed);
            report.extraStep.supplement = "多挂复核 · " + result;
            Trace.record(traceTag,"act.placement","多挂复核 · " + result,
                    Collections.singletonMap("docId",report.docId),null,null,0,0,0);
        } catch (IOException | IllegalStateException e) {
            Trace.record(traceTag,"act.placement","多挂复核不可用，保留原路径",
                    Collections.singletonMap("docId",report.docId),null,null,0,0,0);
        }
    }

    private String intentTemplate;
    void configureIntent(String template) { intentTemplate=template; }
    private String overlapPath, independentPath;

    void configureOverlap(String path,String independence) {
        overlapPath=path;
        independentPath=independence;
    }

    String routeLabel(SemNode leaf) {
        List<SemNode> path=new ArrayList<>();
        if (!findObjPath(root,leaf,path)) throw new IllegalStateException("落位路径已失效");
        List<String> names=new ArrayList<>();
        for (SemNode n : path) if (n!=root) names.add(n.other?"兜底":n.name);
        return String.join(" → ",names);
    }

    Map<String,Double> placementQuestions(String task,String text,LinkedHashMap<String,NoulSpec> qs,
                                          List<Step> steps) throws IOException {
        NoulReply reply=ask(task,"落位路径",text,null,qs,steps);
        for (String key : qs.keySet()) {
            Double v=reply.probs.get(key);
            if (v==null || !(v>=0 && v<=1)) throw new IOException("缺少有效复核分数 "+key);
        }
        return reply.probs;
    }

    private void checkCrossBranch(String content,AddReport rep) {
        if (overlapPath==null || rep.extraAttempted || rep.leafNodes.size()<2) return;
        rep.extraAttempted=true;
        int before=rep.steps.size();
        try {
            MultiPlacement review=MultiPlacement.check(this,rep.leafNodes,content,
                    PromptLoader.read("prompt.placement.overlap",overlapPath),
                    PromptLoader.read("prompt.placement.independent",independentPath),rep.steps);
            List<String> removed=new ArrayList<>();
            for (int i=rep.leafNodes.size()-1;i>=0;i--) {
                if (review.rejected.contains(rep.leafNodes.get(i))) {
                    removed.add(routeLabel(rep.leafNodes.remove(i)));
                    rep.leaves.remove(i);
                }
            }
            String title="多挂事实验收 · "+review.kind+(removed.isEmpty()?"":" · "+String.join("、",removed));
            Map<String,Object> detail=new LinkedHashMap<>();
            detail.put("docId",rep.docId);
            detail.put("evidence",review.evidence);
            detail.put("removed",removed);
            if (rep.steps.size()>before) {
                rep.extraStep=rep.steps.get(before);
                rep.extraStep.supplement=title;
            }
            Trace.record(traceTag,"act.placement",title,detail,null,null,0,0,0);
        } catch (IOException | IllegalStateException e) {
            Trace.record(traceTag,"act.placement","多挂事实验收不可用，保留原路径",
                    Collections.singletonMap("docId",rep.docId),null,null,0,0,0);
        }
    }

    // Keep each question isolated: batching it with siblings can change their scores.
    double admissionScore(SemNode parent, SemNode leaf, String content, List<Step> steps) throws IOException {
        return admissionScore(parent,leaf,content,effectiveRuleOf(parent),steps);
    }

    private double admissionScore(SemNode parent, SemNode leaf, String content, String rule, List<Step> steps) throws IOException {
        Prompts ps=promptsOrThrow();
        String criterion=leaf.admission.criterion;
        String yes=ps.addCriterion(withSubject(leaf.subject,criterion),leaf.name);
        LinkedHashMap<String,NoulSpec> qs=new LinkedHashMap<>();
        qs.put(leaf.name,new NoulSpec(null,yes,criterion,ps.noulNoHan,ps.noulNoLatin));
        NoulReply reply=ask("收编复核",parent.name,content,rule,qs,steps);
        Double score=reply.probs.get(leaf.name);
        if (score==null || !(score>=0 && score<=1)) throw new IOException("收编评分无效");
        return score;
    }

    private void checkAdmission(SemNode parent,List<SemNode> passing,String content,String rule,AddReport rep) {
        for (java.util.Iterator<SemNode> it=passing.iterator(); it.hasNext();) {
            SemNode leaf=it.next();
            if (!leaf.checksAdmission()) continue;
            Map<String,Object> detail=new LinkedHashMap<>();
            detail.put("docId",rep.docId);
            detail.put("nodeId",leaf.id);
            detail.put("gate",leaf.admission.gate);
            detail.put("criterion",leaf.admission.criterion);
            int count=rep.steps.size();
            String result;
            try {
                double score=admissionScore(parent,leaf,content,rule,rep.steps);
                detail.put("score",score);
                boolean accept=score>=leaf.admission.gate;
                if (!accept) it.remove();
                result=accept ? "通过" : "未通过";
            } catch (IOException e) {
                // A failed optional check is not negative evidence.
                result="评分不可用，保留路由";
            }
            String title="收编复核 · "+leaf.name+" · "+result;
            if (rep.steps.size()>count) rep.steps.get(count).supplement=title;
            Trace.record(traceTag,"act.admission",title,detail,null,null,0,0,0);
        }
    }

    private void descendAdd(SemNode node, String content, AddReport rep, String rule) throws IOException {
        if (node.isLeaf()) {
            if (isZoneNode(node)) {   // 分区容器叶（无判据枝）：内容落其下其他叶——与落位兜底语义一致，
                SemNode other = otherLeaf(node);   // growOnFallback「全为兜底叶」即触发在分区下长判据枝
                rep.leaves.add(other.name);
                rep.leafNodes.add(other);
                return;
            }
            rep.leaves.add(node.name);
            rep.leafNodes.add(node);
            return;
        }
        final Prompts ps = promptsOrThrow();
        final String effRule = node.ruleAdd != null ? node.ruleAdd : rule;   // 子树规则覆盖
        LinkedHashMap<String, NoulSpec> qs = new LinkedHashMap<String, NoulSpec>();
        for (SemNode c : node.children) {
            // add 判据 = addCriterion 模板包裹属性解释（题面判据动态拼主语 withSubject，§2.2）；
            // no 判据由 no 模板对裸属性解释现场推导（不存储）
            qs.put(c.name, new NoulSpec(null, ps.addCriterion(withSubject(c.subject, c.add), c.name),
                    c.add, ps.noulNoHan, ps.noulNoLatin));
        }
        // 兜底叶不进请求
        NoulReply r = ask("add", node.name, content, effRule, qs, rep.steps);

        rep.routing.put(node,rep.steps.get(rep.steps.size()-1));
        List<SemNode> passing = new ArrayList<SemNode>();
        for (SemNode c : node.children) {
            Double p = r.probs.get(c.name);
            if (p != null && p >= addGate) passing.add(c);
        }
        boolean routed=!passing.isEmpty();
        checkAdmission(node,passing,content,effRule,rep);
        if (passing.isEmpty()) {
            SemNode other = otherLeaf(node);
            if (routed) rep.admissionFallbacks.add(other);
            rep.leaves.add(other.name);
            rep.leafNodes.add(other);
            return;
        }
        checkExtra(node, passing, r.probs, content, effRule, rep);
        for (SemNode c : passing) {
            descendAdd(c, content, rep, effRule);
        }
    }

    // ── choice 单选下行（每层一题归一化，argmax 单走） ───────────────

    /** choice 层一次判定的结果：胜出节点 + 胜出概率（confidence 缺失时回退该选项概率）。 */
    private static final class ChoicePick {
        final SemNode node;
        final double prob;

        ChoicePick(SemNode node, double prob) {
            this.node = node;
            this.prob = prob;
        }
    }

    private void descendAddChoice(SemNode node, String content, AddReport rep, String rule)
            throws IOException {
        if (node.isLeaf()) {
            rep.leaves.add(node.name);
            rep.leafNodes.add(node);
            return;
        }
        final String effRule = node.ruleAdd != null ? node.ruleAdd : rule;
        ChoicePick pick = askChoice(node, content, effRule, Task.ADD, rep.steps);
        if (pick == null) {   // 选中兜底项或低于采纳线 → 落本层兜底叶（保证必落位）
            SemNode other = otherLeaf(node);
            rep.leaves.add(other.name);
            rep.leafNodes.add(other);
            return;
        }
        descendAddChoice(pick.node, content, rep, effRule);
    }

    /**
     * choice 层判定：criteria = 真实子节点（描述=yes 判据或名字）+ 兜底叶显式选项（归一化逃逸口）。
     * 胜出兜底项或 confidence < choiceGate 返回 null（调用方落兜底）；否则返回胜出子节点与概率。
     * 问句按任务侧别取模板：add（落位）与 search（检索）各一套（prompt.choice.add.* / prompt.choice.search.*）。
     */
    private ChoicePick askChoice(SemNode node, String content, String rule, Task task, List<Step> steps)
            throws IOException {
        final Prompts ps = promptsOrThrow();
        LinkedHashMap<String, String> criteria = new LinkedHashMap<String, String>();
        for (SemNode c : node.children) {
            // 判据按任务侧别包裹（与 noul 共用 criterion 模板）：检索侧包 search 判据模板给「该查询」落点，落位侧恒等属性解释
            String add = c.add != null && !c.add.trim().isEmpty() ? c.add : c.name;
            criteria.put(c.name, ps.criterion(task, withSubject(c.subject, add), c.name));
        }
        SemNode other = otherLeaf(node);
        criteria.put(other.name, ps.choiceOtherOption);

        String question = ps.choiceQuestion(task, node.name);
        long t0 = System.currentTimeMillis();
        NoulReply r;
        try {
            r = backend.choice(content, rule, question, criteria);
        } catch (IOException e) {
            Map<String, Object> d = new LinkedHashMap<String, Object>();
            d.put("task", task == Task.ADD ? "add" : "search");
            d.put("node", node.name);
            d.put("question", question);
            d.put("criteria", criteria);
            d.put("error", String.valueOf(e.getMessage()));
            traceLlm("llm.decision", "choice 判定失败 @ " + node.name, d, null, t0);
            throw e;
        }
        Map<String, Object> d = new LinkedHashMap<String, Object>();
        d.put("task", task == Task.ADD ? "add" : "search");
        d.put("node", node.name);
        d.put("question", question);
        d.put("criteria", criteria);
        d.put("probs", r.probs);
        traceLlm("llm.decision", "choice 判定 @ " + node.name + "（" + criteria.size() + " 选项）", d, r, t0);
        steps.add(new Step(node.name, r));
        requests++;
        totalIn += r.inputTokens;
        totalOut += r.outputTokens;
        totalLatency += r.latencyMs;
        totalCost += r.cost;

        // 胜出者：上游 choice 字段优先，缺失回退 probs argmax；未知选项按兜底处理
        String win = r.choice;
        if (win == null || win.trim().isEmpty()) {
            double best = -1;
            for (Map.Entry<String, Double> e : r.probs.entrySet()) {
                if (e.getValue() > best) {
                    best = e.getValue();
                    win = e.getKey();
                }
            }
        }
        if (win == null) return null;
        SemNode target = null;
        for (SemNode c : node.children) {
            if (c.name.equals(win)) {
                target = c;
                break;
            }
        }
        if (target == null) return null;   // 兜底项或未知选项
        double conf = r.confidence > 0 ? r.confidence
                : (r.probs.get(target.name) != null ? r.probs.get(target.name) : 0.0d);
        if (conf < choiceGate) return null;   // 采纳线不达标 → 落兜底
        return new ChoicePick(target, conf);
    }

    // ── quest：查询原文下行取叶 ─────────────────────────────────────

    /**
     * 自然语言检索：查询下行收集命中叶，取叶上 Doc 并集排序。noul 分数=命中叶数；choice=路径胜出概率连乘。
     * 查询缓存开启时同款查询（原文完全一致）零模型直返；任何表变更（add/grow/edit/remove/双门控）清空缓存。
     */
    public QuestReport quest(String query) throws IOException {
        return quest(query, false);
    }

    /**
     * 同上，confirm 仅在 doc 过滤开启且待过滤 doc 总量（跨命中叶去重）超过 docFilterMaxDocs 时有意义：
     * 超量且 confirm=false → 返回 confirmRequired=true 的待确认响应（ranked 保持未过滤全量，不入缓存），
     * 由客户端向用户确认花销后带 confirm=true 重发才执行过滤；总量未超时 confirm 被忽略。
     */
    public QuestReport quest(String query, boolean confirm) throws IOException {
        return quest(query, confirm, Mode.SEARCH);
    }

    /** 单次扩大到同分组或全部主语。独立于文档过滤确认，不读写快速检索的缓存。 */
    QuestReport quest(String query, boolean confirm, Mode mode) throws IOException {
        if (mode == Mode.SEARCH && questCacheCap > 0) {
            QuestReport cached = questCache.get(query);
            if (cached != null) {
                questCacheHits.put(query, questCacheHits.get(query) + 1);
                cached.fast = true;   // 缓存直出标记（粘性：条目此后一直走缓存）
                return cached;
            }
        }
        QuestReport rep = new QuestReport(query);
        final long q0 = System.currentTimeMillis();   // 全程计时（含下探与 doc 过滤，报告/事件流带 elapsedMs）
        final Prompts ps = promptsOrThrow();
        LinkedHashSet<SemNode> matched = new LinkedHashSet<SemNode>();
        if (choiceMode) {
            // choice 检索同样先包查询角色框架（与 noul 共用 questQuery 模板）：缓存键/报告/节点直取均保持原始查询
            descendQuestChoice(root, ps.questQuery(query), matched, rep, ruleSearch, 1.0d);
        } else if (subjectOn && zoned()) {
            // 分区检索三段式（见 questZoned）：探测题未配置/主语表空时只跑无主语节点——
            // 分区节点无判据不可参与全树判据下行，绝不回退 descendQuest(root,…)
            questZoned(query, ps.questQuery(query), matched, rep, mode);
        } else {
            // 检索请求先包角色框架再下发：给判据检索框架里的「该查询」提供指代 源（缓存键/报告/节点直取均保持原始查询）
            descendQuest(root, ps.questQuery(query), query, matched, rep, rep.steps, ruleSearch);
        }

        LinkedHashMap<Doc, LinkedHashSet<String>> via = new LinkedHashMap<Doc, LinkedHashSet<String>>();
        for (SemNode leaf : matched) {
            rep.matchedLeaves.add(leaf.name);
            for (Doc d : leaf.docs) {
                LinkedHashSet<String> set = via.get(d);
                if (set == null) {
                    set = new LinkedHashSet<String>();
                    via.put(d, set);
                }
                set.add(leaf.name);
            }
        }

        if (rep.listFilter != null && docFilterOn && ps.docFilterCriterion != null) expandList(rep, via);
        // doc 级出检过滤：补齐判定链最后一环（叶命中 → 该叶哪条内容真正与查询相关，如「车」叶下只放行火车）。
        // 跨命中叶去重后分批打包判定（每批一次调用），P(相关) ≥ docFilterGate  才保留；
        // state 只带 content 不带 rule（rule=null，state() 省略键）——相关性框架全在判据模板（「doc」与 state 内容强相关）。
        // 类目意图命中时跳过：子树全量即答案（模型已确认查询强包含节点判据全部内容），无需再过滤。
        LinkedHashMap<String, Double> docProbs = null;   // docId -> P(相关)；null = 未执行过滤（全保留）
        if (docFilterOn && ps.docFilterCriterion != null && !via.isEmpty()) {
            List<Doc> all = new ArrayList<Doc>();
            for (Doc doc : via.keySet()) if (!rep.categoryDocIds.contains(doc.id)) all.add(doc);
            rep.docFilterTotal = all.size();
            if (all.size() > docFilterMaxDocs && !confirm) {
                rep.confirmRequired = true;   // 花销过闸：等用户确认后客户端带 confirm=true 重发
            } else {
                docProbs = new LinkedHashMap<String, Double>();
                for (int i = 0; i < all.size(); i += docFilterBatch) {
                    List<Doc> batch = all.subList(i, Math.min(i + docFilterBatch, all.size()));
                    docProbs.putAll(filterBatch(query, batch, ps, rep, null));
                }
                reviewBorder(query, all, docProbs, ps, rep);
            }
        }

        List<Map.Entry<Doc, LinkedHashSet<String>>> entries =
                new ArrayList<Map.Entry<Doc, LinkedHashSet<String>>>(via.entrySet());
        Collections.sort(entries, new Comparator<Map.Entry<Doc, LinkedHashSet<String>>>() {
            public int compare(Map.Entry<Doc, LinkedHashSet<String>> a, Map.Entry<Doc, LinkedHashSet<String>> b) {
                int byScore = Double.compare(b.getValue().size(), a.getValue().size()); // 分数高在前
                return byScore != 0 ? byScore : a.getKey().id.compareTo(b.getKey().id);
            }
        });
        String emptyTemplate = emptyReviewTemplate;
        EmptyReview empty = emptyTemplate != null && !choiceMode && docFilterOn && ps.docFilterCriterion != null
                && rep.catScopeNode == null && !rep.confirmRequired && rep.borderTotal == 0
                && !rep.categoryReviewFailed ? new EmptyReview(emptyTemplate) : null;
        for (Map.Entry<Doc, LinkedHashSet<String>> e : entries) {
            Double p = docProbs == null ? null : docProbs.get(e.getKey().id);
            if (rep.listExtras.contains(e.getKey().id) && (p == null || !Double.isFinite(p) || p < 0 || p > 1)) {
                rep.categoryReviewFailed = true;
                continue;
            }
            if (p != null && p < docFilterGate) {
                if (empty != null) empty.consider(e.getKey(), p, e.getValue());
                continue;
            }
            double s = choiceMode ? rep.pathScore : e.getValue().size();
            rep.ranked.add(new RankedDoc(e.getKey().id, s, e.getValue(), p == null ? 1.0d : p.doubleValue()));
            if (p != null) rep.docFilterKept++;
        }
        // 类目命中护栏：子树 doc 数超预算时不自动全量返回——confirmRequired 待确认（ranked 保持全量、不入缓存），
        // 客户端确认后带 confirm=true 重发才放行；防误 yes 时一次吐出超大响应。
        if (rep.catScopeNode != null && rep.catScopeDocs > catScopeMaxDocs && !confirm) {
            rep.confirmRequired = true;
        }
        boolean complete = true;
        if ((fallbackOn || nearMargin > 0) && !choiceMode && docFilterOn && ps.docFilterCriterion != null
                && !rep.confirmRequired && rep.catScopeNode == null && !zoned()) {
            boolean nested = false;
            for (SemNode leaf : matched) if (leaf.other) nested = true;
            if (fallbackOn && root.otherLeaf != null && !matched.contains(root.otherLeaf)
                    && (rep.ranked.isEmpty() || nested)) {
                complete = supplement(query, ps, rep, root.otherLeaf, via.keySet(), false, empty);
            }
            if (complete && rep.ranked.isEmpty() && rep.nearLeaf != null) {
                complete = supplement(query, ps, rep, rep.nearLeaf, via.keySet(), true, empty);
            }
        }
        if (complete && pathFallbackOn && !choiceMode && docFilterOn && ps.docFilterCriterion != null
                && !rep.confirmRequired && rep.catScopeNode == null && rep.ranked.isEmpty()) {
            complete = supplementPath(query, ps, rep, via.keySet(), empty);
        }
        if (complete && empty != null && rep.ranked.isEmpty() && !rep.categoryReviewFailed)
            complete = empty.review(query, ps, rep);
        if (!choiceMode && docFilterOn && !rep.confirmRequired && rep.catScopeNode == null) sortFilteredResults(rep);
        if (complete && !choiceMode && docFilterOn && !rep.confirmRequired && rep.catScopeNode == null)
            complete = reviewQualified(query, ps, rep);
        rep.skippedGroups.clear();
        rep.listExtras.clear();
        rep.listFilter = null;
        rep.categoryDocIds.clear();
        rep.pathFallbacks.clear();
        rep.subjectBranches.clear();
        rep.nearLeaf = null;
        if (mode == Mode.SEARCH && complete && !rep.subjectProbeIncomplete && !rep.categoryReviewFailed
                && !rep.confirmRequired && questCacheCap > 0)
            cachePut(query, rep);
        rep.elapsedMs = System.currentTimeMillis() - q0;   // 缓存直出路径在上面已 return，不覆盖首次耗时
        return rep;
    }

    private volatile String wideSearchTemplate;
    void configureWideSearch(String template) {
        if (template != null && (!template.contains("{name}") || !template.contains("{add}")))
            throw new IllegalArgumentException("Wide search requires {name} and {add}");
        if (!java.util.Objects.equals(wideSearchTemplate, template)) {
            wideSearchTemplate = template;
            bustQuestCache();
        }
    }

    private volatile String listRouteTemplate;

    void configureListRoute(String template) {
        if (!java.util.Objects.equals(listRouteTemplate, template)) {
            listRouteTemplate = template;
            bustQuestCache();
        }
    }

    // 对并列主题只看被截断分支的下一层，整批超预算则放弃，不递归展开。
    private void probeSkippedGroups(QuestReport rep, Map<Doc, LinkedHashSet<String>> via,
                                    Map<Doc, LinkedHashSet<String>> extra, int cap) {
        String template = listRouteTemplate;
        if (template == null || rep.skippedGroups.isEmpty() || via.size() > 1) return;
        Map<String,SemNode> leaves = new java.util.TreeMap<>();
        for (SemNode group : rep.skippedGroups) for (SemNode leaf : group.children) {
            if (!leaf.isLeaf() || leaf.docs.isEmpty() || leaf.add == null || leaf.docs.size() > cap) continue;
            leaves.put(leaf.id, leaf);
            if (leaves.size() > 10) return;
        }
        if (leaves.isEmpty()) return;
        Prompts ps = promptsOrThrow();
        LinkedHashMap<String,NoulSpec> qs = new LinkedHashMap<>();
        for (SemNode leaf : leaves.values()) {
            StringBuilder examples = new StringBuilder();
            int sampled = 0;
            for (Doc doc : leaf.docs) {
                if (++sampled > 3) break;
                if (examples.length() > 0) examples.append("、");
                examples.append(doc.content,0,Math.min(24,doc.content.length()));
                if (examples.length() >= 40) break;
            }
            String criterion = template.replace("{name}",leaf.name).replace("{examples}",examples.toString());
            qs.put(leaf.id,new NoulSpec(null,criterion,leaf.add,ps.noulNoHan,ps.noulNoLatin));
        }
        try {
            NoulReply result = ask("list-route","LIST_ROUTE",rep.query,null,qs,rep.steps);
            Map<Doc,LinkedHashSet<String>> pending = new LinkedHashMap<>();
            for (SemNode leaf : leaves.values()) {
                Double value = result.probs.get(leaf.id);
                if (value == null || !Double.isFinite(value) || value < 0 || value > 1) {
                    rep.categoryReviewFailed = true;
                    return;
                }
                if (value < .25) continue; // 仅入围，仍须通过主过滤
                for (Doc doc : leaf.docs) {
                    if (via.containsKey(doc) || extra.containsKey(doc)) continue;
                    pending.computeIfAbsent(doc,k -> new LinkedHashSet<>()).add(leaf.name);
                    if (extra.size() + pending.size() > cap) return;
                }
            }
            extra.putAll(pending);
        } catch (IOException | RuntimeException failure) {
            rep.categoryReviewFailed = true;
        }
    }

    private volatile String listTemplate;
    private static final java.util.regex.Pattern LIST_REQUEST =
            java.util.regex.Pattern.compile("所有|全部|汇总|列出|整理|一览|都找出来");

    void configureListFilter(String template) {
        if (!java.util.Objects.equals(listTemplate, template)) {
            listTemplate = template;
            bustQuestCache();
        }
    }

    // 仅利用已经访问的路径和验收样本。额外候选不得增加主检批次数。
    private void expandList(QuestReport rep, Map<Doc, LinkedHashSet<String>> via) {
        if (rep.categoryReviewFailed || rep.catScopeNode != null || !pathFallbackOn) return;
        int cap = Math.min(fallbackLimit, Math.min(docFilterMaxDocs, docFilterBatch) - via.size());
        if (cap <= 0) return;
        Map<Doc, LinkedHashSet<String>> extra = new LinkedHashMap<>();
        for (SemNode leaf : rep.pathFallbacks) for (Doc doc : leaf.docs) {
            if (!via.containsKey(doc)) extra.computeIfAbsent(doc, k -> new LinkedHashSet<>()).add(leaf.name);
            if (extra.size() > cap) return;
        }
        for (Step step : rep.steps) if ("CAT_VERIFY".equals(step.node)) {
            for (Map.Entry<String,Double> e : step.probs.entrySet()) {
                if (!e.getKey().startsWith("doc.") || e.getValue() == null || !(e.getValue() >= .5 && e.getValue() <= 1)) continue;
                Doc doc = docIndex.get(e.getKey().substring(4));
                if (doc == null || via.containsKey(doc)) continue;
                for (String id : doc.leaves) {
                    SemNode leaf = findById(root, id);
                    if (leaf != null) extra.computeIfAbsent(doc, k -> new LinkedHashSet<>()).add(leaf.name);
                }
                if (extra.size() > cap) return;
            }
        }
        if (extra.size() < cap) probeSkippedGroups(rep, via, extra, cap);
        via.putAll(extra);
        for (Doc doc : extra.keySet()) rep.listExtras.add(doc.id);
    }

    private volatile String emptyReviewTemplate;

    void configureEmptyReview(String template) {
        if (!java.util.Objects.equals(emptyReviewTemplate, template)) {
            emptyReviewTemplate = template;
            bustQuestCache();
        }
    }

    // 仅记录本次检索被过滤的临界项，不进入结果缓存。第二个不同候选会取消复核。
    private final class EmptyReview {
        final String template;
        Doc candidate;
        LinkedHashSet<String> paths;
        boolean ambiguous;

        EmptyReview(String template) { this.template = template; }

        void consider(Doc doc, double p, LinkedHashSet<String> via) {
            if (ambiguous || !borderline(p)) return;
            if (candidate != null && !candidate.id.equals(doc.id)) {
                ambiguous = true;
                return;
            }
            candidate = doc;
            paths = via;
        }

        boolean review(String query, Prompts ps, QuestReport rep) {
            if (ambiguous || candidate == null || candidate.content == null || candidate.content.trim().length() > docFilterMaxLen)
                return true;
            rep.emptyReviewTotal = 1;
            try {
                Map<String,Double> scores = filterBatch(query, Collections.singletonList(candidate), ps, rep,
                        "空返证据复核", template, "DOC_EMPTY_REVIEW");
                Double score = scores.get(candidate.id);
                if (scores.size() != 1 || score == null || !Double.isFinite(score) || score < 0 || score > 1)
                    return false;
                if (score >= evidenceGate()) {
                    rep.ranked.add(new RankedDoc(candidate.id, paths.size(), paths, score));
                    rep.docFilterKept++;
                    rep.emptyRecovered = 1;
                }
                return true;
            } catch (IOException | RuntimeException failure) {
                Trace.record(traceTag, "act.review", "空返复核失败，保留空结果",
                        Collections.<String,Object>singletonMap("error", failure.getClass().getSimpleName()), null,null,0,0,0);
                return false;
            }
        }
    }

    private boolean borderline(double score) {
        return score >= .70 && score < .80 && score < docFilterGate;
    }

    double evidenceGate() { return Math.max(.85, docFilterGate); }

    private volatile String borderTemplate;

    void configureBorder(String template) {
        if (!java.util.Objects.equals(borderTemplate, template)) {
            borderTemplate = template;
            bustQuestCache();
        }
    }

    private void reviewBorder(String query, List<Doc> docs, Map<String,Double> primary,
                              Prompts ps, QuestReport rep) {
        String template = borderTemplate;
        if (template == null || rep.categoryReviewFailed || choiceMode) return;
        Set<String> supported = new LinkedHashSet<>();
        for (Step step : rep.steps) if ("CAT_VERIFY".equals(step.node)) {
            for (Map.Entry<String,Double> e : step.probs.entrySet()) {
                Double value = e.getValue();
                if (e.getKey().startsWith("doc.") && value != null && value >= .5 && value <= 1)
                    supported.add(e.getKey().substring(4));
            }
        }
        List<Doc> batch = new ArrayList<>();
        for (Doc doc : docs) {
            Double value = primary.get(doc.id);
            if (supported.contains(doc.id) && value != null && borderline(value)
                    && doc.content.equals(truncateForFilter(doc.content))) batch.add(doc);
        }
        if (batch.isEmpty() || batch.size() > Math.min(8, docFilterBatch)) return;
        try {
            Map<String,Double> result = filterBatch(query, batch, ps, rep, "临界证据复核", template, "DOC_BORDER");
            rep.borderTotal = batch.size();
            for (Doc doc : batch) {
                Double score = result.get(doc.id);
                if (score == null || !Double.isFinite(score) || score < 0 || score > 1) {
                    rep.categoryReviewFailed = true;
                    return;
                }
            }
            for (Doc doc : batch) {
                double score = result.get(doc.id);
                if (score >= evidenceGate()) {
                    primary.put(doc.id, score);
                    rep.borderRecovered++;
                }
            }
        } catch (IOException | RuntimeException ex) {
            rep.categoryReviewFailed = true;
            Trace.record(traceTag, "act.review", "临界复核失败，保留原判定",
                    Collections.<String,Object>singletonMap("error", ex.getClass().getSimpleName()), null,null,0,0,0);
        }
    }

    private volatile String reviewTemplate;
    // 只识别比较形式，具体比较的属性由复核题判断。
    private static final java.util.regex.Pattern EXTREME_REQUEST =
            java.util.regex.Pattern.compile("最(?!近|后|终|初)\\p{IsHan}|首选|第一选择");

    void configureReview(String template) {
        if (!java.util.Objects.equals(reviewTemplate, template)) {
            reviewTemplate = template;
            bustQuestCache();
        }
    }

    private boolean reviewQualified(String query, Prompts ps, QuestReport rep) {
        String template = reviewTemplate;
        int count = rep.ranked.size();
        if (template == null || count < 2 || count > Math.min(8, docFilterBatch)
                || !EXTREME_REQUEST.matcher(query).find()) return true;
        List<Doc> batch = new ArrayList<Doc>();
        for (RankedDoc item : rep.ranked) {
            Doc doc = docIndex.get(item.docId);
            if (doc == null || !doc.content.equals(truncateForFilter(doc.content))) return true;
            batch.add(doc);
        }
        Map<String,Double> scores;
        try {
            scores = filterBatch(query, batch, ps, rep, "限定条件复核", template);
        } catch (IOException | RuntimeException ex) {
            Trace.record(traceTag, "act.review", "限定条件复核失败，保留原结果",
                    Collections.<String,Object>singletonMap("error", ex.getClass().getSimpleName()), null,null,0,0,0);
            return false;
        }
        rep.reviewTotal = count;
        boolean supported = false;
        for (Doc doc : batch) {
            Double score = scores.get(doc.id);
            if (score == null || !Double.isFinite(score) || score < 0 || score > 1) return false;
            if (score >= .85) supported = true;
        }
        if (supported) {
            rep.ranked.removeIf(item -> scores.get(item.docId) <= .15);
            rep.reviewRemoved = count - rep.ranked.size();
            rep.docFilterKept -= rep.reviewRemoved;
        }
        return true;
    }

    private Map<String, Double> filterBatch(String query, List<Doc> batch, Prompts ps,
                                             QuestReport rep, String label) throws IOException {
        return filterBatch(query, batch, ps, rep, label, null);
    }

    private Map<String, Double> filterBatch(String query, List<Doc> batch, Prompts ps,
                                             QuestReport rep, String label, String review) throws IOException {
        return filterBatch(query,batch,ps,rep,label,review,review == null ? "DOC_FILTER" : "DOC_REVIEW");
    }

    private Map<String, Double> filterBatch(String query, List<Doc> batch, Prompts ps,
                                             QuestReport rep, String label, String review, String stepName) throws IOException {
        LinkedHashMap<String, NoulSpec> qs = new LinkedHashMap<String, NoulSpec>();
        for (Doc d : batch) {
            String text = truncateForFilter(d.content);
            String criterion = review != null ? review : rep.listFilter;
            qs.put(d.id, new NoulSpec(d.id, criterion == null ? ps.docFilterCriterion(text) : criterion.replace("{yes}", text),
                    text, ps.noulNoHan, ps.noulNoLatin));
        }
        long t0 = System.currentTimeMillis();
        NoulReply r = backend.docFilter(query, null, qs);   // rule=null：state 不带 rule，只带 content
        Map<String, Object> d = new LinkedHashMap<String, Object>();
        d.put("query", clip(query));
        d.put("docs", Integer.valueOf(qs.size()));
        if (review == null && rep.listFilter != null) d.put("filterMode", "list");
        if ("DOC_BORDER".equals(stepName) || "DOC_EMPTY_REVIEW".equals(stepName)) d.put("supportGate", evidenceGate());
        else if (review == null) d.put("docFilterGate", docFilterGate);
        else { d.put("supportGate", .85); d.put("rejectGate", .15); }
        d.put("probs", r.probs);
        if (label != null) d.put("reason", label);
        traceLlm("llm.docfilter", (label == null ? "doc 过滤判定" : label) + " · " + qs.size() + " 条", d, r, t0);
        Step step = new Step(stepName, r);
        step.supplement = label;
        rep.steps.add(step);
        synchronized (this) {   // 过滤判定与下行判定共用树账单（并发安全同 ask）
            requests++;
            totalIn += r.inputTokens;
            totalOut += r.outputTokens;
            totalLatency += r.latencyMs;
            totalCost += r.cost;
        }
        rep.docFilterCalls++;
        return r.probs;
    }

    public boolean setQuestFallback(boolean on, int limit) {
        limit = Math.max(1, limit);
        if (fallbackOn == on && fallbackLimit == limit) return false;
        fallbackOn = on;
        fallbackLimit = limit;
        bustQuestCache();
        return true;
    }

    public boolean setNearMargin(double margin) {
        double value = Double.isFinite(margin) ? Math.min(.2, Math.max(0, margin)) : 0;
        if (nearMargin == value) return false;
        nearMargin = value;
        bustQuestCache();
        return true;
    }

    // Use existing filter scores only when every returned document has a valid recorded score.
    static void sortFilteredResults(QuestReport rep) {
        Map<String,Double> scored = new LinkedHashMap<String,Double>();
        for (Step step : rep.steps) if ("DOC_FILTER".equals(step.node)) scored.putAll(step.probs);
        for (RankedDoc doc : rep.ranked) {
            Double value = scored.get(doc.docId);
            if (value == null || !Double.isFinite(value) || value < 0 || value > 1) return;
        }
        Collections.sort(rep.ranked, new Comparator<RankedDoc>() {
            public int compare(RankedDoc a, RankedDoc b) {
                int byProbability = Double.compare(b.docP, a.docP);
                if (byProbability != 0) return byProbability;
                int byPaths = Double.compare(b.score, a.score);
                return byPaths != 0 ? byPaths : a.docId.compareTo(b.docId);
            }
        });
    }

    public boolean setPathFallback(boolean on) {
        if (pathFallbackOn == on) return false;
        pathFallbackOn = on;
        bustQuestCache();
        return true;
    }

    boolean setSubjectFallbackLimit(int limit) {
        limit = Math.max(0, Math.min(10, limit));
        if (subjectFallbackLimit == limit) return false;
        subjectFallbackLimit = limit;
        bustQuestCache();
        return true;
    }

    /** 只检查模型已选中的主语。核对挂载分区和叶指针，不沿其他主语的同名叶补检。 */
    private Set<Doc> addSubjectEvidence(QuestReport rep, Set<Doc> seen, Set<String> filtered,
                                        Map<Doc,LinkedHashSet<String>> pool, int cap) {
        int room = Math.min(subjectFallbackLimit, cap - pool.size());
        if (room <= 0 || rep.subjectBranches.isEmpty() || rep.subjectProbeIncomplete || rep.categoryReviewFailed)
            return Collections.emptySet();
        Map<Doc,Integer> scores = new LinkedHashMap<>();
        Map<Doc,LinkedHashSet<String>> paths = new LinkedHashMap<>();
        for (Map.Entry<String,List<SemNode>> partition : rep.subjectBranches.entrySet()) {
            SubjectNode subject = subjectIndex.get(partition.getKey());
            if (subject == null) continue;
            Map<Doc,Integer> matches = SubjectRouting.recordMatches(subject, rep.query, docIndex, seen, docFilterMaxLen);
            for (Map.Entry<Doc,Integer> match : matches.entrySet()) {
                Doc doc = match.getKey();
                if (filtered.contains(doc.id) || pool.containsKey(doc)) continue;
                for (SemNode zone : partition.getValue()) for (String leafId : doc.leaves) {
                    SemNode leaf = findById(zone, leafId);
                    if (leaf == null || !leaf.docs.contains(doc)) continue;
                    paths.computeIfAbsent(doc, k -> new LinkedHashSet<>()).add(leaf.name);
                    scores.merge(doc, match.getValue(), Math::max);
                }
            }
        }
        // 同分组装不下时整组跳过，不依赖入库顺序选答案。
        List<Doc> ordered = new ArrayList<>(scores.keySet());
        ordered.sort((a,b) -> Integer.compare(scores.get(b), scores.get(a)));
        int cutoff = ordered.size() > room ? scores.get(ordered.get(room)) : 0;
        Set<Doc> added = new LinkedHashSet<>();
        for (Doc doc : ordered) {
            if (scores.get(doc) <= cutoff) break;
            pool.put(doc, paths.get(doc));
            added.add(doc);
        }
        return added;
    }

    private boolean supplementPath(String query, Prompts ps, QuestReport rep, Set<Doc> seen, EmptyReview empty) {
        int cap = Math.min(Math.min(fallbackLimit, docFilterBatch), docFilterMaxDocs - rep.docFilterTotal);
        Set<String> filtered = new LinkedHashSet<String>();
        for (Step step : rep.steps) if ("DOC_FILTER".equals(step.node)) filtered.addAll(step.probs.keySet());
        Map<Doc, LinkedHashSet<String>> pool = new LinkedHashMap<Doc, LinkedHashSet<String>>();
        List<SemNode> sources = new ArrayList<SemNode>(rep.pathFallbacks);
        Collections.sort(sources, new Comparator<SemNode>() {
            public int compare(SemNode a, SemNode b) { return a.id.compareTo(b.id); }
        });
        for (SemNode source : sources) for (Doc doc : source.docs) {
            if (seen.contains(doc) || filtered.contains(doc.id)) continue;
            if (!pool.containsKey(doc)) pool.put(doc, new LinkedHashSet<String>());
            pool.get(doc).add(source.name);
            if (pool.size() > cap) {
                rep.pathFallbackReason = "超过补检上限";
                Trace.record(traceTag, "act.fallback", "路径兜底补检跳过 · 超过上限",
                        Collections.<String,Object>singletonMap("limit", Math.max(0, cap)), null,null,0,0,0);
                return true;
            }
        }
        // 跨叶原文与已有路径兜底共用一个过滤批次、同一门槛和剩余额度。
        Set<Doc> extra = addSubjectEvidence(rep, seen, filtered, pool, cap);
        if (pool.isEmpty()) return true;
        rep.pathFallbackReason = extra.isEmpty() ? "主检空返 · 已访问层兜底"
                : extra.size() == pool.size() ? "主检空返 · 同主语原文补检" : "主检空返 · 路径兜底和同主语原文补检";
        Map<String,Double> probs;
        try {
            probs = filterBatch(query, new ArrayList<Doc>(pool.keySet()), ps, rep, rep.pathFallbackReason);
        } catch (IOException | RuntimeException ex) {
            rep.pathFallbackReason = "补检失败";
            Trace.record(traceTag, "act.fallback", "路径兜底补检失败 · 保留主检结果",
                    Collections.<String,Object>singletonMap("error", ex.getClass().getSimpleName()), null,null,0,0,0);
            return false;
        }
        rep.pathFallbackTotal = pool.size();
        for (Doc doc : extra) rep.subjectFallbackIds.add(doc.id);
        rep.docFilterTotal += pool.size();
        boolean complete = true;
        for (Map.Entry<Doc,LinkedHashSet<String>> entry : pool.entrySet()) {
            Double prob = probs.get(entry.getKey().id);
            if (prob == null || !Double.isFinite(prob) || prob < 0 || prob > 1) { complete = false; continue; }
            if (prob < docFilterGate) {
                if (empty != null) empty.consider(entry.getKey(), prob, entry.getValue());
                continue;
            }
            rep.ranked.add(new RankedDoc(entry.getKey().id, 1.0, entry.getValue(), prob));
            rep.docFilterKept++;
            rep.pathFallbackKept++;
        }
        return complete;
    }

    // 每种补检至多一个批次。共享总量预算，超限时不按写入顺序截断。
    private boolean supplement(String query, Prompts ps, QuestReport rep, SemNode source,
                               Set<Doc> seen, boolean near, EmptyReview empty) {
        String title = near ? "临界分支复核" : "根兜底补检";
        int cap = Math.min(Math.min(fallbackLimit, docFilterBatch), docFilterMaxDocs - rep.docFilterTotal);
        List<Doc> pool = new ArrayList<Doc>();
        for (Doc doc : source.docs) {
            if (seen.contains(doc) || (near && rep.fallbackTotal > 0 && doc.leaves.contains(root.otherLeaf.id))) continue;
            pool.add(doc);
            if (pool.size() > cap) {
                if (near) rep.nearReason = "超过补检上限";
                else rep.fallbackReason = "超过补检上限";
                Trace.record(traceTag, "act.fallback", title + "跳过 · 超过上限",
                        Collections.<String,Object>singletonMap("limit", Math.max(0, cap)), null,null,0,0,0);
                return true;
            }
        }
        if (pool.isEmpty()) return true;
        if (near) rep.nearReason = source.name + " · " + String.format(java.util.Locale.ROOT, "%.3f", rep.nearScore);
        else rep.fallbackReason = rep.ranked.isEmpty() ? "主检空返" : "命中下层兜底";
        Map<String, Double> probs;
        try {
            probs = filterBatch(query, pool, ps, rep, title + " · " + (near ? rep.nearReason : rep.fallbackReason));
        } catch (IOException ex) {
            if (near) rep.nearReason = "复核失败";
            else rep.fallbackReason = "补检失败";
            Trace.record(traceTag, "act.fallback", title + "失败 · 保留主检结果",
                    Collections.<String,Object>singletonMap("error", ex.getClass().getSimpleName()), null,null,0,0,0);
            return false;
        }
        if (near) rep.nearTotal = pool.size();
        else rep.fallbackTotal = pool.size();
        rep.docFilterTotal += pool.size();
        boolean complete = true;
        for (Doc doc : pool) {
            Double p = probs.get(doc.id);
            if (p == null || !(p >= 0 && p <= 1)) { complete = false; continue; }
            if (p < docFilterGate) {
                if (empty != null && borderline(p))
                    empty.consider(doc, p, new LinkedHashSet<>(Collections.singleton(source.name)));
                continue;
            }
            LinkedHashSet<String> via = new LinkedHashSet<String>();
            via.add(source.name);
            rep.ranked.add(new RankedDoc(doc.id, 1.0, via, p));
            rep.docFilterKept++;
            if (near) rep.nearKept++;
            else rep.fallbackKept++;
        }
        return complete;
    }

    /** 子树全部真实叶（含兜底叶——其落位内容也是该类目的一部分）入 matched；返回收集叶数。 */
    private static int collectLeaves(SemNode node, LinkedHashSet<SemNode> matched) {
        if (node.isLeaf()) {
            matched.add(node);
            return 1;
        }
        int n = 0;
        for (SemNode c : node.children) n += collectLeaves(c, matched);
        if (node.otherLeaf != null) {
            matched.add(node.otherLeaf);
            n++;
        }
        return n;
    }

    // ── 层满降维：分流决策 / 重挂 ──────────────────────────────

    /** 判据维度打分（growth.dim.question 六档 score 题）：响应期望分即维度分（越高粒度越细）。
     *  判据空返回 null；降维抽父维度验收的降级通道（reduce-check 随批维度题分缺席时单独补打，
     *  正常路径已并入 reductionAccept 同请求）——抽父维度不再 −1 推导（用户拍板：假数据不可要，宁可无分）。 */
    public Double dimScore(String judge) throws IOException {
        if (judge == null || judge.trim().isEmpty()) return null;
        final Prompts ps = promptsOrThrow();
        LinkedHashMap<String, NoulSpec> qs = new LinkedHashMap<String, NoulSpec>();
        qs.put("dim", ps.dimSpec(judge));
        NoulReply r = ask("dim", null, judge, null, qs, new ArrayList<Step>());
        return r.probs.get("dim");
    }

    /** 降维重挂：在 layerParent 层建公共父分支，把 group 节点整体迁移为其子节点（子树原样平移，落位不动）。
     *  返回新父节点名；撞名/非法抛 IllegalArgumentException。 */
    public String reparentUnder(String layerParent, String newName, String newAdd, List<String> group) {
        SemNode np = find(root, layerParent);
        if (np == null) throw new IllegalArgumentException("父节点不存在: " + layerParent);
        return reparentUnder(np, newName, newAdd, group).name;
    }

    /** 对象版降维重挂：同名层合法后按名定位有歧义，降维链一律传对象引用；返回新父节点对象。 */
    public SemNode reparentUnder(SemNode layerParent, String newName, String newAdd, List<String> group) {
        Set<String> members = new LinkedHashSet<>(group);
        if (members.size() < 2) throw new IllegalArgumentException("抽父至少需要两个不同的直子节点");
        for (String name : members) {
            SemNode child = childIn(layerParent, name);
            if (child == null || child.other) throw new IllegalArgumentException("无效的抽父成员：" + name);
        }
        SemNode np = addNode(layerParent, newName, newAdd);
        moveChildrenInOrder(layerParent, np, group);
        return np;
    }

    /** 吸收式重挂（降维）：把 group 节点整体迁移到同层已有节点 absorbName 之下（不建新枝）。
     *  用于抽父结果与组内某枝同名——模型语义上就是「该枝为父，其余枝并入」。 */
    public void absorbUnder(String layerParent, String absorbName, List<String> group) {
        SemNode np = find(root, layerParent);
        if (np == null) throw new IllegalArgumentException("父节点不存在: " + layerParent);
        absorbUnder(np, absorbName, group);
    }

    /** 对象版吸收式重挂：同名层合法后按名定位有歧义，降维链一律传对象引用。 */
    public void absorbUnder(SemNode layerParent, String absorbName, List<String> group) {
        SemNode np = childIn(layerParent, absorbName);   // 吸收目标限本层直子定位
        if (np == null) throw new IllegalArgumentException("吸收目标不存在: " + absorbName);
        moveChildrenInOrder(layerParent, np, group);
    }

    /** 检索按 children 顺序发题。group 只决定成员，不能让选种、验收的分数排序改变发题顺序。 */
    private void moveChildrenInOrder(SemNode layerParent, SemNode np, List<String> group) {
        Set<String> selected = new LinkedHashSet<>(group);
        List<String> moved = new ArrayList<String>();
        for (Iterator<SemNode> it = layerParent.children.iterator(); it.hasNext();) {
            SemNode child = it.next();
            if (child == np || !selected.remove(child.name)) continue;
            it.remove();
            np.children.add(child);
            moved.add(child.name);
        }
        if (!moved.isEmpty()) otherLeaf(np);   // 新父第一次检索时就有兜底叶
        moveNodePairs(layerParent, np, moved);   // 簇内相关度随迁新层（复用不丢），成员行出原层
        bustQuestCache();
    }

    /** 簇相关度随迁（用户拍板「直接复用别丢了」）：group 成员整体迁入 target 层时，把成员两两对、
     *  target 与成员的对、成员与 target 层现有成员（先前已挂者）的对分数从 layer 层矩阵搬入
     *  target 层矩阵（viz 点进新层可见簇内相互相关度），再清除成员在 layer 层与剩余节点的行。
     *  迁移的对不再重复存在于原层（搬不是拷）。 */
    public boolean moveNodePairs(String layer, String target, List<String> group) {
        SemNode layerObj = find(root, layer);
        SemNode targetObj = find(root, target);
        if (layerObj == null || targetObj == null) return false;
        return moveNodePairs(layerObj, targetObj, group);
    }

    /** 对象版簇相关度随迁：矩阵键=layerKey（分区名/层名），同名层不互串。 */
    public boolean moveNodePairs(SemNode layerObj, SemNode targetObj, List<String> group) {
        boolean changed = false;
        Map<String, Double> from = dimMatrix.get(layerKey(layerObj));
        if (from != null && !from.isEmpty()) {
            String tk = layerKey(targetObj);
            Map<String, Double> to = dimMatrix.get(tk);
            if (to == null) dimMatrix.put(tk, to = new LinkedHashMap<String, Double>());
            List<String> all = new ArrayList<String>(group);
            for (SemNode c : targetObj.children) all.add(c.name);   // target 层现有成员一并纳入对迁移
            all.add(targetObj.name);
            for (int i = 0; i < all.size(); i++) {
                for (int j = i + 1; j < all.size(); j++) {
                    String key = pairKey(all.get(i), all.get(j));
                    Double v = from.remove(key);
                    if (v != null) { to.put(key, v); changed = true; }
                }
            }
        }
        for (String g : group) {
            if (removeNodePairs(layerObj, g)) changed = true;   // 成员与层内其余节点的对清除
        }
        return changed;
    }

    // The eligibility check guarantees that neither the removed branch nor its
    // fallback owns documents. Keep the actual child objects and their stable IDs.
    void liftChildren(SemNode parent,SemNode middle,int index) {
        String from=layerKey(middle), to=layerKey(parent);
        removeNodePairs(parent,middle.name);
        Map<String,Double> old=dimMatrix.remove(from);
        for (SemNode c : middle.children) removeNodePairs(parent,c.name);
        if (old!=null && !from.equals(to)) {
            for (int i=0;i<middle.children.size();i++) {
                for (int j=0;j<i;j++) {
                    String key=pairKey(middle.children.get(i).name,middle.children.get(j).name);
                    Double score=old.get(key);
                    if (score!=null) dimMatrix.computeIfAbsent(to,k->new LinkedHashMap<>()).put(key,score);
                }
            }
        }
        parent.children.remove(index);
        parent.children.addAll(index,middle.children);
        bustQuestCache();
    }

    /** 本层直子按名取（降维/吸收的组员定位）：同名合法后全树按名查找有歧义，限定本层 children。 */
    private static SemNode childIn(SemNode parent, String name) {
        for (SemNode c : parent.children) {
            if (c.name.equals(name)) return c;
        }
        return null;
    }

    /** 以落位 ID 去重，优先取近期记忆；达到样本上限后不再遍历其余子树。 */
    private static void reductionSamples(SemNode node, int limit, Map<String, Doc> samples) {
        for (int i = node.docs.size() - 1; i >= 0 && samples.size() < limit; i--) {
            Doc doc = node.docs.get(i);
            samples.putIfAbsent(doc.id, doc);
        }
        for (SemNode child : node.children) {
            if (samples.size() >= limit) return;
            reductionSamples(child, limit, samples);
        }
        if (samples.size() < limit && node.otherLeaf != null)
            reductionSamples(node.otherLeaf, limit, samples);
    }

    String reductionVersion() {
        return ReductionMemory.fingerprint(backend.name(), backend.model(), prompts.reduceContainTemplate,
                prompts.noulAddCriterion, prompts.noulNoHan, prompts.noulNoLatin, dimContainGate, addGate, intentTemplate);
    }

    /** 仅记录本轮实际抽样内容的指纹，新增无关文档不会触发重试。 */
    static String sampleVersion(SemNode node, int limit) {
        Map<String, Doc> samples = new LinkedHashMap<>();
        reductionSamples(node, limit, samples);
        List<String> content = new ArrayList<>();
        for (Doc sample : samples.values()) content.add(sample.content);
        return ReductionMemory.fingerprint(content);
    }

    /** 用 add 题和 addGate 复核已有落位。这里没有用户查询，不代表 quest 下探或出检结果。 */
    String reductionCounterexample(SemNode layer, SemNode child, String name, String add, int limit) throws IOException {
        Map<String, Doc> samples = new LinkedHashMap<>();
        reductionSamples(child, limit, samples);
        if (samples.isEmpty()) return null;
        Prompts ps = promptsOrThrow();
        LinkedHashMap<String, NoulSpec> qs = new LinkedHashMap<>();
        qs.put(child.name, new NoulSpec(null, ps.addCriterion(withSubject(child.subject, child.add), child.name),
                child.add, ps.noulNoHan, ps.noulNoLatin));
        qs.put(name, new NoulSpec(null, ps.addCriterion(withSubject(child.subject, add), name),
                add, ps.noulNoHan, ps.noulNoLatin));
        String rule = effectiveRuleOf(layer);
        for (Doc sample : samples.values()) {
            NoulReply r = ask("reduce-example", child.name, sample.content, rule, qs, new ArrayList<Step>());
            Double probability = r.probs.get(name);
            if (probability == null || !Double.isFinite(probability)) throw new IOException("样本验证缺少父判据分数");
            if (probability < addGate) return trunc(sample.content, 300);
        }
        return null;
    }

    /** 降维 contain 检查判据的语义范围。父判据做 state（共用），组内每个子
     *  一道父⊇子包含题，P(yes) 即判定置信度，编排层拿它与 dimContainGate 比较；同请求追加一道新父判据
     *  的维度 score 题（key=dim，期望分即维度分——用户拍板：dim 不单独发题，共用 state 零额外请求）。
     *  返回 {子名: P(包含), "dim": 维度分}；模板未配置返回空 map。 */
    public Map<String, Double> reductionAccept(String parentAdd, List<String[]> children) throws IOException {
        return reductionAccept(parentAdd, children, dimCheckOn);
    }

    Map<String, Double> reductionAccept(String parentAdd, List<String[]> children, boolean includeDim) throws IOException {
        Map<String, Double> out = new LinkedHashMap<>();
        if (prompts == null) return out;
        final Prompts ps = promptsOrThrow();
        if (ps.reduceContainTemplate == null) return out;
        LinkedHashMap<String, NoulSpec> qs = new LinkedHashMap<String, NoulSpec>();
        for (String[] c : children) {
            if (c[1] == null || c[1].trim().isEmpty()) continue;
            qs.put(c[0], new NoulSpec(c[0], ps.reduceContain(parentAdd, c[1]), c[1], ps.noulNoHan, ps.noulNoLatin));
        }
        if (includeDim && !qs.containsKey("dim")) qs.put("dim", ps.dimSpec(parentAdd));   // 维度题随批：新父判据同 state 同请求打分（混合题型 ask 已有 growth 先例）；dimCheck 关时不发题省 token
        NoulReply r = ask("reduce-check", parentAdd, parentAdd, null, qs, new ArrayList<Step>());
        out.putAll(r.probs);
        return out;
    }

    // Forward containment has already passed. Reverse containment means that a
    // child covers the proposed parent too, so the new hop adds no boundary.
    String redundantBoundary(SemNode layer,String name,String candidate,List<String[]> members) throws IOException {
        Prompts ps=promptsOrThrow();
        if (ps.reduceContainTemplate==null) return null;
        LinkedHashMap<String,NoulSpec> qs=new LinkedHashMap<>();
        for (String[] m : members) {
            String q=ps.reduceContain(m[1],candidate);
            qs.put("子节点 "+m[0],new NoulSpec(null,q,candidate,ps.noulNoHan,ps.noulNoLatin));
        }
        if (layer.add!=null) {
            String q=ps.reduceContain(candidate,layer.add);
            qs.put("上层 "+layer.name,new NoulSpec(null,q,layer.add,ps.noulNoHan,ps.noulNoLatin));
        }
        if (intentTemplate!=null) {
            List<String> parts=new ArrayList<>();
            for (String[] member : members) parts.add(member[0]+" "+member[1]);
            String q=intentTemplate.replace("{name}",name).replace("{group}",String.join("；",parts));
            qs.put("主题拼接",new NoulSpec(null,q,q,ps.noulNoHan,ps.noulNoLatin));
        }
        NoulReply r=ask("降维层级验收",layer.name,null,null,qs,new ArrayList<Step>());
        for (String key : qs.keySet()) {
            Double score=r.probs.get(key);
            if (score==null || !(score>=0 && score<=1)) throw new IOException("层级验收缺少有效评分 "+key);
            if ("主题拼接".equals(key)) {
                if (score>=.85) return "缺少共同检索意图，主题拼接置信度 "+String.format(java.util.Locale.ROOT,"%.3f",score);
            } else if (score>=Math.max(.90,dimContainGate())) {
                return "与"+key+"范围重叠，反向包含 "+String.format(java.util.Locale.ROOT,"%.3f",score);
            }
        }
        return null;
    }

    /** 相关度矩阵就绪（prompt.dim.pair 模板已配置）——打分钩子与矩阵分簇的前置检查。 */
    public boolean dimPairReady() {
        return prompts != null && prompts.dimPairTemplate != null;
    }

    /** 读对分（期望分 0~2 原值）：未评返回 null，编排层按未评对走纯维度兜底。 */
    public Double pairOf(String parent, String a, String b) {
        SemNode p = find(root, parent);
        return p == null ? null : pairOf(p, a, b);
    }

    /** 对象版读对分：矩阵键=layerKey（分区名/层名），同名层不互串。 */
    public Double pairOf(SemNode parentObj, String a, String b) {
        Map<String, Double> m = dimMatrix.get(layerKey(parentObj));
        return m == null ? null : m.get(pairKey(a, b));
    }

    /** 层矩阵只读快照（编排层分簇用；key=pairKey，value=期望分 0~2）。 */
    public Map<String, Double> matrixOf(String parent) {
        SemNode p = find(root, parent);
        return p == null ? Collections.<String, Double>emptyMap() : matrixOf(p);
    }

    /** 对象版层矩阵快照：矩阵键=layerKey（分区名/层名），同名层不互串。 */
    public Map<String, Double> matrixOf(SemNode layerNode) {
        Map<String, Double> m = dimMatrix.get(layerKey(layerNode));
        return m == null ? Collections.<String, Double>emptyMap() : Collections.unmodifiableMap(m);
    }

    /**
     * 节点所在父层名（矩阵查询用）：ROOT 直下返回 "ROOT"，ROOT 自身/未找到返回 null。
     * 兜底叶视为挂在其宿主节点下（与 find 的递归顺序一致）。
     */
    public String parentOf(String name) {
        return name == null ? null : parentOf(root, name.trim());
    }

    private static String parentOf(SemNode n, String name) {
        if (n.name.equals(name)) return null;   // ROOT 自身：无父层
        for (SemNode c : n.children) {
            if (c.name.equals(name)) return n.name;
            String r = parentOf(c, name);
            if (r != null) return r;
        }
        if (n.otherLeaf != null) {
            if (n.otherLeaf.name.equals(name)) return n.name;
            String r = parentOf(n.otherLeaf, name);
            if (r != null) return r;
        }
        return null;
    }

    /**
     * 本层相关度邻居视图（viz 节点详情展示）：节点所在层内其他有判据节点——已评对按期望分降序，
     * 未评对按层序附后（score 缺省，矩阵稀疏区可见）。名字取自当前树活视图（删改残留行自动不展示）。
     * limit>0 只返回前 limit 条已评邻居（详情首屏瘦身请求体，未评不返回；前端展开再查全量），
     * total 始终为全量条数（含未评）。返回 {parent, neighbors:[{name, score?}], total}；
     * ROOT 自身/未找到节点 parent=null 邻居空。
     */
    /** 本层相关度邻居排序：同名合法后按名定位有歧义，编排层一律走路径版 matrixView(List,…)。 */
    public Map<String, Object> matrixView(String name, int limit) {
        return matrixView(name == null ? null : find(root, name.trim()), limit);
    }

    /** 对象版邻居排序：nmNode 可 null（返回空邻居）；层名随对象上溯（同名层安全）。 */
    public Map<String, Object> matrixView(SemNode nmNode, int limit) {
        LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
        List<Object> ns = new ArrayList<Object>();
        out.put("neighbors", ns);
        String nm = nmNode == null ? null : nmNode.name;
        SemNode layerObj = nmNode == null ? null : parentNodeOf(nmNode);
        String parent = layerObj == null ? null : layerObj.name;
        out.put("parent", parent);
        if (parent == null || nmNode == null) return out;
        SemNode parentObj = parentNodeOf(nmNode);   // 同名层合法后矩阵键走 layerKey（分区名/层名）
        Map<String, Double> m = parentObj == null ? null : dimMatrix.get(layerKey(parentObj));
        List<Object[]> scored = new ArrayList<Object[]>();   // [名字, 期望分]
        List<String[]> unscored = new ArrayList<String[]>();
        for (String[] n : parentObj == null ? new ArrayList<String[]>() : branchView(parentObj)) {
            if (n[0].equals(nm)) continue;
            if (n[1] == null || n[1].trim().isEmpty()) continue;   // 无判据节点不参与打分
            Double s = m == null ? null : m.get(pairKey(nm, n[0]));
            if (s == null) unscored.add(n); else scored.add(new Object[]{n[0], s});
        }
        Collections.sort(scored, new Comparator<Object[]>() {
            public int compare(Object[] a, Object[] b) { return Double.compare((Double) b[1], (Double) a[1]); }
        });
        int cap = limit > 0 ? Math.min(limit, scored.size()) : scored.size();   // 首屏只取前 limit 条已评（0=全量）
        for (int i = 0; i < cap; i++) {
            LinkedHashMap<String, Object> e = new LinkedHashMap<String, Object>();
            e.put("name", scored.get(i)[0]);
            e.put("score", scored.get(i)[1]);
            ns.add(e);
        }
        if (limit <= 0) {
            for (String[] n : unscored) {
                LinkedHashMap<String, Object> e = new LinkedHashMap<String, Object>();
                e.put("name", n[0]);
                ns.add(e);   // score 缺省：未评
            }
        }
        out.put("total", scored.size() + unscored.size());   // 全量条数（含未评）：首屏截断时前端算「其余」
        return out;
    }

    /** 截尾均值（两端各去 10% 后取平均，对数不足 10 时不截尾）：稳健统计量，不因边界元素拉偏；
     *  矩阵分簇资格线与 viz 矩阵面板配色共用。 */
    public static double trimMean(Collection<Double> vals) {
        if (vals == null || vals.isEmpty()) return 0d;
        double[] a = new double[vals.size()];
        int i = 0;
        for (Double v : vals) a[i++] = v;
        Arrays.sort(a);
        int cut = a.length / 10;
        double sum = 0;
        int cnt = 0;
        for (int j = cut; j < a.length - cut; j++) { sum += a[j]; cnt++; }
        return cnt > 0 ? sum / cnt : 0d;
    }

    /**
     * 相关度矩阵打分（DESIGN-dim-matrix-cluster §4）：newNode 与每个候选一道 score 题，
     * 响应期望分原值直接入阵（0~2 连续分数，不做离散化）。一次请求全量打包（已拍板形态）：
     * 基准判据（newNode「名字：判据」）与共用判档标准（rule=三档全文）各一份进 state，
     * 题内只带对照侧判据与档位短标签——重复度与候选数无关，请求体不随层规模膨胀。
     * 返回写入对数；矩阵未就绪 / 新分支或候选无判据 / 候选空返回 0。变更后由编排层落盘。
     */
    public int scoreMatrixPairs(String parent, String newNode, List<String[]> candidates) throws IOException {
        return scoreMatrixPairs(find(root, parent), find(root, newNode), candidates);
    }

    /** 对象版矩阵打分：矩阵键=layerKey（分区名/层名），同名层不互串；新分支/层定位走对象引用。 */
    public int scoreMatrixPairs(SemNode parentObj, SemNode nn, List<String[]> candidates) throws IOException {
        if (prompts == null || prompts.dimPairTemplate == null) return 0;
        final Prompts ps = promptsOrThrow();
        if (parentObj == null || nn == null || nn.add == null || nn.add.trim().isEmpty()) return 0;
        if (candidates == null || candidates.isEmpty()) return 0;
        List<String> crit = ps.dimPairLabels();
        // 共用部分只发一份：基准判据进 state.content、三档全文进 state.rule，题内只带对照侧判据
        // （短标签剔除描述后判档略宽，矩阵阈值按新基线复核）
        String pivot = nn.name + "：" + trunc(withSubject(nn.subject, nn.add), 200);
        String rubric = ps.dimPairRubric();
        LinkedHashMap<String, NoulSpec> qs = new LinkedHashMap<String, NoulSpec>();
        for (String[] c : candidates) {
            if (c[0].equals(nn.name)) continue;
            if (c[1] == null || c[1].trim().isEmpty()) continue;   // 无判据节点无从对谈
            SemNode cn = childIn(parentObj, c[0]);
            String[] sig = subjectPairSignal(nn.subject, cn == null ? null : cn.subject);   // {是否同主语, 同主语时的主语名清单片段}
            qs.put(pairKey(nn.name, c[0]),
                    NoulSpec.score(ps.dimPairInstructions(c[0] + "：" + trunc(withSubject(cn == null ? null : cn.subject, c[1]), 200),
                            sig[0], sig[1]), crit));
        }
        if (qs.isEmpty()) return 0;
        NoulReply r = ask("dim-pair", nn.name, pivot, rubric, qs, new ArrayList<Step>());
        String lk = layerKey(parentObj);
        Map<String, Double> m = dimMatrix.get(lk);
        if (m == null) dimMatrix.put(lk, m = new LinkedHashMap<String, Double>());
        int wrote = 0;
        for (Map.Entry<String, NoulSpec> e : qs.entrySet()) {
            Double s = r.probs.get(e.getKey());
            if (s == null) continue;
            m.put(e.getKey(), Math.max(0.0d, Math.min(2.0d, s)));
            wrote++;
        }
        return wrote;
    }

    /** dim-pair 主语信号（每对判据一份）：同主语（含不同称谓同一对象）=是+主语名清单；否/未知不带名单，避免污染注意力。 */
    private String[] subjectPairSignal(String sa, String sb) {
        if (sa == null || sb == null) return new String[]{"未知", ""};
        if (sa.equals(sb)) return new String[]{"是", subjectNames(sa)};
        Double p = subjectSimOf(sa, sb);
        if (p == null) return new String[]{"未知", ""};
        if (p >= subjectSimGate) return new String[]{"是（不同称谓、同一对象）", "；主语名：" + sa + "、" + sb};
        return new String[]{"否", ""};
    }

    /** 指针主语的题面名单：「；主语名：」前缀 + 别名前5（含正名）；主语缺失退回正名。 */
    private String subjectNames(String name) {
        SubjectNode s = subjectIndex.get(name);
        return s == null ? "；主语名：" + name : "；主语名：" + subjectAliasTop5(s);
    }

    /** 主语相关度矩阵取值（对称双向；无记录返回 null）。 */
    private Double subjectSimOf(String a, String b) {
        Map<String, Double> row = subjectMatrix.get(a);
        Double p = row == null ? null : row.get(b);
        if (p == null) { row = subjectMatrix.get(b); p = row == null ? null : row.get(a); }
        return p;
    }

    /** 节点相关度行清除（被吸收/删除后不再独立参与本层矩阵）；有变更返回 true（编排层据此落盘）。 */
    public boolean removeNodePairs(String parent, String name) {
        SemNode p = find(root, parent);
        return p != null && removeNodePairs(p, name);
    }

    /** 对象版节点相关度行清除：矩阵键=layerKey（分区名/层名），同名层不互串。 */
    public boolean removeNodePairs(SemNode parentObj, String name) {
        Map<String, Double> m = dimMatrix.get(layerKey(parentObj));
        return m != null && stripPairs(m, name);
    }

    /** 节点相关度行清除（跨全部层——手工删子树涉及多层）；有变更返回 true（编排层据此落盘）。 */
    public boolean removeNodePairsAny(String name) {
        boolean changed = false;
        for (Map<String, Double> m : dimMatrix.values()) {
            if (stripPairs(m, name)) changed = true;
        }
        return changed;
    }

    /** 单层矩阵删含 name 的行（removeNodePairs/removeNodePairsAny 共用）。 */
    private boolean stripPairs(Map<String, Double> m, String name) {
        boolean changed = false;
        Iterator<Map.Entry<String, Double>> it = m.entrySet().iterator();
        while (it.hasNext()) {
            String[] nm = it.next().getKey().split("\u0001", 2);
            if (name.equals(nm[0]) || name.equals(nm[1])) { it.remove(); changed = true; }
        }
        return changed;
    }

    /** 矩阵序列化（编排层落盘 tables/<id>.json.matrix / 回退快照用）：{parent:{pairKey:期望分}}。 */
    public String matrixJson() {
        Map<String, Object> cache = new LinkedHashMap<>();
        cache.put("metric", "generalizability-v1");
        cache.put("template", matrixTemplate);
        cache.put("layers", dimMatrix);
        return Json.write(cache);
    }

    /** 矩阵回灌（启动加载）：文件缺失/结构非法静默跳过——丢矩阵退纯维度兜底，无害。
     *  返回是否发生了旧键迁移（编排层据此立即落盘一次，保证「回灌时一次性迁移」不留滞内存）。
     *  旧口径迁移（仅分区表）：历史纯层名键 X 按名唯一定位到树节点后升格为 layerKey——分区根层=「X/X」，
     *  分区下普通层=「分区名/X」。定位失败/同名歧义保留原键（死键读不出退兜底，无害）；
     *  目标键已有分（分区化后新打）冲突时保留已有值。非分区表历史键=层名=新口径，天然兼容不迁移。 */
    public boolean loadMatrixJson(String json) {
        if (json == null || json.trim().isEmpty()) return false;
        boolean migrated = false;
        try {
            Map<String, Object> cache = Json.parseObject(json);
            if (!"generalizability-v1".equals(cache.get("metric"))) return false;
            String template = (String) cache.get("template");
            if (prompts != null && !java.util.Objects.equals(prompts.dimPairTemplate, template)) return false;
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = (Map<String, Object>) cache.get("layers");
            LinkedHashMap<String, Map<String, Double>> incoming = new LinkedHashMap<String, Map<String, Double>>();
            for (Map.Entry<String, Object> e : parsed.entrySet()) {
                if (!(e.getValue() instanceof Map)) continue;
                Map<String, Double> m = new LinkedHashMap<String, Double>();
                for (Map.Entry<?, ?> p : ((Map<?, ?>) e.getValue()).entrySet()) {
                    if (p.getValue() instanceof Number) {
                        m.put(String.valueOf(p.getKey()), ((Number) p.getValue()).doubleValue());
                    }
                }
                incoming.put(e.getKey(), m);
            }
            if (zoned()) {
                List<String> olds = new ArrayList<String>();
                for (String k : incoming.keySet()) if (k != null && !k.contains("/")) olds.add(k);
                for (String old : olds) {
                    Map<String, Double> m = incoming.get(old);
                    if (m.isEmpty()) { incoming.remove(old); continue; }   // 空键直接丢弃
                    SemNode layerObj = findUnique(old);
                    if (layerObj == null) continue;   // 定位失败/同名歧义：保留原键不迁（避免错位串层）
                    String nk = layerKey(layerObj);
                    if (nk.equals(old)) continue;   // 已是正确口径
                    Map<String, Double> dst = incoming.get(nk);
                    if (dst == null) {
                        incoming.put(nk, m);
                    } else {
                        for (Map.Entry<String, Double> p : m.entrySet())
                            if (!dst.containsKey(p.getKey())) dst.put(p.getKey(), p.getValue());   // 冲突保留新键已有值
                    }
                    incoming.remove(old);
                    migrated = true;
                    System.out.println("[矩阵迁移] 旧键升格 " + old + " → " + nk + "（" + m.size() + " 对）");
                }
            }
            matrixTemplate = template;
            dimMatrix.putAll(incoming);
        } catch (Exception ignore) {
            // 坏损矩阵不阻断启动：退纯维度兜底
        }
        return migrated;
    }

    /** 全树按名唯一查找（旧矩阵键迁移用）：恰好一个匹配返回之；0 个或多个（同名歧义）返回 null。 */
    private SemNode findUnique(String name) {
        List<SemNode> hits = new ArrayList<SemNode>();
        collectByName(root, name, hits);
        return hits.size() == 1 ? hits.get(0) : null;
    }

    private static void collectByName(SemNode n, String name, List<SemNode> out) {
        if (n == null) return;
        if (n.name.equals(name)) out.add(n);
        for (SemNode c : n.children) collectByName(c, name, out);
        if (n.otherLeaf != null) collectByName(n.otherLeaf, name, out);
    }

    /** 对 key（按名字典序上三角，\u0001 分隔——名字不含控制字符）；编排层分簇建图同款使用。 */
    public static String pairKey(String a, String b) {
        return a.compareTo(b) < 0 ? a + "\u0001" + b : b + "\u0001" + a;
    }

    /** 文本截断（打分输入体量护栏）：超 max 以 … 收尾。 */
    private static String trunc(String s, int max) {
        String t = s == null ? "" : s.trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    /** 类目意图截断组配置热载应用；任一值变化即清查询缓存（截断口径变了旧报告不可信）并返回 true。
     *  实际生效还须 Prompts.catScopeCriterion 模板就位（未配置即禁用）。 */
    public boolean setQuestCatScope(boolean on, double gate, int maxDocs) {
        boolean changed = catScopeOn != on || questCatGate != gate || catScopeMaxDocs != maxDocs;
        catScopeOn = on;
        questCatGate = Math.min(1.0d, Math.max(0.0d, gate));
        catScopeMaxDocs = Math.max(1, maxDocs);
        if (changed) bustQuestCache();
        return changed;
    }

    /** 降维总开关读点（层满护栏用；dimReduce=false 时层满直接拒绝生长，不再尝试降维腾名额）。 */
    public boolean dimReduceOn() {
        return dimReduceOn;
    }

    /** 降维配置热置：只影响 add 侧降维编排，不触碰已缓存查询结果。 */
    public void setDimReduce(boolean on, double containGate, boolean dimCheck, int batch) {
        dimReduceOn = on;
        dimContainGate = Math.min(1.0d, Math.max(0.0d, containGate));
        dimCheckOn = dimCheck;
        dimReduceBatch = Math.max(1, batch);
    }

    /** 顺带收编热置：只影响 add 侧降维编排，不触碰已缓存查询结果。 */
    public void setDimSweep(boolean on) {
        dimSweepOn = on;
    }

    /** 相关度矩阵配置热置（DESIGN-dim-matrix-cluster §4.2/§5 v2）：打分开关/近邻上限
     *  保险丝（维度预筛窗口已废除——粒度差大不代表不相关）。分簇资格线（层内截尾均值）为统计量现算，
     *  不落配置。只影响 add 侧编排与打分钩子，不触碰已缓存查询结果。 */
    public void setDimMatrix(boolean on, int maxPairs) {
        dimMatrixOn = on;
        dimMatrixMaxPairs = Math.max(0, maxPairs);
    }

    /** 矩阵打分钩子开关（编排层 scoreNewBranch 前置检查，与 dimPairReady 叠加）。 */
    public boolean dimMatrixOn() { return dimMatrixOn; }
    
    /** 近邻上限保险丝 m（候选对超此值取维度最近的 m 个；0=不限——一次请求全量打包已拍板）。 */
    public int dimMatrixMaxPairs() { return dimMatrixMaxPairs; }

    /** 父维度验收开关（编排层跳过维度判定用；关=contain 全过即挂入）。 */
    public boolean dimCheckOn() { return dimCheckOn; }

    /** 抽父批次大小（编排层凑批用）：一次给决策模型几个待收拢分支抽公共上位父。 */
    public int dimReduceBatch() {
        return dimReduceBatch;
    }

    /** 顺带收编开关（编排层用）：抽父验收后全层扫一遍 contain，过线者并入新父。 */
    public boolean dimSweepOn() {
        return dimSweepOn;
    }

    /** 父⊇子包含验收门（编排层比较用）。 */
    public double dimContainGate() {
        return dimContainGate;
    }

    /** 降维验收能力就绪（reduce-contain 模板已配置）——编排层开工前检查，缺失直接中止降维。 */
    public boolean dimAcceptReady() {
        return prompts != null && prompts.reduceContainTemplate != null;
    }

    /** doc 原文截断：超过 docFilterMaxLen 取前缀加省略号（判据只求判定相关性， 防长文撑爆单批）。 */
    private String truncateForFilter(String content) {
        if (content == null) return "";
        String c = content.trim();
        return c.length() <= docFilterMaxLen ? c : c.substring(0, docFilterMaxLen) + "…";
    }

    private void descendQuestChoice(SemNode node, String query, LinkedHashSet<SemNode> matched,
                                    QuestReport rep, String rule, double pathProb) throws IOException {
        if (node.isLeaf()) {
            matched.add(node);
            rep.pathScore = pathProb;
            return;
        }
        final String effRule = node.ruleSearch != null ? node.ruleSearch : rule;   // 子树规则覆盖
        ChoicePick pick = askChoice(node, query, effRule, Task.SEARCH, rep.steps);
        if (pick == null) return;   // 选中兜底或低于采纳线：检索到此为止（不落兜底）
        descendQuestChoice(pick.node, query, matched, rep, effRule, pathProb * pick.prob);
    }

    private void descendQuest(SemNode node, String query, String rawQuery, LinkedHashSet<SemNode> matched,
                              QuestReport rep, List<Step> steps, String rule) throws IOException {
        if (node.isLeaf()) {
            matchLeaf(node, matched);
            return;
        }
        if (pathFallbackOn && node.otherLeaf != null && !node.otherLeaf.docs.isEmpty()) rep.pathFallbacks.add(node.otherLeaf);
        final Prompts ps = promptsOrThrow();
        final String effRule = node.ruleSearch != null ? node.ruleSearch : rule;   // 子树规则覆盖
        LinkedHashMap<String, NoulSpec> qs = new LinkedHashMap<String, NoulSpec>();
        // 每层每个子节点双题同请求：有关系判定（原下探判定）+ 完全包含判定（__cat.<名>）——
        // 「查询所寻找的内容是否强包含该子节点判据囊括的全部内容」。第一步（ROOT 层）就能触发：
        // 任一子节点 P(包含) ≥ questCatGate → 直接收编该子节点子树全量返回（关系低也拦不住），
        // 省掉下探一层的往返时延与后续判定/docFilter；P(包含) 低但关系过门 → 正常下探，行为与现状一致。
        boolean catProbe = rep.allowCategory && catScopeOn && ps.catScopeCriterion != null;
        // Keep category batches and deeper decisions unchanged. The zone query already names the subject.
        String wide = !catProbe && isZoneNode(node) && node.subject != null && node.children.size() >= 12
                ? wideSearchTemplate : null;
        for (SemNode c : node.children) {   // 兜底叶不参与检索
            // search 判据 = searchCriterion 模板包裹属性解释；no 判据对裸属性解释现场推导；
            // 题面判据动态拼主语（withSubject，§2.2），no 种子保持裸属性解释
            String criterion = wide != null && node.subject.equals(c.subject) && c.add != null
                    ? wide.replace("{name}", c.name).replace("{add}", c.add)
                    : ps.criterion(Task.SEARCH, rep.compactRoute && !isZoneNode(node)
                            && c.subject != null && subjectIndex.containsKey(c.subject)
                            ? c.add : withSubject(c.subject, c.add), c.name);
            qs.put(c.name, new NoulSpec(null, criterion,
                    c.add, ps.noulNoHan, ps.noulNoLatin));
            if (catProbe) {
                // cat 题面 {query} 用裸检索句（rawQuery）：分区下探的 query 带主语画像前缀，嵌进每道 cat 题
                // 会把画像全文 × 分支数重复计费（34 题请求 in 2万+ tok 的主因）；画像上下文只服务 quest 关系题
                qs.put(CAT_PREFIX + c.name, new NoulSpec(c.name, ps.catScopeCriterion(rawQuery, withSubject(c.subject, c.add)),
                        c.add, ps.noulNoHan, ps.noulNoLatin));
            }
        }
        NoulReply r = ask("search", node.name, query, effRule, qs, steps);
        // 完全包含优先：命中子节点直接收编（可多个，多标签语义），其余相关分支继续下探
        List<SemNode> catHits = new ArrayList<SemNode>();
        if (catProbe) {
            for (SemNode c : node.children) {
                Double cp = r.probs.get(CAT_PREFIX + c.name);
                if (cp != null && cp >= questCatGate) catHits.add(c);
            }
            verifyCategories(catHits, rawQuery, rep, steps, ps);
            for (SemNode hit : catHits) acceptCategory(hit, rawQuery, matched, rep);
        }
        List<SemNode> hits = new ArrayList<SemNode>();
        for (SemNode c : node.children) {
            Double p = r.probs.get(c.name);
            if (p != null && p >= questGate && !catHits.contains(c)) hits.add(c);
            else if (node == root && nearMargin > 0 && p != null && p >= questGate - nearMargin
                    && c.isLeaf() && !c.docs.isEmpty() && (rep.nearLeaf == null || p > rep.nearScore)) {
                rep.nearLeaf = c;
                rep.nearScore = p;
            }
        }
        if (rep.listFilter != null && listRouteTemplate != null && !isZoneNode(node)
                && MULTI_REQUEST.matcher(rawQuery).find()) {
            for (SemNode child : node.children) {
                Double score = r.probs.get(child.name);
                if (!child.isLeaf() && !catHits.contains(child) && score != null && score >= .2 && score < questGate)
                    rep.skippedGroups.add(child);
            }
        }
        node.rememberRoute(hits);
        // 只在跨出主语分区首层时切换一次。由原始查询重组，不截取画像或用户输入中的分隔符。
        final String nextQuery = subjectOn && !questRepeatSubjectProfile && node.subject != null && isZoneNode(node)
                ? subjectQuery(node.subject, null, ps.questQuery(rawQuery)) : query;
        if (hits.isEmpty()) {
            if (!catHits.isEmpty()) return;
            // 旧快照直接加载时可能还没有兜底叶，仍可在已命中的主语中补查。
            if (node.otherLeaf != null) matched.add(node.otherLeaf);
        } else if (hits.size() == 1) {
            descendQuest(hits.get(0), nextQuery, rawQuery, matched, rep, steps, effRule);   // 单命中零开销串行
        } else {
            // 同层多命中并发下探（递归扇出：每分支一线程，下层多命中再各自扇出）；Trace 会话归属靠
            // InheritableThreadLocal 随线程构造链式继承，工作线程里 record 的判定事件仍进当前会话。
            // 各分支独立收集 matched/steps（非线程安全），join 后按分支顺序合并（保序=原串行语义）；
            // LLM 往返秒级，线程开销可忽略；任一分支异常待全部 join 后冒泡（与串行同语义）
            long par0 = System.currentTimeMillis();
            final long[] branchMs = new long[hits.size()];
            List<LinkedHashSet<SemNode>> parts = new ArrayList<LinkedHashSet<SemNode>>();
            List<List<Step>> stepParts = new ArrayList<List<Step>>();
            List<FutureTask<Void>> fts = new ArrayList<FutureTask<Void>>();
            for (int i = 0; i < hits.size(); i++) {
                final SemNode c = hits.get(i);
                final int idx = i;
                final LinkedHashSet<SemNode> part = new LinkedHashSet<SemNode>();
                final List<Step> sp = new ArrayList<Step>();
                parts.add(part);
                stepParts.add(sp);
                FutureTask<Void> ft = new FutureTask<Void>(new Callable<Void>() {
                    public Void call() throws IOException {
                        long b0 = System.currentTimeMillis();
                        descendQuest(c, nextQuery, rawQuery, part, rep, sp, effRule);
                        branchMs[idx] = System.currentTimeMillis() - b0;   // 各槽位独立写无竞争；get() 后可见
                        return null;
                    }
                });
                fts.add(ft);
                Thread th = new Thread(ft, "quest-descend-" + c.name);
                th.setDaemon(true);
                th.start();
            }
            IOException err = null;
            for (FutureTask<Void> ft : fts) {
                try {
                    ft.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    if (err == null) err = new IOException("并发下探中断", e);
                } catch (ExecutionException e) {
                    if (err == null) err = e.getCause() instanceof IOException
                            ? (IOException) e.getCause() : new IOException(e.getCause());
                }
            }
            long parallelMs = System.currentTimeMillis() - par0, serialMs = 0;
            StringBuilder branchLine = new StringBuilder();
            for (int i = 0; i < hits.size(); i++) {
                matched.addAll(parts.get(i));   // 按分支顺序合并（保序）
                steps.addAll(stepParts.get(i));
                serialMs += branchMs[i];
                branchLine.append(i > 0 ? " · " : "").append(hits.get(i).name).append(' ').append(branchMs[i]).append("ms");
            }
            if (err != null) throw err;   // 分支异常冒泡（其余分支已 join 完）
            long savedMs = Math.max(0, serialMs - parallelMs);
            Map<String, Object> pd = new LinkedHashMap<String, Object>();
            pd.put("node", node.name);
            pd.put("branches", branchLine.toString());
            pd.put("serialMs", Long.valueOf(serialMs));
            pd.put("parallelMs", Long.valueOf(parallelMs));
            pd.put("savedMs", Long.valueOf(savedMs));
            Trace.record(traceTag, "act.quest-parallel", "并发下探 " + hits.size() + " 分支 @ " + node.name
                    + " · " + serialMs + "ms→" + parallelMs + "ms（省 " + savedMs + "ms）", pd, null, null, 0, 0, 0);
        }
    }

    private static String subjectQuery(String name, String profile, String queryText) {
        return "主语：" + name + (profile == null ? "" : "\n主语画像：" + profile) + "\n\n" + queryText;
    }

    private volatile String categoryVerifyTemplate, categorySampleTemplate;

    void configureCategoryVerify(String template) {
        configureCategoryVerify(template, null);
    }

    void configureCategoryVerify(String template, String sample) {
        if (!java.util.Objects.equals(categoryVerifyTemplate, template)
                || !java.util.Objects.equals(categorySampleTemplate, sample)) {
            categoryVerifyTemplate = template;
            categorySampleTemplate = sample;
            bustQuestCache();
        }
    }

    // At most three distinct witnesses per candidate, without enumerating a large subtree.
    private static void witnesses(SemNode node, Set<Doc> sample) {
        for (Doc doc : node.docs) {
            if (sample.size() >= 3) return;
            sample.add(doc);
        }
        for (SemNode child : node.children) {
            if (sample.size() >= 3) return;
            witnesses(child, sample);
        }
        if (node.otherLeaf != null && sample.size() < 3) witnesses(node.otherLeaf, sample);
    }

    private void verifyCategories(List<SemNode> proposed, String query, QuestReport rep,
                                  List<Step> steps, Prompts ps) {
        String template = categoryVerifyTemplate;
        String sampleTemplate = categorySampleTemplate;
        if (template == null || proposed.isEmpty()) return;
        LinkedHashMap<String,NoulSpec> questions = new LinkedHashMap<>();
        Map<SemNode,List<String>> keys = new LinkedHashMap<>();
        for (SemNode node : proposed) {
            String scope = isZoneNode(node) ? node.name + "的全部信息" : node.name + " " + withSubject(node.subject,node.add);
            List<String> ids = new ArrayList<>();
            keys.put(node, ids);
            String id = "scope." + node.name;
            ids.add(id);
            questions.put(id, new NoulSpec(null, template.replace("{scope}",scope).replace("{query}",query),
                    scope, ps.noulNoHan, ps.noulNoLatin));
            Set<Doc> sample = new LinkedHashSet<>();
            witnesses(node, sample);
            if (sampleTemplate != null || ps.docFilterCriterion != null) for (Doc doc : sample) {
                String text = truncateForFilter(doc.content);
                String key = "doc." + doc.id;
                ids.add(key);
                // 整枝直返只检查样本是否在查询范围内，单条无需回答整个问题。
                String question = sampleTemplate == null ? ps.docFilterCriterion(text)
                        : sampleTemplate.replace("{query}", query).replace("{yes}", text);
                questions.put(key, new NoulSpec(null, question, text, ps.noulNoHan, ps.noulNoLatin));
            }
        }
        try {
            NoulReply result = ask("cat-verify", "CAT_VERIFY", query, null, questions, steps);
            for (Map.Entry<SemNode,List<String>> entry : keys.entrySet()) {
                for (String key : entry.getValue()) {
                    Double score = result.probs.get(key);
                    if (score == null || !Double.isFinite(score) || score < 0 || score > 1) rep.categoryReviewFailed = true;
                    if (score == null || !(score >= (key.startsWith("scope.") ? questCatGate : .5) && score <= 1))
                        proposed.remove(entry.getKey());
                }
            }
        } catch (IOException | RuntimeException failure) {
            rep.categoryReviewFailed = true;
            proposed.clear();
        }
    }

    /** 旧快照可能把内容挂在分区本身，追加时又创建兜底叶。查询需同时保留这两处指针。 */
    private void matchLeaf(SemNode node, Set<SemNode> matched) {
        if (isZoneNode(node) && node.otherLeaf != null) {
            if (!node.docs.isEmpty()) matched.add(node);
            matched.add(node.otherLeaf);
        } else matched.add(node);
    }

    private void acceptCategory(SemNode node, String query, Set<SemNode> matched, QuestReport rep) {
        acceptCategory(Collections.singletonList(node), query, matched, rep);
    }

    private void acceptCategory(List<SemNode> roots, String query, Set<SemNode> matched, QuestReport rep) {
        LinkedHashSet<SemNode> leaves = new LinkedHashSet<SemNode>();
        for (SemNode n : roots) {
            if (n.isLeaf()) matchLeaf(n, leaves);
            else collectLeaves(n, leaves);
        }
        SemNode node = roots.get(0);
        matched.addAll(leaves);
        Set<String> ids = new LinkedHashSet<String>();
        for (SemNode leaf : leaves) for (Doc doc : leaf.docs) ids.add(doc.id);
        synchronized (rep) {
            rep.categoryDocIds.addAll(ids);
            rep.catScopeDocs = rep.categoryDocIds.size();
            rep.catScopeNode = (rep.catScopeNode == null ? "" : rep.catScopeNode + "、") + node.name;
        }
        Map<String,Object> detail = new LinkedHashMap<String,Object>();
        detail.put("node", node.name);
        detail.put("query", clip(query));
        detail.put("gate", isZoneNode(node) ? Math.max(.95, questCatGate) : questCatGate);
        detail.put("docs", ids.size());
        Trace.record(traceTag, "act.catscope", "类目直返 @ " + node.name + " · " + ids.size() + " 条",
                detail, null, null, 0, 0, 0);
    }

    // 扩大范围时也分批探测。意图只随第一批问一次，明确不属于类目检索后，后续批次只问相关性。
    private static final int SUBJECT_PROBE_BATCH = 32;
    private static final int ZONE_WORKERS = 16;

    private SubjectRouting.Plan probeSubjects(String query, String queryText, boolean compact,
                                              Mode mode, QuestReport rep, Prompts ps,
                                              Map<String,Double> probs, Set<String> direct) throws IOException {
        if (ps.questSubjectsTemplate == null || subjectIndex.isEmpty()) return null;
        SubjectRouting.Plan plan = null;
        Collection<SubjectNode> subjects = subjectIndex.values();
        SubjectRouting routing = subjectRouting;
        boolean named = false;
        if (routing.searchLimit > 0 && subjectIndex.size() > routing.searchLimit) {
            SubjectCandidates.Selection selection = subjectSelection(query, null, subjectImplicitTemplate != null);
            named = selection.mentionCount > 0;
            plan = routing.select(subjects, docIndex, selection, query,
                    mode, subjectRephraseLimit(), subjectHistoryGate, null);
        }
        List<SubjectNode> chosen = new ArrayList<>();
        for (SubjectNode s : subjects)
            if (plan == null || mode == Mode.ALL || plan.names.contains(s.name)) chosen.add(s);

        boolean category = catScopeOn && ps.catScopeCriterion != null;
        int batch = plan != null || mode != Mode.SEARCH ? SUBJECT_PROBE_BATCH : chosen.size();
        int questions = 0;
        for (int from = 0; from < chosen.size(); from += batch) {
            List<SubjectNode> candidates = chosen.subList(from, Math.min(chosen.size(), from + batch));
            LinkedHashMap<String, NoulSpec> qs = new LinkedHashMap<String, NoulSpec>();
            for (SubjectNode s : candidates) {
                String prof = compact ? s.name : (s.profile == null || s.profile.trim().isEmpty() ? subjectLiteralOf(s) : s.profile);
                if (plan != null && plan.excerpts.containsKey(s.name))
                    prof += "\n分区记忆摘录「" + plan.excerpts.get(s.name) + "」";
                qs.put(s.name, new NoulSpec(null, ps.questSubjects(s.name, subjectAliasTop5(s), prof, queryText),
                        prof, ps.noulNoHan, ps.noulNoLatin));
            }
            boolean probe = category && (from == 0 || rep.allowCategory);
            Map<String,String> scopeKeys = new LinkedHashMap<>();
            if (probe) for (SubjectNode s : candidates) {
                String scope = "主语「" + s.name + "」的全部信息，包括任何主题、属性和时期";
                String coverage = named && questSubjectScope != null
                        ? questSubjectScope.replace("{subject}", s.name).replace("{query}", query)
                        : ps.catScopeCriterion(query, scope);
                String key = CAT_PREFIX + s.name;
                while (qs.containsKey(key)) key += "_";
                scopeKeys.put(s.name, key);
                qs.put(key, new NoulSpec(null, coverage,
                        scope, ps.noulNoHan, ps.noulNoLatin));
            }
            String intentKey = "__scopeIntent";
            while (qs.containsKey(intentKey)) intentKey += "_";
            if (probe && from == 0) {
                String intent = named && questSubjectIntent != null ? questSubjectIntent.replace("{query}", query)
                        : "「" + query + "」是否要浏览某类全部记录？询问具体事实、属性值、最值或数量均否。";
                qs.put(intentKey, new NoulSpec(null, intent, intent, ps.noulNoHan, ps.noulNoLatin));
            }
            NoulReply r = ask("quest-subjects", "SUBJECTS", null, null, qs, rep.steps);
            questions += qs.size();
            // 保留可用的打分，但不能把上游漏答缓存成确定的空结果。
            for (String key : qs.keySet()) {
                Double value = r.probs.get(key);
                if (value == null || !(value >= 0 && value <= 1)) {
                    rep.subjectProbeIncomplete = true;
                    break;
                }
            }
            if (from == 0) {
                // Missing intent falls back to ordinary retrieval with document filtering.
                Double intentScore = r.probs.get(intentKey);
                rep.allowCategory = probe && intentScore != null && intentScore >= 0.5 && intentScore <= 1;
                if (listTemplate != null && rep.allowCategory && intentScore >= .8
                        && LIST_REQUEST.matcher(query).find() && !EXTREME_REQUEST.matcher(query).find()) {
                    rep.listFilter = listTemplate;
                }
            }
            for (SubjectNode candidate : candidates) {
                String name = candidate.name;
                Double cp = probe ? r.probs.get(scopeKeys.get(name)) : null;
                // A false positive here would expose the entire partition.
                if (rep.allowCategory && cp != null && cp >= Math.max(.95, questCatGate) && cp <= 1) direct.add(name);
                Double p = r.probs.get(name);
                if (p != null && !(p >= 0 && p <= 1)) p = null;
                if (p != null || direct.contains(name)) probs.put(name, p == null ? 0d : p);
            }
        }
        if (plan != null && mode != Mode.ALL) {
            rep.subjectRoute = plan.details();
            rep.subjectRoute.put("questions", questions);
            int withTies = chosen.size() + plan.skippedTies;
            if (plan.skippedTies > 0 && withTies < subjectIndex.size())
                rep.subjectRoute.put("tieQuestions", category ? withTies * 2 + 1 : withTies);
            if (mode == Mode.WITH_TIES) rep.subjectRoute.put("includeSubjectTies", true);
            rep.subjectRoute.put("fullQuestions", category ? subjectIndex.size() * 2 + 1 : subjectIndex.size());
        }
        return plan;
    }

    /**
     * 分区检索三段式：①候选主语的相关性与可选的类目题（题面已拼检索句，请求级 content 传 null），
     * P ≥ questSubjectGate 为命中；②命中主语各分区节点（不懒建，缺失跳过）并行下探，下探题面
     * 首层拼主语名和画像，深层按开关决定是否重复画像；③无主语节点存在则原句下探一次全查。
     * 探测题未配置/主语表空只跑无主语节点；分区节点无判据不可参与判据下行，绝不回退 descendQuest(root,…)。
     */
    private void questZoned(String query, String queryText, LinkedHashSet<SemNode> matched,
                            QuestReport rep, Mode mode) throws IOException {
        final Prompts ps = promptsOrThrow();
        // Omit the biography only when the single subject is explicitly named.
        boolean compact = compactNamedSubject && !questRepeatSubjectProfile && subjectIndex.size() == 1
                && query.contains(subjectIndex.keySet().iterator().next());
        Set<String> direct = new LinkedHashSet<String>();
        Map<String, Double> probs = new LinkedHashMap<String, Double>();
        SubjectRouting.Plan plan = probeSubjects(query, queryText, compact, mode, rep, ps, probs, direct);
        // 融合会保留原分区和叶 ID。相同正名可能对应多个分区，跨分区只问一次主语。
        Map<String,List<SemNode>> partitions = new LinkedHashMap<>();
        for (SemNode child : root.children) {
            if (child.add == null && child.subject != null && probs.containsKey(child.subject))
                partitions.computeIfAbsent(child.subject, k -> new ArrayList<>()).add(child);
        }
        direct.retainAll(partitions.keySet());
        if (!direct.isEmpty() && categoryVerifyTemplate != null) {
            List<SemNode> candidates = new ArrayList<>();
            for (String h : direct) candidates.addAll(partitions.get(h));
            verifyCategories(candidates, query, rep, rep.steps, ps);
            direct.removeIf(h -> !candidates.containsAll(partitions.get(h)));
        }
        List<String> hits = new ArrayList<String>();
        for (Map.Entry<String, Double> e : probs.entrySet()) {
            if (e.getValue().doubleValue() >= questSubjectGate || direct.contains(e.getKey())) hits.add(e.getKey());
        }
        Map<String, Object> td = new LinkedHashMap<String, Object>();
        td.put("query", clip(query));
        td.put("gate", Double.valueOf(questSubjectGate));
        td.put("repeatSubjectProfile", questRepeatSubjectProfile);
        // Preserve the profile for category queries and potential multi-part questions.
        rep.compactRoute = compact && !rep.allowCategory && !MULTI_REQUEST.matcher(query).find();
        td.put("compactNamedSubject", compact);
        td.put("compactRoute", rep.compactRoute);
        td.put("probs", probs);
        td.put("hits", hits);
        if (rep.subjectRoute != null) td.put("subjectRoute", rep.subjectRoute);
        if (rep.subjectProbeIncomplete) td.put("incomplete", true);
        if (plan != null && !plan.sources.isEmpty()) td.put("recordSources", plan.sources);
        if (mode == Mode.ALL) td.put("fullSubjects", true);
        String scope = rep.subjectRoute == null ? "" : " · 候选 " + rep.subjectRoute.get("candidates") + "/" + subjectIndex.size();
        Trace.record(traceTag, "act.quest-subjects", "quest 主语探测" + scope + " · 命中 " + hits
                + "（门控 " + questSubjectGate + "）", td, null, null, 0, 0, 0);
        // 下探清单：命中主语分区拼「主语名 + 主语画像」公共信息（画像缺失只写主语行）；无主语节点用原检索句
        List<SemNode> zones = new ArrayList<SemNode>();
        List<String> queries = new ArrayList<String>();
        for (String h : hits) {
            List<SemNode> branches = partitions.get(h);
            if (branches == null) continue;
            if (direct.contains(h)) {
                acceptCategory(branches, query, matched, rep);
                continue;
            }
            SubjectNode s = subjectIndex.get(h);
            if (s != null && pathFallbackOn && subjectFallbackLimit > 0) rep.subjectBranches.put(h, branches);
            String prof = s != null && s.profile != null && !s.profile.trim().isEmpty() ? s.profile : null;
            String q = subjectQuery(h, rep.compactRoute ? null : prof, queryText);
            zones.addAll(branches);
            queries.addAll(Collections.nCopies(branches.size(), q));
        }
        SemNode noZone = noSubjectZone(false);
        if (noZone != null && direct.isEmpty()) { zones.add(noZone); queries.add(queryText); }
        if (zones.isEmpty()) return;
        // 限制每次检索并发下探的分区数。每个分区独立收集结果，仍按原顺序合并。
        long par0 = System.currentTimeMillis();
        final long[] branchMs = new long[zones.size()];
        List<LinkedHashSet<SemNode>> parts = new ArrayList<LinkedHashSet<SemNode>>();
        List<List<Step>> stepParts = new ArrayList<List<Step>>();
        List<FutureTask<Void>> fts = new ArrayList<FutureTask<Void>>();
        for (int i = 0; i < zones.size(); i++) {
            final SemNode z = zones.get(i);
            final int idx = i;
            final String q = queries.get(i);
            final LinkedHashSet<SemNode> part = new LinkedHashSet<SemNode>();
            final List<Step> sp = new ArrayList<Step>();
            parts.add(part);
            stepParts.add(sp);
            FutureTask<Void> ft = new FutureTask<Void>(new Callable<Void>() {
                public Void call() throws IOException {
                    long b0 = System.currentTimeMillis();
                    descendQuest(z, q, query, part, rep, sp, ruleSearch);
                    branchMs[idx] = System.currentTimeMillis() - b0;   // 各槽位独立写无竞争；get() 后可见
                    return null;
                }
            });
            fts.add(ft);
        }
        // 每次检索单独创建，保证工作线程继承当前 Trace，避免跨请求串流。
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(ZONE_WORKERS, zones.size()), task -> {
            Thread thread = new Thread(task, "quest-zone");
            thread.setDaemon(true);
            return thread;
        });
        try {
            for (FutureTask<Void> ft : fts) pool.execute(ft);
        } finally {
            pool.shutdown();
        }
        IOException err = null;
        for (FutureTask<Void> ft : fts) {
            try {
                ft.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (err == null) err = new IOException("分区下探中断", e);
            } catch (ExecutionException e) {
                if (err == null) err = e.getCause() instanceof IOException
                        ? (IOException) e.getCause() : new IOException(e.getCause());
            }
        }
        long parallelMs = System.currentTimeMillis() - par0, serialMs = 0;
        StringBuilder branchLine = new StringBuilder();
        for (int i = 0; i < zones.size(); i++) {
            matched.addAll(parts.get(i));   // 按分区顺序合并（保序）
            rep.steps.addAll(stepParts.get(i));
            serialMs += branchMs[i];
            branchLine.append(i > 0 ? " · " : "").append(zones.get(i).name).append(' ').append(branchMs[i]).append("ms");
        }
        if (err != null) throw err;   // 分支异常冒泡（其余分支已 join 完）
        long savedMs = Math.max(0, serialMs - parallelMs);
        Map<String, Object> pd = new LinkedHashMap<String, Object>();
        pd.put("branches", branchLine.toString());
        pd.put("serialMs", Long.valueOf(serialMs));
        pd.put("parallelMs", Long.valueOf(parallelMs));
        pd.put("savedMs", Long.valueOf(savedMs));
        Trace.record(traceTag, "act.quest-zones", "分区并行下探 " + zones.size() + " 分支 · "
                + serialMs + "ms→" + parallelMs + "ms（省 " + savedMs + "ms）", pd, null, null, 0, 0, 0);
    }

    /** 缓存未命中后的慢路结果入池；超容量按「命中次数最少优先、同次数最久未用优先」淘汰。 */
    private void cachePut(String query, QuestReport rep) {
        if (questCache.containsKey(query)) return;   // 变更清空后同查询重建，不会走到
        questCache.put(query, rep);
        questCacheHits.put(query, 1);
        while (questCache.size() > questCacheCap) cacheEvict();
    }

    /** 淘汰一个条目：命中次数最少者出局；同次数取最久未用（accessOrder 迭代序最前）。 */
    private void cacheEvict() {
        String victim = null;
        int min = Integer.MAX_VALUE;
        for (String k : questCache.keySet()) {
            int h = questCacheHits.get(k);
            if (h < min) {
                min = h;
                victim = k;
            }
        }
        if (victim != null) {
            questCache.remove(victim);
            questCacheHits.remove(victim);
        }
    }

    /** 任何表变更（add / 增长 / 修改 / 删除 / 双门控调整 / 延伸落位）后缓存结果不再可信，整池清空。 */
    private long placementRevision;
    long placementRevision() { return placementRevision; }

    public void bustQuestCache() {
        placementRevision++;
        if (!questCache.isEmpty()) {
            questCache.clear();
            questCacheHits.clear();
        }
    }

    /** doc 过滤组配置热载应用；任一值变化即清查询缓存（过滤口径变了旧报告不可信）并返回 true。实际过滤还须 Prompts.docFilterCriterion 就位。 */
    public boolean setDocFilter(boolean on, int batch, double gate, int maxLen, int maxDocs) {
        boolean changed = docFilterOn != on || docFilterBatch != batch || docFilterGate != gate
                || docFilterMaxLen != maxLen || docFilterMaxDocs != maxDocs;
        docFilterOn = on;
        docFilterBatch = Math.max(1, batch);
        docFilterGate = Math.min(1.0d, Math.max(0.0d, gate));
        docFilterMaxLen = Math.max(1, maxLen);
        docFilterMaxDocs = Math.max(1, maxDocs);
        if (changed) bustQuestCache();
        return changed;
    }

    /** doc 过滤采纳线（viz 轨迹详情标 kept 用；过滤执行时判定口径与 quest 排序一致）。 */
    public double docFilterGate() {
        return docFilterGate;
    }

    /** 当前缓存容量上限（0=关闭）。 */
    public int questCacheCap() {
        return questCacheCap;
    }

    /** 设置查询缓存容量（热载调用）：0=关闭并清空；缩容时立即按 LFU 淘汰到新上限。 */
    public void setQuestCacheCap(int n) {
        this.questCacheCap = Math.max(0, n);
        while (questCache.size() > questCacheCap) cacheEvict();
    }

    // ── 公共 ────────────────────────────────────────────────────────

    /**
     * 热载置换树级默认规则（prompt.rule.*）：仅当当前规则仍等于 old 文本时替换——按旧配置自定义过的树不动，
     * 节点级 ruleAdd/ruleSearch 覆盖不受影响。发生置换即清查询缓存（规则变了旧报告不可信）。返回是否置换。
     */
    public boolean swapDefaultRules(String oldAdd, String newAdd, String oldSearch, String newSearch) {
        boolean changed = false;
        if (oldAdd != null && newAdd != null && !oldAdd.equals(newAdd) && oldAdd.equals(ruleAdd)) {
            this.ruleAdd = newAdd;
            changed = true;
        }
        if (oldSearch != null && newSearch != null && !oldSearch.equals(newSearch) && oldSearch.equals(ruleSearch)) {
            this.ruleSearch = newSearch;
            changed = true;
        }
        if (changed) bustQuestCache();
        return changed;
    }

    /** 当前树级 add 规则文本（可视化/调试读取用）。 */
    public String ruleAdd() {
        return ruleAdd;
    }

    /** 当前树级 search 规则文本（可视化/调试读取用）。 */
    public String ruleSearch() {
        return ruleSearch;
    }

    /** 运行时调整落位门控（0 < addGate ≤ 1），只影响其后的 add / grow 判定，不重排已落位数据。 */
    public void setAddGate(double g) {
        if (!(g > 0 && g <= 1)) throw new IllegalArgumentException("落位门控须在 (0, 1] 区间: " + g);
        this.addGate = g;
        bustQuestCache();   // 门变了，缓存结果与重跑慢路不再一致
    }

    /** 当前落位门控值（热载线程读取比对用）。 */
    public double addGate() {
        return addGate;
    }

    /** 运行时调整检索门控（0 < questGate ≤ 1），只影响其后的 quest 判定。 */
    public void setQuestGate(double g) {
        if (!(g > 0 && g <= 1)) throw new IllegalArgumentException("检索门控须在 (0, 1] 区间: " + g);
        this.questGate = g;
        bustQuestCache();
    }

    /** 当前检索门控值。 */
    public double questGate() {
        return questGate;
    }

    /** 运行时调整 choice 采纳线（0 < choiceGate ≤ 1），只影响其后的判定。 */
    public void setChoiceGate(double g) {
        if (!(g > 0 && g <= 1)) throw new IllegalArgumentException("采纳线须在 (0, 1] 区间: " + g);
        this.choiceGate = g;
        bustQuestCache();
    }

    /** 当前 choice 采纳线。 */
    public double choiceGate() {
        return choiceGate;
    }

    /** 树分支模式：noul（多选多落）/ choice（单选单走）。创建时定死。 */
    public boolean choiceMode() {
        return choiceMode;
    }

    /** 按叶名取 Doc 列表（只读视图）。 */
    public int docCount() {
        return docIndex.size();
    }

    /** 累计账单行：请求数 / tokens / 费用 / 判定耗时合计。 */
    public String statsLine() {
        String cost = totalCost > 0
                ? String.format("$%.5f (上游计费)", totalCost)
                : "未计费";
        return String.format("判定 %d 次请求 · tokens in %,d / out %,d · 费用 %s · 判定耗时合计 %,d ms",
                requests, totalIn, totalOut, cost, totalLatency);
    }

    // ── 持久化与可视化 API ──────────────────────────────────────────

    /** 把已持久化的落位结果挂回树（不调模型；seq/subjects 随表文件回放）。
     *  定位顺序：引用先按节点 id 精确查找（新快照 leafIds），未命中回退按叶名 resolveLeaf（旧快照，
     *  同名叶历史歧义保留现状）——挂载成功后一律升级为 id 存储，下次落盘起持久化指针不再有歧义。 */
    public void attachPersisted(String docId, String content, long seq, List<String> subjects,
                                List<String> leafRefs) {
        Doc doc = new Doc(docId, content, seq);
        if (subjects != null && !subjects.isEmpty()) doc.subjects = new ArrayList<String>(subjects);
        if (seq >= docSeq) docSeq = seq + 1;   // 回放校准游标：新 doc 从最大 seq+1 起自增
        for (String ref : leafRefs) {
            SemNode n = findById(root, ref);
            if (n == null || !n.isLeaf()) n = resolveLeaf(ref);   // 旧快照叶名回退（X_OTHER 懒创建同旧行为）
            if (n != null) {
                if (subjects != null && !subjects.isEmpty()
                        && (n.subject == null || n.subject.trim().isEmpty()))
                    n.subject = subjects.get(0).trim();   // 归属指针随 doc 回放重建（grown 判据指针先回放，null 才写=判据登记优先）
                if (doc.leaves.add(n.id)) n.docs.add(doc);   // 同一旧快照可能同时存在名字和 id
            }
        }
        docIndex.put(docId, doc);
    }

    /** 旧快照可能只在文档中保留了已失效的兜底 id。只允许回退到唯一同名的兜底。 */
    String recoverOtherRef(String ref, String label) {
        if (!label.endsWith(OTHER_SUFFIX) || nodeById(ref) != null) return ref;
        List<SemNode> matches = new ArrayList<>();
        collectOtherByName(root, label, matches);
        return matches.size() == 1 ? matches.get(0).id : ref;
    }

    private static void collectOtherByName(SemNode n, String label, List<SemNode> matches) {
        if (n.otherLeaf != null && label.equals(n.otherLeaf.name)) matches.add(n.otherLeaf);
        for (SemNode child : n.children) collectOtherByName(child, label, matches);
    }

    /** 为所有内部节点预创建兜底叶（持久化载入后 find 可达；幂等）。 */
    public void ensureOtherLeaves() {
        ensureOthers(root);
        reorderRootZones();   // 旧表快照根层顺序可能不规范（无主语节点夹在主语分区中间）：载入后统一归位
    }

    /** 落位正文快照（持久化用）：[{id, content, seq, subjects?, leaves, leafIds}]——
     *  leaves=落位叶名（人读；同名叶此处有歧义），leafIds=落位叶节点 id（回放真源，同名无歧义）。 */
    public List<Object> docsSnapshot() {
        List<Object> out = new ArrayList<Object>();
        Map<String, String> idNames = new LinkedHashMap<String, String>();
        collectIdNames(root, idNames);
        for (Doc d : docIndex.values()) {
            LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", d.id);
            m.put("content", d.content);
            m.put("seq", Long.valueOf(d.seq));
            if (d.subjects != null) m.put("subjects", new ArrayList<String>(d.subjects));
            List<String> names = new ArrayList<String>();
            for (String nid : d.leaves) {
                String nm = idNames.get(nid);
                names.add(nm == null ? nid : nm);   // 悬空 id 反查不到名时原样透出（回放侧同样不命中，悬空自愈处理）
            }
            m.put("leaves", names);
            m.put("leafIds", new ArrayList<String>(d.leaves));
            out.add(m);
        }
        return out;
    }

    // ── 主语系统（DESIGN-subject-node.zh-CN.md）──────────────────────────

    /** doc seq 自增（时间维度索引；画像增量按 seq 区间取）。add 在表锁内调用，synchronized 兜底 Demo 直调。 */
    synchronized long nextDocSeq() {
        return ++docSeq;
    }

    /** 主语判据拼装（§2.2）：subject 非 null 时判据为多行字段式「主语：S⏎判据 A」——主语行与判据行分行
     *  呈现（单行拼接时「节点判据:主语：… 判据 …」嵌套难读），判据文本本身不带主语（add 存纯语义描述句），
     *  主语由节点 subject 指针承载、判定组装时动态拼入；subject=null 原样返回（过渡兼容：旧判据含
     *  「关于〈主体〉…」句式文本）。所有用到判据组装判定题面的位置统一走此函数。 */
    public static String withSubject(String subject, String add) {
        if (subject == null || subject.trim().isEmpty() || add == null) return add;
        return "主语：" + subject.trim() + "\n判据 " + add;
    }

    /** 按正名取主语（null=不在表中）。 */
    public SubjectNode subjectOf(String name) {
        return name == null ? null : subjectIndex.get(name);
    }

    /** 只返回指代唯一的对象。查已确定的正名请用 subjectOf。 */
    public SubjectNode subjectByAlias(String text) {
        List<SubjectNode> owners = aliasOwners(text);
        return owners.size() == 1 ? owners.get(0) : null;
    }

    private List<SubjectNode> aliasOwners(String text) {
        List<SubjectNode> owners = new ArrayList<>();
        if (text == null || text.isEmpty()) return owners;
        for (SubjectNode s : subjectIndex.values()) {
            if (text.equalsIgnoreCase(s.name)) {
                owners.add(s);
                continue;
            }
            for (SubjectNode.Alias a : s.aliases) {
                if (text.equalsIgnoreCase(a.text)) {
                    owners.add(s);
                    break;
                }
            }
        }
        return owners;
    }

    /** 生长不能用全称、别名或原线索绕过本条记录的消歧和复核。 */
    String growthSubject(String literal, SubjectAssign assign) {
        if (literal == null || literal.trim().isEmpty()) return null;
        String term = literal.trim();
        List<SubjectNode> owners = aliasOwners(term);
        if (owners.size() > 1) return null;
        if (assign == null) return literal;
        if (assign.rephraseSources.containsKey(term.toLowerCase(java.util.Locale.ROOT))) return null;
        if (!owners.isEmpty()) {
            String name = owners.get(0).name;
            if (!assign.hits.contains(name) && (assign.disambiguated.contains(name) || assign.rephraseSource(name) != null
                    || assign.sharedScores.containsKey(name) || assign.implicitRejected.contains(name))) return null;
        } else {
            for (Map.Entry<String, Set<String>> entry : assign.profileClues.entrySet()) {
                if (!assign.sharedScores.containsKey(entry.getKey()) && !assign.implicitRejected.contains(entry.getKey())) continue;
                for (String clue : entry.getValue()) if (term.equalsIgnoreCase(clue)) return null;
            }
        }
        return literal;
    }

    /** 主语表快照（持久化/回退快照用）。历史核验只存证据指针，不复制正文。 */
    public List<Object> subjectsSnapshot() {
        List<Object> out = new ArrayList<Object>();
        for (SubjectNode s : subjectIndex.values()) {
            LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("name", s.name);
            if (s.profile != null) m.put("profile", s.profile);
            if (!s.rephrases.isEmpty()) m.put("rephrases", s.rephrases);
            if (!s.history.isEmpty()) {
                List<Object> checks = new ArrayList<>();
                for (SubjectHistory h : s.history.values()) checks.add(h.view());
                m.put("history", checks);
            }
            m.put("lastProfileSeq", Long.valueOf(s.lastProfileSeq));
            s.window.snapshot(m, s.lastProfileSeq, docIndex);
            List<Object> al = new ArrayList<Object>();
            for (SubjectNode.Alias a : s.aliases) {
                LinkedHashMap<String, Object> am = new LinkedHashMap<String, Object>();
                am.put("text", a.text);
                am.put("count", Integer.valueOf(a.count));
                al.add(am);
            }
            m.put("aliases", al);
            m.put("docs", new ArrayList<String>(s.docIds));
            out.add(m);
        }
        return out;
    }

    /** 主语表灌回（载表/回退恢复；替换式）。 */
    public void loadSubjects(List<Map<String, Object>> arr) {
        if (!questCache.isEmpty()) bustQuestCache();
        subjectIndex.clear();
        if (arr == null) return;
        for (Map<String, Object> m : arr) {
            String name = String.valueOf(m.get("name"));
            SubjectNode s = new SubjectNode(name,
                    m.get("profile") instanceof String ? (String) m.get("profile") : null);
            if (m.get("lastProfileSeq") instanceof Number)
                s.lastProfileSeq = ((Number) m.get("lastProfileSeq")).longValue();
            if (m.get("aliases") instanceof List) {
                for (Object o : (List<?>) m.get("aliases")) {
                    if (!(o instanceof Map)) continue;
                    Map<?, ?> am = (Map<?, ?>) o;
                    int c = am.get("count") instanceof Number ? ((Number) am.get("count")).intValue() : 1;
                    s.aliases.add(new SubjectNode.Alias(String.valueOf(am.get("text")), c));
                }
            }
            s.replaceProfile(s.profile, m.get("rephrases"), SubjectProfile.MAX_REPHRASES);
            if (m.get("docs") instanceof List) {
                for (Object o : (List<?>) m.get("docs")) s.docIds.add(String.valueOf(o));
            }
            s.window.restore(m.get("profileCarry"));
            subjectIndex.put(name, s);
        }
        if (!docIndex.isEmpty()) restoreSubjectHistory(arr);
    }

    /** 服务载表先建主语再挂文档，等两端都在后才校验证据。 */
    void restoreSubjectHistory(Object subjects) {
        if (!(subjects instanceof List)) return;
        for (Object item : (List<?>) subjects) {
            if (!(item instanceof Map)) continue;
            Map<?, ?> row = (Map<?, ?>) item;
            SubjectNode s = subjectIndex.get(row.get("name"));
            if (s != null) SubjectHistory.restore(s, row.get("history"), docIndex);
        }
    }

    /** 主语相关度矩阵序列化（持久化/回退快照用）：{name:{name:P}}。 */
    public String subjectMatrixJson() {
        return Json.write(subjectMatrix);
    }

    /** 主语相关度矩阵灌回（载表/回退恢复；坏损抛回调用方）。 */
    public void loadSubjectMatrixJson(String json) {
        Map<String, Object> m = Json.parseObject(json);
        subjectMatrix.clear();
        for (Map.Entry<String, Object> row : m.entrySet()) {
            if (!(row.getValue() instanceof Map)) continue;
            String a = row.getKey();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) row.getValue()).entrySet()) {
                if (!(entry.getValue() instanceof Number)) continue;
                String b = String.valueOf(entry.getKey());
                double score = ((Number) entry.getValue()).doubleValue();
                if (a.equals(b) || !(score >= 0 && score <= 1)) continue;
                // 旧快照可能只有一个方向，按双向恢复，否则画像变更时会遗留反向旧分数。
                subjectMatrix.computeIfAbsent(a, k -> new LinkedHashMap<>()).put(b, score);
                subjectMatrix.computeIfAbsent(b, k -> new LinkedHashMap<>()).put(a, score);
            }
        }
    }

    /** 主语画像读取（编排层组装画像增量/融合画像输入；name 不存在返回 null）。 */
    public String subjectProfileOf(String name) {
        SubjectNode s = subjectIndex.get(name);
        return s == null ? null : s.profile;
    }

    /** 归属命中落位叶补 subject 指针：同名叶按名先序会补错对象，编排层一律走对象版。 */
    public void attachSubjectLeaf(String leafName, List<String> subjects) {
        attachSubjectLeaf(resolveLeaf(leafName), subjects);
    }

    /** 对象版补指针（viz 紫标随落位体现）：节点已有指针不覆盖（判据登记优先）；多主语命中取首名。 */
    public void attachSubjectLeaf(SemNode n, List<String> subjects) {
        if (subjects == null || subjects.isEmpty() || n == null) return;
        if (n.subject == null || n.subject.trim().isEmpty()) n.subject = subjects.get(0).trim();
    }

    /** 按落位叶 id 批量补指针（防御路径：AddReport 缺失时用 doc.leaves 里的节点 id 反查叶对象，
     *  同名叶按名先序会补错对象）。未知 id 静默跳过（对象版自带 null 防御）。 */
    public void attachSubjectLeafIds(String docId, List<String> subjects) {
        Doc d = docIndex.get(docId);
        if (d == null) return;
        for (String nid : d.leaves) attachSubjectLeaf(findById(root, nid), subjects);
    }

    /** 在归属提交后登记文档，文档与主语指针即刻可用，只有画像生成可以延后。 */
    public void attachSubjectDocs(String docId, List<String> hits) {
        Doc doc = docIndex.get(docId);
        if (doc == null || hits == null) return;
        for (String name : hits) {
            SubjectNode s = subjectIndex.get(name);
            if (s != null) s.window.attach(s, doc, docIndex);
        }
    }

    /** 基础步长。共同事件和明确变更在此基础上调整，均不另发分类请求。 */
    public int subjectProfileStep(int stock) {
        int step = stock <= 10 ? 1 : stock <= 12 ? 2 : stock <= 16 ? 4
                : stock <= 24 ? 8 : stock <= 40 ? 16 : Integer.MAX_VALUE;
        return Math.min(Math.max(1, subjectProfileBatch), step);
    }

    void configureProfileUpdates(boolean adaptive, int sharedBatch, int maxPeers) {
        adaptiveProfiles = adaptive;
        subjectSharedBatch = Math.max(1, sharedBatch);
        subjectSimMaxPeers = Math.max(0, maxPeers);
    }

    void setSubjectRelatedTemplate(String template) {
        if (subjectRelatedTemplate != null && !java.util.Objects.equals(subjectRelatedTemplate, template))
            subjectMatrix.clear();
        subjectRelatedTemplate = template;
    }

    boolean adaptiveProfiles() { return adaptiveProfiles; }

    private int profileStep(SubjectNode s) {
        s.window.ensure(s, docIndex);
        int step = subjectProfileStep(s.docIds.size());
        if (!adaptiveProfiles) return step;
        if (s.window.retryAt() > 0) return s.window.retryAt();
        if (s.profile == null || s.profile.trim().isEmpty() || s.window.urgent()) return 1;
        int shared = Math.min(subjectSharedBatch, subjectProfileBatch);
        return step < shared && s.window.sharedOnly(docIndex) ? shared : step;
    }

    String profileReason(SubjectNode s) {
        if (adaptiveProfiles && s.window.retryAt() > 0) return "失败重试";
        if (s.profile == null || s.profile.trim().isEmpty()) return "首抽";
        if (adaptiveProfiles && s.window.urgent()) return "变更优先";
        if (profileStep(s) > subjectProfileStep(s.docIds.size())) return "共同事件";
        return "常规增量";
    }

    void subjectProfileFailed(SubjectNode s) {
        if (adaptiveProfiles) s.window.failed(Math.max(1, subjectProfileBatch));
    }

    public boolean subjectProfileDue(String name) {
        SubjectNode s = subjectIndex.get(name);
        return s != null && profileStep(s) <= s.window.size();
    }

    List<Doc> subjectProfileBatch(String name) {
        SubjectNode s = subjectIndex.get(name);
        if (s == null) return Collections.emptyList();
        s.window.ensure(s, docIndex);
        return s.window.batch(docIndex, Math.max(1, subjectProfileBatch));
    }

    public List<String> pendingSubjectDocs(String name) {
        SubjectNode s = subjectIndex.get(name);
        if (s == null) return Collections.emptyList();
        s.window.ensure(s, docIndex);
        List<String> out = new ArrayList<>();
        for (Doc d : s.window.batch(docIndex, Integer.MAX_VALUE)) out.add(d.content);
        return out;
    }

    /** 兼容直接调用，默认确认整个待处理窗口。服务端生成只确认本次送出的那一批。 */
    public void applySubjectProfile(String name, String profile) {
        applySubjectProfile(name, profile, Collections.emptyMap());
    }

    void applySubjectProfile(String name, String profile, Map<String, String> terms) {
        SubjectNode s = subjectIndex.get(name);
        if (s == null) return;
        s.window.ensure(s, docIndex);
        if (!java.util.Objects.equals(s.profile, profile)) discardSubjectScores(name);
        applySubjectProfile(s, profile, terms, s.window.batch(docIndex, Integer.MAX_VALUE));
    }

    void applySubjectProfile(SubjectNode s, String profile, Map<String, String> terms, List<Doc> sent) {
        if (!java.util.Objects.equals(s.profile, profile) || !java.util.Objects.equals(s.rephrases, terms))
            bustQuestCache();
        s.replaceProfile(profile, terms, subjectRephraseLimit());
        consumeSubjectBatch(s, sent);
    }

    void consumeSubjectBatch(SubjectNode s, List<Doc> sent) {
        s.window.consume(s, docIndex, sent);
    }

    /** 画像变化后，旧分数不可再参与融合。新请求失败时也不能恢复失效的边。 */
    private Map<String, Double> discardSubjectScores(String name) {
        Map<String, Double> old = subjectMatrix.remove(name);
        if (old == null) return Collections.emptyMap();
        for (String peer : old.keySet()) {
            Map<String, Double> reverse = subjectMatrix.get(peer);
            if (reverse != null) reverse.remove(name);
        }
        return old;
    }

    /** 小表全比，大表仅送候选。只使用决策模型实际返回的分数建立双向边。 */
    public List<String> subjectSimScan(String name) throws IOException {
        return subjectSimScan(name, new LinkedHashMap<>());
    }

    List<String> subjectSimScan(String name, Map<String, Object> historyCheck) throws IOException {
        return subjectSimScan(name, historyCheck, false, new LinkedHashMap<>());
    }

    List<String> subjectSimScan(String name, Map<String, Object> historyCheck, boolean reuse,
                                Map<String, Object> detail) throws IOException {
        List<String> out = new ArrayList<>();
        Map<String, Double> previous = reuse ? subjectMatrix.getOrDefault(name, Collections.emptyMap())
                : discardSubjectScores(name);
        if (subjectIndex.size() < 2 || prompts == null || prompts.subjectSimTemplate == null) return out;
        SubjectNode a = subjectIndex.get(name);
        if (a == null || a.profile == null || a.profile.trim().isEmpty()) return out;
        final Prompts ps = promptsOrThrow();
        LinkedHashMap<String, NoulSpec> qs = new LinkedHashMap<>();
        int limit = subjectSimMaxPeers;
        String related = adaptiveProfiles ? subjectRelatedTemplate : null;
        List<String> cross = new ArrayList<>();
        for (SubjectNode b : SubjectPeers.select(a, subjectIndex.values(), previous, limit, subjectSimGate,
                reuse, subjectRephraseLimit(), subjectHistoryGate)) {
            String question;
            if (related != null && SubjectPeers.crossMention(a, b)) {
                cross.add(b.name);
                question = related.replace("{subjectA}", a.name).replace("{subjectB}", b.name)
                        .replace("{profileA}", a.profile).replace("{profileB}", b.profile);
            } else question = ps.subjectSim(a.profile, b.profile);
            qs.put(b.name, new NoulSpec(null, question, a.profile, ps.noulNoHan, ps.noulNoLatin));
        }
        if (!cross.isEmpty()) detail.put("crossMentions", cross);
        detail.put("compared", qs.size());
        detail.put("limit", limit);
        detail.put("unchanged", reuse);
        if (qs.isEmpty() && previous.isEmpty()) return out;
        // 历史措辞独立于画像变化。已有比对分时可以只核验新证据，核验分不进入矩阵。
        double gate = subjectHistoryGate;
        String template = subjectHistoryTemplate;
        SubjectHistory check = template == null ? null : SubjectHistory.propose(a, subjectIndex.values(),
                docIndex, subjectRephraseLimit(), gate);
        String key = "__history";
        if (check != null) {
            while (subjectIndex.containsKey(key)) key += "_";
            qs.put(key, new NoulSpec(null, check.question(template, name, docIndex), check.term,
                    ps.noulNoHan, ps.noulNoLatin));
        }
        if (qs.isEmpty()) return out;
        NoulReply r = ask("subject-sim", "SUBJECTS", name, null, qs, new ArrayList<Step>());
        if (check != null) {
            qs.remove(key);
            check.remember(a, r.probs.get(key), gate);
            SubjectHistory result = a.history.get(check.term);
            if (result != null && result.score >= gate && !questCache.isEmpty()) bustQuestCache();
            historyCheck.putAll((result == null ? check : result).view());
            historyCheck.put("gate", gate);
            historyCheck.put("accepted", result != null && result.score >= gate);
        }
        Map<String, Double> row = subjectMatrix.get(name);
        if (row == null) {
            row = new LinkedHashMap<String, Double>();
            subjectMatrix.put(name, row);
        }
        for (String other : qs.keySet()) {
            Double p = r.probs.get(other);
            if (p == null || !(p >= 0 && p <= 1)) continue;
            row.put(other, p);
            Map<String, Double> rev = subjectMatrix.get(other);
            if (rev == null) {
                rev = new LinkedHashMap<String, Double>();
                subjectMatrix.put(other, rev);
            }
            rev.put(name, p);
            if (p.doubleValue() >= subjectSimGate) out.add(other);
        }
        return out;
    }

    /** 连通分量展开（§6 融合触发）：从种子闭包出矩阵中 ≥ subjectSimGate 的完整连通分量（对称 BFS 不动点）——
     *  间接撞线成员（A-B、B-C 撞而 A-C 未撞）一并入组。 */
    public List<String> subjectExpandComponent(List<String> seed) {
        LinkedHashSet<String> comp = new LinkedHashSet<String>(seed);
        boolean grown = true;
        while (grown) {
            grown = false;
            for (String n : new ArrayList<String>(comp)) {
                Map<String, Double> row = subjectMatrix.get(n);
                if (row == null) continue;
                for (Map.Entry<String, Double> e : row.entrySet()) {
                    if (e.getValue() != null && e.getValue().doubleValue() >= subjectSimGate && comp.add(e.getKey())) grown = true;
                }
            }
        }
        return new ArrayList<String>(comp);
    }

    /**
     * 主语融合（§6 六步）：①正名=组内别名合集 count 最大者（平局字典序；可能是某成员别名而非正名，
     * 承载节点随之改名）；②别名合并计数降序重建；③画像=融合画像（编排层生成后传入，生成失败不进本方法）；
     * ④合并文档与待更新指针；⑤判据节点 subject 批量迁移；⑥按画像更新策略清理矩阵。
     * 返回报告 {keep, merged, movedDocs, movedNodes}。
     */
    public Map<String, Object> mergeSubjects(List<String> group, String profile) {
        return mergeSubjects(group, profile, Collections.emptyMap());
    }

    Map<String, Object> mergeSubjects(List<String> group, String profile, Map<String, String> terms) {
        Map<String, Object> rep = new LinkedHashMap<String, Object>();
        List<SubjectNode> ns = new ArrayList<SubjectNode>();
        for (String g : group) {
            SubjectNode s = subjectIndex.get(g);
            if (s != null) ns.add(s);
        }
        if (ns.isEmpty()) {
            rep.put("keep", "");
            rep.put("merged", new ArrayList<String>());
            rep.put("movedDocs", 0);
            rep.put("movedNodes", 0);
            return rep;
        }
        // ① 正名：别名合集 count 最大（计数累加）
        LinkedHashMap<String, Integer> counts = new LinkedHashMap<String, Integer>();
        for (SubjectNode s : ns) {
            for (SubjectNode.Alias al : s.aliases) {
                Integer c = counts.get(al.text);
                counts.put(al.text, (c == null ? 0 : c.intValue()) + al.count);
            }
        }
        String keep = ns.get(0).name;
        int best = -1;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            // 共享称谓也可能是组外对象的正名，不能用它覆盖未参与融合的主语。
            SubjectNode owner = subjectIndex.get(e.getKey());
            if (owner != null && !ns.contains(owner)) continue;
            if (e.getValue() > best || (e.getValue() == best && e.getKey().compareTo(keep) < 0)) {
                best = e.getValue().intValue();
                keep = e.getKey();
            }
        }
        SubjectNode keepNode = null;
        for (SubjectNode s : ns) if (s.name.equals(keep)) { keepNode = s; break; }
        if (keepNode == null) keepNode = ns.get(0);   // 正名是某成员的别名而非正名：首成员改名承载
        List<String> mergedNames = new ArrayList<String>();
        String keepOldName = keepNode.name;
        for (SubjectNode s : ns) if (s != keepNode) mergedNames.add(s.name);
        if (!keepOldName.equals(keep)) mergedNames.add(keepOldName);
        // ② 别名合集重建（count 降序、平局字典序） + ③ 融合画像写回
        keepNode.aliases.clear();
        List<Map.Entry<String, Integer>> sorted = new ArrayList<Map.Entry<String, Integer>>(counts.entrySet());
        Collections.sort(sorted, new Comparator<Map.Entry<String, Integer>>() {
            public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                int c = b.getValue().intValue() - a.getValue().intValue();
                return c != 0 ? c : a.getKey().compareTo(b.getKey());
            }
        });
        for (Map.Entry<String, Integer> e : sorted) keepNode.aliases.add(new SubjectNode.Alias(e.getKey(), e.getValue().intValue()));
        keepNode.history.clear();
        keepNode.replaceProfile(profile, terms, subjectRephraseLimit());
        if (!keepNode.rephrases.isEmpty()) rep.put("rephrases", keepNode.rephrases);
        // ④ docs 合集 + doc.subjects 改指向正名
        int movedDocs = 0;
        for (SubjectNode s : ns) s.window.ensure(s, docIndex);
        Set<String> combined = new LinkedHashSet<>(keepNode.docIds);
        for (SubjectNode s : ns) {
            if (s == keepNode) continue;
            keepNode.window.include(s.window);
            for (String id : s.docIds) {
                combined.add(id);
                Doc d = docIndex.get(id);
                if (d != null && d.subjects != null && d.subjects.remove(s.name)
                        && !d.subjects.contains(keep)) {
                    d.subjects.add(keep);
                    movedDocs++;
                }
            }
            if (s.lastProfileSeq > keepNode.lastProfileSeq) keepNode.lastProfileSeq = s.lastProfileSeq;
        }
        if (!keepOldName.equals(keep)) {   // 承载者改名：其旧名在 doc.subjects 的指针一并迁移
            for (Doc d : docIndex.values()) {
                if (d.subjects != null && d.subjects.remove(keepOldName) && !d.subjects.contains(keep)) d.subjects.add(keep);
            }
        }
        keepNode.docIds.clear();
        keepNode.routing = null;
        keepNode.docIds.addAll(combined);
        keepNode.docIds.sort(Comparator.comparingLong(id -> docIndex.containsKey(id) ? docIndex.get(id).seq : 0L));
        // ⑤ 判据节点 subject 迁移（文本不动）
        int movedNodes = renameSubjectRefs(mergedNames, keep);
        // ⑥ 新画像尚未比较，不能用原来的分数触发连锁融合。兼容模式沿用旧矩阵。
        if (adaptiveProfiles) {
            for (SubjectNode s : ns) discardSubjectScores(s.name);
        } else {
            for (String old : mergedNames) {
                subjectMatrix.remove(old);   // 被并行整行删
                Map<String, Double> keepRow = subjectMatrix.get(keep);
                if (keepRow != null) keepRow.remove(old);   // 正名行的被并列删
                for (Map.Entry<String, Map<String, Double>> re : subjectMatrix.entrySet()) {
                    if (re.getKey().equals(keep)) continue;
                    Map<String, Double> row = re.getValue();
                    Double v = row.remove(old);
                    if (v != null) {
                        Double cur = row.get(keep);
                        if (cur == null || v.doubleValue() > cur.doubleValue()) row.put(keep, v);
                    }
                }
            }
        }
        // 正名注册：承载者改名时旧键替换；被并成员条目本体同步移除——别名/画像/doc/节点指针/矩阵
        // 均已并入正名，条目残留会让归属题继续对旧名出题、画像继续对旧名抽取，撞线融合反复震荡
        for (SubjectNode s : ns) {
            if (s != keepNode) subjectIndex.remove(s.name);
        }
        subjectIndex.remove(keepOldName);
        keepNode.name = keep;
        subjectIndex.put(keep, keepNode);
        bustQuestCache();
        rep.put("keep", keep);
        rep.put("merged", mergedNames);
        rep.put("movedDocs", movedDocs);
        rep.put("movedNodes", movedNodes);
        return rep;
    }

    /** 全树判据节点 subject 指针迁移（融合⑤）：指向被并名的全部换成正名，判据文本不动。 */
    private int renameSubjectRefs(List<String> olds, String keep) {
        LinkedHashSet<String> old = new LinkedHashSet<String>(olds);
        int[] n = new int[1];
        renameRefs(root, old, keep, n);
        return n[0];
    }

    private void renameRefs(SemNode n, Set<String> olds, String keep, int[] count) {
        if (n == null) return;
        if (n.subject != null && olds.contains(n.subject)) {
            n.subject = keep;
            if (n.add == null) n.name = keep;   // 分区节点名随正名走：名字即主语标识，只改指针会留下与 subject 脱节的旧名分区
            count[0]++;
        }
        for (SemNode c : n.children) renameRefs(c, olds, keep, count);
    }

    /** 字面主语登记结果（判据生成侧，§3.3）：name=主语正名；literal=本条登记的字面称谓；
     *  created=本次新建（验收回滚时须整删，§8.2 #1）；否则为归入（回滚时按 #2 逆向）。 */
    public static final class SubjectAttach {
        public final String name;
        public final String literal;
        public final boolean created;

        SubjectAttach(String name, String literal, boolean created) {
            this.name = name;
            this.literal = literal;
            this.created = created;
        }
    }

    /** 空画像主语的归属题面回退描述（§5 慢启动期）：正名+别名表字面信息——名字本身就是最可靠的字面信号。 */
    private String subjectLiteralOf(SubjectNode s) {
        StringBuilder sb = new StringBuilder("画像尚未生成；名称：").append(s.name);
        List<String> als = new ArrayList<String>();
        for (SubjectNode.Alias a : s.aliases) {
            if (!a.text.equals(s.name) && !als.contains(a.text)) als.add(a.text);
        }
        if (!als.isEmpty()) sb.append("（别名：").append(String.join("、", als)).append("）");
        return sb.toString();
    }

    /** 主语挂载 doc 存量（§7 纵向生长水位判断用）。 */
    public int subjectDocCount(String name) {
        SubjectNode s = subjectIndex.get(name);
        return s == null ? 0 : s.docIds.size();
    }

    /** 判据树中 subject 指针指向该主语的节点名清单（遍历序；§7 纵向生长承载节点选取用）。 */
    public List<String> subjectNodeNames(String subjectName) {
        List<String> out = new ArrayList<String>();
        collectSubjectNodes(root, subjectName, out);
        return out;
    }

    private void collectSubjectNodes(SemNode n, String subjectName, List<String> out) {
        if (n == null) return;
        if (subjectName.equals(n.subject) && n.add != null && !n.add.trim().isEmpty()) out.add(n.name);
        for (SemNode c : n.children) collectSubjectNodes(c, subjectName, out);
    }

    /**
     * 随归属登记（§3.3 变体）：字面称谓查主语表未命中、但 doc 已归属主语时，判据节点直接挂到已归属
     * 主语（不新建主语、不动别名表；字面往往是对同一对象的更细粒度表述，如「问义树相关度矩阵」之于
     * 「问义树」）——归属判定先行命中即以归属为准，主语表不被生成侧字面分裂。返回 literal=null 的
     * SubjectAttach（detachSubject 对此形态 no-op，回滚零残留）；无归属命中或字面命中主语表时回原逻辑。
     */
    public SubjectAttach attachSubject(String nodeName, String literal, List<String> assignHits) {
        return attachSubject(find(root, nodeName), literal, assignHits);
    }

    /** 对象版归属挂载：同名节点合法后按名定位有歧义，生长链一律传对象引用。 */
    public SubjectAttach attachSubject(SemNode node, String literal, List<String> assignHits) {
        if (node == null || literal == null || literal.trim().isEmpty()) return null;
        String t = literal.trim();
        List<SubjectNode> owners = aliasOwners(t);
        if (owners.size() > 1) {
            if (assignHits == null) return null;
            owners.removeIf(s -> !assignHits.contains(s.name));
            if (owners.size() != 1) return null;
        } else if (owners.isEmpty() && assignHits != null && !assignHits.isEmpty()) {
            if (assignHits.size() != 1) return null;
            node.subject = assignHits.get(0);
            return new SubjectAttach(node.subject, null, false);
        }
        return registerSubject(node, t, owners.isEmpty() ? null : owners.get(0));
    }

    /**
     * 判据生成的字面主语登记（§3.3，主语创建唯一时机）：字面称谓（生成模型从样本抽取的文中实际称谓）
     * 查主语表——命中（正名/别名）归入（未登记文本补别名 {text,1}）；未命中建新主语节点（profile 起步
     * 为空，慢启动门控抽取画像 §5；别名种子 {literal,1}）。登记成功即写判据节点 subject 指针（重判
     * 题面即时带主语拼装）。字面为空、指代不明或节点不存在时返回 null。横向链在验收通过后调用
     * （天然延迟提交，§8.4）；延伸链在入树后调用，验收回滚时以返回值调 detachSubject 逆向（§8.2 #1/#2）。
     */
    public SubjectAttach attachSubject(String nodeName, String literal) {
        return attachSubject(find(root, nodeName), literal);
    }

    /** 对象版字面主语登记：同名节点合法后按名定位有歧义，生长链一律传对象引用。 */
    public SubjectAttach attachSubject(SemNode node, String literal) {
        return attachSubject(node, literal, null);
    }

    private SubjectAttach registerSubject(SemNode node, String t, SubjectNode s) {
        boolean created = false;
        if (s == null) {
            s = new SubjectNode(t, "");   // 空画像起步：首条 doc 不界定画像，慢启动门控抽取（§5）
            s.aliases.add(new SubjectNode.Alias(t, 1));
            subjectIndex.put(t, s);
            created = true;
        } else {
            boolean found = false;
            for (SubjectNode.Alias al : s.aliases) {
                if (al.text.equals(t)) { al.count++; found = true; break; }
            }
            if (!found) s.aliases.add(new SubjectNode.Alias(t, 1));
        }
        node.subject = s.name;
        return new SubjectAttach(s.name, t, created);
    }

    /** 纯写判据节点 subject 指针（grown 回放重建用；不登记主语——主语表由 subjects 键独立回放，
     *  重复登记会别名计数翻倍）。null/空白 = 清除指针。 */
    public void setNodeSubject(String nodeName, String subject) {
        setNodeSubject(find(root, nodeName), subject);
    }

    /** 对象版写指针：同名节点合法后按名定位有歧义，生长链一律传对象引用。 */
    public void setNodeSubject(SemNode node, String subject) {
        if (node != null) node.subject = (subject == null || subject.trim().isEmpty()) ? null : subject.trim();
    }

    /** 节点 subject 指针读取（延伸链主语注入开关用；null = 该节点无主语）。 */
    public String nodeSubjectOf(String nodeName) {
        return nodeSubjectOf(find(root, nodeName));
    }

    /** 对象版读指针：同名节点合法后按名定位有歧义，编排层一律传对象引用。 */
    public String nodeSubjectOf(SemNode n) {
        return n == null ? null : n.subject;
    }

    /** 落位叶所属主语：沿根到该叶路径上溯第一个分区节点的 subject（分区名=主语正名）；
     *  兜底叶经 otherLeaf 分支可达；无分区归属（未分区结构/无主语子树/空树根叶）返回 null。 */
    public String leafSubjectOf(String leafName) {
        List<String> path = new ArrayList<String>();
        if (!findPath(root, leafName, path)) return null;
        for (String p : path) {
            SemNode n = find(root, p);
            if (n != null && n.subject != null) return n.subject;
        }
        return null;
    }

    /** 对象版落位叶主语：同名节点合法后按名找路径有歧义，编排层传落位叶对象引用。 */
    public String leafSubjectOf(SemNode leaf) {
        List<SemNode> path = new ArrayList<SemNode>();
        if (!findObjPath(root, leaf, path)) return null;
        for (SemNode n : path) {
            if (n.subject != null) return n.subject;
        }
        return null;
    }

    /** 按对象引用找根到目标路径（同名节点合法后按名定位有歧义的场合一律用对象路径）。 */
    private static boolean findObjPath(SemNode n, SemNode target, List<SemNode> path) {
        path.add(n);
        if (n == target) return true;
        for (SemNode c : n.children) {
            if (findObjPath(c, target, path)) return true;
        }
        if (n.otherLeaf != null && findObjPath(n.otherLeaf, target, path)) return true;
        path.remove(path.size() - 1);
        return false;
    }

    // Only compare ancestors and descendants in this branch. A different subject can
    // legitimately have a node with the same label.
    boolean repeatsBranch(SemNode parent, String name, String add) {
        List<SemNode> path=new ArrayList<>();
        if (parent==null || !findObjPath(root,parent,path)) return false;
        for (SemNode n : path)
            if (n.add!=null && (n.name.equals(name) || n.add.equals(add))) return true;
        return repeatsBelow(parent,name,add);
    }

    boolean sameZoneName(SemNode parent,String name) {
        SemNode zone=zoneRootOf(parent);
        return zone!=root && find(zone,name)!=null;
    }

    private static boolean repeatsBelow(SemNode n,String name,String add) {
        for (SemNode c : n.children) {
            if (c.add==null) continue;
            if (c.name.equals(name) || c.add.equals(add) || repeatsBelow(c,name,add)) return true;
        }
        return false;
    }

    /** 节点所属分区根：分区表=第一层分区节点；未分区结构=root。矩阵层键（layerKey）与分区判定用。 */
    SemNode zoneRootOf(SemNode n) {
        if (n == root || !zoned()) return root;
        List<SemNode> path = new ArrayList<SemNode>();
        if (!findObjPath(root, n, path)) return root;
        return path.size() >= 2 ? path.get(1) : root;
    }

    /** 矩阵层键：未分区表=层名；分区表=「分区名/层名」（同名层合法后跨分区同名层矩阵不得互串）。 */
    public String layerKey(SemNode layerNode) {
        if (layerNode == null) return null;
        SemNode z = zoneRootOf(layerNode);
        return z == root ? layerNode.name : z.name + "/" + layerNode.name;
    }

    /** 节点宿主对象（生长/延伸/矩阵层定位）：ROOT 返回 null；兜底叶视作挂在其宿主节点下。 */
    public SemNode parentNodeOf(SemNode n) {
        if (n == null || n == root) return null;
        List<SemNode> path = new ArrayList<SemNode>();
        if (!findObjPath(root, n, path)) return null;
        return path.size() >= 2 ? path.get(path.size() - 2) : null;
    }

    /** 字面主语登记逆向（§8.2 #1/#2）：延伸链验收回滚（undoGrow 拆判据节点）时撤销本次登记——
     *  新建主语整节点删除；归入主语的字面条目 count--（减至 0 整条移除）。 */
    public void detachSubject(SubjectAttach a) {
        if (a == null) return;
        SubjectNode s = subjectIndex.get(a.name);
        if (s == null) return;
        if (a.created) {
            subjectIndex.remove(a.name);
            return;
        }
        for (Iterator<SubjectNode.Alias> it = s.aliases.iterator(); it.hasNext(); ) {
            SubjectNode.Alias al = it.next();
            if (al.text.equals(a.literal)) {
                if (--al.count <= 0) it.remove();
                break;
            }
        }
    }

    /**
     * 主语表 viz 视图（GET /subjects）：正名/画像/别名（含正名标记）/doc 存量/窗口 pending/承载判据节点/
     * 相似度矩阵行。别名按存储序（登记序）展示，前端渲染时正名加标。 */
    public List<Map<String, Object>> subjectsView() {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (SubjectNode s : subjectIndex.values()) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("name", s.name);
            m.put("profile", s.profile);
            if (!s.rephrases.isEmpty()) m.put("rephrases", s.rephrases);
            if (!s.history.isEmpty() && subjectHistoryGate > 0 && subjectRephraseLimit() > 0) {
                List<Object> verified = new ArrayList<>();
                for (SubjectHistory h : s.history.values()) {
                    if (h.score >= subjectHistoryGate) verified.add(h.view());
                    if (verified.size() >= subjectRephraseLimit()) break;
                }
                if (!verified.isEmpty()) m.put("history", verified);
            }
            List<Map<String, Object>> als = new ArrayList<Map<String, Object>>();
            for (SubjectNode.Alias a : s.aliases) {
                Map<String, Object> am = new LinkedHashMap<String, Object>();
                am.put("text", a.text);
                am.put("count", a.count);
                als.add(am);
            }
            m.put("aliases", als);
            m.put("docCount", s.docIds.size());
            m.put("step", profileStep(s));
            m.put("pendingDocs", s.window.size());
            if (s.window.size() > 0) m.put("profileReason", profileReason(s));
            m.put("simGate", subjectSimGate);
            m.put("simMaxPeers", subjectSimMaxPeers);
            m.put("lastProfileSeq", s.lastProfileSeq);
            m.put("nodes", subjectNodeNames(s.name));
            Map<String, Double> row = subjectMatrix.get(s.name);
            m.put("sim", row == null ? new LinkedHashMap<String, Double>() : row);
            out.add(m);
        }
        return out;
    }

    /** 人工画像编辑（viz）：直接写回 profile；lastProfileSeq 不动（编辑值视作当前画像，下次增量窗口在其上融合）。返回是否生效。 */
    public boolean editSubjectProfile(String name, String profile) {
        SubjectNode s = subjectIndex.get(name);
        if (s == null) return false;
        String text = profile == null ? "" : profile.trim();
        if (!text.equals(s.profile)) {
            s.history.clear();
            discardSubjectScores(name);
            s.window.resetProfile();
            s.replaceProfile(text, null, 0);
            bustQuestCache();
        }
        return true;
    }

    /** 人工别名登记（viz）：存在 count++，不存在新登记 {text,1}；与判据生成登记同一规则。 */
    public boolean aliasAdd(String name, String text) {
        SubjectNode s = subjectIndex.get(name);
        if (s == null) return false;
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) return false;
        for (SubjectNode.Alias al : s.aliases) {
            if (al.text.equals(t)) { al.count++; bustQuestCache(); return true; }
        }
        s.aliases.add(new SubjectNode.Alias(t, 1));
        s.history.values().removeIf(h -> !h.applies(s));
        bustQuestCache();
        return true;
    }

    /** 人工别名移除（viz）：整条移除；正名不可移除（正名是身份标识，改名走融合）。 */
    public boolean aliasRemove(String name, String text) {
        SubjectNode s = subjectIndex.get(name);
        if (s == null) return false;
        String t = text == null ? "" : text.trim();
        if (t.isEmpty() || t.equals(s.name)) return false;
        for (Iterator<SubjectNode.Alias> it = s.aliases.iterator(); it.hasNext(); ) {
            if (it.next().text.equals(t)) { it.remove(); bustQuestCache(); return true; }
        }
        return false;
    }

    /** 清空表（viz）：仅保留空 ROOT——子树/落位/主语/双矩阵全清；回退快照保留（误清可撤销），grown/edits 由调用方清。 */
    public void clearAll() {
        root.children.clear();
        root.otherLeaf = null;
        root.docs.clear();
        docIndex.clear();
        subjectIndex.clear();
        subjectMatrix.clear();
        dimMatrix.clear();
        bustQuestCache();
    }

    /** 删除主语（viz）：主语条目+画像+别名整删；挂载判据节点指针与 doc 归属记录同步移除（节点保留为无主语）；相似度矩阵行列随删。 */
    public boolean subjectDelete(String name) {
        SubjectNode s = subjectIndex.remove(name);
        if (s == null) return false;
        clearNodeSubjectPtr(root, name);
        for (Doc d : docIndex.values()) {
            if (d.subjects != null) d.subjects.remove(name);
        }
        subjectMatrix.remove(name);
        for (Map<String, Double> row : subjectMatrix.values()) row.remove(name);
        bustQuestCache();
        return true;
    }

    /** 递归清指向已删主语的节点指针。 */
    private void clearNodeSubjectPtr(SemNode n, String name) {
        if (name.equals(n.subject)) n.subject = null;
        for (SemNode c : n.children) clearNodeSubjectPtr(c, name);
    }

    /** 主语节点总数（载入日志/viz 用）。 */
    public int subjectCount() {
        return subjectIndex.size();
    }

    /** 主语系统组配置热载应用（on/归属门控/画像窗口/融合阈值/纵向水位）。返回是否发生变化。 */
    public boolean setSubject(boolean on, double gate, int profileBatch, double simGate, int maxDocs) {
        if (subjectOn == on && subjectGate == gate && subjectProfileBatch == profileBatch
                && subjectSimGate == simGate && subjectMaxDocs == maxDocs) return false;
        if (subjectOn != on) bustQuestCache();
        subjectOn = on;
        subjectGate = gate;
        subjectProfileBatch = profileBatch;
        subjectSimGate = simGate;
        subjectMaxDocs = maxDocs;
        return true;
    }

    /** 主语系统开关状态（server 编排接入判断：开且归属题模板就位才实际判定）。 */
    public boolean subjectOn() {
        return subjectOn;
    }

    void setSubjectNameFilter(boolean enabled) {
        if (subjectNameFilter != enabled) bustQuestCache();
        subjectNameFilter = enabled;
    }

    void configureSubjectRouting(SubjectRouting next) {
        SubjectRouting old = subjectRouting;
        subjectRouting = next;
        if (old.searchLimit != next.searchLimit || old.activityLimit != next.activityLimit
                || old.excerptChars != next.excerptChars) bustQuestCache();
    }

    void configureSubjectScope(String scope, String intent) {
        if (java.util.Objects.equals(questSubjectScope, scope) && java.util.Objects.equals(questSubjectIntent, intent))
            return;
        questSubjectScope = scope;
        questSubjectIntent = intent;
        bustQuestCache();
    }

    void configureImplicitSubject(String template, String reviewTemplate, double strong, int maxOwners) {
        if ((subjectImplicitTemplate == null) != (template == null) || subjectImplicitMaxOwners != Math.max(0, maxOwners))
            bustQuestCache();
        subjectImplicitTemplate = template;
        subjectImplicitReviewTemplate = reviewTemplate;
        subjectImplicitStrong = Math.max(0, Math.min(1, strong));
        subjectImplicitMaxOwners = Math.max(0, maxOwners);
    }

    void configureSubjectRephrases(int limit, String reviewTemplate) {
        int next = Math.max(0, Math.min(limit, SubjectProfile.MAX_REPHRASES));
        if (subjectRephrases != next) bustQuestCache();
        subjectRephrases = next;
        subjectRephraseReviewTemplate = reviewTemplate;
    }

    void configureSubjectHistory(double gate, String template, String roleTemplate) {
        double next = template != null && gate > 0 && gate <= 1 ? gate : 0;
        if (subjectHistoryGate != next || (subjectHistoryRoleTemplate == null) != (roleTemplate == null))
            bustQuestCache();
        subjectHistoryTemplate = template;
        subjectHistoryRoleTemplate = roleTemplate;
        subjectHistoryGate = next;
    }

    int subjectRephraseLimit() {
        return subjectOn && subjectNameFilter && subjectImplicitTemplate != null && subjectIndex.size() > 1
                ? subjectRephrases : 0;
    }

    void configureSharedAlias(String template) {
        subjectSharedTemplate = template;
    }

    void configureSubjectReview(String template, double min) {
        if ((subjectReviewTemplate == null) != (template == null)) bustQuestCache();
        subjectReviewMin = Math.max(0, Math.min(1, min));
        subjectReviewTemplate = template;
    }

    /** 主语归属判定采纳线。 */
    public double subjectGate() {
        return subjectGate;
    }

    /** 画像增量窗口（条）。 */
    public int subjectProfileBatch() {
        return subjectProfileBatch;
    }

    /** 融合相似度阈值。 */
    public double subjectSimGate() {
        return subjectSimGate;
    }

    /** 纵向生长水位（主语节点 doc 存量上限）。 */
    public int subjectMaxDocs() {
        return subjectMaxDocs;
    }

    /** quest 主语探测采纳线热置（quest.subjectGate；独立于 subject.gate——quest 是「可能有关系」的宽语义）。返回是否变化。 */
    public boolean setQuestSubjectGate(double gate) {
        double g = Math.min(1.0d, Math.max(0.0d, gate));
        if (questSubjectGate == g) return false;
        questSubjectGate = g;
        bustQuestCache();
        return true;
    }

    /** quest 主语探测采纳线。 */
    public double questSubjectGate() {
        return questSubjectGate;
    }

    /** 热切换后，同一句查询必须重新按新题面检索。 */
    public void setQuestRepeatSubjectProfile(boolean repeat) {
        if (questRepeatSubjectProfile == repeat) return;
        questRepeatSubjectProfile = repeat;
        bustQuestCache();
    }

    // ── 主语分区层（第一层重组：主语分区节点 + 无主语节点，见 DESIGN-subject-node 分区节）──

    /**
     * 是否分区节点（第一层路由节点）：add=null 不参与判定（无判据）；有主语分区 subject=主语名，
     * 无主语节点名为 {@link #NO_SUBJECT_NODE} 且 subject=null。普通判据节点 add 非空不会误判。
     */
    private boolean isZoneNode(SemNode n) {
        return n.add == null && (NO_SUBJECT_NODE.equals(n.name) ? n.subject == null : n.subject != null);
    }

    /** 节点名是否分区节点（server 降维编排过滤用：分区节点不点火不收编）。 */
    public boolean isZoneNode(String nodeName) {
        SemNode n = nodeName == null ? null : find(root, nodeName.trim());
        return n != null && isZoneNode(n);
    }

    // Preserve zone IDs, their fallbacks and documents when upgrading a mixed legacy root.
    boolean repairMixedRoot() {
        if (!subjectOn || choiceMode || !zoned()) return false;
        List<SemNode> loose=new ArrayList<>();
        for (SemNode n : root.children) {
            if (isZoneNode(n)) continue;
            SemNode home=n.subject==null ? noSubjectZone(false) : zoneNodeOf(n.subject,false);
            if (home!=null) for (SemNode child : home.children)
                if (child.name.equals(n.name)) throw new IllegalStateException("分区下存在同名节点，请先重命名："+n.name);
            loose.add(n);
        }
        if (loose.isEmpty()) return false;
        for (SemNode n : loose) {
            SemNode home=n.subject==null ? noSubjectZone(true) : zoneNodeOf(n.subject,true);
            root.children.remove(n);
            home.children.add(n);
        }
        bustQuestCache();
        return true;
    }

    /** 第一层是否已重组为分区层：存在任一分区节点即视为已重组。 */
    public boolean zoned() {
        for (SemNode c : root.children) if (isZoneNode(c)) return true;
        return false;
    }

    /**
     * 自动分区（载入/主语热载后触发，取代手动点重组按钮）：主语开启、主语表非空、尚未分区
     * 且第一层存在挂主语的判据节点（subject 与 add 双非空，分区节点 add=null 不算）→ 重组为分区层。
     * 幂等：已分区/刚开主语的空表/未挂主语的表不动。返回是否实际重组（调用方据此落盘）。
     */
    public boolean autoZoneIfNeeded() {
        if (!subjectOn || subjectIndex.isEmpty() || zoned()) return false;
        for (SemNode c : root.children) {
            if (c.subject != null && c.add != null) {
                restructureZones();
                return true;
            }
        }
        return false;
    }

    /** 根层分区排序：主语分区在前（保持原相对顺序），「无主语节点」垫底——root 兜底叶渲染在 children 之后，天然最底。 */
    private void reorderRootZones() {
        List<SemNode> zones = new ArrayList<SemNode>();
        List<SemNode> noSubj = new ArrayList<SemNode>();
        for (SemNode c : root.children) {
            if (isZoneNode(c) && c.subject == null) noSubj.add(c);
            else zones.add(c);
        }
        if (noSubj.isEmpty()) return;   // 已是目标顺序，免清空重建
        root.children.clear();
        root.children.addAll(zones);
        root.children.addAll(noSubj);
    }

    /**
     * 主语分区节点定位：create=false 只查不建（quest 下探——分区缺失跳过，不静默长结构）；
     * create=true 懒创建（add 落位——判定落了就该有家）。分区节点 add=null、subject=主语名。
     */
    private SemNode zoneNodeOf(String subject, boolean create) {
        for (SemNode c : root.children) {
            if (c.subject != null && c.subject.equals(subject) && c.add == null) return c;
        }
        if (!create) return null;
        SemNode z = new SemNode(subject, null, false, new ArrayList<SemNode>(), null, null);
        z.subject = subject;
        root.children.add(z);
        reorderRootZones();   // 新分区归位：主语分区在前、无主语节点垫底
        System.out.println("[tree] 懒创建主语分区节点: " + subject);
        return z;
    }

    /** 无主语节点定位（create=true 懒创建）。add=null、subject=null：未命中主语的落位与检索全查它。 */
    private SemNode noSubjectZone(boolean create) {
        for (SemNode c : root.children) {
            if (NO_SUBJECT_NODE.equals(c.name) && c.subject == null && c.add == null) return c;
        }
        if (!create) return null;
        SemNode z = new SemNode(NO_SUBJECT_NODE, null, false, new ArrayList<SemNode>(), null, null);
        root.children.add(z);
        reorderRootZones();   // 无主语节点垫到所有主语分区之后（root 兜底叶再其下）
        System.out.println("[tree] 懒创建无主语节点");
        return z;
    }

    /** 主语分区懒建（回放兼容用公开包装）：grown 记录归位后指向分区名，而分区节点是运行时结构——载入回放时按此重建。 */
    public void ensureZone(String subject) {
        if (subject != null && !subject.trim().isEmpty()) zoneNodeOf(subject.trim(), true);
    }

    /** 收编新枝主语归位：把判据节点从落兜 parent 摘出移入其主语分区（分区节点懒建，挂第一层）。
     *  parent 已是目标分区或节点已在分区下时 no-op；返回实际归属分区名（null=节点/主语名非法）。 */
    public String moveToZone(String fromParent, String nodeName, String subject) {
        return moveToZone(find(root, fromParent), find(root, nodeName), subject);
    }

    /** 对象版归位：同名节点合法后按名定位有歧义，生长链一律传对象引用。 */
    public String moveToZone(SemNode p, SemNode n, String subject) {
        if (p == null || n == null || subject == null || subject.trim().isEmpty()) return null;
        SemNode zone = zoneNodeOf(subject.trim(), true);
        if (zoneRootOf(p) == zone) return p.name;   // 已在目标分区内，保留父子关系
        for (SemNode c : zone.children) if (c == n) return zone.name;   // 已在分区下
        p.children.remove(n);
        zone.children.add(n);
        bustQuestCache();   // 结构变了，查询缓存作废
        return zone.name;
    }

    /**
     * 第一层重组为分区层（幂等规范化器，server 编排 subject-restructure action 与自动分区触发）：遍历原第一层快照——
     * 挂主语的判据节点（含整棵子树）移入其主语分区（按首次出现序补建）；未挂主语的移入无主语节点（必建，
     * 空分区也在——quest 未命中主语时全查它）；分区节点按 subject 整体归并到同主语分区——重复分区、名与
     * subject 脱节的旧名分区（融合改名等历史遗留）在此收敛，分区名始终与主语名一致。
     * 返回摘要 {zones:[{name,subject,children}], moved:{节点名:归属分区}, mergedZones:收敛数}。
     */
    public Map<String, Object> restructureZones() {
        bustQuestCache();   // 结构大变，旧查询结果全部作废
        List<SemNode> old = new ArrayList<SemNode>(root.children);
        root.children.clear();
        Map<String, Object> moved = new LinkedHashMap<String, Object>();
        int mergedZones = 0;
        for (SemNode n : old) {
            SemNode home = n.subject != null ? zoneNodeOf(n.subject, true) : noSubjectZone(true);
            if (isZoneNode(n)) {   // 分区节点：子树整体并入 home——首个出现的分区由 zoneNodeOf 新建承载（名随主语），后续重复分区在此收敛
                home.children.addAll(n.children);
                mergedZones++;
                continue;
            }
            home.children.add(n);   // 分区若因此变内部节点，兜底叶在落位/下探时懒创建
            moved.put(n.name, home.name);
        }
        noSubjectZone(true);   // 无主语节点必建
        List<Map<String, Object>> zones = new ArrayList<Map<String, Object>>();
        for (SemNode c : root.children) {
            if (!isZoneNode(c)) continue;
            Map<String, Object> z = new LinkedHashMap<String, Object>();
            z.put("name", c.name);
            z.put("subject", c.subject);
            z.put("children", Integer.valueOf(c.children.size()));
            zones.add(z);
        }
        System.out.println("[tree] 第一层重组为分区层: " + zones.size() + " 分区"
                + (mergedZones > 0 ? "（收敛重复分区 " + mergedZones + " 个）" : ""));
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("zones", zones);
        out.put("moved", moved);
        out.put("mergedZones", Integer.valueOf(mergedZones));
        return out;
    }

    /** 按 id 取 doc（编排层主语归属提交用；null=未知）。 */
    public Doc docOf(String docId) {
        return docIndex.get(docId);
    }

    /** 写入前的归属结果。生长验收后可向 hits 追加新登记的主语，最后统一写入文档。 */
    public static final class SubjectAssign {
        public Map<String,Object> subjectRoute;
        public final List<String> candidates = new ArrayList<>();
        public final List<String> mentioned = new ArrayList<>();
        public final Map<String, Set<String>> profileClues = new LinkedHashMap<>();
        public final Map<String, Integer> skippedClues = new LinkedHashMap<>();
        public final Map<String, String> rephraseSources = new LinkedHashMap<>();
        final Map<String, SubjectHistory> historyClues = new LinkedHashMap<>();
        final Set<String> sharedHistory = new LinkedHashSet<>();
        public final List<String> implicit = new ArrayList<>();
        public final Map<String, Set<String>> sharedAliases = new LinkedHashMap<>();
        public final List<String> disambiguated = new ArrayList<>();
        public final Map<String, Double> sharedScores = new LinkedHashMap<>();
        public final List<String> hits = new ArrayList<String>();
        public final Map<String, Double> probs = new LinkedHashMap<String, Double>();
        public final Map<String, Double> reviewProbs = new LinkedHashMap<>();
        public final List<String> recovered = new ArrayList<>();
        public final List<String> implicitRejected = new ArrayList<>();
        public boolean reviewFailed;
        public final List<Step> steps = new ArrayList<Step>();

        private String rephraseSource(String name) {
            Set<String> clues = profileClues.get(name);
            return clues != null && clues.size() == 1 ? rephraseSources.get(clues.iterator().next()) : null;
        }
    }

    private SubjectCandidates.Selection subjectSelection(String content, String docId, boolean implicit) {
        SubjectCandidates.Selection selection = SubjectCandidates.scan(subjectIndex.values(), content, implicit,
                subjectImplicitMaxOwners, subjectRephraseLimit(), subjectHistoryGate);
        String roleTemplate = subjectReviewTemplate == null ? null : subjectHistoryRoleTemplate;
        // 同 ID 重写不能用自己作证。后来新增的同名称谓也会使旧证据失去唯一性。
        selection.historyClues.entrySet().removeIf(e -> {
            SubjectHistory h = e.getValue();
            String name = e.getKey();
            if ((roleTemplate != null || !selection.sharedHistory.contains(name)) && !h.uses(docId)
                    && h.supportedBy(subjectIndex.get(name), subjectIndex.values(), docIndex)) return false;
            selection.sharedHistory.remove(name);
            selection.names.remove(name);
            selection.clues.remove(name);
            selection.distinctClues.remove(name);
            selection.rephraseSources.remove(h.term);
            return true;
        });
        return selection;
    }

    /** 候选主语批量首判。漏判补查和隐含主语的临界确认共用至多一次复核。 */
    public SubjectAssign assignSubjects(String content) throws IOException {
        return assignSubjects(content, null);
    }

    SubjectAssign assignSubjects(String content, String docId) throws IOException {
        Prompts ps = prompts;
        if (!subjectOn || ps == null || ps.subjectCriterion == null) return null;
        SubjectAssign out = new SubjectAssign();
        if (subjectIndex.isEmpty()) return out;

        String implicitTemplate = subjectNameFilter && subjectIndex.size() > 1 ? subjectImplicitTemplate : null;
        SubjectCandidates.Selection selection = subjectNameFilter
                ? subjectSelection(content, docId, implicitTemplate != null) : new SubjectCandidates.Selection();
        String roleTemplate = subjectReviewTemplate == null ? null : subjectHistoryRoleTemplate;
        SubjectRouting routing = subjectRouting;
        int limit = routing.writeLimit;
        SubjectRouting.Plan route = null;
        if (subjectNameFilter && limit > 0 && subjectIndex.size() > limit
                && (selection.names.isEmpty() || selection.names.size() > limit)) {
            route = routing.select(subjectIndex.values(), docIndex, selection, content,
                    Mode.WRITE, subjectRephraseLimit(), subjectHistoryGate, docId);
            out.subjectRoute = route.details();
            // 复核和事件详情只引用实际发题的候选。原称谓的完整指代范围留给消歧题。
            selection.names.keySet().retainAll(route.names);
            selection.clues.keySet().retainAll(route.names);
            selection.historyClues.keySet().retainAll(route.names);
            selection.sharedHistory.retainAll(route.names);
        }
        Map<String, Set<String>> selected = selection.names;
        out.profileClues.putAll(selection.clues);
        out.skippedClues.putAll(selection.skippedClues);
        out.rephraseSources.putAll(selection.rephraseSources);
        out.historyClues.putAll(selection.historyClues);
        out.sharedHistory.addAll(selection.sharedHistory);
        for (Map.Entry<String, Set<String>> entry : selection.shared.entrySet()) {
            Set<String> owners = entry.getValue();
            if (route != null) {
                owners = new LinkedHashSet<>(route.names);
                owners.retainAll(entry.getValue());
            }
            out.sharedAliases.put(entry.getKey(), owners);
        }
        String sharedTemplate = subjectSharedTemplate;
        double gate = subjectGate;
        double reviewMin = subjectReviewMin;
        LinkedHashMap<String, NoulSpec> qs = new LinkedHashMap<String, NoulSpec>();
        for (SubjectNode s : subjectIndex.values()) {
            if (route != null && !route.names.contains(s.name)) continue;
            Set<String> mentions = selected.get(s.name);
            if (!selected.isEmpty() && mentions == null) continue;
            out.candidates.add(s.name);
            if (mentions != null && !mentions.isEmpty()) out.mentioned.add(s.name);
            String template = ps.subjectCriterion;
            String source = content;
            String aliases;
            if (implicitTemplate != null && (mentions == null || mentions.isEmpty())) {
                template = implicitTemplate;
                aliases = subjectAliasTop5(s);
                source = selection.markedClue(content, s.name);
                out.implicit.add(s.name);
            } else if (sharedTemplate != null && mentions != null && !mentions.isEmpty()
                    && out.sharedAliases.keySet().containsAll(mentions)) {
                template = sharedTemplate.replace("{owners}", SubjectCandidates.ownerNames(s.name, mentions, selection.shared));
                aliases = limitedAliases(mentions);
                source = selection.markedContent(content, mentions);
                out.disambiguated.add(s.name);
            } else {
                aliases = assignmentAliases(s, mentions, out.sharedAliases.keySet());
            }
            SubjectHistory history = out.historyClues.get(s.name);
            qs.put(s.name, subjectSpec(ps, template, s, aliases, source, history == null ? null : history.first));
        }
        NoulReply reply = ask("subject-assign", "SUBJECTS", null, null, qs, out.steps);
        for (String name : qs.keySet()) {
            Double score = reply.probs.get(name);
            if (score == null || !Double.isFinite(score) || score < 0 || score > 1) continue;
            out.probs.put(name, score);
        }
        if (out.probs.isEmpty()) throw new IOException("主语归属未返回有效分数");
        boolean complete = out.probs.size() == qs.size();
        // 补入第三个隐含对象后，原本同名的对象仍只与彼此竞争。
        boolean aliasesOnly = out.disambiguated.size() == qs.size();
        if (selection.mentionCount == 1 && out.disambiguated.size() > 1
                && (aliasesOnly || !selection.clues.isEmpty())) scoreSharedGroup(out, out.disambiguated);
        // 单候选预算截断了完全同分的多义称谓，无法比较竞争者，不能把它当作唯一指代。
        if (selection.mentionCount == 1 && aliasesOnly && qs.size() == 1 && route != null && route.skippedTies > 0)
            out.sharedScores.put(out.disambiguated.get(0), 0.0);
        for (List<String> group : selection.sharedClueGroups()) scoreSharedGroup(out, group);
        String review = subjectReviewTemplate;
        if (review != null && complete && out.sharedScores.size() < qs.size()
                && (selected.size() > 1 || !selection.clues.isEmpty())
                && out.probs.entrySet().stream().anyMatch(e -> out.sharedScores.getOrDefault(e.getKey(), e.getValue()) >= gate)) {
            reviewSubjects(ps, review, roleTemplate, selection, content, reviewMin, gate, out);
        }
        // 保持主语表顺序，首判分数原样保留，便于从事件流定位补回原因。
        for (Map.Entry<String, Double> e : out.probs.entrySet()) {
            String name = e.getKey();
            Double checked = out.reviewProbs.get(name);
            if (out.sharedScores.getOrDefault(name, e.getValue()) >= gate) {
                if ((checked != null && checked < gate && out.profileClues.containsKey(name))
                        || (checked == null && out.sharedHistory.contains(name)))
                    out.implicitRejected.add(name);
                else out.hits.add(name);
            } else if (checked != null && checked >= gate) {
                out.hits.add(name);
                out.recovered.add(name);
            }
        }
        return out;
    }

    /** 仅有一处共享称谓或相同的画像线索时，结合组内最强竞争者的反向分数。
     *  乘积是保守的判定分，不是概率。多处称谓仍逐个判断。 */
    private static void scoreSharedGroup(SubjectAssign out, Collection<String> group) {
        // 竞争者缺分时，不能把它当作确定不匹配而选中其他同指候选。
        if (!out.probs.keySet().containsAll(group)) {
            for (String name : group) out.sharedScores.put(name, 0.0);
            return;
        }
        double first = 0, second = 0;
        for (String name : group) {
            double score = out.probs.get(name);
            if (score >= first) {
                second = first;
                first = score;
            } else if (score > second) second = score;
        }
        for (String name : group) {
            double score = out.probs.get(name);
            double other = score == first ? second : first;
            out.sharedScores.put(name, score * (1 - other));
        }
    }

    private NoulSpec subjectSpec(Prompts ps, String template, SubjectNode s, String aliases, String content,
                                 String evidenceId) {
        String profile = s.profile == null || s.profile.trim().isEmpty() ? subjectLiteralOf(s) : s.profile;
        Doc evidence = evidenceId == null ? null : docIndex.get(evidenceId);
        if (evidence != null) profile = evidence.content;
        String question = Prompts.subjectQuestion(template, s.name, aliases, profile, content);
        return new NoulSpec(null, question, profile, ps.noulNoHan, ps.noulNoLatin);
    }

    private void reviewSubjects(Prompts ps, String template, String roleTemplate, SubjectCandidates.Selection selection,
                                String content, double min, double gate, SubjectAssign out) {
        Map<String, Set<String>> selected = selection.names;
        Set<String> independent = SubjectCandidates.independent(selected, out.sharedAliases.keySet());
        independent.addAll(selection.distinctClues);
        LinkedHashMap<String, NoulSpec> questions = new LinkedHashMap<>();
        String implicitReview = subjectImplicitReviewTemplate;
        String rephraseReview = subjectRephraseReviewTemplate;
        double strong = subjectImplicitStrong;
        for (Map.Entry<String, Double> e : out.probs.entrySet()) {
            String name = e.getKey();
            if (out.sharedScores.containsKey(name)) continue;
            double score = e.getValue();
            // 共同事件进入两份画像后，只为首判通过的历史候选确认参与关系。不能靠相关话题补回。
            if (out.sharedHistory.contains(name)) {
                if (score >= gate) {
                    String term = out.historyClues.get(name).term;
                    String question = roleTemplate.replace("{term}", term).replace("{content}", content);
                    questions.put(name, new NoulSpec(null, question, term, ps.noulNoHan, ps.noulNoLatin));
                }
                continue;
            }
            Set<String> clues = out.profileClues.get(name);
            boolean recover = score >= min && score < gate && independent.contains(name);
            // 临界命中可能只是提及某类对象，点名对象不参与反向确认。
            boolean confirm = clues != null && implicitReview != null && score >= gate && score < strong;
            if (!recover && !confirm) continue;
            String source = out.rephraseSource(name);
            // 等价描述是模型提出的弱证据。首判明确否定时，不用同一条改写反向补回。
            if (source != null && recover && strong > gate && 1.0 - score >= strong) continue;
            SubjectHistory history = out.historyClues.get(name);
            String check = template;
            String original = content;
            // 历史已核验时，两轮分别参照两条独立的点名原文，避免只用丢失了措辞的概括反查。
            if (history != null) {
                check = subjectImplicitTemplate;
                original = selection.markedClue(content, name);
            } else if (source != null && rephraseReview != null)
                check = rephraseReview.replace("{source}", source).replace("{clues}", limitedAliases(clues));
            else if (clues != null && implicitReview != null)
                check = implicitReview.replace("{clues}", limitedAliases(clues));
            SubjectNode s = subjectIndex.get(name);
            String aliases = assignmentAliases(s, selected.get(name), out.sharedAliases.keySet());
            questions.put(name, subjectSpec(ps, check, s, aliases, original, history == null ? null : history.second));
        }
        if (questions.isEmpty()) return;
        try {
            NoulReply reply = ask("主语归属复核", "SUBJECTS", null, null, questions, out.steps);
            for (String name : questions.keySet()) {
                Double score = reply.probs.get(name);
                if (score == null || !Double.isFinite(score) || score < 0 || score > 1) out.reviewFailed = true;
                else out.reviewProbs.put(name, score);
            }
        } catch (IOException | RuntimeException e) {
            out.reviewFailed = true; // 一般候选保留首判，共用历史措辞缺少参与证据时跳过该候选。
        }
    }

    /** 同句中既有独立称谓又有共享简称时，不能把共享简称直接解释成当前对象的别名。 */
    private String assignmentAliases(SubjectNode s, Set<String> mentions, Set<String> shared) {
        if (subjectSharedTemplate != null && mentions != null && !Collections.disjoint(mentions, shared)) {
            Set<String> specific = new LinkedHashSet<>(mentions);
            specific.removeAll(shared);
            return limitedAliases(specific);
        }
        return subjectAliasTop5(s, mentions);
    }

    private static String limitedAliases(Set<String> terms) {
        return terms.stream().limit(5).collect(java.util.stream.Collectors.joining("、"));
    }

    /** 归属题面别名清单：count 降序前 5（含正名），顿号连接。 */
    private static String subjectAliasTop5(SubjectNode s) {
        return subjectAliasTop5(s, null);
    }

    // 低频别名若在本条出现，也要让模型看到它和正名的对应关系。
    private static String subjectAliasTop5(SubjectNode s, Set<String> mentions) {
        List<SubjectNode.Alias> sorted = new ArrayList<SubjectNode.Alias>(s.aliases);
        java.util.Collections.sort(sorted, new java.util.Comparator<SubjectNode.Alias>() {
            public int compare(SubjectNode.Alias a, SubjectNode.Alias b) {
                if (mentions != null && mentions.contains(a.text) != mentions.contains(b.text))
                    return mentions.contains(a.text) ? -1 : 1;
                return Integer.compare(b.count, a.count);
            }
        });
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sorted.size() && i < 5; i++) {
            if (i > 0) sb.append('、');
            sb.append(sorted.get(i).text);
        }
        return sb.toString();
    }

    /** 全局元信息：后端 / 模式 / 双门控 / 采纳线 / 落位总数。 */
    public Map<String, Object> metaMap() {
        LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("backend", backend != null ? backend.name() : "(未接)");
        m.put("mode", choiceMode ? "choice" : "noul");
        m.put("addGate", addGate);
        m.put("questGate", questGate);
        m.put("choiceGate", choiceGate);
        m.put("docCount", docIndex.size());
        return m;
    }

    /**
     * 单层节点信息（可视化逐层展开一次取一层）：节点本身 + 直接子节点（子不带孙）。
     * name 传 null 取根。找不到返回 null。
     */
    // Zoned writes fall back inside the selected zone. Keep legacy root documents visible.
    private boolean showFallback(SemNode n) {
        return n.otherLeaf!=null && !(n==root && subjectOn && !choiceMode && zoned() && n.otherLeaf.docs.isEmpty());
    }

    /** 单层展开（viz 懒查子层）：同名合法后按名定位有歧义，编排层一律走路径版 nodeLevel(List)。 */
    public Map<String, Object> nodeLevel(String name) {
        return nodeLevel(name == null ? root : find(root, name));
    }

    /** 对象版展开：node 可 null（返回 null=未知节点）。 */
    public Map<String, Object> nodeLevel(SemNode n) {
        if (n == null) return null;
        Map<String, Object> m = shallowMap(n);
        List<Object> children = new ArrayList<Object>();
        for (SemNode c : n.children) children.add(shallowMap(c));
        if (showFallback(n)) children.add(shallowMap(n.otherLeaf));
        m.put("children", children);
        return m;
    }

    private Map<String, Object> shallowMap(SemNode n) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", n.id);
        m.put("name", n.name);
        m.put("leaf", n.isLeaf());
        m.put("other", n.other);
        if (n.add != null) m.put("add", n.add);
        if (n.admission!=null) n.admission.writeTo(m);
        if (n.dim > 0) m.put("dim", round3(n.dim));   // 展示统一三位小数
        if (n.subject != null) m.put("subject", n.subject);
        m.put("docCount", n.docs.size());
        return m;
    }

    /** 层结构速览（生长编排用）：指定节点的真实子分支清单，每项 {name, add 属性解释（空回名字）}；节点不存在返回 null。 */
    public List<String[]> branchView(String nodeName) {
        return branchView(find(root, nodeName));
    }

    /** 对象版层速览：同名节点合法后按名定位有歧义，生长/降维编排一律传对象引用。 */
    public List<String[]> branchView(SemNode n) {
        if (n == null) return null;
        List<String[]> out = new ArrayList<String[]>();
        for (SemNode c : n.children) {
            out.add(new String[]{c.name, c.add == null || c.add.trim().isEmpty() ? c.name : c.add});
        }
        return out;
    }

    /** 全树结构 → 可 JSON 化的 Map（含每叶 docCount，不含正文——正文点击才查）。 */
    public Map<String, Object> treeMap() {
        LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("backend", backend != null ? backend.name() : "(未接)");
        m.put("mode", choiceMode ? "choice" : "noul");
        m.put("addGate", addGate);
        m.put("questGate", questGate);
        m.put("choiceGate", choiceGate);
        m.put("docCount", docIndex.size());
        m.put("root", nodeMap(root));
        return m;
    }

    /** 表文件内嵌 schema（持久化用）：mode / 双门控 / 规则 / 干净节点结构（不含 docCount）。 */
    public Map<String, Object> schemaMap() {
        LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("mode", choiceMode ? "choice" : "noul");
        m.put("addGate", addGate);
        m.put("questGate", questGate);
        m.put("choiceGate", choiceGate);
        m.put("ruleAdd", ruleAdd);
        m.put("ruleSearch", ruleSearch);
        m.put("root", schemaNode(root));
        return m;
    }

    private Map<String, Object> schemaNode(SemNode n) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", n.name);
        m.put("id", n.id);   // 节点稳定 id：回放时 parseNode 恢复，doc 落位指针 leafIds 才能跨重启精确挂载
        // 兜底不在 children 中，但也是持久化落位目标。
        if (n.otherLeaf != null) m.put("otherId", n.otherLeaf.id);
        if (n.add != null) m.put("add", n.add);
        if (n.admission!=null) n.admission.writeTo(m);
        if (n.dim > 0) m.put("dim", round3(n.dim));   // 展示统一三位小数
        if (n.subject != null) m.put("subject", n.subject);
        if (n.ruleAdd != null) m.put("ruleAdd", n.ruleAdd);
        if (n.ruleSearch != null) m.put("ruleSearch", n.ruleSearch);
        List<Object> children = new ArrayList<Object>();
        for (SemNode c : n.children) children.add(schemaNode(c));
        if (!children.isEmpty()) m.put("children", children);
        return m;
    }

    /**
     * 节点详情（可视化点击时调用，叶与内部节点共用一个视图）：路径 + 判据 + 落位正文；
     * 内部节点另带直接子节点列表（shallow，含兜底叶）与子树落位合计 docTotal。找不到返回 null。
     */
    /** 叶/节点详情（viz 右栏）：同名合法后按名定位有歧义，编排层一律走路径版 leafInfo(List)。 */
    public Map<String, Object> leafInfo(String name) {
        return leafInfo(find(root, name));
    }

    /** 对象版详情：node 可 null（返回 null=未知节点）；路径用 findObjPath 上溯（同名安全）。 */
    public Map<String, Object> leafInfo(SemNode node) {
        if (node == null) return null;
        SemNode n = node;
        List<String> path = new ArrayList<String>();
        List<SemNode> objPath = new ArrayList<SemNode>();
        if (findObjPath(root, n, objPath)) {
            for (int i = 1; i < objPath.size(); i++) path.add(objPath.get(i).name);   // 跳过 ROOT：路径首段=ROOT 直子（与 nodeAt 约定一致，viz 可直接回传）
        }
        LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", n.name);
        m.put("leaf", n.isLeaf());
        m.put("other", n.other);
        m.put("path", path);
        if (n.add != null) m.put("add", n.add);
        if (n.admission!=null) n.admission.writeTo(m);
        if (n.dim > 0) m.put("dim", round3(n.dim));   // 展示统一三位小数
        if (n.subject != null) {   // 主语画像随详情返回（viz 详情面板展示；树 payload 仍不携带画像正文）
            m.put("subject", n.subject);
            m.put("subjectProfile", subjectProfileOf(n.subject));
            m.put("subjectDocs", subjectDocCount(n.subject));
            m.put("subjectPending", pendingSubjectDocs(n.subject).size());
        }
        List<Object> docs = new ArrayList<Object>();
        int docCap = Math.min(n.docs.size(), 3);   // 详情首屏只带前 3 条（大量落位时瘦身请求体），其余前端展开再查
        for (int i = 0; i < docCap; i++) {
            Doc d = n.docs.get(i);
            LinkedHashMap<String, Object> dm = new LinkedHashMap<String, Object>();
            dm.put("id", d.id);
            dm.put("content", d.content);
            docs.add(dm);
        }
        m.put("docs", docs);
        m.put("docCount", n.docs.size());   // 全量条数（含未返回的）：折叠摘要与「加载更多」分页用
        if (!n.isLeaf()) {
            List<SemNode> kids = new ArrayList<SemNode>(n.children);
            if (n.otherLeaf != null) kids.add(n.otherLeaf);
            List<Object> children = new ArrayList<Object>();
            int childCap = Math.min(kids.size(), 3);   // 详情首屏只带前 3 个子节点（子层大时瘦身请求体），其余前端展开再查
            for (int i = 0; i < childCap; i++) children.add(shallowMap(kids.get(i)));
            m.put("children", children);
            m.put("childrenTotal", kids.size());   // 全量子节点数（含兜底叶）：折叠摘要与「展开再查」用
            m.put("docTotal", docsUnder(n).size());
        }
        return m;
    }

    // A binary wrapper that makes nearly all existing traffic descend another
    // internal level saves just one sibling. Count distinct memory IDs, not placements.
    static boolean redundantLayer(SemNode a,SemNode b) {
        if (a==null || b==null || a.isLeaf()==b.isLeaf()) return false;
        SemNode deep=a.isLeaf()?b:a, side=a.isLeaf()?a:b;
        Map<String,Doc> stored=new LinkedHashMap<>();
        int bound=(int)Math.min(Integer.MAX_VALUE,Math.max(4L,4L*side.docs.size()));
        reductionSamples(deep,bound,stored);
        int existing=stored.size();
        if (existing<4) return false;
        if (existing>=bound) return true;
        for (Doc d : side.docs) stored.putIfAbsent(d.id,d);
        return 5L*existing>=4L*stored.size();
    }

    /** 子树内全部落位 Doc 去重集合（一 Doc 多叶只计一次）。 */
    private LinkedHashSet<Doc> docsUnder(SemNode n) {
        LinkedHashSet<Doc> acc = new LinkedHashSet<Doc>();
        collectDocs(n, acc);
        return acc;
    }

    private static void collectDocs(SemNode n, LinkedHashSet<Doc> acc) {
        acc.addAll(n.docs);
        for (SemNode c : n.children) collectDocs(c, acc);
        if (n.otherLeaf != null) collectDocs(n.otherLeaf, acc);
    }

    // ── 节点直取：指定节点返回子树全部叶内容（零模型调用） ──────────

    /** 节点直取的一条文档：id + 正文 + 落位叶名列表（全量叶指针，子树外的落位叶也可见）。 */
    public static final class NodeDoc {
        public final String id;
        public final String content;
        public final List<String> viaLeaves;

        NodeDoc(Doc d, Map<String, String> idNames) {
            this.id = d.id;
            this.content = d.content;
            List<String> names = new ArrayList<String>();
            for (String nid : d.leaves) {   // 落位叶 id 反查展示名（doc.leaves 存 id，同名叶无歧义）
                String nm = idNames.get(nid);
                names.add(nm == null ? nid : nm);
            }
            this.viaLeaves = names;
        }
    }

    /**
     * 节点直取报告：指定节点的子树内全部叶的落位内容（叶与内部节点通用）。
     * 文档按x叶 DFS 顺序去重（一 Doc 多叶只出一次）；兜底叶内容包含在内，viaLeaves 露出 X_OTHER 后缀可辨。
     */
    public static final class NodeDocs {
        public final String node;
        public final List<String> leaves;   // 子树叶名（DFS 序，含兜底叶）
        public final List<NodeDoc> docs;

        NodeDocs(String node, List<String> leaves, List<NodeDoc> docs) {
            this.node = node;
            this.leaves = leaves;
            this.docs = docs;
        }
    }

    /** 指定节点子树内全部叶的落位内容（零模型调用，未知节点抛 400）。 */
    /** 节点直取（子树落位内容）：同名合法后按名定位有歧义，编排层一律走路径版 nodeDocs(List)。 */
    public NodeDocs nodeDocs(String nodeName) {
        return nodeDocs(find(root, nodeName), nodeName);
    }

    /** 对象版直取：node 可 null（抛错=未知节点）。 */
    public NodeDocs nodeDocs(SemNode n, String hint) {
        if (n == null) throw new IllegalArgumentException("未知节点: " + hint);
        List<String> leaves = new ArrayList<String>();
        collectLeafNames(n, leaves);
        Map<String, String> idNames = new LinkedHashMap<String, String>();
        collectIdNames(root, idNames);
        List<NodeDoc> docs = new ArrayList<NodeDoc>();
        for (Doc d : docsUnder(n)) docs.add(new NodeDoc(d, idNames));
        return new NodeDocs(n.name, leaves, docs);
    }

    private static void collectLeafNames(SemNode n, List<String> out) {
        if (n.isLeaf()) {
            out.add(n.name);
            return;
        }
        for (SemNode c : n.children) collectLeafNames(c, out);
        if (n.otherLeaf != null) out.add(n.otherLeaf.name);
    }

    // ── doc 直取定位：按 id / 原文查落位（零模型调用） ─────────────────

    /** 一条命中 doc 的落位：id、原文、落位叶清单（一 Doc 可多叶；doc.leaves 存节点 id，此处反查叶名展示）。 */
    public static final class LocatedDoc {
        public final String id;
        public final String content;
        public final List<String> leaves;

        LocatedDoc(Doc d, Map<String, String> idNames) {
            this.id = d.id;
            this.content = d.content;
            List<String> names = new ArrayList<String>();
            for (String nid : d.leaves) {
                String nm = idNames.get(nid);
                names.add(nm == null ? nid : nm);
            }
            this.leaves = names;
        }
    }

    /** doc 直取定位报告：mode=id/content（命中方式），docs=命中清单（同原文可多条）。 */
    public static final class LocateReport {
        public final String mode;
        public final List<LocatedDoc> docs = new ArrayList<LocatedDoc>();

        LocateReport(String mode) {
            this.mode = mode;
        }
    }

    /**
     * doc 直取定位（零模型调用）：key 先按 doc id 精确匹配，未命中再按原文精确匹配（两侧 trim）。
     * 同原文多 doc 全部返回；无命中抛 IllegalArgumentException——调用方回退节点直取 / 自然语言检索。
     */
    public LocateReport locateDocs(String key) {
        String k = key == null ? "" : key.trim();
        if (k.isEmpty()) throw new IllegalArgumentException("空定位键");
        Map<String, String> idNames = new LinkedHashMap<String, String>();
        collectIdNames(root, idNames);   // 落位叶 id 反查展示名（viaLeaves 保持叶名输出）
        Doc byId = docIndex.get(k);
        if (byId != null) {
            LocateReport r = new LocateReport("id");
            r.docs.add(new LocatedDoc(byId, idNames));
            return r;
        }
        LocateReport r = new LocateReport("content");
        for (Doc d : docIndex.values()) {
            if (d.content != null && d.content.trim().equals(k)) r.docs.add(new LocatedDoc(d, idNames));
        }
        if (r.docs.isEmpty()) throw new IllegalArgumentException("无 doc 命中");
        return r;
    }

    // ── 增长：补层 + 存量回填 ───────────────────────────────────────

    /** 增长报告：新判据下受影响存量的逐条重判结果。dimProb = 维度 score 题（首条重判请求顺带；
     * choice 链/父判据空为 null——维度验收降级放行）。 */
    public static final class GrowReport {
        public final String parent;
        public final String node;
        public final SemNode parentRef;   // 对象引用：同名节点合法后按名定位有歧义，编排层回滚/主语/维度/矩阵一律走引用
        public final SemNode nodeRef;
        public final List<Move> moves = new ArrayList<Move>();
        public Double dimProb;

        GrowReport(String parent, String node) {
            this(parent, node, null, null);
        }

        GrowReport(String parent, String node, SemNode parentRef, SemNode nodeRef) {
            this.parent = parent;
            this.node = node;
            this.parentRef = parentRef;
            this.nodeRef = nodeRef;
        }
    }

    /** 一条存量的重判结果：过门迁入新叶（内部父级同时挪出兜底叶），不过留原位。 */
    public static final class Move {
        public final String docId;
        public final double prob;
        public final boolean moved;

        Move(String docId, double prob, boolean moved) {
            this.docId = docId;
            this.prob = prob;
            this.moved = moved;
        }
    }

    /** 纯结构增长（零模型调用）：在 parent 下追加判断节点；回放持久化增长记录用。 */
    public SemNode addNode(String parent, String name, String add) {
        SemNode p = find(root, parent);
        if (p == null) throw new IllegalArgumentException("父节点不存在: " + parent);
        return addNode(p, name, add);
    }

    /**
     * 对象版追加判断节点。撞名只查同级兄弟：判定下行让相似内容进同一节点，同层出现同名词的概率极小，
     * 且同层同名词会让判定题键（按节点名）互相覆盖——这是判定协议约束不是唯一性洁癖；不同层/不同主语
     * 分区允许同名节点（各主语都可以有自己的「性别属性」枝），判据（add）区分语义即可。
     */
    public SemNode addNode(SemNode p, String name, String add) {
        if (p == null) throw new IllegalArgumentException("父节点不存在");
        if (name == null || name.trim().isEmpty()) throw new IllegalArgumentException("节点名不可为空");
        String trimmed = name.trim();
        for (SemNode c : p.children) {
            if (c.name.equals(trimmed)) throw new IllegalArgumentException("同级已有同名分支: " + trimmed);
        }
        SemNode n = new SemNode(trimmed, add, false, new ArrayList<SemNode>());
        p.children.add(n);
        otherLeaf(p);   // 首个实子节点落地即生成兜底叶：choice 每层请求恒含兜底选项，UI 同步可见
        return n;
    }

    /**
     * 补层增长 + 挂靠回填：新增判断节点后，把受影响存量逐条重判（每条 1 次请求）：
     * noul——父为内部节点 → 重判其兜底叶存量，P(yes)≥落位门控迁入新叶（挪出兜底），不过留兜底；
     * 父为叶（分化）→ 该叶全部正文重判，过门进新叶，不过进新建兜底叶。
     * choice——新增节点=父层新选项，受影响存量对父层整题（全部选项+兜底）重选，
     * 选中新选项且达采纳线迁入，否则留/落兜底。add 判据为属性解释；no 判据由 no 模板现场推导（仅 noul）。
     */
    public GrowReport growNode(String parent, String name, String add) throws IOException {
        SemNode p = find(root, parent);
        if (p == null) throw new IllegalArgumentException("父节点不存在: " + parent);
        return growNode(p, name, add, null);   // 按名生长不带候选主语（viz 手动）：验收题面退裸判据
    }

    /** 对象版生长：同名节点合法后按名定位有歧义，编排层一律优先走对象引用。
     *  subject=候选主语（生成端从存量推断，如无主语兜底长枝时标注归属主语）：入树即落指针——
     *  存量验收题面随对象指针拼主语行（「主语：S⏎判据」），验收失败 undoGrow 拆节点时指针一并撤销；
     *  收编成功后编排层 setNodeSubject 同值幂等。null=不带主语。 */
    public GrowReport growNode(SemNode p, String name, String add, String subject) throws IOException {
        String parent = p.name;
        bustQuestCache();   // 结构变了，查询缓存全部作废
        if (!choiceMode && (add == null || add.trim().isEmpty())) {
            throw new IllegalArgumentException("add 判据（属性解释）不可为空");
        }
        long t0Grow = System.currentTimeMillis();   // 动作流：生长验收（存量重判）整体耗时
        String addT = add != null ? add.trim() : "";
        String effRule = effectiveRuleOf(p);   // 父所在子树若有规则覆盖（如中文子树），重判沿用它

        // 叶分化判定：children 空且兜底叶无存量才是真叶——children 空但兜底挂着 doc（如无主语分区
        // 尚无真实分支时落兜底）按内部形态重判兜底存量；误判分化会把 affected 收成空 → 无重判 → 生长必回滚
        boolean differentiate = p.isLeaf() && (p.otherLeaf == null || p.otherLeaf.docs.isEmpty());
        List<Doc> affected = new ArrayList<Doc>(differentiate ? p.docs
                : (p.otherLeaf != null ? p.otherLeaf.docs : new ArrayList<Doc>()));
        SemNode target = addNode(p, name, addT.isEmpty() ? null : addT);
        if (subject != null && !subject.trim().isEmpty()) {
            target.subject = subject.trim();   // 候选主语验收前落指针：验收题面即带正确主语行（收编后编排层同值幂等）
        }
        GrowReport rep = new GrowReport(parent, target.name, p, target);

        try {
            return rejudgeGrowth(p, target, parent, addT, effRule, affected, differentiate, rep, t0Grow);
        } catch (IOException | RuntimeException failure) {
            SemNode source = differentiate ? p : otherLeaf(p);
            for (Doc d : affected) {
                d.leaves.remove(target.id);
                if (differentiate) d.leaves.remove(p.otherLeaf.id);
                d.leaves.add(source.id);
            }
            source.docs.clear();
            source.docs.addAll(affected);
            p.children.remove(target);
            if (differentiate) p.otherLeaf = null;
            throw failure;
        }
    }

    private GrowReport rejudgeGrowth(SemNode p, SemNode target, String parent, String addT,
            String effRule, List<Doc> affected, boolean differentiate, GrowReport rep, long t0Grow)
            throws IOException {
        if (choiceMode) {
            List<Step> discarded = new ArrayList<Step>();   // 回填轨迹不进任何报告，账单照记
            for (Doc d : affected) {
                ChoicePick pick = askChoice(p, d.content, effRule, Task.ADD, discarded);
                boolean pass = pick != null && pick.node == target;
                if (differentiate) {
                    p.docs.remove(d);
                    d.leaves.remove(p.id);
                } else {
                    SemNode other = p.otherLeaf;
                    other.docs.remove(d);
                    d.leaves.remove(other.id);
                }
                if (pass) {
                    target.docs.add(d);
                    d.leaves.add(target.id);
                } else if (differentiate) {
                    SemNode other = otherLeaf(p);
                    other.docs.add(d);
                    d.leaves.add(other.id);
                }   // 非分化且未过：留在兜底叶（指针未动）
                rep.moves.add(new Move(d.id, pick != null ? pick.prob : 0.0d, pass));
            }
            traceRejudge(rep, parent, addT, affected.size(), t0Grow);
            return rep;
        }

        if (differentiate) {
            SemNode other = otherLeaf(p);
            NoulSpec dimSpec = dimSpecOf(addT, p.add);   // 维度 score 题并入首条重判请求（一次请求双任务）
            for (Doc d : affected) {
                JudgeReply jr = judgeOne(d.content, target, addT, dimSpec);
                if (rep.dimProb == null) rep.dimProb = jr.dimProb;   // 首条顺带的维度分
                dimSpec = null;   // 仅首条带维度题，后续重判不再重复
                double prob = jr.prob;
                boolean pass = prob >= addGate;
                p.docs.remove(d);
                d.leaves.remove(p.id);
                if (pass) {
                    target.docs.add(d);
                    d.leaves.add(target.id);
                } else {
                    other.docs.add(d);
                    d.leaves.add(other.id);
                }
                rep.moves.add(new Move(d.id, prob, pass));
            }
        } else {
            SemNode other = p.otherLeaf;   // 兜底存量存在则必已建
            NoulSpec dimSpec = dimSpecOf(addT, p.add);
            for (Doc d : affected) {
                JudgeReply jr = judgeOne(d.content, target, addT, dimSpec);
                if (rep.dimProb == null) rep.dimProb = jr.dimProb;
                dimSpec = null;
                double prob = jr.prob;
                if (prob >= addGate) {
                    other.docs.remove(d);
                    d.leaves.remove(other.id);
                    target.docs.add(d);
                    d.leaves.add(target.id);
                    rep.moves.add(new Move(d.id, prob, true));
                } else {
                    rep.moves.add(new Move(d.id, prob, false));
                }
            }
        }
        traceRejudge(rep, parent, addT, affected.size(), t0Grow);
        return rep;
    }

    /** 追踪埋点：存量重判验收动作（act.rejudge，生长收编第一测）——逐条 P 值与移动结果。 */
    private void traceRejudge(GrowReport rep, String parent, String addT, int affectedN, long t0) {
        Map<String, Object> d = new LinkedHashMap<String, Object>();
        d.put("parent", parent);
        d.put("node", rep.node);
        d.put("add", addT);
        d.put("affected", Integer.valueOf(affectedN));
        List<Map<String, Object>> mv = new ArrayList<Map<String, Object>>();
        for (Move m : rep.moves) {
            Map<String, Object> mm = new LinkedHashMap<String, Object>();
            mm.put("docId", m.docId);
            mm.put("prob", Double.valueOf(m.prob));
            mm.put("moved", Boolean.valueOf(m.moved));
            mv.add(mm);
        }
        d.put("moves", mv);
        Trace.record(traceTag, "act.rejudge", "存量重判验收 · " + rep.moves.size() + " 条",
                d, null, null, 0, 0, System.currentTimeMillis() - t0);
    }

    /**
     * 生长回滚（growNode 的逆操作，零模型调用）：删掉刚长出的分支，把其收编的存量放回原位。
     * 本枝为父层唯一实子（父层原为叶，分化路径）→ 收编存量连同分化新建的兜底叶存量全部还原到父叶本身，
     * 父层回叶形态（空兜底叶连带撤掉）；否则（挂靠回填路径）→ 收编存量还原到父层兜底叶。
     * 与 removeNode 不同：不删任何文档、不受「兜底叶仍有落位」护栏限制（专为生长验收回滚用）。
     */
    public void undoGrow(String parentName, String nodeName) {
        SemNode p = find(root, parentName);
        undoGrow(p, p == null ? null : find(root, nodeName));
    }

    /** 对象版回滚：同名节点合法后按名定位有歧义，编排层一律传 growNode 报告里的对象引用。 */
    public void undoGrow(SemNode p, SemNode n) {
        bustQuestCache();   // 结构变了，查询缓存全部作废
        if (p == null || n == null || n.other || !p.children.contains(n)) {
            throw new IllegalArgumentException("回滚目标非法: " + (n == null ? "null" : n.name));
        }
        boolean toLeaf = p.children.size() == 1;   // 本枝是唯一实子 → 删除后父层回叶形态
        List<Doc> back = new ArrayList<Doc>(docsUnder(n));
        if (toLeaf && p.otherLeaf != null) back.addAll(p.otherLeaf.docs);
        for (Doc d : back) {
            stripFromSubtree(n, d);   // 从收编枝（及其子树）上摘下
            if (toLeaf) {
                if (p.otherLeaf != null) {   // 分化新建的兜底叶：存量一并还原到父叶
                    p.otherLeaf.docs.remove(d);
                    d.leaves.remove(p.otherLeaf.id);
                }
                p.docs.add(d);
                d.leaves.add(p.id);
            } else {
                SemNode o = otherLeaf(p);
                o.docs.add(d);
                d.leaves.add(o.id);
            }
        }
        p.children.remove(n);
        if (toLeaf && p.otherLeaf != null && p.otherLeaf.docs.isEmpty()) {
            p.otherLeaf = null;   // 分化新建的空兜底叶连带撤掉，父层回叶形态
        }
        Map<String, Object> d = new LinkedHashMap<String, Object>();
        d.put("parent", p.name);
        d.put("node", n.name);
        d.put("restored", Integer.valueOf(back.size()));
        d.put("toLeaf", Boolean.valueOf(toLeaf));
        Trace.record(traceTag, "act.rollback", "生长回滚 · " + n.name + "（还原 " + back.size() + " 条）",
                d, null, null, 0, 0, 0);
    }

    /** 全树扫描摘 doc（add 重落/removeDoc 用）：同名节点合法后按 doc.leaves 名定位有歧义，直接按对象摘。 */
    private static void sweepDoc(SemNode n, Doc d) {
        n.docs.remove(d);
        for (SemNode c : n.children) sweepDoc(c, d);
        if (n.otherLeaf != null) sweepDoc(n.otherLeaf, d);
    }

    /** 从 n 子树内的各叶上摘下 doc（含兜底叶；叶内指针与 doc 叶 id 指针双向清除）。 */
    private static void stripFromSubtree(SemNode n, Doc d) {
        if (n.isLeaf()) {
            n.docs.remove(d);
            d.leaves.remove(n.id);
            return;
        }
        for (SemNode c : n.children) stripFromSubtree(c, d);
        if (n.otherLeaf != null) stripFromSubtree(n.otherLeaf, d);
    }

    // ── 节点延伸（深度生长）：拥挤叶由 Server 编排在表锁外串行拆细，任意层可递复用 ──

    /** 延伸准备快照（表锁内调用）：延伸串行闭环每一轮的输入——目标含义、现有子分支、存量样本与待重判清单。 */
    public static final class ExtendPlan {
        public final String node;              // 延伸目标节点名
        public final String parentAdd;         // 目标节点属性解释（子类的公共上限，生成提示词 {parentAdd}）
        public final int totalDocs;            // 待整理存量条数
        public final List<String[]> siblings;  // 现有子分支 {name, add}（互斥基准，可能为空）
        public final List<String> samples;     // 存量均匀抽样（内容概述，生成器输入）
        public final List<String[]> affected;  // 全量待重判存量 {id, content}
        public final String rule;              // 有效 add 规则（重判沿用）

        ExtendPlan(String node, String parentAdd, int totalDocs, List<String[]> siblings,
                   List<String> samples, List<String[]> affected, String rule) {
            this.node = node;
            this.parentAdd = parentAdd;
            this.totalDocs = totalDocs;
            this.siblings = siblings;
            this.samples = samples;
            this.affected = affected;
            this.rule = rule;
        }
    }

    /**
     * 延伸目标校验 + 快照。目标=真实叶（拆直挂存量）或内部节点（拆其兜底叶存量），口径与 growNode
     * 受影响存量一致；兜底叶本身不可延伸（对其父节点触发）。choice 模式不支持：选项整题重选依赖
     * 树结构，锁外化代价高，手动与水位触发均拒绝。节点不存在抛 IllegalArgumentException。
     */
    public ExtendPlan planExtend(String nodeName, int sampleLimit) {
        return planExtend(nodeName == null ? null : find(root, nodeName.trim()), sampleLimit);
    }

    /** 对象版延伸快照：同名节点合法后按名定位有歧义，延伸链一律传对象引用。 */
    public ExtendPlan planExtend(SemNode n, int sampleLimit) {
        if (n == null) throw new IllegalArgumentException("节点不存在: null");
        if (choiceMode) throw new IllegalStateException("choice 表不支持延伸（仅 noul 多标签树）");
        if (n.other) throw new IllegalArgumentException("兜底叶不可直接延伸，请对其父节点触发");
        List<Doc> src = n.isLeaf() ? n.docs : (n.otherLeaf != null ? n.otherLeaf.docs : new ArrayList<Doc>());
        List<String[]> affected = new ArrayList<String[]>();
        for (Doc d : src) affected.add(new String[]{d.id, d.content});
        List<String> samples = new ArrayList<String>();
        if (!affected.isEmpty()) {   // 均匀步长抽样：整体代表性优于只取前 N 条
            int limit = Math.min(Math.max(sampleLimit, 1), affected.size());
            double step = (double) affected.size() / limit;
            for (int i = 0; i < limit; i++) samples.add(affected.get((int) (i * step))[1]);
        }
        List<String[]> siblings = new ArrayList<String[]>();
        for (SemNode c : n.children) {
            siblings.add(new String[]{c.name, c.add == null || c.add.trim().isEmpty() ? c.name : c.add});
        }
        return new ExtendPlan(n.name, n.add == null ? "" : n.add, affected.size(),
                siblings, samples, affected, effectiveRuleOf(n));
    }

    /** 延伸口径的存量条数（真实叶直挂数 / 内部节点兜底叶数）；非法目标（不存在/兜底叶/choice 表）返回 -1。水位触发检查用。 */
    public int extendDocCount(String nodeName) {
        return extendDocCount(nodeName == null ? null : find(root, nodeName.trim()));
    }

    /** 对象版存量条数：同名节点合法后按名定位有歧义，水位触发一律传落位叶对象。 */
    public int extendDocCount(SemNode n) {
        if (choiceMode || n == null || n.other) return -1;
        return n.isLeaf() ? n.docs.size() : (n.otherLeaf != null ? n.otherLeaf.docs.size() : 0);
    }

    /** 延伸发布首个子节点时先转存父叶内容。即使某次重判超时或中途存档，也始终有有效落位。 */
    void parkForExtension(SemNode parent) {
        if (parent.isLeaf() || parent.docs.isEmpty()) return;
        SemNode fallback = otherLeaf(parent);
        for (Doc d : parent.docs) {
            d.leaves.remove(parent.id);
            if (d.leaves.add(fallback.id)) fallback.docs.add(d);
        }
        parent.docs.clear();
        bustQuestCache();
    }

    /**
     * 延伸逐条落位（表锁内短临界区调用）：一条存量按新子枝判定结果移动——P≥门从原位（真实叶或
     * 父层兜底叶）迁入新枝返回 true；不过门从真实叶落进兜底叶（与 growNode 口径一致）、已在兜底
     * 原地不动返回 false。doc 已被并发增删或节点缺失返回 false（留待下一轮快照自然收正）。
     */
    public boolean moveJudged(String nodeName, String docId, String targetName, double prob) {
        return moveJudged(find(root, nodeName), docId, find(root, targetName), prob);
    }

    /** 对象版逐条落位：同名节点合法后按名定位有歧义，延伸链一律传对象引用。 */
    public boolean moveJudged(SemNode p, String docId, SemNode t, double prob) {
        if (p == null || t == null || !p.children.contains(t) || !t.isLeaf()) return false;
        Doc d = docIndex.get(docId);
        if (d == null) return false;
        boolean fromLeaf = p.docs.contains(d);
        if (!fromLeaf && (p.otherLeaf == null || !p.otherLeaf.docs.contains(d))) return false;
        if (prob >= addGate) {   // 延伸迁移过落位门控（与 growNode 存量重判同口径）
            if (fromLeaf) {
                p.docs.remove(d);
                d.leaves.remove(p.id);
            } else {
                p.otherLeaf.docs.remove(d);
                d.leaves.remove(p.otherLeaf.id);
            }
            t.docs.add(d);
            d.leaves.add(t.id);
            return true;
        }
        if (fromLeaf) {
            p.docs.remove(d);
            d.leaves.remove(p.id);
            SemNode o = otherLeaf(p);
            o.docs.add(d);
            d.leaves.add(o.id);
        }
        return false;
    }

    /** 父子树有效 add 规则（有覆盖用覆盖，无则全局）——growNode 与 planExtend 共用。 */
    private String effectiveRuleOf(SemNode n) {
        List<SemNode> pathNodes = new ArrayList<SemNode>();
        if (findNodePath(root, n, pathNodes)) {
            for (int i = pathNodes.size() - 1; i >= 0; i--) {
                if (pathNodes.get(i).ruleAdd != null) return pathNodes.get(i).ruleAdd;
            }
        }
        return ruleAdd;
    }

    /**
     * 单题重判结果：prob=目标节点 P(yes)；dimProb=维度 score 题期望分（未带维度题或 refusal 时 null）。
     */
    public static final class JudgeReply {
        public final double prob;
        public final Double dimProb;

        JudgeReply(double prob, Double dimProb) {
            this.prob = prob;
            this.dimProb = dimProb;
        }
    }

    /** 维度 score 题组装：只要求新枝判据非空（ROOT 层生长无父基准也照样打分存档，供后续作父基准）；
     * 判据空（choice 链）返回 null（维度题缺席 → 验收降级放行）。 */
    private NoulSpec dimSpecOf(String childAdd, String parentAdd) throws IOException {
        if (childAdd == null || childAdd.trim().isEmpty()) return null;
        return promptsOrThrow().dimSpec(childAdd);
    }

    /** score 期望分统一保留三位小数（维度分展示/存档/比较共用精度）。 */
    private static double round3(double v) {
        return Math.round(v * 1000.0d) / 1000.0d;
    }

    /** 单题重判（增长回填与延伸编排用），计入账单。存量验收请求无 state（rule/content 均不带）：
     * 被判内容拼入题目（addCriterion 模板中的「这条内容」替换为内容原文），全是 question。
     * add 判据=属性解释，add 判据模板包裹、no 判据模板现场推导。纯参数化不读树结构：
     * 延伸编排可在表锁外调用，账单累加同步保证并发安全。同名合法后按名取主语指针有歧义，
     * 编排层一律走对象版（judgeOne(SemNode,…)）。
     *
     * @param dimSpec 维度 score 题（非 null 时同一请求附加一道 __dim__ 题，score 期望分=新枝判据维度分；
     *                null=不带）
     */
    public JudgeReply judgeOne(String content, String name, String add,
                               NoulSpec dimSpec) throws IOException {
        return judgeOne(content, find(root, name), add, dimSpec);
    }

    /** 对象版单题重判：验收题面判据随节点对象取主语指针（withSubject，§2.2）——同名合法后按名定位有歧义，
     *  新枝验收必须用新枝自己的指针（按名 find 会命中先序同名节点、拼上别人的主语行）。node 可 null
     *  （题面退裸判据）；锁外调用安全：只读 node.subject 字段，不遍历树结构。
     *
     * @param dimSpec 维度 score 题（非 null 时同一请求附加一道 __dim__ 题，score 期望分=新枝判据维度分；
     *                null=不带）
     */
    public JudgeReply judgeOne(String content, SemNode node, String add,
                               NoulSpec dimSpec) throws IOException {
        final Prompts ps = promptsOrThrow();
        LinkedHashMap<String, NoulSpec> qs = new LinkedHashMap<String, NoulSpec>();
        String subj = node == null ? null : node.subject;   // 主语指针随对象：题面判据动态拼主语（withSubject，§2.2）；no 种子保持裸判据
        String nodeName = node == null ? "" : node.name;
        qs.put(nodeName, new NoulSpec(null, ps.rejudgeCriterion(withSubject(subj, add), nodeName, content),
                add, ps.noulNoHan, ps.noulNoLatin));
        if (dimSpec != null) qs.put("__dim__", dimSpec);
        long t0 = System.currentTimeMillis();
        NoulReply r;
        try {
            r = backend.noul(null, null, qs);   // 无 state：内容已拼入题目，rule 不用于存量验收
        } catch (IOException e) {
            Map<String, Object> d = new LinkedHashMap<String, Object>();
            d.put("task", "rejudge");
            d.put("node", nodeName);
            d.put("content", clip(content));
            d.put("questions", qsDetail(qs));
            d.put("error", String.valueOf(e.getMessage()));
            traceLlm("llm.decision", "存量重判失败 @ " + nodeName, d, null, t0);
            throw e;
        }
        Map<String, Object> d = new LinkedHashMap<String, Object>();
        d.put("task", "rejudge");
        d.put("node", nodeName);
        d.put("content", clip(content));
        d.put("questions", qsDetail(qs));
        Double pv0 = r.probs.get(nodeName);
        d.put("prob", pv0 == null ? Double.valueOf(0.0d) : pv0);
        if (dimSpec != null && r.probs.get("__dim__") != null)
            d.put("dim", round3(r.probs.get("__dim__")));   // 同请求顺带的维度 score 期望分（三位小数）
        traceLlm("llm.decision", "存量重判 @ " + nodeName, d, r, t0);
        synchronized (this) {   // 延伸线程在表锁外调用：账单计数并发安全
            requests++;
            totalIn += r.inputTokens;
            totalOut += r.outputTokens;
            totalLatency += r.latencyMs;
            totalCost += r.cost;
        }
        Double p = r.probs.get(nodeName);
        Double dp = dimSpec == null ? null : r.probs.get("__dim__");
        return new JudgeReply(p == null ? 0.0d : p.doubleValue(), dp == null ? null : round3(dp));
    }

    /**
     * 维度双题打分（延伸链验收用）：一次决策请求两道 score 题（父判据 + 子判据各一题，共用 state、
     * 无 rule——维度打分无判定规则语义），score 期望分即维度分（0~5 精确小数，方向一致：分数越高粒度越细）。
     * 题目不含对判据的递进约束，child > parent 由调用方完成。计入账单，表锁外可调。
     *
     * @return double[]{parentDim, childDim}
     */
    public double[] judgeDimPair(String parentAdd, String childAdd) throws IOException {
        final Prompts ps = promptsOrThrow();
        LinkedHashMap<String, NoulSpec> qs = new LinkedHashMap<String, NoulSpec>();
        qs.put("q_parent", ps.dimSpec(parentAdd));
        qs.put("q_child", ps.dimSpec(childAdd));
        long t0 = System.currentTimeMillis();
        NoulReply r;
        try {
            r = backend.noul(parentAdd == null ? "" : parentAdd, null, qs);   // state 不带 rule
        } catch (IOException e) {
            Map<String, Object> d = new LinkedHashMap<String, Object>();
            d.put("task", "dim");
            d.put("parent", clip(parentAdd));
            d.put("child", clip(childAdd));
            d.put("questions", qsDetail(qs));
            d.put("error", String.valueOf(e.getMessage()));
            traceLlm("llm.decision", "维度打分失败", d, null, t0);
            throw e;
        }
        Double pd = r.probs.get("q_parent");
        Double cd = r.probs.get("q_child");
        double pdv = pd == null ? 0.0d : round3(pd);
        double cdv = cd == null ? 0.0d : round3(cd);
        Map<String, Object> d = new LinkedHashMap<String, Object>();
        d.put("task", "dim");
        d.put("parent", clip(parentAdd));
        d.put("child", clip(childAdd));
        d.put("questions", qsDetail(qs));
        d.put("parentDim", pdv);
        d.put("childDim", cdv);
        traceLlm("llm.decision", "维度打分（延伸验收） → 父 " + pdv + " / 子 " + cdv, d, r, t0);
        synchronized (this) {
            requests++;
            totalIn += r.inputTokens;
            totalOut += r.outputTokens;
            totalLatency += r.latencyMs;
            totalCost += r.cost;
        }
        return new double[]{pdv, cdv};
    }

    // ── 修改节点：改名 + 判据编辑（零模型调用） ─────────────────────

    /** 修改报告：节点 id / 旧名 / 新名 / 生效属性解释 / 父节点名（可视化刷新与编辑记录 id 化用）。 */
    public static final class EditReport {
        public final String oldName;
        public String newName;
        public String add;
        public String parent;
        public String id;   // 被改节点的稳定 id：编辑记录回放按 id 精确重演，同名节点不串

        EditReport(String oldName) {
            this.oldName = oldName;
            this.newName = oldName;
        }
    }

    /**
     * 修改节点：改名与 add 判据（属性解释）编辑，零模型调用。
     * 叶改名无需动落位指针（doc.leaves 存节点 id，跨改名稳定）；内部节点改名连带重命名其已创建的兜底叶。
     * 改判据不重判已落位数据（判据语义变了，落位由后续 add/quest 自然收正或 --reseed 重跑）。
     * no 判据由 no 模板现场推导，不存储、不可编辑。
     */
    /** 修改节点（viz 手动）：同名合法后按名定位有歧义，编排层一律走路径版 editNode(List,…)。 */
    public EditReport editNode(String name, String newName, String add) {
        if (name == null || name.trim().isEmpty()) throw new IllegalArgumentException("节点名不可为空");
        return editNode(find(root, name.trim()), newName, add);
    }

    /** 对象版修改：路径用 findObjPath 上溯（同名安全，兄弟查重查的是真父层）。 */
    public EditReport editNode(SemNode n, String newName, String add) {
        bustQuestCache();   // 判据/名字变了，缓存结果与重跑慢路不再一致
        if (n == null) throw new IllegalArgumentException("节点不存在");
        if (n == root) throw new IllegalArgumentException("根节点不可修改");
        if (n.other) throw new IllegalArgumentException("兜底叶不参与判定请求，无判据可改；名称跟随父节点，随父节点连带管理");
        EditReport rep = new EditReport(n.name);
        rep.id = n.id;

        List<SemNode> pathNodes = new ArrayList<SemNode>();
        if (findObjPath(root, n, pathNodes) && pathNodes.size() >= 2) {
            rep.parent = pathNodes.get(pathNodes.size() - 2).name;
        }
        SemNode parentNode = pathNodes.size() >= 2 ? pathNodes.get(pathNodes.size() - 2) : null;

        if (newName != null && !newName.trim().isEmpty() && !newName.trim().equals(n.name)) {
            String nn = newName.trim();
            if (parentNode != null) {   // 同级查重：判定协议按节点名出题（同层同名词题键互相覆盖会静默丢分支）；跨层/跨分区允许同名，判据区分
                for (SemNode c : parentNode.children) {
                    if (c != n && c.name.equals(nn)) throw new IllegalArgumentException("同级已有同名分支: " + nn);
                }
            }
            n.name = nn;
            rep.newName = nn;
            if (n.otherLeaf != null) {   // 兜底叶随父唯一（兄弟查重已保证 nn+SUFFIX 不与同级冲突），直接改
                n.otherLeaf.name = nn + OTHER_SUFFIX;
            }
            // doc.leaves 存节点 id：改名无需动落位指针（跨改名/融合/重组稳定）
        }
        if (add != null && !add.trim().isEmpty()) {
            n.add = add.trim();
        }
        rep.add = n.add;
        return rep;
    }

    // ── 删除：剪除子树 + 清理落位 ──────────────────────────────────

    /** 删除报告：被移除的节点名（父先于子，含各级兜底叶）与被清理的文档 id。 */
    public static final class RemoveReport {
        public final String parent;
        public final List<String> removed = new ArrayList<String>();
        public final List<String> removedIds = new ArrayList<String>();   // 被移除节点 id：grown/edits 记录与 doc.leaves 指针按 id 精确清理
        public final List<String> docsRemoved = new ArrayList<String>();

        RemoveReport(String parent) {
            this.parent = parent;
        }
    }

    /**
     * 删除节点及其整个子树（含各级兜底叶）：子树各叶上的落位指针一并清理；
     * 文档因此不再挂任何叶的（孤儿正文）从索引移除并记入 docsRemoved。
     * 根节点与兜底叶不可直接删除（兜底叶随父节点连带移除）。
     */
    /** 删除节点（viz 手动）：同名合法后按名定位有歧义，编排层一律走路径版 removeNode(List)。 */
    public RemoveReport removeNode(String name) {
        if (name == null || name.trim().isEmpty()) throw new IllegalArgumentException("节点名不可为空");
        return removeNode(find(root, name.trim()));
    }

    /** 对象版删除：路径用 findObjPath 上溯（同名安全）。根节点与兜底叶不可直接删（兜底叶随父连带移除）。 */
    public RemoveReport removeNode(SemNode target) {
        bustQuestCache();   // 结构变了，查询缓存全部作废
        if (target == null) throw new IllegalArgumentException("节点不存在");
        if (target == root) throw new IllegalArgumentException("根节点不可删除");
        if (target.other) {
            throw new IllegalArgumentException("兜底叶不可单独删除——删除其父节点即可连带移除");
        }
        List<SemNode> path = new ArrayList<SemNode>();
        if (!findObjPath(root, target, path)) throw new IllegalArgumentException("节点不存在: " + target.name);
        SemNode parent = path.get(path.size() - 2);
        if (parent.children.size() == 1 && parent.otherLeaf != null && !parent.otherLeaf.docs.isEmpty()) {
            throw new IllegalArgumentException("不可删除: " + target.name + " 是 " + parent.name
                    + " 下最后一个实子节点，且其兜底叶仍有 " + parent.otherLeaf.docs.size()
                    + " 条落位——先处理兜底数据（否则快照回放会丢落位）");
        }

        RemoveReport rep = new RemoveReport(parent.name);
        collectNames(target, rep.removed);
        collectIds(target, rep.removedIds);   // 节点 id 集：doc.leaves 指针与 grown/edits 记录按 id 精确清理（同名不误伤）

        for (Doc d : new ArrayList<Doc>(docIndex.values())) {
            if (d.leaves.removeAll(rep.removedIds) && d.leaves.isEmpty()) {
                docIndex.remove(d.id);
                rep.docsRemoved.add(d.id);
            }
        }
        if (!rep.docsRemoved.isEmpty()) detachSubjectDocs(new LinkedHashSet<>(rep.docsRemoved));
        parent.children.remove(target);
        if (parent.children.isEmpty() && parent.otherLeaf != null && parent.otherLeaf.docs.isEmpty()) {
            parent.otherLeaf = null;   // 层回到叶形态：空兜底叶连带撤掉（有落位时上方护栏已拒删）
        }
        return rep;
    }

    /** 收集 node 及其全部子孙的名字（含各内部节点的兜底叶），父先于子。 */
    private static void collectNames(SemNode n, List<String> out) {
        out.add(n.name);
        for (SemNode c : n.children) collectNames(c, out);
        if (n.otherLeaf != null) collectNames(n.otherLeaf, out);
    }

    /** 收集 node 及其全部子孙的节点 id（含各级兜底叶）：删除时清 doc.leaves 指针与 grown/edits 记录。 */
    private static void collectIds(SemNode n, Collection<String> out) {
        out.add(n.id);
        for (SemNode c : n.children) collectIds(c, out);
        if (n.otherLeaf != null) collectIds(n.otherLeaf, out);
    }

    /** SemNode 版路径查找：找到返回 true，path 即根到目标。 */
    private static boolean findNodePath(SemNode n, SemNode target, List<SemNode> path) {
        path.add(n);
        if (n == target) return true;
        for (SemNode c : n.children) {
            if (findNodePath(c, target, path)) return true;
        }
        if (n.otherLeaf != null && findNodePath(n.otherLeaf, target, path)) return true;
        path.remove(path.size() - 1);
        return false;
    }

    // ── 内部 ────────────────────────────────────────────────────────

    /** 动作流归属表 id 回填（SemQuestServer 建表/迁移时调用）。 */
    public void setTraceTag(String tableId) {
        this.traceTag = tableId;
    }

    /** noul 问题规格 → detail 键值（每分支：判据文本 + 短指令；完整 req/resp 体在事件外层）。 */
    private static Map<String, Object> qsDetail(LinkedHashMap<String, NoulSpec> qs) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        for (Map.Entry<String, NoulSpec> en : qs.entrySet()) {
            Map<String, Object> q = new LinkedHashMap<String, Object>();
            q.put("criterion", en.getValue().yes);
            q.put("instructions", en.getValue().instructions);
            if (en.getValue().scoreCriteria != null) {
                q.put("type", "score");
                q.put("criteria", en.getValue().scoreCriteria);   // score 题展示档位选项
            } else {
                q.put("no", en.getValue().no);
            }
            out.put(en.getKey(), q);
        }
        return out;
    }

    /** 内容/查询文本截断（detail 用；完整原文在 act.add / act.quest 事件 detail 里也截断，防动作流单条过大）。 */
    private static String clip(String s) {
        if (s == null) return "";
        return s.length() > 120 ? s.substring(0, 120) + "…" : s;
    }

    /** 追踪埋点：模型调用事件（llm.*）。req/resp 体取自 Http.LAST_POST 线程捕获；r 为 null 表示调用失败。 */
    private void traceLlm(String type, String title, Map<String, Object> detail,
                          NoulReply r, long t0) {
        detail = new LinkedHashMap<String,Object>(detail);
        if (r != null) {
            detail.put("upstreamCostUsd", r.costReported ? r.cost : null);
            detail.put("requestId", r.requestId);
        }
        String[] cap = Http.LAST_POST.get();
        Trace.record(traceTag, type, title, detail,
                cap == null ? null : cap[1], cap == null ? null : cap[2],
                r == null ? 0 : r.inputTokens, r == null ? 0 : r.outputTokens,
                System.currentTimeMillis() - t0);
    }

    private NoulReply ask(String taskName, String nodeName, String content, String rule,
                          LinkedHashMap<String, NoulSpec> qs, List<Step> steps) throws IOException {
        long t0 = System.currentTimeMillis();
        NoulReply r;
        try {
            r = backend.noul(content, rule, qs);
        } catch (IOException e) {
            Map<String, Object> detail = new LinkedHashMap<String, Object>();
            detail.put("task", taskName);
            detail.put("node", nodeName);
            detail.put("content", clip(content));
            detail.put("questions", qsDetail(qs));
            detail.put("error", String.valueOf(e.getMessage()));
            traceLlm("llm.decision", taskName + " 判定失败 @ " + nodeName, detail, null, t0);
            throw e;
        }
        Map<String, Object> detail = new LinkedHashMap<String, Object>();
        detail.put("task", taskName);
        detail.put("node", nodeName);
        detail.put("content", clip(content));
        detail.put("questions", qsDetail(qs));
        detail.put("probs", r.probs);
        String label = taskName + " 批量判定";
        if ("多挂复核".equals(taskName)) {
            detail.put("rejectBelow", Math.min(extraReject,addGate));
            detail.put("strong", extraStrong);
        } else if ("reduce-example".equals(taskName)) {
            label = "降维样本落位复核（add）";
            detail.put("addGate", addGate);
        } else if ("reduce-check".equals(taskName)) {
            label = "降维判据包含验收";
            detail.put("dimContainGate", dimContainGate);
        } else if ("search".equals(taskName)) {
            detail.put("questGate", questGate);
            if (catScopeOn) detail.put("questCatGate", questCatGate);
        }
        traceLlm("llm.decision", label + " @ " + nodeName + "（" + qs.size() + " 题）", detail, r, t0);
        steps.add(new Step(nodeName, r));
        synchronized (this) {
            requests++;
            totalIn += r.inputTokens;
            totalOut += r.outputTokens;
            totalLatency += r.latencyMs;
            totalCost += r.cost;
        }
        return r;
    }

    /** 内部节点的兜底叶（懒创建）。不参与判定请求，故无判据（add 置 null，可视化不展示）。 */
    private SemNode otherLeaf(SemNode node) {
        if (node.otherLeaf == null) {
            node.otherLeaf = new SemNode(node.name + OTHER_SUFFIX, null, true,
                    new ArrayList<SemNode>());
        }
        return node.otherLeaf;
    }

    /** 节点名是否存在（快照回放判重用）。 */
    public boolean hasNode(String name) {
        return name != null && find(root, name.trim()) != null;
    }

    /** parent 下是否已有同名实子（回放 grown 判重用：同名跨层/跨分区合法后，全树判重会误跳同名新枝）。 */
    public boolean hasNodeUnder(String parent, String name) {
        return hasNodeUnder(parent == null ? null : find(root, parent.trim()), name);
    }

    /** 对象版同名实子判重：同名合法后按名定位父层有歧义，回放一律传对象引用。 */
    public boolean hasNodeUnder(SemNode p, String name) {
        if (p == null || name == null) return false;
        for (SemNode c : p.children) if (c.name.equals(name.trim())) return true;
        return false;
    }

    /** 按名取节点对象（先序第一个同名命中）：回放/防御场景用；viz 读写一律走路径定位 nodeAt。 */
    public SemNode nodeOf(String name) {
        return name == null ? null : find(root, name.trim());
    }

    /** 按节点 id 取节点（grown/edits 回放与删除清理的精确引用；同名消歧，不存在返回 null）。 */
    public SemNode nodeById(String id) {
        return id == null ? null : findById(root, id);
    }

    /** 路径定位（viz 消歧主通道）：从 ROOT 起逐层取直子（childIn），路径不含 ROOT 本身；
     *  任一层缺失返回 null。同名节点靠祖先链唯一化，viz 全部读写接口以路径定位为准。 */
    public SemNode nodeAt(List<String> path) {
        if (path == null || path.isEmpty()) return null;
        SemNode n = root;
        for (String seg : path) {
            SemNode c = childIn(n, seg);
            if (c == null && n.otherLeaf != null && n.otherLeaf.name.equals(seg)) c = n.otherLeaf;   // 兜底叶不在 children：路径段允许命中宿主节点的 _OTHER
            if (c == null) return null;
            n = c;
        }
        return n;
    }

    private static SemNode find(SemNode n, String name) {
        if (n.name.equals(name)) return n;
        for (SemNode c : n.children) {
            SemNode r = find(c, name);
            if (r != null) return r;
        }
        return n.otherLeaf != null ? find(n.otherLeaf, name) : null;
    }

    /** 按节点 id 定位（doc 落位指针 doc.leaves 的持久化引用）：递归扫描，找不到返回 null。 */
    private static SemNode findById(SemNode n, String id) {
        if (n.id.equals(id)) return n;
        for (SemNode c : n.children) {
            SemNode r = findById(c, id);
            if (r != null) return r;
        }
        return n.otherLeaf != null ? findById(n.otherLeaf, id) : null;
    }

    /** 全树节点 id→名字映射（快照 leaves/直取 viaLeaves/removeDoc 返回值反查展示名）。 */
    private static void collectIdNames(SemNode n, Map<String, String> acc) {
        acc.put(n.id, n.name);
        for (SemNode c : n.children) collectIdNames(c, acc);
        if (n.otherLeaf != null) collectIdNames(n.otherLeaf, acc);
    }

    /** 按叶名定位叶：真实叶须已存在；X_OTHER 在 X 为内部节点时懒创建。 */
    private SemNode resolveLeaf(String name) {
        if (name.endsWith(OTHER_SUFFIX)) {
            String parent = name.substring(0, name.length() - OTHER_SUFFIX.length());
            SemNode p = find(root, parent);
            return p != null && !p.isLeaf() ? otherLeaf(p) : null;
        }
        SemNode n = find(root, name);
        return n != null && n.isLeaf() ? n : null;
    }

    // ── 维度存取（生长验收打分回存；不影响判定路径） ────────────────

    /** 节点维度分（0=未评；0~5，越低越宽泛越高越细致，统一保留三位小数）。节点不存在返回 0。 */
    public double dimOf(String nodeName) {
        return dimOf(nodeName == null ? null : find(root, nodeName.trim()));
    }

    /** 对象版读维度分：同名节点合法后按名定位有歧义，验收链一律传对象引用。 */
    public double dimOf(SemNode n) {
        return n == null || n.dim <= 0 ? 0.0d : round3(n.dim);   // 历史满精度存档读取时也归一三位
    }

    /** 写入节点维度分（统一三位小数；不影响判定路径，不清查询缓存；生长/延伸验收通过后回存，重启回放零模型恢复）。 */
    public void setDim(String nodeName, double dim) {
        setDim(nodeName == null ? null : find(root, nodeName.trim()), dim, nodeName);
    }

    /** 对象版写维度分：同名节点合法后按名定位有歧义，验收链一律传对象引用。 */
    public void setDim(SemNode n, double dim) {
        setDim(n, dim, n == null ? null : n.name);
    }

    private void setDim(SemNode n, double dim, String forErr) {
        if (n == null) throw new IllegalArgumentException("节点不存在: " + forErr);
        n.dim = Math.min(5.0d, Math.max(0.0d, round3(dim)));
    }

    /** 读节点属性解释（无此节点或未配置回 null；ROOT 判据为 null）。供生长语境包取父判据。 */
    public String nodeAdd(String nodeName) {
        return nodeAdd(nodeName == null ? null : find(root, nodeName.trim()));
    }

    /** 对象版读属性解释：同名节点合法后按名定位有歧义，生长语境一律传对象引用。 */
    public String nodeAdd(SemNode n) {
        return n == null ? null : n.add;
    }

    // ── 落位指针一致性（悬空自愈） ─────────────────────────────────

    /** 一条悬空指针：docId + 指向已不存在节点的叶名。 */
    public static final class DanglingLeaf {
        public final String docId;
        public final String leaf;

        DanglingLeaf(String docId, String leaf) {
            this.docId = docId;
            this.leaf = leaf;
        }
    }

    /**
     * 悬空叶指针清单（零模型调用）：doc.leaves 里 findById 不可达的叶 id。
     * 成因：异常中断把落位中间态固化进快照 / 回放对缺失叶静默跳过——载入后校验自愈用。
     */
    public List<DanglingLeaf> danglingLeaves() {
        List<DanglingLeaf> out = new ArrayList<DanglingLeaf>();
        for (Doc d : docIndex.values()) {
            for (String ln : d.leaves) {
                if (findById(root, ln) == null) out.add(new DanglingLeaf(d.id, ln));
            }
        }
        return out;
    }

    /** 摘除全部悬空叶指针（自愈，零模型调用），返回摘除清单；无悬空返回空表。 */
    public List<DanglingLeaf> detachDanglingLeaves() {
        List<DanglingLeaf> out = danglingLeaves();
        if (out.isEmpty()) return out;
        for (DanglingLeaf d : out) {
            Doc doc = docIndex.get(d.docId);
            if (doc != null) doc.leaves.remove(d.leaf);
        }
        return out;
    }

    /** 递归为所有内部节点预创建兜底叶（持久化载入后 find/findPath 可达）。 */
    private void ensureOthers(SemNode n) {
        if (n.isLeaf()) return;
        otherLeaf(n);
        for (SemNode c : n.children) ensureOthers(c);
    }

    /** 根到 name 的路径名累积；找到返回 true（acc 即路径），未找到回溯并返回 false。 */
    private static boolean findPath(SemNode n, String name, List<String> acc) {
        acc.add(n.name);
        if (n.name.equals(name)) return true;
        for (SemNode c : n.children) {
            if (findPath(c, name, acc)) return true;
        }
        if (n.otherLeaf != null && findPath(n.otherLeaf, name, acc)) return true;
        acc.remove(acc.size() - 1);
        return false;
    }

    /** 节点 → 可 JSON 化 Map：结构 + 判据 + docCount（不含正文）。 */
    private Map<String, Object> nodeMap(SemNode n) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", n.name);
        m.put("leaf", n.isLeaf());
        m.put("other", n.other);
        if (n.add != null) m.put("add", n.add);
        if (n.admission!=null) n.admission.writeTo(m);
        if (n.dim > 0) m.put("dim", round3(n.dim));   // 展示统一三位小数
        if (n.subject != null) m.put("subject", n.subject);
        m.put("docCount", n.docs.size());
        List<Object> children = new ArrayList<Object>();
        for (SemNode c : n.children) children.add(nodeMap(c));
        if (showFallback(n)) children.add(nodeMap(n.otherLeaf));
        if (!children.isEmpty()) m.put("children", children);
        return m;
    }

    /** 供 Demo 打印的树形概览。 */
    public String treeView() {
        StringBuilder sb = new StringBuilder();
        view(root, 0, sb);
        return sb.toString();
    }

    private void view(SemNode n, int depth, StringBuilder sb) {
        for (int i = 0; i < depth; i++) sb.append("  ");
        sb.append(n.isLeaf() ? "· " : "├ ").append(n.name);
        if (n.other) sb.append(" (兜底)");
        if (n.isLeaf() && !n.docs.isEmpty()) sb.append("  [" + n.docs.size() + " docs]");
        sb.append('\n');
        for (SemNode c : n.children) view(c, depth + 1, sb);
        if (n.otherLeaf != null) view(n.otherLeaf, depth + 1, sb);
    }
}
