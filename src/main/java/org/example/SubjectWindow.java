package org.example;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.example.SemQuestTree.Doc;

/** 画像的待处理指针。旧表按游标惰性重建一次，普通追加只看本条，不重复遍历历史。 */
final class SubjectWindow {
    static final int DEFAULT_SHARED_BATCH = 4;
    private final Set<String> pending = new LinkedHashSet<>();
    private int indexed = -1;
    private long lastSeq;
    private String priorityId;
    // 仅保留已成功处理的最近一条指针。重复提交无需每次加急，仍进入正常批次。
    private Doc lastReviewed;
    private int retryAt, retryDelay = 1;

    // 只决定是否提早送审，不据此写画像或改归属。没有明确信号的记忆仍按原顺序进窗口。
    private static final Pattern CHANGE = Pattern.compile(
            "更名|改名|改称|改为|改用|改乘|改由|变更为|调整为|转为|(?:转|迁|调)(?:到|至|往)|更正[，,:：为]|"
            + "(?:改|调|转|升|出|接|卸|离)任|接替|接手|任命为|辞去|入职|离职|"
            + "不再(?:是|担任|负责|属于|使用)|"
            + "(?:现在|目前|开始|改为|正式|长期|主要|从此|专职|现已|已经|现|(?:从|自)[^，。；]{1,8}起)"
            + "(?:是|任|负责|担任|成为|改用)|"
            + "\\b(?:renamed|changed (?:its |his |her |their )?name|no longer|promoted to|appointed (?:as|to)|"
            + "took over|stepped down|replaced by|now (?:a|an|the|responsible|in charge|known as|leads|manages|serves)|became)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TENTATIVE = Pattern.compile(
            "(?:计划|打算|考虑|可能|拟|准备|即将|询问|讨论|是否|听说|尚未|并未|没有|从未|未曾|临时|暂时|《|"
            + "\\b(?:may|might|could|if|whether|plans? to|will|would|never|not|temporarily)\\b)[^。！？!?；;，,\\n]{0,14}$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern CONDITIONAL = Pattern.compile(
            "(?:如果|假如|倘若|要是|\\bif\\b|[“「《])[^。！？!?；;”」》\\n]*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern QUESTION = Pattern.compile("^[^。！!；;\\n]*[?？]");
    private static final Pattern REPORTED = Pattern.compile("(?:说|通知|提到|表示)[^。！？；]*$");

    private static final Pattern PERSON_CHANGE = Pattern.compile("改名|更名|入职|离职|(?:调|升|出|接|卸|离)任");

    static boolean important(SubjectNode s, Doc d) {
        String text = d.content;
        if (text == null || text.isEmpty()) return false;
        Matcher change = CHANGE.matcher(text);
        while (change.find()) {
            if (s.profile != null && s.profile.contains(text.trim())) return false;
            String before = text.substring(Math.max(0, change.start() - 40), change.start());
            String after = text.substring(change.end(), Math.min(text.length(), change.end() + 32));
            if (TENTATIVE.matcher(before).find() || CONDITIONAL.matcher(before).find()
                    || QUESTION.matcher(after).find()) continue;
            // 变更词可能只是在修饰另一位参与者。此时不据它给本对象加急。
            if (PERSON_CHANGE.matcher(change.group()).matches()
                    && (after.startsWith("的") || before.contains(s.name + "的"))) continue;
            // “改为”也常用于临时安排。无明确归属的转述留到正常批次。
            if ("改为".equals(change.group()) && REPORTED.matcher(before).find()) continue;
            if (d.subjects == null || d.subjects.size() <= 1) return true;

            // 共同行动中优先处理变更谓词所属的对象。“改由某人”则看后面的名字。
            boolean follows = "改由".equals(change.group()) || "replaced by".equalsIgnoreCase(change.group());
            String context = (follows ? after : before).toLowerCase(Locale.ROOT);
            int pos = position(context, s.name, follows);
            for (SubjectNode.Alias alias : s.aliases)
                pos = Math.max(pos, position(context, alias.text, follows));
            boolean other = false;
            for (String name : d.subjects) {
                if (name.equals(s.name)) continue;
                if (position(context, name, follows) > pos || after.contains("的" + name)) { other = true; break; }
            }
            if (!other) return true;
        }
        return false;
    }

    private static int position(String context, String name, boolean follows) {
        String key = name.toLowerCase(Locale.ROOT);
        if (!follows) return context.lastIndexOf(key);
        int i = context.indexOf(key);
        return i < 0 ? -1 : context.length() - i;
    }

    void restore(Object carried) {
        if (carried instanceof List) for (Object id : (List<?>) carried)
            if (id instanceof String) pending.add((String) id);
    }

    /** 融合时两个主语的游标可能交错。只额外保存落在新游标之前、但尚未送审的指针。 */
    void snapshot(Map<String, Object> row, long cursor, Map<String, Doc> docs) {
        List<String> carried = new ArrayList<>();
        for (String id : pending) {
            Doc d = docs.get(id);
            if (d != null && d.seq <= cursor) carried.add(id);
            else if (indexed >= 0) break; // 重建后按 seq 升序，越过游标即可停止
        }
        if (!carried.isEmpty()) row.put("profileCarry", carried);
    }

    void ensure(SubjectNode s, Map<String, Doc> docs) {
        if (indexed == s.docIds.size()) return;
        List<Doc> batch = new ArrayList<>();
        lastSeq = 0;
        for (String id : s.docIds) {
            Doc d = docs.get(id);
            if (d == null) continue;
            lastSeq = Math.max(lastSeq, d.seq);
            if (d.seq > s.lastProfileSeq || pending.contains(id)) batch.add(d);
        }
        batch.sort(Comparator.comparingLong(d -> d.seq));
        pending.clear();
        priorityId = null;
        for (Doc d : batch) enqueue(s, d);
        indexed = s.docIds.size();
    }

    private void enqueue(SubjectNode s, Doc d) {
        pending.add(d.id);
        if ((lastReviewed == null || priorityId != null || !java.util.Objects.equals(lastReviewed.content, d.content))
                && important(s, d)) {
            if (priorityId == null) retryAt = 0;
            priorityId = d.id;
        }
    }

    void attach(SubjectNode s, Doc d, Map<String, Doc> docs) {
        ensure(s, docs);
        // 正常写入的 seq 严格递增。只在重复挂载、回放旧记录时做全表去重。
        if (d.seq <= lastSeq && s.docIds.contains(d.id)) return;
        s.docIds.add(d.id);
        if (d.seq <= lastSeq) { ensure(s, docs); return; }
        lastSeq = d.seq;
        indexed++;
        if (d.seq > s.lastProfileSeq) enqueue(s, d);
    }

    void remove(Set<String> ids) {
        pending.removeAll(ids);
        if (lastReviewed != null && ids.contains(lastReviewed.id)) lastReviewed = null;
        resetRetry();
        indexed = -1;
    }

    void include(SubjectWindow other) {
        pending.addAll(other.pending);
        resetProfile();
        indexed = -1;
    }

    // 仅对同一批连续失败退避。等待以新增记录计，重启或人工修订后可在下次写入重新尝试。
    void failed(int max) {
        retryAt = pending.size() + Math.min(max, retryDelay);
        retryDelay = Math.min(max, retryDelay * 2);
    }

    void resetProfile() { lastReviewed = null; resetRetry(); }
    private void resetRetry() { retryAt = 0; retryDelay = 1; }
    int retryAt() { return retryAt; }
    int size() { return pending.size(); }
    boolean urgent() { return priorityId != null; }

    boolean sharedOnly(Map<String, Doc> docs) {
        if (pending.isEmpty()) return false;
        for (String id : pending) {
            Doc d = docs.get(id);
            if (d == null || d.subjects == null || d.subjects.size() <= 1) return false;
        }
        return true;
    }

    List<Doc> batch(Map<String, Doc> docs, int limit) {
        List<Doc> out = new ArrayList<>();
        for (String id : pending) {
            Doc d = docs.get(id);
            if (d != null) out.add(d);
            if (out.size() >= limit) break;
        }
        return out;
    }

    /** 只确认成功的那一批，后续积压、失败重试和同 id 的新版本不随游标丢失。 */
    void consume(SubjectNode s, Map<String, Doc> docs, List<Doc> sent) {
        resetRetry();
        for (Doc d : sent) {
            if (docs.get(d.id) != d || !pending.remove(d.id)) continue;
            s.lastProfileSeq = Math.max(s.lastProfileSeq, d.seq);
            lastReviewed = d;
            if (d.id.equals(priorityId)) priorityId = null;
        }
    }
}
