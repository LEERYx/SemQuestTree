package org.example;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 每表的降维失败记录。仅在持表锁的编排线程读写，和树一起存档、回退。 */
final class ReductionMemory {
    enum Reason {
        NO_PARENT("无法归纳"), CONTAINMENT("包含不足"), LENGTH("超出字数"),
        SAMPLE("记忆漏判"), BOUNDARY("边界不清");

        final String label;
        Reason(String label) { this.label = label; }
    }

    private static final class Entry {
        final Reason reason;
        final String version;
        Entry(Reason reason, String version) { this.reason = reason; this.version = version; }
    }

    private final Map<String, Map<String, Entry>> layers = new LinkedHashMap<>();

    static String fingerprint(Object... values) {
        byte[] bytes = Json.write(Arrays.asList(values)).getBytes(StandardCharsets.UTF_8);
        return UUID.nameUUIDFromBytes(bytes).toString();
    }

    /** 只在相关输入变化后重试。次序固定，维度分变化导致的顺序交换不影响种子身份。 */
    private static String version(Reason reason, String policy, SemQuestTree.SemNode parent,
            SemQuestTree.SemNode a, SemQuestTree.SemNode b, int samples) {
        if (a.id.compareTo(b.id) > 0) {
            SemQuestTree.SemNode temp = a;
            a = b;
            b = temp;
        }
        String context = null;
        if (reason == Reason.SAMPLE) {
            context = fingerprint(SemQuestTree.sampleVersion(a, samples), SemQuestTree.sampleVersion(b, samples));
        } else if (reason == Reason.BOUNDARY) {
            List<String> peers = new ArrayList<>();
            for (SemQuestTree.SemNode n : parent.children) {
                if (!n.other && java.util.Objects.equals(a.subject, n.subject))
                    peers.add(fingerprint(n.id, n.name, n.add));
            }
            java.util.Collections.sort(peers);
            context = fingerprint(peers);
        }
        return fingerprint(policy, parent.name, a.subject, a.name, a.add, b.name, b.add, context);
    }

    Reason previous(String policy, SemQuestTree.SemNode parent, SemQuestTree.SemNode a,
                    SemQuestTree.SemNode b, int samples) {
        Map<String, Entry> layer = layers.get(parent.id);
        if (layer == null) return null;
        String key = SemQuestTree.pairKey(a.id, b.id);
        Entry e = layer.get(key);
        if (e == null) return null;
        if (e.version.equals(version(e.reason, policy, parent, a, b, samples))) return e.reason;
        layer.remove(key);
        return null;
    }

    void remember(Reason reason, String policy, SemQuestTree.SemNode parent,
                  SemQuestTree.SemNode a, SemQuestTree.SemNode b, int samples) {
        layers.computeIfAbsent(parent.id, k -> new LinkedHashMap<>()).put(SemQuestTree.pairKey(a.id, b.id),
                new Entry(reason, version(reason, policy, parent, a, b, samples)));
    }

    void prune(SemQuestTree.SemNode parent) {
        Map<String, Entry> layer = layers.get(parent.id);
        if (layer == null) return;
        Set<String> ids = new HashSet<>();
        for (SemQuestTree.SemNode child : parent.children) ids.add(child.id);
        layer.keySet().removeIf(key -> {
            int split = key.indexOf('\u0001');
            return split < 0 || !ids.contains(key.substring(0, split)) || !ids.contains(key.substring(split + 1));
        });
        if (layer.isEmpty()) layers.remove(parent.id);
    }

    // 记录重挂后的直子 ID。新父本身不计入新增，删除再新增也不会受净宽度影响。
    private final Map<String, Set<String>> baseline = new LinkedHashMap<>();
    private final Map<String, Integer> streak = new LinkedHashMap<>();

    int remaining(SemQuestTree.SemNode parent, SemQuestServer.ReductionLimits limits) {
        Set<String> old = baseline.get(parent.id);
        int width = parent.children.size();
        if (old == null || width >= limits.urgent) return 0;
        int step = width >= limits.pressure ? limits.pressureStep : limits.normalStep;
        int extra = Math.min(limits.backoff, Math.max(0, streak.getOrDefault(parent.id, 0) - 1));
        int added = 0;
        for (SemQuestTree.SemNode child : parent.children)
            if (!old.contains(child.id)) added++;
        return Math.max(0, Math.min(limits.urgent - width, step + extra - added));
    }

    void recordAttempt(SemQuestTree.SemNode parent, boolean success) {
        Set<String> ids = new java.util.LinkedHashSet<>();
        for (SemQuestTree.SemNode child : parent.children) ids.add(child.id);
        baseline.put(parent.id, ids);
        streak.put(parent.id, success ? 0 : streak.getOrDefault(parent.id, 0) + 1);
    }

    void writeTo(Map<String, Object> table) {
        List<Map<String, Object>> cooldowns = new ArrayList<>();
        baseline.forEach((id, children) -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("parent", id);
            entry.put("children", new ArrayList<>(children));
            entry.put("failures", streak.get(id));
            cooldowns.add(entry);
        });
        if (!cooldowns.isEmpty()) table.put("reductionCooldowns", cooldowns);
        List<Map<String, String>> records = new ArrayList<>();
        layers.forEach((parent, layer) -> layer.forEach((key, entry) -> {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("parent", parent);
            m.put("pair", key);
            m.put("reason", entry.reason.name());
            m.put("version", entry.version);
            records.add(m);
        }));
        if (!records.isEmpty()) table.put("reductionFailures", records);
    }

    void restore(Map<String, Object> table) {
        layers.clear();
        baseline.clear();
        streak.clear();
        Object saved = table.get("reductionCooldowns");
        if (saved instanceof List) for (Object raw : (List<?>) saved) {
            if (!(raw instanceof Map)) continue;
            Map<?, ?> m = (Map<?, ?>) raw;
            if (!(m.get("parent") instanceof String) || !(m.get("children") instanceof List)
                    || !(m.get("failures") instanceof Number)) continue;
            String id = (String) m.get("parent");
            Set<String> ids = new java.util.LinkedHashSet<>();
            for (Object child : (List<?>) m.get("children")) if (child instanceof String) ids.add((String) child);
            baseline.put(id, ids);
            streak.put(id, Math.max(0, ((Number) m.get("failures")).intValue()));
        }
        Object records = table.get("reductionFailures");
        if (!(records instanceof List)) return;
        for (Object record : (List<?>) records) {
            if (!(record instanceof Map)) continue;
            Map<?, ?> m = (Map<?, ?>) record;
            if (!(m.get("parent") instanceof String) || !(m.get("pair") instanceof String)
                    || !(m.get("version") instanceof String)) continue;
            try {
                Reason reason = Reason.valueOf(String.valueOf(m.get("reason")));
                layers.computeIfAbsent((String) m.get("parent"), k -> new LinkedHashMap<>())
                        .put((String) m.get("pair"), new Entry(reason, (String) m.get("version")));
            } catch (IllegalArgumentException unknown) {
                // 未知版本的失败原因不阻断表加载，也不阻止本次候选。
            }
        }
    }
}
