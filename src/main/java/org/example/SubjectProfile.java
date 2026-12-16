package org.example;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 画像正文与本地检索短语分开。短语只负责补候选，不能作为事实、别名或下一轮画像的输入。 */
final class SubjectProfile {
    static final int DEFAULT_REPHRASES = 3;
    static final int MAX_REPHRASES = 6;

    final String text;
    final Map<String, String> rephrases;  // 等价短语 → 正文中的原词

    private SubjectProfile(String text, Map<String, String> rephrases) {
        this.text = text;
        this.rephrases = rephrases;
    }

    /** 增量协议只有单个等号或有效的 JSON 画像。未更新的短语仍需在新正文中找到依据。 */
    static SubjectProfile parseUpdate(String raw, SubjectNode s, List<String> docs, int maxChars, int limit) {
        String value = raw == null ? "" : raw.trim();
        if ("=".equals(value)) return new SubjectProfile(s.profile, s.rephrases);
        if (!value.startsWith("{")) throw new IllegalArgumentException("画像增量格式不正确");
        SubjectProfile next = parse(value, s.profile, docs, maxChars, Math.max(1, limit));
        if ("=".equals(next.text)) throw new IllegalArgumentException("画像正文不能是标记");
        Map<String, String> terms = new LinkedHashMap<>();
        if (limit > 0) terms.putAll(next.rephrases);
        s.rephrases.forEach(terms::putIfAbsent);
        return new SubjectProfile(next.text, terms);
    }

    /** 旧模板的纯文本仍可用。损坏的结构化响应不能成为画像或推进增量游标。 */
    static SubjectProfile parse(String raw, String previous, List<String> docs, int maxChars, int limit) {
        String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) throw new IllegalArgumentException("画像生成为空");
        if (limit <= 0) return new SubjectProfile(clamp(text, maxChars), Collections.emptyMap());
        Object pairs = null;
        if (text.startsWith("{") || text.startsWith("[")) {
            Map<String, Object> data = Json.parseObject(text);
            text = data.get("profile") instanceof String ? ((String) data.get("profile")).trim() : "";
            pairs = data.get("rephrases");
        } else if (text.contains("\"rephrases\"") || text.contains("\"profile\"")) {
            throw new IllegalArgumentException("画像响应混入未解析的结构化字段");
        }
        if (text.isEmpty()) throw new IllegalArgumentException("画像生成为空");
        text = clamp(text, maxChars);
        if (!(pairs instanceof List)) return new SubjectProfile(text, Collections.emptyMap());

        Map<String, String> terms = new LinkedHashMap<>();
        for (Object pair : (List<?>) pairs) {
            if (!(pair instanceof List) || ((List<?>) pair).size() != 2) continue;
            List<?> row = (List<?>) pair;
            if (!(row.get(0) instanceof String) || !(row.get(1) instanceof String)) continue;
            String source = ((String) row.get(0)).trim();
            String term = ((String) row.get(1)).trim();
            // 不接受模型从自己新写的画像中凭空补出的依据，且不得跨多条文档拼接。
            if (!phrase(term, 3) || !phrase(source, 2) || !SubjectCandidates.containsTerm(text, source)) continue;
            if (!SubjectCandidates.containsTerm(previous, source)
                    && (docs == null || docs.stream().noneMatch(d -> SubjectCandidates.containsTerm(d, source)))) continue;
            terms.putIfAbsent(term, source);
        }
        // 生成结果已给出相反语序时，用原词补全同样的换序。只用剩余名额，不挤掉模型给出的短语。
        for (Map.Entry<String, String> entry : new LinkedHashMap<>(terms).entrySet()) {
            if (terms.size() >= limit) break;
            String swapped = swappedForm(entry.getValue(), entry.getKey());
            if (swapped != null) terms.putIfAbsent(swapped, entry.getValue());
        }
        return new SubjectProfile(text, terms);
    }

    /** 仅当一整段移到了另一端，另一段仍有相同字且长度一致，才有换序证据。 */
    private static String swappedForm(String source, String term) {
        if (source.length() != term.length() || source.length() > 32
                || !source.codePoints().allMatch(Character::isIdeographic)) return null;
        for (int cut = 2; cut <= source.length() - 2; cut++) {
            if (Character.isLowSurrogate(source.charAt(cut))) continue;
            String left = source.substring(0, cut), right = source.substring(cut);
            if (left.codePointCount(0, left.length()) < 2 || right.codePointCount(0, right.length()) < 2) continue;
            if ((term.endsWith(left) && term.codePointAt(0) == right.codePointAt(0))
                    || (term.startsWith(right) && term.codePointBefore(term.length()) == left.codePointBefore(left.length())))
                return right + left;
        }
        return null;
    }

    /** 生成、融合及旧存档恢复共用校验。保留同一原词的不同说法。 */
    static Map<String, String> checkedTerms(SubjectNode subject, Object pairs, int limit) {
        if (limit <= 0 || subject.profile == null || !(pairs instanceof Map) || ((Map<?, ?>) pairs).isEmpty())
            return Collections.emptyMap();
        Map<String, String> out = new LinkedHashMap<>();
        String profile = subject.profile.toLowerCase(Locale.ROOT);
        for (Map.Entry<?, ?> item : ((Map<?, ?>) pairs).entrySet()) {
            if (!(item.getKey() instanceof String) || !(item.getValue() instanceof String)) continue;
            String term = ((String) item.getKey()).trim();
            String source = ((String) item.getValue()).trim();
            if (!phrase(term, 3) || !phrase(source, 2) || !SubjectCandidates.containsTerm(subject.profile, source)) continue;
            if (source.codePointCount(0, source.length()) >= 3 && term.contains(source)) continue;
            if (profile.contains(term.toLowerCase(Locale.ROOT)) || containsName(subject, source) || containsName(subject, term)) continue;
            if (out.keySet().stream().noneMatch(term::equalsIgnoreCase)) out.put(term, source);
            if (out.size() >= Math.min(limit, MAX_REPHRASES)) break;
        }
        return Collections.unmodifiableMap(out);
    }

    static boolean containsName(SubjectNode subject, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        if (SubjectCandidates.containsTerm(lower, subject.name.toLowerCase(Locale.ROOT))) return true;
        for (SubjectNode.Alias alias : subject.aliases)
            if (alias.text != null && SubjectCandidates.containsTerm(lower, alias.text.toLowerCase(Locale.ROOT))) return true;
        return false;
    }

    static boolean phrase(String text, int minLetters) {
        if (text.codePointCount(0, text.length()) > 32) return false;
        int letters = 0;
        for (int i = 0; i < text.length();) {
            int c = text.codePointAt(i);
            if (Character.isLetter(c)) letters++;
            else if (!Character.isDigit(c) && " -'’·".indexOf(c) < 0) return false;
            i += Character.charCount(c);
        }
        return letters >= minLetters;
    }

    /** 先截断再验依据，避免用已截掉的内容补候选。 */
    private static String clamp(String text, int max) {
        if (max < 1) throw new IllegalArgumentException("画像字数上限必须为正数");
        if (text.codePointCount(0, text.length()) <= max) return text;
        int end = text.offsetByCodePoints(0, max);
        for (int i = end - 1; i >= 0; i--)
            if ("。！？\n；".indexOf(text.charAt(i)) >= 0) return text.substring(0, i + 1);
        return text.substring(0, end);
    }
}
