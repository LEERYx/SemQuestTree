package org.example;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 从点名记忆中找出画像没保留的重复措辞。持久化只记依据和文档指针，正文始终从文档索引读取。 */
final class SubjectHistory {
    static final double DEFAULT_GATE = 0.90;
    private static final int WINDOW = 24;
    private static final int MAX_DOC = 96;

    final String term, source, first, second;
    final double score;

    private SubjectHistory(String term, String source, String first, String second, double score) {
        this.term = term;
        this.source = source;
        this.first = first;
        this.second = second;
        this.score = score;
    }

    /** 核验只引用短画像的首句。原依据变更后不能沿用旧分数。 */
    private static String anchor(String profile) {
        if (profile == null) return "";
        int end = 0;
        for (int n = 0; n < 64 && end < profile.length(); n++) {
            int cp = profile.codePointAt(end);
            end += Character.charCount(cp);
            if ("。！？!?；;\n".indexOf(cp) >= 0 || (cp == '.' && end < profile.length()
                    && Character.isWhitespace(profile.charAt(end)))) break;
        }
        return profile.substring(0, end).trim();
    }

    boolean applies(SubjectNode s) {
        return !source.isEmpty() && source.equals(anchor(s.profile)) && !SubjectProfile.containsName(s, term);
    }

    boolean uses(String id) {
        return first.equals(id) || second.equals(id);
    }

    boolean supportedBy(SubjectNode s, Collection<SubjectNode> all, Map<String, SemQuestTree.Doc> docs) {
        if (s == null || !applies(s) || !s.docIds.contains(first) || !s.docIds.contains(second)) return false;
        String a = evidence(docs.get(first), s, all, null), b = evidence(docs.get(second), s, all, null);
        return SubjectCandidates.containsTerm(a, term) && SubjectCandidates.containsTerm(b, term)
                && !fingerprint(a).equals(fingerprint(b));
    }

    /** 两端指针必须一致且只有本对象。保守地只采正名，排除同名、多对象、隐含命中及未挂载记录。 */
    private static String evidence(SemQuestTree.Doc doc, SubjectNode s, Collection<SubjectNode> all,
                                   Set<String> verified) {
        if (doc == null || doc.subjects == null || doc.subjects.size() != 1 || !doc.subjects.contains(s.name)
                || doc.content == null || doc.content.codePointCount(0, doc.content.length()) > MAX_DOC) return null;
        String text = doc.content.toLowerCase(Locale.ROOT);
        String name = s.name.toLowerCase(Locale.ROOT);
        if (name.codePointCount(0, name.length()) < 2 || !SubjectCandidates.containsTerm(text, name)) return null;
        String masked = text.replace(name, "\0");
        // 已核实的一份证据足够。重复正文无需再遍历主语表，未通过的记录也不能占用去重名额。
        String key = verified == null ? null : fingerprint(masked);
        if (verified != null && verified.contains(key)) return null;
        for (SubjectNode other : all)
            if (other != s && SubjectProfile.containsName(other, text)) return null;
        if (verified != null) verified.add(key);
        return masked;
    }

    private static String fingerprint(String text) {
        StringBuilder out = new StringBuilder();
        text.codePoints().filter(Character::isLetter).forEach(out::appendCodePoint);
        return out.toString();
    }

    /** 同一条记忆只算一份，换标点、大小写、日期编号也不额外计票。每轮最多送审一条。 */
    static SubjectHistory propose(SubjectNode s, Collection<SubjectNode> all, Map<String, SemQuestTree.Doc> docs,
                                  int limit, double gate) {
        if (limit <= 0 || gate <= 0 || s.docIds.size() < 2 || s.profile == null) return null;
        int active = 0;
        for (SubjectHistory h : s.history.values()) if (h.score >= gate && ++active >= limit) return null;
        String source = anchor(s.profile);
        if (source.isEmpty()) return null;
        String profile = s.profile.toLowerCase(Locale.ROOT);
        Map<String, String> samples = new LinkedHashMap<>();
        Set<String> distinct = new HashSet<>();
        for (int i = s.docIds.size() - 1; i >= Math.max(0, s.docIds.size() - WINDOW); i--) {
            String id = s.docIds.get(i);
            String text = evidence(docs.get(id), s, all, distinct);
            if (text != null) samples.put(id, text);
        }
        if (samples.size() < 2) return null;

        // 用四字符前缀定位另一份文档，从公共片段的起点向右延伸，不组合跨句词语。
        Map<String, String> seen = new LinkedHashMap<>();
        SubjectHistory best = null;
        for (Map.Entry<String, String> sample : samples.entrySet()) {
            String a = sample.getValue();
            for (int i = 0; i + 4 <= a.length(); i++) {
                if (!Character.isLetter(a.codePointAt(i)) || SubjectCandidates.insideWord(a, i)) continue;
                String key = a.substring(i, i + 4);
                String previous = seen.putIfAbsent(key, sample.getKey());
                if (previous == null || previous.equals(sample.getKey())) continue;
                String b = samples.get(previous);
                int j = b.indexOf(key);
                while (j >= 0 && SubjectCandidates.insideWord(b, j)) j = b.indexOf(key, j + 1);
                if (j < 0) continue;
                String term = common(a, i, b, j);
                if (term == null || s.history.containsKey(term) || (best != null && best.term.length() >= term.length())
                        || SubjectCandidates.containsTerm(profile, term))
                    continue;
                SubjectHistory h = new SubjectHistory(term, source, sample.getKey(), previous, Double.NaN);
                if (h.applies(s) && s.rephrases.keySet().stream().noneMatch(term::equalsIgnoreCase)) best = h;
            }
        }
        return best;
    }

    private static String common(String a, int i, String b, int j) {
        if (i > 0 && j > 0 && a.codePointBefore(i) == b.codePointBefore(j)
                && Character.isLetter(a.codePointBefore(i))) return null;
        int end = i;
        while (end < a.length() && j < b.length()) {
            int cp = a.codePointAt(end);
            if (cp != b.codePointAt(j) || (!Character.isLetterOrDigit(cp) && " -'’·".indexOf(cp) < 0)) break;
            end += Character.charCount(cp);
            j += Character.charCount(cp);
        }
        while (end > i && (SubjectCandidates.insideWord(a, end) || SubjectCandidates.insideWord(b, j))) {
            int delta = Character.charCount(a.codePointBefore(end));
            end -= delta;
            j -= delta;
        }
        String term = a.substring(i, end).trim();
        return SubjectProfile.phrase(term, 4) ? term : null;
    }

    String question(String template, String name, Map<String, SemQuestTree.Doc> docs) {
        return template.replace("{profile}", source).replace("{subject}", name).replace("{term}", term)
                .replace("{a}", docs.get(first).content).replace("{b}", docs.get(second).content);
    }

    void remember(SubjectNode s, Double value, double gate) {
        if (value == null || !(value >= 0 && value <= 1)) return;
        // 有效词和最近的拒绝记录分开限量，拒绝记录不挤掉已通过的词。
        if (s.history.size() >= 2 * SubjectProfile.MAX_REPHRASES) {
            String expired = null;
            for (SubjectHistory old : s.history.values())
                if (old.score < gate) { expired = old.term; break; }
            if (expired == null) return;
            s.history.remove(expired);
        }
        s.history.put(term, new SubjectHistory(term, source, first, second, value));
    }

    Map<String, Object> view() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("term", term);
        row.put("source", source);
        row.put("first", first);
        row.put("second", second);
        if (Double.isFinite(score)) row.put("score", score);
        return row;
    }

    static void restore(SubjectNode s, Object records, Map<String, SemQuestTree.Doc> docs) {
        if (!(records instanceof List)) return;
        for (Object item : (List<?>) records) {
            if (!(item instanceof Map)) continue;
            Map<?, ?> m = (Map<?, ?>) item;
            if (!(m.get("term") instanceof String) || !(m.get("source") instanceof String)
                    || !(m.get("first") instanceof String) || !(m.get("second") instanceof String)
                    || !(m.get("score") instanceof Number)) continue;
            SubjectHistory h = new SubjectHistory(((String) m.get("term")).toLowerCase(Locale.ROOT),
                    (String) m.get("source"), (String) m.get("first"), (String) m.get("second"),
                    ((Number) m.get("score")).doubleValue());
            // 回放只校验两份原文及其归属。跨主语的重名检查留到实际命中时，避免逐条扫描整张表。
            if (h.score >= 0 && h.score <= 1 && SubjectProfile.phrase(h.term, 4)
                    && h.supportedBy(s, Collections.emptyList(), docs)) s.history.put(h.term, h);
            if (s.history.size() >= 2 * SubjectProfile.MAX_REPHRASES) break;
        }
    }
}
