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
        SAMPLE("记忆漏判"), BOUNDARY("边界不清"), IMBALANCE("单侧子树占比过高");

        final String label;
        Reason(String label) { this.label = label; }
    }

    private static final class Entry {
        final Reason reason;
        final String version;
        final int peerCount;
        Entry(Reason reason, String version, int peerCount) {
            this.reason = reason;
            this.version = version;
            this.peerCount = peerCount;
        }
    }

    private final Map<String, Map<String, Entry>> layers = new LinkedHashMap<>();

    static String fingerprint(Object... values) {
        byte[] bytes = Json.write(Arrays.asList(values)).getBytes(StandardCharsets.UTF_8);
        return UUID.nameUUIDFromBytes(bytes).toString();
    }

    /** 只在相关输入变化后重试。次序固定，维度分变化导致的顺序交换不影响种子身份。 */
    private static String version(Reason reason, String policy, SemQuestTree.SemNode parent,
            SemQuestTree.SemNode a, SemQuestTree.SemNode b, int samples, int peerCount) {
        if (a.id.compareTo(b.id) > 0) {
            SemQuestTree.SemNode temp = a;
            a = b;
            b = temp;
        }
        String context = null;
        if (reason == Reason.IMBALANCE && !SemQuestTree.redundantLayer(a,b)) return null;
        if (reason == Reason.SAMPLE) {
            context = fingerprint(SemQuestTree.sampleVersion(a, samples), SemQuestTree.sampleVersion(b, samples));
        } else if (reason == Reason.BOUNDARY || reason == Reason.IMBALANCE) {
            // 新枝追加在末尾。原同主语分支被编辑、移除或重排时保守地重新检查。
            List<String> peers = new ArrayList<>();
            int count = 0;
            for (SemQuestTree.SemNode n : parent.children) {
                if (n.other || !java.util.Objects.equals(a.subject, n.subject)) continue;
                if (peerCount <= 0 || count < peerCount) peers.add(fingerprint(n.id, n.name, n.add));
                count++;
            }
            // 覆盖率与分差会因新增分支而改变，扩容至少一半再给原组合一次机会。
            if (peerCount > 0 && count >= peerCount + (peerCount + 1) / 2) {
                return null;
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
        if (e.version.equals(version(e.reason, policy, parent, a, b, samples, e.peerCount))) return e.reason;
        layer.remove(key);
        return null;
    }

    void remember(Reason reason, String policy, SemQuestTree.SemNode parent,
                  SemQuestTree.SemNode a, SemQuestTree.SemNode b, int samples) {
        int count = 0;
        if (reason == Reason.BOUNDARY || reason == Reason.IMBALANCE) {
            for (SemQuestTree.SemNode n : parent.children)
                if (!n.other && java.util.Objects.equals(a.subject,n.subject)) count++;
        }
        layers.computeIfAbsent(parent.id, k -> new LinkedHashMap<>()).put(SemQuestTree.pairKey(a.id, b.id),
                new Entry(reason, version(reason, policy, parent, a, b, samples, count), count));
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
        if (old == null) return 0;
        // 仅跨入紧急水位时提前检查。水位以上仍需新增直子，连续失败仍退避。
        if (old.size() < limits.urgent && width >= limits.urgent) return 0;
        int step = width >= limits.pressure ? limits.pressureStep : limits.normalStep;
        int extra = Math.min(limits.backoff, Math.max(0, streak.getOrDefault(parent.id, 0) - 1));
        int added = 0;
        for (SemQuestTree.SemNode child : parent.children)
            if (!old.contains(child.id)) added++;
        int wait = Math.max(0, step + extra - added);
        return old.size() < limits.urgent ? Math.min(limits.urgent - width, wait) : wait;
    }

    void compressed(SemQuestTree.SemNode parent,SemQuestTree.SemNode removed) {
        layers.remove(removed.id);
        baseline.remove(removed.id);
        streak.remove(removed.id);
        prune(parent);
        recordAttempt(parent,true);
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
            if (entry.peerCount > 0) m.put("peerCount", Integer.toString(entry.peerCount));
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
                        .put((String) m.get("pair"), new Entry(reason, (String) m.get("version"),
                                m.get("peerCount") == null ? 0 : Integer.parseInt(m.get("peerCount").toString())));
            } catch (IllegalArgumentException unknown) {
                // 未知版本的失败原因不阻断表加载，也不阻止本次候选。
            }
        }
    }
}
