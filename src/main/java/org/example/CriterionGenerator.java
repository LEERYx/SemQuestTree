package org.example;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 判据生成器：add 落兜底（树里没有能承接这条内容的类别）时，由通用生成模型为该层提出新分支（名字 + 判据），
 * 供 server 侧生长编排验收后入树。判定后端只判分不产文——写判据是另一种能力，与判定后端分离。
 *
 * <p>实现两个：
 * <ul>
 *   <li>{@link OpenRouterGenerator}——openrouter chat completions 端点（通用生成模型；
 *       凭据复用 openrouter.apikey，模型经 growth.model 配置，落兜底生长提示词经 growth.prompt 配置、
 *       节点延伸提示词经 growth.extend.prompt 配置——两者值均为提示词文件路径（构造时读取，文件内容即模板，
 *       层级无关——不写死「第几层」，只约束「比父节点细一层」，任意深度可递复用；缺失/空白即抛错，
 *       由生长编排记入 growthStep.failed）；
 *       免费模型即零成本生长；思考型模型可用 growth.maxTokens 限输出、growth.thinking 控推理力度，
 *       落兜底那一次生成从几十秒降到几秒）
 *   <li>{@link MockGenerator}——零 token 确定性生成（mock 判定沙箱与 E2E 用）：
 *       名字取触发样本的尾三字，验收时（mock 按子串匹配）查询含该名字即可命中
 * </ul>
 *
 * <p>生成只是建议：server 侧会在 growNode 的存量重判里查本条是否收编做验收，收编不了当场回滚，分支不会留在树里。
 */
public interface CriterionGenerator {

    /** 一次生成的产物与账单：branches 为空 = 生成方认为无值得生长的区分。每项 {name, add 属性解释,
     *  subject 字面主语（未要求抽取或无法指明时为 null，
     *  仅 grow/extend 两类生成输出，reduce 系恒 null）}。 */
    final class GrowthResult {
        public final List<String[]> branches = new ArrayList<String[]>();   // 每项 {name, add 属性解释}
        public int inputTokens;
        public int outputTokens;
        public long latencyMs;
    }

    /**
     * 为层 parentName 提出至多 maxNew 个新分支。
     *
     * @param parentAdd  父节点属性解释（子类的公共上限；ROOT 层为空串）——生成须在其之内再收一层
     * @param siblings   现有兄弟分支（每项 {name, add 属性解释}，判据空回名字）——生成须与其不重叠
     * @param nearMisses 高分落选信号：本层未过落位门控但 P 值相对高的分支判据行——生成须避开这些相近含义
     * @param samples    落兜底的正文（同步生长时就是触发本条内容）
     * @param injectSubject 未命中已知主语时，随判据提取可指明的主语。允许返回空串。
     */
    GrowthResult generate(String parentName, String parentAdd,
                          List<String[]> siblings, List<String> nearMisses, List<String> samples, int maxNew,
                          boolean injectSubject)
            throws IOException;

    /**
     * 延伸生成：为拥挤节点 parentName 提出 1 个更细的子分支（串行闭环每轮一次，siblings 恒为最新状态）。
     * parentAdd=父节点属性解释（子类的公共上限，提示模型粒度要再收一层）；
     * totalDocs=待整理存量条数；samples=存量样本（内容概述，模型从中挑最大且内部相似的一簇）；
     * subject=父层主语名（画像行「主语：」字段）；
     * subjectProfile=主语画像（父层主语指针非空时传入；模板 {profileLine} 行有画像才拼出「主语：名+画像」，无画像整行不出现防污染注意力）；
     * injectSubject=主语口径注入开关（父层无主语才注入 subject 规则，子分支字段随开关增减）。
     */
    GrowthResult generateExtend(String parentName, String parentAdd, int totalDocs,
                                List<String[]> siblings, List<String> samples, String subject,
                                String subjectProfile, boolean injectSubject) throws IOException;

    /** 降维抽父：为同主语种子对 group（每项 {name, add}）
     *  提出 1 个公共上位父分支（{name, add}），层满腾名额用；语义无法归纳时 branches 返回空。
     *  subject=仓主语名、profile=仓主语画像（主语隔离分簇产物；{profileLine} 行有画像才拼出
     *  「主语：名+画像」，无画像整行不出现）。 */
    GrowthResult reduce(String parentName, int limit, List<String[]> group, String subject, String profile) throws IOException;

    /** 旧生成器可沿用原接口，编排层对所有实现执行相同的字数检查。 */
    default GrowthResult reduce(String parentName, int limit, List<String[]> group, String subject,
                                String profile, int maxChars) throws IOException {
        return reduce(parentName, limit, group, subject, profile);
    }

    /** fails 给出需修订的种子，passed 给出需保留的范围，why 包含原因和反例。 */
    GrowthResult reduceFix(String parentName, int limit, String name, String add,
                           List<String[]> fails, List<String> passed, String why, String subject,
                           String profile) throws IOException;

    default GrowthResult reduceFix(String parentName, int limit, String name, String add,
                                    List<String[]> fails, List<String> passed, String why, String subject,
                                    String profile, int maxChars) throws IOException {
        return reduceFix(parentName, limit, name, add, fails, passed, why, subject, profile);
    }

    /**
     * 主语画像生成（DESIGN-subject-node §5/§6）：当前画像 + 增量 doc 正文（融合场景=组内多画像
     * 逐行列举、docs 空）→ 新画像正文。正文即画像（非 JSON，不解析 branches）。
     * 模板未配置（prompt.subject.profile 缺失）抛 IllegalStateException，编排层跳过本轮窗口
     * （旧画像保持，留待下次；§8.2 #4 原子性——生成成功才写回）。
     *
     * @param subjectName 主语正名（注入题面「主语：」字段供模型对准对象，同时用于 trace 归属）
     * @param profile     当前画像；融合场景=组内画像逐行列举
     * @param docs        增量 doc 正文（融合场景传空列表）
     */
    String generateProfile(String subjectName, String profile, List<String> docs) throws IOException;

    /** 可选的联合模板在同一请求中生成画像与检索短语。旧生成器继续返回纯正文。 */
    default String generateProfile(String subjectName, String profile, List<String> docs, String combinedTemplate) throws IOException {
        return generateProfile(subjectName, profile, docs);
    }

    /** openrouter chat completions 通用生成（与决策端点同平台不同端点，同一把 key）。 */
    final class OpenRouterGenerator implements CriterionGenerator {
        private final String url;
        private final String model;
        private final String apiKey;
        private final int timeoutMs;
        private final String promptTemplate;   // growth.prompt 提示词文件内容（构造时读取）
        private final String extendTemplate;   // growth.extend.prompt 提示词文件内容（构造时读取）
        private final String reduceTemplate;   // prompt.dim.reduce 提示词文件内容（构造时读取；null=降维禁用）
        private final String reduceFixTemplate;   // prompt.dim.fix 提示词文件内容（构造时读取；null=修订轮跳过）
        private final String subjectProfileTemplate;   // prompt.subject.profile 内容（构造时读取；null=画像生成/融合禁用）
        private final String subjectRulesTemplate;   // growth.subject.rules 内容（构造时读取；null=路径未配，subject 段整块不出现）
        private final int maxTokens;           // growth.maxTokens（<=0 = 不发 max_tokens，沿用模型默认）
        private final int profileMaxChars;     // subject.profile.maxChars（渲染画像提示词时替换 {maxChars} 占位符）
        private final String thinking;         // growth.thinking（none/low/medium/high；空白 = 不发 reasoning）
        private final String traceTag;         // 动作流归属表 id（viz 🔎 追踪按表过滤）

        // 输出示例分支 item：按注入开关二选一——true 含 subject/subject_null_reason 字段，false 只含名字与判据
        private static final String BRANCH_ITEM_SUBJ = "{\"name\":\"…\",\"add\":\"…\",\"subject\":\"…\",\"subject_null_reason\":\"…\"}";
        private static final String BRANCH_ITEM_PLAIN = "{\"name\":\"…\",\"add\":\"…\"}";

        public OpenRouterGenerator(String url, String model, String apiKey, int timeoutMs, String promptPath,
                                   int maxTokens, String thinking, String extendPath,
                                   String traceTag, String reducePath, String reduceFixPath,
                                   String subjectProfilePath, String subjectRulesPath, int profileMaxChars) {
            this.url = url;
            this.model = model;
            this.apiKey = apiKey;
            this.timeoutMs = timeoutMs;
            // 提示词正文全部来自提示词文件（代码零内置模板、零默认回退）：growth.prompt / growth.extend.prompt = 文件路径
            this.promptTemplate = PromptLoader.read("growth.prompt", promptPath);
            this.extendTemplate = PromptLoader.read("growth.extend.prompt", extendPath);
            this.reduceTemplate = reducePath == null || reducePath.trim().isEmpty()
                    ? null : PromptLoader.read("prompt.dim.reduce", reducePath);
            this.reduceFixTemplate = reduceFixPath == null || reduceFixPath.trim().isEmpty()
                    ? null : PromptLoader.read("prompt.dim.fix", reduceFixPath);
            this.subjectProfileTemplate = subjectProfilePath == null || subjectProfilePath.trim().isEmpty()
                    ? null : PromptLoader.read("prompt.subject.profile", subjectProfilePath);
            this.subjectRulesTemplate = subjectRulesPath == null || subjectRulesPath.trim().isEmpty()
                    ? null : PromptLoader.read("growth.subject.rules", subjectRulesPath);
            this.maxTokens = maxTokens;
            this.thinking = thinking != null && !thinking.trim().isEmpty() ? thinking.trim() : null;
            this.traceTag = traceTag;
            this.profileMaxChars = profileMaxChars;
        }

        public GrowthResult generate(String parentName, String parentAdd,
                                     List<String[]> siblings, List<String> nearMisses,
                                     List<String> samples, int maxNew, boolean injectSubject) throws IOException {
            String prompt = promptTemplate
                    .replace("{parent}", parentName)
                    .replace("{parentAdd}", parentAdd == null || parentAdd.trim().isEmpty()
                            ? "（根层，无父类约束——提出顶层大类）" : parentAdd)
                    .replace("{siblings}", siblingsBlock(siblings))
                    .replace("{siblingNames}", growthNames(siblings))
                    .replace("{nearMisses}", nearMissesBlock(nearMisses))
                    .replace("{count}", String.valueOf(samples.size()))
                    .replace("{samples}", samplesBlock(samples))
                    .replace("{maxNew}", String.valueOf(maxNew))
                    .replace("{subjectRules}", injectSubject && subjectRulesTemplate != null ? subjectRulesTemplate : "")
                    .replace("{branchItem}", injectSubject ? BRANCH_ITEM_SUBJ : BRANCH_ITEM_PLAIN);
            return callModel("grow", parentName, prompt);
        }

        public GrowthResult generateExtend(String parentName, String parentAdd, int totalDocs,
                                           List<String[]> siblings, List<String> samples, String subject,
                                           String subjectProfile, boolean injectSubject) throws IOException {
            String prompt = extendTemplate
                    .replace("{parent}", parentName)
                    .replace("{parentAdd}", parentAdd == null ? "" : parentAdd)
                    .replace("{count}", String.valueOf(totalDocs))
                    .replace("{siblings}", siblingsBlock(siblings))
                    .replace("{siblingNames}", growthNames(siblings))
                    .replace("{samples}", samplesBlock(samples))
                    .replace("{profileLine}", profileLine(subject, "这批内容谈论的主语对象；生成时贴合此语境", subjectProfile))
                    .replace("{subjectRules}", injectSubject && subjectRulesTemplate != null ? subjectRulesTemplate : "")
                    .replace("{branchItem}", injectSubject ? BRANCH_ITEM_SUBJ : BRANCH_ITEM_PLAIN);
            return callModel("extend", parentName, prompt);
        }

        public GrowthResult reduce(String parentName, int limit, List<String[]> group, String subject,
                                   String profile) throws IOException {
            return reduce(parentName, limit, group, subject, profile, -1);
        }

        String reductionVersion() {
            return ReductionMemory.fingerprint(model, reduceTemplate, reduceFixTemplate);
        }

        public GrowthResult reduce(String parentName, int limit, List<String[]> group, String subject,
                                   String profile, int maxChars) throws IOException {
            if (reduceTemplate == null)
                throw new IllegalStateException("降维提示词未配置: prompt.dim.reduce");
            String prompt = reduceTemplate
                    .replace("{maxChars}", maxChars < 0 ? "不限" : String.valueOf(maxChars))
                    .replace("{parent}", parentName)
                    .replace("{limit}", String.valueOf(limit))
                    .replace("{profileLine}", profileLine(subject, "这批分支谈论的主语对象；抽父时贴合此语境", profile))
                    .replace("{group}", siblingsBlock(group));
            return callModel("reduce", parentName, prompt);
        }

        public GrowthResult reduceFix(String parentName, int limit, String name, String add,
                                      List<String[]> fails, List<String> passed, String why, String subject,
                                      String profile) throws IOException {
            return reduceFix(parentName, limit, name, add, fails, passed, why, subject, profile, -1);
        }

        public GrowthResult reduceFix(String parentName, int limit, String name, String add,
                                      List<String[]> fails, List<String> passed, String why, String subject,
                                      String profile, int maxChars) throws IOException {
            if (reduceFixTemplate == null)
                throw new IllegalStateException("降维修订提示词未配置: prompt.dim.fix");
            String prompt = reduceFixTemplate
                    .replace("{maxChars}", maxChars < 0 ? "不限" : String.valueOf(maxChars))
                    .replace("{parent}", parentName)
                    .replace("{limit}", String.valueOf(limit))
                    .replace("{name}", name)
                    .replace("{add}", add == null ? "" : add)
                    .replace("{profileLine}", profileLine(subject, "这批分支谈论的主语对象；抽父时贴合此语境", profile))
                    .replace("{fails}", siblingsBlock(fails))
                    .replace("{passed}", passedBlock(passed))
                    .replace("{why}", why == null || why.trim().isEmpty() ? "（原因缺失）" : why);
            return callModel("reduce-fix", parentName, prompt);
        }

        public String generateProfile(String subjectName, String profile, List<String> docs) throws IOException {
            return generateProfile(subjectName, profile, docs, null);
        }

        /** 画像与检索短语共用一次生成，调用方校验依据并分开存储。 */
        public String generateProfile(String subjectName, String profile, List<String> docs, String combinedTemplate) throws IOException {
            if (subjectProfileTemplate == null)
                throw new IllegalStateException("主语画像提示词未配置: prompt.subject.profile");
            String template = combinedTemplate == null ? subjectProfileTemplate : combinedTemplate;
            // 增量模板逐行列出正文，省去逐条编号。旧模板的 {docs} 保持原格式。
            boolean compact = template.contains("{records}");
            StringBuilder ds = new StringBuilder();
            if (docs != null) {
                for (int i = 0; i < docs.size(); i++) {
                    if (!compact) ds.append(i + 1).append(". ");
                    ds.append(docs.get(i));
                    if (!compact || i + 1 < docs.size()) ds.append('\n');
                }
            }
            String prompt = template.replace("{maxChars}", String.valueOf(profileMaxChars))
                    .replace("{subject}", subjectName)
                    .replace("{profile}", profile == null || profile.trim().isEmpty()
                            ? "（尚无——从下方新增内容概括）" : profile)
                    .replace(compact ? "{records}" : "{docs}", ds.length() == 0 ? "（无）\n" : ds.toString());
            PostOutcome po = postForContent("subject-profile", subjectName, prompt);
            Map<String, Object> d = new java.util.LinkedHashMap<String, Object>();
            d.put("kind", "subject-profile");
            d.put("model", model);
            d.put("subject", subjectName);
            d.put(combinedTemplate == null ? "profileLen" : "outputChars", po.content.trim().length());
            String[] cap = Http.LAST_POST.get();
            Trace.record(traceTag, "llm.gen", "画像生成 · " + subjectName, d,
                    cap == null ? null : cap[1], cap == null ? null : cap[2],
                    po.inputTokens, po.outputTokens, po.latencyMs);
            return po.content.trim();
        }

        /** 主语画像条件行（三种生成的 {profileLine} 占位符共用）：有画像才拼出「主语：名+画像」整行
         *  （行尾换行；风格对齐画像题面「主语：{subject}」字段行），无画像返回空串整行不出现——
         *  防「（无）」式空占位污染注意力。subject=主语名（调用点保证画像非空时必非空）。 */
        private static String profileLine(String subject, String note, String profile) {
            return profile == null || profile.trim().isEmpty() ? ""
                    : "主语：" + subject.trim() + "（" + note + "）；主语画像：" + profile.trim() + "\n";
        }

        /** 过线子名清单行（dim-fix 的 {passed} 占位符共用）。 */
        private static String passedBlock(List<String> passed) {
            StringBuilder sb = new StringBuilder();
            if (passed == null || passed.isEmpty()) sb.append("（无）\n");
            else for (String p : passed) sb.append("- ").append(p).append('\n');
            return sb.toString();
        }

        /** 生长默认只传有限类别名，旧模板的 {siblings} 仍提供完整判据。 */
        static String growthNames(List<String[]> siblings) {
            if (siblings.isEmpty()) return "（无）";
            List<String> names = new ArrayList<>();
            for (String[] sibling : siblings) {
                if (names.size() == 12) {
                    names.add("…");
                    break;
                }
                names.add(shortText(sibling[0],16));
            }
            return String.join("、",names);
        }

        static String shortText(String value, int max) {
            return value.codePointCount(0,value.length()) <= max ? value
                    : value.substring(0,value.offsetByCodePoints(0,max)) + "…";
        }

        private static String siblingsBlock(List<String[]> siblings) {
            StringBuilder sib = new StringBuilder();
            if (siblings.isEmpty()) {
                sib.append("（尚无分支）\n");
            } else {
                for (String[] s : siblings) {
                    sib.append("- ").append(s[0]).append("：").append(s[1]).append('\n');
                }
            }
            return sib.toString();
        }

        /** 高分落选信号块（{nearMisses} 占位符）：本层 P 值不低却未过门的相近分支——生成须避开这些含义。 */
        private static String nearMissesBlock(List<String> nearMisses) {
            if (nearMisses == null || nearMisses.isEmpty()) {
                return "（无）\n";
            }
            StringBuilder sb = new StringBuilder();
            for (String nm : nearMisses) {
                sb.append("- ").append(nm).append('\n');
            }
            return sb.toString();
        }

        /** 样本编号行（两种生成的 {samples} 占位符共用）。 */
        private static String samplesBlock(List<String> samples) {
            StringBuilder smp = new StringBuilder();
            for (int i = 0; i < samples.size(); i++) {
                smp.append(i + 1).append(". ").append(samples.get(i)).append('\n');
            }
            return smp.toString();
        }

        /** chat completions 单次请求的产物与账单（branches / groups 两种解析共用）。 */
        final class PostOutcome {
            String content;      // 剥栅栏后的正文
            int inputTokens;
            int outputTokens;
            long latencyMs;
        }

        /**
         * 共用请求与解析：发 chat completions、记 token 账单、剥栅栏、解析 branches（空/结构不符=无值得生长的区分）。
         * 动作流埋点（llm.gen）：完整请求/响应体取自 Http.LAST_POST 线程捕获；成功与失败都记。
         */
        private GrowthResult callModel(String kind, String parentName, String prompt) throws IOException {
            PostOutcome po = postForContent(kind, parentName, prompt);
            GrowthResult out = new GrowthResult();
            out.latencyMs = po.latencyMs;
            out.inputTokens = po.inputTokens;
            out.outputTokens = po.outputTokens;
            Map<String, Object> parsed = Json.parseObject(po.content);
            Object arr = parsed.get("branches");
            List<String> reasons = new ArrayList<String>();   // 与 branches 平行：subject 留空原因（提示词强制自述）
            if (arr instanceof List) {
                for (Object o : (List<?>) arr) {
                    if (!(o instanceof Map)) continue;
                    Object n = ((Map<?, ?>) o).get("name");
                    // add = 属性解释（生成提示词要求的新键）；兼容生成模型沿用旧键 yes 的情况
                    Object y = ((Map<?, ?>) o).get("add");
                    if (!(y instanceof String)) y = ((Map<?, ?>) o).get("yes");
                    // subject = 字面主语（grow/extend 提示词要求的字段；缺/空/null → null，样本无明确主语）
                    Object su = ((Map<?, ?>) o).get("subject");
                    // subject_null_reason = subject 留空时模型自述的原因（提示词强制；动作流留痕供漏抽核查）
                    Object nr = ((Map<?, ?>) o).get("subject_null_reason");
                    if (n instanceof String && !((String) n).trim().isEmpty()
                            && y instanceof String && !((String) y).trim().isEmpty()) {
                        out.branches.add(new String[]{((String) n).trim(), ((String) y).trim(),
                                su instanceof String && !((String) su).trim().isEmpty() ? ((String) su).trim() : null});
                        reasons.add(nr instanceof String ? ((String) nr).trim() : "");
                    }
                }
            }   // 空或结构不符：视为无值得生长的区分

            // 动作流：生成调用成功事件（判据生成 grow / 延伸生成 extend / 降维抽父 reduce）
            Map<String, Object> d = new java.util.LinkedHashMap<String, Object>();
            d.put("kind", kind);
            d.put("model", model);
            d.put("parent", parentName);
            List<Map<String, Object>> brs = new ArrayList<Map<String, Object>>();
            for (int i = 0; i < out.branches.size(); i++) {
                String[] b = out.branches.get(i);
                Map<String, Object> bm = new java.util.LinkedHashMap<String, Object>();
                bm.put("name", b[0]);
                bm.put("add", b[1]);
                if (b[2] != null) {
                    bm.put("subject", b[2]);
                } else if (i < reasons.size() && !reasons.get(i).isEmpty()) {
                    bm.put("subjectNullReason", reasons.get(i));
                }
                brs.add(bm);
            }
            d.put("branches", brs);
            if ("reduce-fix".equals(kind)) {
                // 修订依据仅供动作流核对，不能代替父子包含性验收。
                for (String key : new String[]{"gap", "keep"}) {
                    Object value = parsed.get(key);
                    if (value instanceof String) d.put(key, value);
                }
            }
            String[] cap = Http.LAST_POST.get();
            Trace.record(traceTag, "llm.gen", genKindLabel(kind)
                    + " @ " + parentName + "（" + out.branches.size() + " 候选）",
                    d, cap == null ? null : cap[1], cap == null ? null : cap[2],
                    out.inputTokens, out.outputTokens, out.latencyMs);
            // 只有明确返回空数组才能视为无法归纳。格式异常不进入失败记忆。
            if (kind.startsWith("reduce") && out.branches.isEmpty()
                    && (!(arr instanceof List) || !((List<?>) arr).isEmpty()))
                throw new IOException("降维生成结果缺少有效的 branches 数组");
            return out;
        }

        /** 共用请求与账单：发 chat completions、剥栅栏返回正文（PostOutcome 带回账单）；失败记 llm.gen
         *  失败埋点后原样抛出——branches / groups 两种解析各自负责成功埋点。 */
        private PostOutcome postForContent(String kind, String parentName, String prompt) throws IOException {
            Map<String, Object> m0 = new java.util.LinkedHashMap<String, Object>();
            m0.put("role", "user");
            m0.put("content", prompt);
            java.util.List<Object> msgs = new ArrayList<Object>();
            msgs.add(m0);
            Map<String, Object> body = new java.util.LinkedHashMap<String, Object>();
            body.put("model", model);
            body.put("messages", msgs);
            // 提速护栏（均「配了才发」，不配则请求体与原来逐字一致）：耗时几乎正比于输出 token 数，
            // 思考型模型的思维链常占输出的九成，限住这两项即可把落兜底那一次生成从几十秒压到几秒。
            if (maxTokens > 0) body.put("max_tokens", maxTokens);
            if (thinking != null) {
                Map<String, Object> rs = new java.util.LinkedHashMap<String, Object>();
                rs.put("effort", thinking);   // OpenRouter 统一 reasoning 参数，下发给各上游
                body.put("reasoning", rs);
            }

            long start = System.nanoTime();
            try {
                String resp = Http.post(url, apiKey, Json.write(body), timeoutMs);
                PostOutcome po = new PostOutcome();
                po.latencyMs = (System.nanoTime() - start) / 1_000_000L;
                Map<String, Object> ro = Json.parseObject(resp);
                Object usage = ro.get("usage");
                if (usage instanceof Map) {
                    Object p = ((Map<?, ?>) usage).get("prompt_tokens");
                    Object c = ((Map<?, ?>) usage).get("completion_tokens");
                    if (p instanceof Number) po.inputTokens = ((Number) p).intValue();
                    if (c instanceof Number) po.outputTokens = ((Number) c).intValue();
                }
                Object choices = ro.get("choices");
                if (!(choices instanceof List) || ((List<?>) choices).isEmpty()) {
                    throw new IllegalStateException("生成响应缺 choices: " + resp.substring(0, Math.min(200, resp.length())));
                }
                Object first = ((List<?>) choices).get(0);
                String content = null;
                String finish = null;
                if (first instanceof Map) {
                    Object fr = ((Map<?, ?>) first).get("finish_reason");
                    if (fr instanceof String) finish = (String) fr;
                    Object mo = ((Map<?, ?>) first).get("message");
                    if (mo instanceof Map) {
                        Object co = ((Map<?, ?>) mo).get("content");
                        if (co instanceof String) content = (String) co;
                    }
                }
                if (content == null || content.trim().isEmpty()) {
                    throw new IllegalStateException("生成响应缺 message.content"
                            + (finish != null ? "（finish_reason=" + finish + "）" : "")
                            + ("length".equals(finish)
                            ? "：疑被 growth.maxTokens 截断（只出了思维链没出正文），调大 growth.maxTokens 或收紧 growth.thinking" : ""));
                }
                po.content = stripFences(content.trim());
                return po;
            } catch (IOException e) {
                Map<String, Object> d = new java.util.LinkedHashMap<String, Object>();
                d.put("kind", kind);
                d.put("model", model);
                d.put("parent", parentName);
                d.put("error", String.valueOf(e.getMessage()));
                String[] cap = Http.LAST_POST.get();
                Trace.record(traceTag, "llm.gen", genKindLabel(kind) + "失败 @ " + parentName,
                        d, cap == null ? null : cap[1], cap == null ? null : cap[2],
                        0, 0, (System.nanoTime() - start) / 1_000_000L);
                throw e;
            }
        }

        /** llm.gen 埋点文案（grow/extend/reduce/subject-profile 四种生成共用）。 */
        private static String genKindLabel(String kind) {
            return "extend".equals(kind) ? "延伸生成"
                    : "reduce".equals(kind) ? "降维抽父"
                    : "reduce-fix".equals(kind) ? "降维修订"
                    : "subject-profile".equals(kind) ? "画像生成"
                    : "判据生成";
        }

        /** 剥 markdown 代码栅栏（```json … ```）：部分模型爱包一层。 */
        private static String stripFences(String s) {
            if (s.startsWith("```")) {
                int nl = s.indexOf('\n');
                if (nl > 0) s = s.substring(nl + 1);
                int end = s.lastIndexOf("```");
                if (end >= 0) s = s.substring(0, end);
            }
            return s.trim();
        }
    }

    /** 零 token 确定性生成（mock 判定链路配套）：名字取触发样本尾三字，验收按子串匹配即可命中。 */
    final class MockGenerator implements CriterionGenerator {
        public String generateProfile(String subjectName, String profile, List<String> docs) {
            StringBuilder sb = new StringBuilder();
            if (profile != null && !profile.trim().isEmpty()) sb.append(profile.trim()).append('；');
            if (docs != null) for (String d : docs) sb.append(d.trim()).append('；');
            String s = sb.toString();
            return s.length() > 120 ? s.substring(0, 120) : s;   // mock：拼接截断即可（E2E 零 token 确定性）
        }
        public GrowthResult generate(String parentName, String parentAdd,
                                     List<String[]> siblings, List<String> nearMisses,
                                     List<String> samples, int maxNew, boolean injectSubject) {
            return mockBranch(siblings, samples);
        }

        public GrowthResult generateExtend(String parentName, String parentAdd, int totalDocs,
                                           List<String[]> siblings, List<String> samples, String subject,
                                           String subjectProfile, boolean injectSubject) {
            return mockBranch(siblings, samples);
        }

        public GrowthResult reduce(String parentName, int limit, List<String[]> group, String subject,
                                   String profile) {
            GrowthResult out = new GrowthResult();
            if (group == null || group.isEmpty()) return out;   // mock：组内首名加「总类」后缀做父名，判据为全组判据拼接（mock 判定沙箱用）
            StringBuilder add = new StringBuilder("涵盖");
            for (String[] g : group) add.append(g[1] == null ? g[0] : g[1]).append("；");
            out.branches.add(new String[]{group.get(0)[0] + "总类", add.toString(), null});
            return out;
        }

        public GrowthResult reduceFix(String parentName, int limit, String name, String add,
                                      List<String[]> fails, List<String> passed, String why, String subject,
                                      String profile) {
            GrowthResult out = new GrowthResult();   // mock 修订：原父判据追加未过线子判据（mock 按子串匹配可验收通过；why 不参与 mock 组装）
            StringBuilder sb = new StringBuilder(add == null ? "" : add);
            for (String[] f : fails) sb.append("；含").append(f[1] == null ? f[0] : f[1]);
            out.branches.add(new String[]{name, sb.toString(), null});
            return out;
        }

        /** 两种生成的共用 mock 语义：样本尾三字做名字，与现有分支重名视作已覆盖（返回空=闭环终止）。 */
        private static GrowthResult mockBranch(List<String[]> siblings, List<String> samples) {
            GrowthResult out = new GrowthResult();
            if (samples == null || samples.isEmpty()) return out;
            String s = samples.get(samples.size() - 1).trim();
            if (s.length() < 2) return out;   // 过短样本无区分价值，不生长
            String name = s.length() > 3 ? s.substring(s.length() - 3) : s;
            for (String[] sib : siblings) {
                if (sib[0].equals(name)) return out;   // 与现有分支重名：视作已覆盖，不生长
            }
            out.branches.add(new String[]{name, "内容表达与" + name + "相关的事", null});
            return out;
        }
    }
}
