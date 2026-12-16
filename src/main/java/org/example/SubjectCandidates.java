package org.example;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** 写入前在本地找候选。名称只决定向模型询问哪些主语，归属仍由判据决定。 */
final class SubjectCandidates {
    static final int DEFAULT_MAX_OWNERS = 8;

    private SubjectCandidates() {}

    /** 同一位置保留最长称谓及其全部可能指代。 */
    private static final class Mention {
        final int end;
        final String text;
        final Set<String> owners = new LinkedHashSet<>();

        Mention(int end, String text) {
            this.end = end;
            this.text = text;
        }
    }

    /** 复用最长称谓匹配的位置，避免把全称的一部分当成另一个对象。 */
    static final class Selection {
        final Map<String, Set<String>> names = new LinkedHashMap<>();
        final Map<String, Set<String>> shared = new LinkedHashMap<>();
        final Map<String, Set<String>> clues = new LinkedHashMap<>();
        final Map<String, Integer> skippedClues = new LinkedHashMap<>();
        final Map<String, String> rephraseSources = new LinkedHashMap<>();
        final Map<String, SubjectHistory> historyClues = new LinkedHashMap<>();
        final Set<String> sharedHistory = new LinkedHashSet<>();
        final Set<String> distinctClues = new LinkedHashSet<>();
        int mentionCount;
        private String context;
        private final Map<Integer, Mention> standalone = new LinkedHashMap<>();

        // 同一简称还出现在更长称谓内时，只在对应的消歧题中标记独立出现的位置。
        String markedContent(String content, Set<String> terms) {
            StringBuilder marked = new StringBuilder();
            int from = 0;
            for (Map.Entry<Integer, Mention> item : standalone.entrySet()) {
                Mention m = item.getValue();
                if (!terms.contains(m.text)) continue;
                marked.append(content, from, item.getKey()).append('【')
                        .append(content, item.getKey(), m.end).append('】');
                from = m.end;
            }
            return from == 0 ? content : marked.append(content, from, content.length()).toString();
        }

        private boolean alsoEmbedded(String text) {
            String shortName = text.toLowerCase(Locale.ROOT);
            for (String owner : shared.get(text)) {
                for (String term : names.get(owner)) {
                    if (term.length() > text.length() && term.toLowerCase(Locale.ROOT).contains(shortName)) return true;
                }
            }
            return false;
        }

        /** 只标出原文中最完整的线索，避开已点名的对象和西文单词内部。 */
        String markedClue(String content, String name) {
            Set<String> terms = clues.get(name);
            if (terms == null || context == null || context.length() != content.length()) return content;
            String term = Collections.max(terms, (a, b) -> Integer.compare(a.length(), b.length()));
            StringBuilder marked = new StringBuilder();
            int from = 0;
            for (int at = find(context, term, 0); at >= 0; at = find(context, term, from)) {
                int end = at + term.length();
                marked.append(content, from, at).append('【').append(content, at, end).append('】');
                from = end;
            }
            return from == 0 ? content : marked.append(content, from, content.length()).toString();
        }

        /** 只在同一处描述的竞争者之间消歧，不让同句另一个独立对象参与竞争。 */
        Collection<List<String>> sharedClueGroups() {
            if (clues.size() < 2 || context == null) return Collections.emptyList();
            Map<String, List<String>> groups = new LinkedHashMap<>();
            clues.forEach((name, terms) -> {
                if (terms.size() == 1)
                    groups.computeIfAbsent(terms.iterator().next(), k -> new ArrayList<>()).add(name);
            });
            groups.entrySet().removeIf(e -> {
                if (e.getValue().size() < 2) return true;
                String term = e.getKey();
                int at = find(context, term, 0);
                return at < 0 || find(context, term, at + term.length()) >= 0;
            });
            return groups.values();
        }
    }

    /** 返回候选正名和原文中的称谓。空映射表示证据不足，调用方应保留全表。 */
    static Map<String, Set<String>> select(Collection<SubjectNode> subjects, String content) {
        return scan(subjects, content).names;
    }

    static Selection scan(Collection<SubjectNode> subjects, String content) {
        return scan(subjects, content, false);
    }

    static Selection scan(Collection<SubjectNode> subjects, String content, boolean implicit) {
        return scan(subjects, content, implicit, DEFAULT_MAX_OWNERS);
    }

    static Selection scan(Collection<SubjectNode> subjects, String content, boolean implicit, int maxOwners) {
        return scan(subjects, content, implicit, maxOwners, SubjectProfile.DEFAULT_REPHRASES);
    }

    static Selection scan(Collection<SubjectNode> subjects, String content, boolean implicit,
                          int maxOwners, int rephraseLimit) {
        return scan(subjects, content, implicit, maxOwners, rephraseLimit, SubjectHistory.DEFAULT_GATE);
    }

    static Selection scan(Collection<SubjectNode> subjects, String content, boolean implicit,
                          int maxOwners, int rephraseLimit, double historyGate) {
        Selection result = new Selection();
        if (subjects.size() < 2 || content == null || content.isEmpty()) return result;
        int originalLength = content.length();
        content = content.toLowerCase(Locale.ROOT);
        TreeMap<Integer, Mention> mentions = new TreeMap<>();
        for (SubjectNode s : subjects) {
            collect(mentions, content, s.name, s.name);
            for (SubjectNode.Alias alias : s.aliases) {
                if (!s.name.equals(alias.text)) collect(mentions, content, alias.text, s.name);
            }
        }

        Map<String, Set<String>> matches = result.names;
        boolean reliable = false;
        int end = 0;
        Set<String> context = new LinkedHashSet<>();
        StringBuilder rest = implicit ? new StringBuilder(content) : null;
        for (Map.Entry<Integer, Mention> item : mentions.entrySet()) {
            Mention m = item.getValue();
            if (m.end <= end) continue;  // 被更长称谓包含。其他位置的独立出现仍然有效。
            result.mentionCount++;
            if (implicit) {
                for (int at = item.getKey(); at < m.end; at++) rest.setCharAt(at, '\0');
            } else if (item.getKey() > end) addHints(context, content, end, item.getKey());
            if (m.owners.size() > 1) {
                result.shared.put(m.text, m.owners);
                // 大小写转换改变下标或称谓部分交叠时，保留原文。
                if (content.length() == originalLength && item.getKey() >= end)
                    result.standalone.put(item.getKey(), m);
            }
            end = m.end;
            if (m.text.codePointCount(0, m.text.length()) >= 2) reliable = true;
            for (String owner : m.owners) {
                matches.computeIfAbsent(owner, key -> new LinkedHashSet<>()).add(m.text);
            }
        }
        if (!reliable) {
            Selection unnamed = new Selection();
            if (implicit && mentions.isEmpty()) supplement(subjects, content, unnamed, maxOwners, rephraseLimit, historyGate);
            return unnamed;
        }
        if (!result.standalone.isEmpty()) {
            Set<String> embedded = new LinkedHashSet<>(result.shared.keySet());
            embedded.removeIf(term -> !result.alsoEmbedded(term));
            result.standalone.values().removeIf(m -> !embedded.contains(m.text));
        }
        if (implicit) {
            supplement(subjects, rest.toString(), result, maxOwners, rephraseLimit, historyGate);
            return result;
        }
        if (end < content.length()) addHints(context, content, end, content.length());

        // 已点名主语的画像能解释的短语，不能单独作为补入其他主语的依据。
        for (SubjectNode s : subjects) {
            if (context.isEmpty()) break;
            if (!matches.containsKey(s.name) || s.profile == null) continue;
            String profile = s.profile.toLowerCase(Locale.ROOT);
            context.removeIf(hint -> find(profile, hint, 0) >= 0);
        }
        // 与生长规则的第一人称归一约定一致，只保留候选，不直接指定归属。
        boolean firstPerson = content.contains("我");
        for (SubjectNode s : subjects) {
            if (matches.containsKey(s.name)) continue;
            if ((firstPerson && isUser(s)) || sharesHint(s.profile, context))
                matches.put(s.name, Collections.emptySet());
        }
        return result;
    }

    /** 从未点名的部分找画像线索。短片段被更完整的描述包含时，只保留完整描述的候选。 */
    private static void supplement(Collection<SubjectNode> subjects, String text, Selection result,
                                   int maxOwners, int rephraseLimit, double historyGate) {
        result.context = text;
        String self = firstPerson(text);
        TreeMap<Integer, Mention> spans = new TreeMap<>();
        Map<String, List<Integer>> anchors = new LinkedHashMap<>();
        for (int i = 0; i < text.length(); ) {
            int start = i;
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (!Character.isLetter(cp) || insideWord(text, start)) continue;
            int end = i;
            if (wordChar(cp)) {
                while (end < text.length() && wordChar(text.codePointAt(end)))
                    end += Character.charCount(text.codePointAt(end));
                if (text.codePointCount(start, end) < 4) continue;
            } else {
                for (int n = 1; n < 3 && end < text.length() && Character.isLetter(text.codePointAt(end)); n++)
                    end += Character.charCount(text.codePointAt(end));
                if (text.codePointCount(start, end) < 3 || insideWord(text, end)) continue;
            }
            anchors.computeIfAbsent(text.substring(start, end), k -> new ArrayList<>()).add(start);
        }
        BitSet covered = new BitSet();
        boolean hasRephrases = false;
        for (SubjectNode s : subjects) {
            if (!s.rephrases.isEmpty() || (historyGate > 0 && !s.history.isEmpty())) hasRephrases = true;
            boolean named = result.names.containsKey(s.name);
            if (!named && self != null && isUser(s))
                result.clues.computeIfAbsent(s.name, k -> new LinkedHashSet<>()).add(self);
            if (!anchors.isEmpty()) matchProfile(text, self, s, anchors, spans, covered);
        }
        int end = 0;
        int selfAt = self == null ? -1 : find(text, self, 0);
        List<Mention> broad = new ArrayList<>();
        Map<String, BitSet> sharedWithNamed = new LinkedHashMap<>();
        covered.clear();
        for (Map.Entry<Integer, Mention> item : spans.entrySet()) {
            Mention m = item.getValue();
            if (m.end <= end) continue;
            end = m.end;
            if (hasRephrases) covered.set(item.getKey(), m.end);
            // 三字短片段若被多个画像共用，通常只是语法成分或泛称，不能据此缩小范围。
            if (m.owners.size() > 1 && m.text.codePointCount(0, m.text.length()) < 4) continue;
            if (!Collections.disjoint(result.names.keySet(), m.owners)) {
                // 一次共同事件可能被写进两份画像。只有另一方有独立的历史依据时，才允许补回它。
                if (historyGate > 0 && m.owners.size() == 2) {
                    for (String owner : m.owners) if (!result.names.containsKey(owner))
                        sharedWithNamed.computeIfAbsent(owner, k -> new BitSet()).set(item.getKey(), end);
                }
                continue;
            }
            if (m.owners.size() == 1) result.distinctClues.addAll(m.owners);
            // “我的室友”中的“我”只是关系的一部分，另有独立自称时才可据此补回本人。
            if (selfAt >= item.getKey() && selfAt < end) selfAt = find(text, self, end);
            if (maxOwners > 0 && m.owners.size() > maxOwners) broad.add(m);
            else addClue(result, m);
        }
        // 有更具体的指代时不让公共背景撑大候选集。仅有共用描述时保留整组，不按登记顺序截断。
        if (result.names.isEmpty() && result.clues.isEmpty()) {
            for (Mention m : broad) addClue(result, m);
        } else {
            for (Mention m : broad) result.skippedClues.put(m.text, m.owners.size());
        }
        for (Map.Entry<String, Set<String>> item : result.clues.entrySet()) {
            if (selfAt >= 0 && item.getValue().contains(self)) result.distinctClues.add(item.getKey());
            result.names.put(item.getKey(), Collections.emptySet());
        }
        // 只扩大已经过筛的候选，不用模型改写缩小原本应比较的范围。
        if (hasRephrases && rephraseLimit > 0 && !result.names.isEmpty() && result.names.size() < subjects.size())
            supplementRephrases(subjects, text, covered, sharedWithNamed, result, rephraseLimit, historyGate);
    }

    /** 弱线索必须全文匹配，且只有一个可能的归属。称谓和原画像命中始终优先。 */
    private static void supplementRephrases(Collection<SubjectNode> subjects, String text,
                                            BitSet direct, Map<String, BitSet> sharedWithNamed,
                                            Selection result, int limit, double historyGate) {
        TreeMap<Integer, Mention> matches = new TreeMap<>();
        Map<String, String> sources = new LinkedHashMap<>();
        Map<String, SubjectHistory> verified = new LinkedHashMap<>();
        for (SubjectNode s : subjects) {
            if (historyGate > 0 && !s.history.isEmpty()) {
                int count = 0;
                for (SubjectHistory h : s.history.values()) {
                    if (h.score < historyGate) continue;
                    if (++count > limit) break;
                    if (find(text, h.term, 0) < 0) continue;
                    collect(matches, text, h.term, s.name);
                    verified.put(h.term, h);
                    sources.put(h.term, h.source);
                }
            }
            int used = 0;
            for (Map.Entry<String, String> e : s.rephrases.entrySet()) {
                if (++used > limit) break;
                String term = e.getKey().toLowerCase(Locale.ROOT);
                if (find(text, term, 0) < 0) continue;
                collect(matches, text, term, s.name);
                sources.putIfAbsent(term, e.getValue());
            }
        }
        int end = 0;
        for (Map.Entry<Integer, Mention> item : matches.entrySet()) {
            Mention m = item.getValue();
            if (m.end <= end) continue;
            end = m.end;
            if (m.owners.size() != 1) continue;
            String name = m.owners.iterator().next();
            if (result.names.containsKey(name)) continue;
            if (direct.nextClearBit(item.getKey()) >= end) {
                BitSet shared = sharedWithNamed.get(name);
                if (!verified.containsKey(m.text) || shared == null || shared.nextClearBit(item.getKey()) < end) continue;
                result.sharedHistory.add(name);
            }
            result.names.put(name, Collections.emptySet());
            result.clues.put(name, Collections.singleton(m.text));
            result.rephraseSources.put(m.text, sources.get(m.text));
            if (verified.containsKey(m.text)) result.historyClues.put(name, verified.get(m.text));
            result.distinctClues.add(name);
        }
    }

    private static void addClue(Selection result, Mention m) {
        for (String owner : m.owners)
            result.clues.computeIfAbsent(owner, k -> new LinkedHashSet<>()).add(m.text);
    }

    /** 重复片段只在每份画像内定位一次，不同位置仍分别判断后续描述和词界。 */
    private static void matchProfile(String text, String self, SubjectNode s,
                                     Map<String, List<Integer>> anchors, Map<Integer, Mention> spans, BitSet covered) {
        if (s.profile == null || s.profile.isEmpty()) return;
        String profile = s.profile.toLowerCase(Locale.ROOT);
        if ("我".equals(self) && profile.contains("用户的"))
            profile += '\n' + profile.replace("用户的", "我") + '\n' + profile.replace("用户的", "我的");
        for (Map.Entry<String, List<Integer>> anchor : anchors.entrySet()) {
            String key = anchor.getKey();
            int first = -1;
            for (int start : anchor.getValue()) {
                if (covered.get(start)) continue;
                if (first < 0) first = find(profile, key, 0);
                if (first < 0) break;
                int end = longest(text, start, key, profile, first);
                if (end <= start) continue;
                Mention m = spans.get(start);
                if (m == null || end > m.end) {
                    m = new Mention(end, text.substring(start, end));
                    spans.put(start, m);
                }
                if (end == m.end) m.owners.add(s.name);
                // 已匹配到短语边界，内部起点不可能再延伸出更长线索。
                // 保留首位以发现共用描述，避免受两份画像的登记顺序影响。
                if (end == text.length() || !canExtend(text.codePointAt(end)))
                    covered.set(start + 1, end);
            }
        }
    }

    private static String firstPerson(String text) {
        if (text.contains("我")) return "我";
        for (String word : new String[]{"i", "my", "me", "myself"})
            if (find(text, word, 0) >= 0) return word;
        return null;
    }

    private static boolean canExtend(int cp) {
        return Character.isLetterOrDigit(cp) || cp == ' ';
    }

    private static int longest(String text, int start, String key, String profile, int first) {
        int best = start;
        for (int pos = first; pos >= 0; pos = find(profile, key, pos + 1)) {
            int i = start + key.length(), j = pos + key.length();
            // 三字片段至少一侧应有画像边界，避免在长句中截出无关的片段。
            if (key.codePointCount(0, key.length()) >= 4 || pos == 0 || j == profile.length()
                    || !Character.isLetter(profile.codePointBefore(pos)) || !Character.isLetter(profile.codePointAt(j)))
                best = Math.max(best, i);
            while (i < text.length() && j < profile.length()) {
                int cp = text.codePointAt(i);
                if (cp != profile.codePointAt(j) || !canExtend(cp)) break;
                i += Character.charCount(cp);
                j += Character.charCount(cp);
                if (cp != ' ' && !insideWord(text, i) && !insideWord(profile, j)) best = Math.max(best, i);
            }
            if (best == text.length() || !canExtend(text.codePointAt(best))) break;
        }
        return best;
    }

    /** 同名对象多时限制每题的候选清单长度，并保留当前对象。 */
    static String ownerNames(String name, Set<String> terms, Map<String, Set<String>> shared) {
        List<String> names = new ArrayList<>(5);
        for (String term : terms) {
            for (String owner : shared.get(term)) {
                if (names.contains(owner)) continue;
                if (names.size() == 5) {
                    if (!names.contains(name)) names.set(4, name);
                    return String.join("、", names) + "等";
                }
                names.add(owner);
            }
        }
        return String.join("、", names);
    }

    /** 有独立称谓的对象才值得再问。共享别名本身不能证明存在第二个对象。
     *  无称谓的候选只在唯一时复核，避免把同一画像线索扩展到多个主语。 */
    static Set<String> independent(Map<String, Set<String>> selected, Set<String> shared) {
        int implicit = 0;
        for (Set<String> terms : selected.values()) {
            if (terms.isEmpty()) implicit++;
        }
        Set<String> names = new LinkedHashSet<>();
        for (Map.Entry<String, Set<String>> entry : selected.entrySet()) {
            Set<String> terms = entry.getValue();
            if (terms.isEmpty() ? implicit == 1 : !shared.containsAll(terms)) names.add(entry.getKey());
        }
        return names;
    }

    private static void collect(Map<Integer, Mention> mentions, String content, String text, String owner) {
        if (text == null || text.trim().isEmpty()) return;
        String literal = text.toLowerCase(Locale.ROOT);
        for (int at = find(content, literal, 0); at >= 0; at = find(content, literal, at + 1)) {
            int end = at + literal.length();
            Mention current = mentions.get(at);
            if (current == null || end > current.end) {
                current = new Mention(end, text);
                mentions.put(at, current);
            }
            if (end == current.end) current.owners.add(owner);
        }
    }

    private static boolean isUser(SubjectNode subject) {
        if ("用户".equals(subject.name)) return true;
        for (SubjectNode.Alias alias : subject.aliases)
            if ("用户".equals(alias.text)) return true;
        return false;
    }

    private static boolean sharesHint(String profile, Set<String> hints) {
        if (profile == null || hints.isEmpty()) return false;
        String lower = profile.toLowerCase(Locale.ROOT);
        for (String hint : hints)
            if (find(lower, hint, 0) >= 0) return true;
        return false;
    }

    static boolean containsTerm(String text, String term) {
        return text != null && term != null && !term.isEmpty() && find(text, term, 0) >= 0;
    }

    private static int find(String text, String term, int from) {
        for (int at = text.indexOf(term, from); at >= 0; at = text.indexOf(term, at + 1)) {
            if (!insideWord(text, at) && !insideWord(text, at + term.length())) return at;
        }
        return -1;
    }

    // 连续的西文、数字和下划线组成一个词，汉字相邻无需空格。
    static boolean insideWord(String s, int at) {
        return at > 0 && at < s.length() && wordChar(s.codePointBefore(at)) && wordChar(s.codePointAt(at));
    }

    private static boolean wordChar(int cp) {
        return cp == '_' || Character.isDigit(cp) || Character.isUpperCase(cp) || Character.isLowerCase(cp);
    }

    /** 仅用称谓之外的连续四字短语或完整单词补候选。线索在本条内容中只提取一次。 */
    private static void addHints(Set<String> hints, String text, int start, int end) {
        int letters = 0;
        for (int at = start; at < end; ) {
            int cp = text.codePointAt(at);
            at += Character.charCount(cp);
            letters = Character.isLetter(cp) ? letters + 1 : 0;
            if (letters < 4 || insideWord(text, at)) continue;
            int from = text.offsetByCodePoints(at, -4);
            while (from > start && insideWord(text, from))
                from -= Character.charCount(text.codePointBefore(from));
            hints.add(text.substring(from, at));
        }
    }
}
