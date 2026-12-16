package org.example;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.example.SemQuestTree.Doc;

/** 主语与分区内原文的本地候选。只决定送审范围，不能直接命中分区或收编记忆。 */
final class SubjectRouting {
    enum Mode { WRITE, SEARCH, WITH_TIES, ALL }
    static final SubjectRouting DEFAULT = new SubjectRouting(16, 16, 4, 64);
    final int writeLimit, searchLimit, activityLimit, excerptChars;

    SubjectRouting(int write, int search, int activity, int excerpt) {
        writeLimit = Math.max(0, write);
        searchLimit = Math.max(0, search);
        activityLimit = Math.max(1, activity);
        excerptChars = Math.max(0, Math.min(500, excerpt));
    }

    static final class Plan {
        final Set<String> names = new LinkedHashSet<>();
        final Map<String,String> excerpts = new LinkedHashMap<>();
        final Map<String,String> sources = new LinkedHashMap<>();
        final int total, limit;
        int protectedCount, evidenceCount, skippedTies;

        Plan(int total, int limit) {
            this.total = total;
            this.limit = limit;
        }

        Map<String,Object> details() {
            Map<String,Object> m = new LinkedHashMap<>();
            m.put("total", total);
            m.put("limit", limit);
            m.put("candidates", names.size());
            m.put("protected", protectedCount);
            m.put("evidence", evidenceCount);
            m.put("recordHints", excerpts.size());
            if (skippedTies > 0) m.put("skippedTies", skippedTies);
            int activity = names.size() - protectedCount - evidenceCount;
            m.put("activityFallback", activity > 0);
            if (activity > 0) m.put("activityCount", activity);
            m.put("limited", names.size() < total);
            return m;
        }
    }

    private static final class Match {
        final SubjectNode owner;
        final BitSet profile = new BitSet(), records = new BitSet();
        long last;
        double score;

        Match(SubjectNode s, Map<String,Doc> docs) {
            owner = s;
            int n = s.docIds.size();
            Doc d = n == 0 ? null : docs.get(s.docIds.get(n - 1));
            if (d != null) last = d.seq;
        }
    }

    /** 保留独立点名、具体线索和小型同名组。超大同名组还要比较称谓之外的证据。 */
    Plan select(Collection<SubjectNode> subjects, Map<String,Doc> docs,
                SubjectCandidates.Selection selection, String input, Mode mode,
                int termLimit, double historyGate, String docId) {
        String text = input == null ? "" : input;
        boolean search = mode != Mode.WRITE;
        int limit = search ? searchLimit : writeLimit;
        Plan plan = new Plan(subjects.size(), limit);
        selection.names.forEach((name, terms) -> {
            if (selection.distinctClues.contains(name)) plan.names.add(name);
            for (String term : terms) {
                Set<String> shared = selection.shared.get(term);
                if (shared == null || shared.size() <= Math.max(2, limit)) plan.names.add(name);
            }
        });
        plan.protectedCount = plan.names.size();
        if (plan.names.size() >= limit && mode != Mode.ALL) return plan;

        Map<Integer,String> features = new LinkedHashMap<>();
        terms(text, (key, from, to) -> features.putIfAbsent(key, text.substring(from, to)));
        int[] keys = features.keySet().stream().mapToInt(Integer::intValue).toArray();
        int[] frequency = new int[keys.length];
        List<Match> matches = new ArrayList<>();
        boolean weakRecord = search && selection.names.isEmpty();
        String lower = text.toLowerCase(Locale.ROOT);
        for (SubjectNode s : subjects) {
            // 写入已经找到的画像或称谓不应被无关的主题扩充。
            if (!search && !selection.names.isEmpty() && !selection.names.containsKey(s.name)) continue;
            Match m = new Match(s, docs);
            Index index = indexOf(s, docs, search);
            for (int i = 0; i < keys.length; i++) {
                if (index.profile.has(keys[i])) m.profile.set(i);
                else if (search && index.records.has(keys[i])) m.records.set(i);
                else continue;
                frequency[i]++;
            }
            if (plan.names.contains(s.name)) continue;
            if (selection.names.containsKey(s.name)) m.score += 8;
            if (selection.mentionCount == 0 && SubjectCandidates.containsTerm(lower, s.name.toLowerCase(Locale.ROOT))) m.score += 4;
            if (selection.mentionCount == 0) for (SubjectNode.Alias alias : s.aliases) {
                if (alias.text.equals(s.name)) continue;
                if (SubjectCandidates.containsTerm(lower, alias.text.toLowerCase(Locale.ROOT))) {
                    m.score += 4;
                    break;
                }
            }
            if (termLimit > 0 && hasTerm(s, lower, termLimit, historyGate, subjects, docs, docId)) m.score += 4;
            if (m.score > 0) weakRecord = false;
            matches.add(m);
        }
        int matchedTerms = 0;
        for (int i = 0; i < keys.length; i++) {
            if (frequency[i] == 0 || frequency[i] == subjects.size()) continue;
            if (weakRecord) {
                String term = features.get(keys[i]);
                if (++matchedTerms > 1 || term.codePointCount(0, term.length()) > 2) weakRecord = false;
            }
            double weight = Math.log((subjects.size() + 1.0) / (frequency[i] + 1));
            // 明确点名时，不因通用背景或问句中的常用词引入大量旁支。
            for (Match m : matches) {
                if (plan.protectedCount > 0 && frequency[i] > 1 && !selection.names.containsKey(m.owner.name)) continue;
                if (m.profile.get(i)) {
                    weakRecord = false;
                    m.score += weight;
                } else if (m.records.get(i)) m.score += weight * .7;
            }
        }
        matches.sort(Comparator.comparingDouble((Match m) -> m.score).reversed()
                .thenComparing(Comparator.comparingLong((Match m) -> m.last).reversed())
                .thenComparing(Comparator.comparingInt((Match m) -> m.owner.docIds.size()).reversed())
                .thenComparing(m -> m.owner.name));
        double cutoff = -1;
        for (Match m : matches) {
            if (m.score == 0) break;
            if (mode != Mode.ALL && plan.names.size() >= limit) {
                if (m.score != cutoff) break;
                if (mode != Mode.WITH_TIES) {
                    plan.skippedTies++;
                    continue;
                }
            }
            plan.names.add(m.owner.name);
            cutoff = m.score;
            plan.evidenceCount++;
            if (search && excerptChars > 0 && !m.records.isEmpty()) evidence(plan, m, keys, features, frequency, docs);
        }
        // 只在原文中重合一个短词可能是偶合。保留该候选，并与无线索时一样补足活跃对象。
        if (plan.names.isEmpty() || weakRecord) for (Match m : matches) {
            if (plan.names.size() >= Math.min(limit, activityLimit)) break;
            plan.names.add(m.owner.name);
        }
        return plan;
    }

    /** 仅在主题没有写入画像时，给相关性题附一段能核对的原文。不改画像、类目题或下探规则。 */
    private void evidence(Plan plan, Match m, int[] keys, Map<Integer,String> features,
                          int[] frequency, Map<String,Doc> docs) {
        int best = -1;
        for (int i = m.records.nextSetBit(0); i >= 0; i = m.records.nextSetBit(i + 1)) {
            if (frequency[i] > Math.max(2, plan.total / 10)) continue;
            if (best < 0 || frequency[i] < frequency[best]) best = i;
        }
        if (best < 0) return;
        SubjectNode s = m.owner;
        int at = s.routing.records.position(keys[best]);
        if (at < 0 || at >= s.docIds.size()) return;
        Doc d = docs.get(s.docIds.get(at));
        if (d == null || d.subjects == null || !d.subjects.contains(s.name)) return;
        // 先按字面复核，不能把哈希碰撞对应的原文带进题面。
        String term = features.get(keys[best]);
        String text = d.content;
        int found = text.indexOf(term);
        if (found < 0) {
            for (int i = 0; i + term.length() <= text.length(); i++) {
                if (text.regionMatches(true, i, term, 0, term.length())) { found = i; break; }
            }
        }
        if (found < 0) return;
        int length = term.codePointCount(0, term.length());
        if (length > excerptChars) return;
        int before = Math.min(excerptChars / 3, excerptChars - length);
        int start = text.offsetByCodePoints(found, -Math.min(text.codePointCount(0, found), before));
        int end = text.offsetByCodePoints(start, Math.min(text.codePointCount(start, text.length()), excerptChars));
        plan.excerpts.put(s.name, text.substring(start, end));
        plan.sources.put(s.name, d.id);
    }

    private static boolean hasTerm(SubjectNode s, String lower, int limit, double historyGate,
                                   Collection<SubjectNode> all, Map<String,Doc> docs, String docId) {
        int count = 0;
        for (String term : s.rephrases.keySet()) {
            if (++count > limit) break;
            if (SubjectCandidates.containsTerm(lower, term.toLowerCase(Locale.ROOT))) return true;
        }
        if (historyGate <= 0) return false;
        count = 0;
        for (SubjectHistory h : s.history.values()) {
            if (h.score < historyGate) continue;
            if (++count > limit) break;
            if (SubjectCandidates.containsTerm(lower, h.term) && !h.uses(docId) && h.supportedBy(s, all, docs))
                return true;
        }
        return false;
    }

    private static Index indexOf(SubjectNode s, Map<String,Doc> docs, boolean search) {
        if (s.routing == null) s.routing = new Index();
        s.routing.prepare(s, docs, search);
        return s.routing;
    }

    /** 已命中主语但检索空返时，按原文找可能被其他分支收走的记忆。
     * 不用画像替代原文，不把主语名称本身当作主题证据。 */
    static Map<Doc,Integer> recordMatches(SubjectNode s, String query, Map<String,Doc> docs,
                                          Set<Doc> seen, int maxLen) {
        Map<Doc,Integer> scores = new LinkedHashMap<>();
        if (s.docIds.isEmpty()) return scores;
        String lower = query.toLowerCase(Locale.ROOT);
        StringBuilder masked = new StringBuilder(lower);
        maskName(lower, masked, s.name);
        for (SubjectNode.Alias alias : s.aliases)
            if (!alias.text.equals(s.name)) maskName(lower, masked, alias.text);
        String text = masked.toString();
        Set<String> phrases = new LinkedHashSet<>();
        Set<Integer> keys = new LinkedHashSet<>();
        terms(text, (key, from, to) -> {
            if (Character.isIdeographic(text.codePointAt(from))) {
                // 两个相邻字对构成三字线索。不能靠首尾的结构助词把普通双字词凑成三字。
                if (to < text.length() && Character.isIdeographic(text.codePointAt(to))
                        && text.charAt(from) != '的' && text.charAt(to) != '的') {
                    phrases.add(text.substring(from, text.offsetByCodePoints(to, 1)));
                    keys.add(key);
                    keys.add(pair(text.codePointBefore(to), text.codePointAt(to)));
                }
            } else if (text.codePointCount(from, to) >= 4) {
                phrases.add(text.substring(from, to));
                keys.add(key);
            }
        });
        if (phrases.isEmpty()) return scores;

        // 小分区直接核对，可同时找回同一词的多条记录。大分区复用增量索引，避免逐次扫描历史。
        Set<String> ids = new LinkedHashSet<>();
        if (s.docIds.size() <= 64) ids.addAll(s.docIds);
        else {
            Keys records = indexOf(s, docs, true).records;
            for (int key : keys) {
                int pos = records.uniquePosition(key);
                if (pos >= 0 && pos < s.docIds.size()) ids.add(s.docIds.get(pos));
            }
        }
        for (String id : ids) {
            Doc doc = docs.get(id);
            if (doc == null || seen.contains(doc) || doc.content == null
                    || doc.subjects == null || !doc.subjects.contains(s.name)) continue;
            // 指纹仅用于寻址。模型看不到的截断部分以及哈希碰撞不能作为补检依据。
            String body = doc.content.trim();
            body = body.substring(0, Math.min(maxLen, body.length())).toLowerCase(Locale.ROOT);
            int score = 0;
            for (String phrase : phrases) if (SubjectCandidates.containsTerm(body, phrase)) score++;
            if (score > 0) scores.put(doc, score);
        }
        return scores;
    }

    private static void maskName(String text, StringBuilder masked, String alias) {
        if (alias.isEmpty()) return;
        String term = alias.toLowerCase(Locale.ROOT);
        for (int at = text.indexOf(term); at >= 0; at = text.indexOf(term, at + term.length())) {
            int end = at + term.length();
            if (SubjectCandidates.insideWord(text, at) || SubjectCandidates.insideWord(text, end)) continue;
            for (int i = at; i < end; i++) masked.setCharAt(i, ' ');
        }
    }

    /** 画像替换只重建本人的画像词。原文指纹仅检索时按新增挂载追加，删除、覆盖、融合后丢弃重建。 */
    static final class Index {
        private String indexedProfile;
        private int through;
        private Keys profile = new Keys();
        private final Keys records = new Keys();

        private void prepare(SubjectNode s, Map<String,Doc> docs, boolean search) {
            if (indexedProfile != s.profile) {
                indexedProfile = s.profile;
                profile = new Keys();
                terms(s.profile, (key, from, to) -> profile.add(key, 0));
            }
            if (search) while (through < s.docIds.size()) {
                Doc d = docs.get(s.docIds.get(through++));
                if (d != null && d.subjects != null && d.subjects.contains(s.name))
                    terms(d.content, (key, from, to) -> records.add(key, through - 1));
            }
        }
    }

    private interface Token {
        void accept(int key, int from, int to);
    }

    private static int pair(int first, int second) {
        return (first * 0x01000193) ^ second;
    }

    // 连续汉字取相邻两字，西文和数字编号保留整词。按 Unicode 码点遍历。
    private static void terms(String text, Token out) {
        if (text == null) return;
        int last = -1, lastAt = 0, word = -1, hash = 0;
        for (int at = 0; at < text.length();) {
            int start = at, c = text.codePointAt(at);
            at += Character.charCount(c);
            c = Character.toLowerCase(c);
            boolean ideograph = Character.isIdeographic(c);
            if (!ideograph && (Character.isLetterOrDigit(c) || c == '_')) {
                if (word < 0) { word = start; hash = 0x811c9dc5; }
                hash = (hash ^ c) * 0x01000193;
            } else if (word >= 0) {
                out.accept(hash, word, start);
                word = -1;
            }
            if (ideograph && last != -1) out.accept(pair(last, c), lastAt, at);
            last = ideograph ? c : -1;
            lastAt = start;
        }
        if (word >= 0) out.accept(hash, word, text.length());
    }

    /** 每词一槽。高 32 位是指纹，低 31 位是最近的挂载位置加一，另 1 位标记跨记录重复。 */
    private static final class Keys {
        private long[] table = new long[0];
        private int size;

        private int slot(int key) {
            int p = (key ^ (key >>> 16)) & (table.length - 1);
            while (table[p] != 0 && (int) (table[p] >>> 32) != key) p = (p + 1) & (table.length - 1);
            return p;
        }

        int position(int key) {
            return table.length == 0 ? -1 : ((int) table[slot(key)] & Integer.MAX_VALUE) - 1;
        }

        // 补检要定位一条原文。多条都出现过时，不能因为索引只存最新位置而偏向新记录。
        int uniquePosition(int key) {
            if (table.length == 0) return -1;
            int stored = (int) table[slot(key)];
            return stored > 0 ? stored - 1 : -1;
        }

        boolean has(int key) {
            return position(key) >= 0;
        }

        void add(int key, int index) {
            if (size * 3 >= table.length * 2) {
                long[] old = table;
                table = new long[Math.max(16, old.length * 2)];
                for (long value : old) if (value != 0) table[slot((int) (value >>> 32))] = value;
            }
            int slot = slot(key);
            long value = index + 1L;
            if (table[slot] == 0) size++;
            else if ((int) table[slot] != value) value |= 0x80000000L;
            table[slot] = ((long) key << 32) | value;
        }
    }
}
