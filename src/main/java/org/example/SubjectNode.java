package org.example;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 主语节点（DESIGN-subject-node.zh-CN.md §2.1）：以「主语画像」为判据的永久记忆单元。
 *
 * <p>判定 doc 谈论的主体对象——画像存节点上，判定不依赖模型临时上下文；同对象异称谓
 * （问义树↔判据树）经相似度判定融合归一。别名表做零 token 预筛与记忆积累（count 降序展示）；
 * 画像随 doc 增量丰富：lastProfileSeq 游标 + seq 区间取增量（见树侧主语系统方法）。
 *
 * <p>主语节点的创建时机唯一：判据节点生成（横向 growth / 纵向 extend）时抽取样本字面主语、
 * 主语表未命中才建新节点（树侧归属判定流程只消费主语表，不创建主语）。
 */
public final class SubjectNode {

    /** 别名条目：该主语在文中实际出现过的称谓（正名含其中）；count=累计出现次数。 */
    public static final class Alias {
        public final String text;
        public int count;

        Alias(String text, int count) {
            this.text = text;
            this.count = count;
        }
    }

    /** 正名；融合后 = 别名表中出现次数最多者（记忆积累决定，不靠名字匹配判定归一）。 */
    public String name;
    /** 主语画像（简洁、固定性质内容、可判定）：判据生成时作上下文增强，不承担抽主语职能。 */
    public String profile;
    /** 检索短语 → 画像依据。仅在本地补充候选，不计入正式别名，不写入模型的比对题面。 */
    Map<String, String> rephrases = Collections.emptyMap();
    /** 由两条点名记忆交叉核验的说法。未通过的也短期保留，避免每次画像更新重复询问。 */
    final Map<String, SubjectHistory> history = new LinkedHashMap<>();
    /** 别名表（含正名）：按 count 降序展示；判据生成的字面主语抽取按 text 命中归入。 */
    public final List<Alias> aliases = new ArrayList<Alias>();
    /** 挂载 doc 的 id 集（doc 本体单存在树 docIndex，此处存指针——与叶挂 Doc 指针同构）。 */
    public final List<String> docIds = new ArrayList<String>();
    /** 上次画像已消费的最大 seq。融合后落在此游标前的未处理指针由 window 单独保留。 */
    public long lastProfileSeq;
    final SubjectWindow window = new SubjectWindow();
    /** 大表首次需要时才建，随主语对象释放，不写入表或回退快照。 */
    SubjectRouting.Index routing;

    public SubjectNode(String name, String profile) {
        this.name = name;
        this.profile = profile;
    }

    void replaceProfile(String text, Object terms, int limit) {
        profile = text;
        rephrases = SubjectProfile.checkedTerms(this, terms, limit);
        history.values().removeIf(h -> !h.applies(this));
    }
}
