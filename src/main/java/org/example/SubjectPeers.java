package org.example;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/** 仅选择本轮送模型比对的画像。候选排序不写入相似度矩阵，也不能直接融合主语。 */
final class SubjectPeers {
    static final int DEFAULT_LIMIT = 16;

    private final SubjectNode subject;
    private final int order;
    private final double score;

    private SubjectPeers(SubjectNode subject, int order, double score) {
        this.subject = subject;
        this.order = order;
        this.score = score;
    }

    static List<SubjectNode> select(SubjectNode a, Collection<SubjectNode> all, Map<String, Double> row,
                                    int limit, double gate, boolean reuse, int terms, double historyGate) {
        if (reuse && limit > 0 && !row.isEmpty()) {
            // 已有分数占用本轮名额。补缺时只补差额，避免反复扫描未变的画像。
            int completed = 0;
            for (Double p : row.values()) if (p != null && p < gate) completed++;
            int retry = row.size() - completed;
            if (completed >= limit && retry == 0) return Collections.emptyList();
            limit = Math.max(Math.min(limit, retry), limit - completed);
        }
        List<SubjectNode> peers = new ArrayList<>();
        for (SubjectNode b : all) {
            if (b == a || b.profile == null || b.profile.trim().isEmpty()) continue;
            Double previous = row.get(b.name);
            if (reuse && previous != null && previous < gate) continue;
            peers.add(b);
        }
        if (limit <= 0 || peers.size() <= limit) return peers;

        Set<String> source = words(a.profile);
        // 有限抽样降低常见词的影响，不构造跨主语的全量倒排表。
        Map<String, Integer> frequency = new HashMap<>();
        int sample = Math.min(128, peers.size());
        for (int i = 0; i < sample; i++) {
            SubjectNode b = peers.get((int) ((long) i * peers.size() / sample));
            for (String w : words(b.profile)) if (source.contains(w)) frequency.merge(w, 1, Integer::sum);
        }
        Comparator<SubjectPeers> worst = Comparator.comparingDouble((SubjectPeers p) -> p.score)
                .thenComparingInt(p -> -p.order);
        PriorityQueue<SubjectPeers> top = new PriorityQueue<>(limit, worst);
        for (int i = 0; i < peers.size(); i++) {
            SubjectNode b = peers.get(i);
            Double previous = row.get(b.name);
            double score = previous != null && previous >= gate ? 4 : 0;
            if (crossMention(a, b) || sharedAlias(a, b)) score += 3;
            // 仅用于保留候选，不拼进模型题面、不改变模型分数。
            else if (terms > 0 && (mentions(a, b.profile, terms, historyGate)
                    || mentions(b, a.profile, terms, historyGate))) score += 1.5;
            Set<String> other = words(b.profile);
            double same = 0;
            for (String w : other) if (source.contains(w))
                same += 1.0 / (1 + frequency.getOrDefault(w, 0));
            score += 2.0 * same / Math.max(1, source.size() + other.size());
            if (previous != null) score += previous * 0.25;
            top.offer(new SubjectPeers(b, i, score));
            if (top.size() > limit) top.poll();
        }
        // 保留一个轮换位置，给缺少共同字词的异称机会。明确名称与历史撞线不被挤掉。
        List<SubjectNode> selected = new ArrayList<>(limit);
        if (limit > 1 && top.peek().score < 2) {
            int start = Math.floorMod(Long.hashCode(a.lastProfileSeq) ^ a.name.hashCode(), peers.size());
            Set<SubjectNode> chosen = new HashSet<>();
            for (SubjectPeers p : top) chosen.add(p.subject);
            for (int i = 0; i < peers.size(); i++) {
                SubjectNode b = peers.get((start + i) % peers.size());
                if (!chosen.contains(b)) { top.poll(); selected.add(b); break; }
            }
        }
        while (!top.isEmpty()) selected.add(top.poll().subject);
        Collections.reverse(selected);
        return selected;
    }

    static boolean crossMention(SubjectNode a, SubjectNode b) {
        return SubjectProfile.containsName(a, b.profile) || SubjectProfile.containsName(b, a.profile);
    }

    private static boolean mentions(SubjectNode s, String text, int limit, double historyGate) {
        if (s.rephrases.isEmpty() && s.history.isEmpty()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        int n = 0;
        for (String term : s.rephrases.keySet()) {
            if (++n > limit) break;
            if (SubjectCandidates.containsTerm(lower, term.toLowerCase(Locale.ROOT))) return true;
        }
        if (historyGate <= 0) return false;
        n = 0;
        for (SubjectHistory h : s.history.values()) {
            if (h.score < historyGate) continue;
            if (++n > limit) break;
            if (SubjectCandidates.containsTerm(lower, h.term)) return true;
        }
        return false;
    }

    private static boolean sharedAlias(SubjectNode a, SubjectNode b) {
        for (SubjectNode.Alias x : a.aliases)
            for (SubjectNode.Alias y : b.aliases)
                if (x.text.equalsIgnoreCase(y.text)) return true;
        return false;
    }

    /** 无需分词模型。汉字按字统计，兼容语序不同的短语。其他文字按词边界。 */
    private static Set<String> words(String text) {
        String s = text.toLowerCase(Locale.ROOT);
        Set<String> out = new HashSet<>();
        int word = -1;
        for (int i = 0; i < s.length();) {
            int c = s.codePointAt(i), end = i + Character.charCount(c);
            boolean ideograph = Character.isIdeographic(c);
            if (!ideograph && Character.isLetterOrDigit(c)) {
                if (word < 0) word = i;
            } else if (word >= 0) {
                out.add(s.substring(word, i));
                word = -1;
            }
            if (ideograph) out.add(s.substring(i, end));
            i = end;
        }
        if (word >= 0) out.add(s.substring(word));
        return out;
    }
}
