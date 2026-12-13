package org.example;

import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * 同层同主语的一张临时邻接表。只消费已有矩阵，选种线程在发起抽父前完成全部计算。
 * observed 区分未评分与低分。eligible 只含本轮过线且未被失败记忆排除的边。
 */
final class SeedNeighborhood {
    private final Map<String, Integer> index = new HashMap<>();
    private final BitSet[] observed, eligible, strong;
    private final double normalGate;
    private final int extraCapacity;
    private final BitSet comparable = new BitSet(), work = new BitSet();

    SeedNeighborhood(Collection<String> names, double normalGate, int capacity) {
        for (String name : names) index.put(name, index.size());
        int size = names.size();
        this.normalGate = normalGate;
        // 除种子外，至少留一个同主语外部成员用来判断边界。
        extraCapacity = Math.max(0, Math.min(capacity - 2, size - 3));
        observed = rows(size);
        eligible = rows(size);
        strong = rows(size);
    }

    private static BitSet[] rows(int n) {
        BitSet[] rows = new BitSet[n];
        for (int i = 0; i < n; i++) rows[i] = new BitSet();
        return rows;
    }

    private static void link(BitSet[] rows, int a, int b) {
        rows[a].set(b);
        rows[b].set(a);
    }

    void observe(String first, String second) {
        link(observed, index.get(first), index.get(second));
    }

    void qualify(String first, String second, double score) {
        int a = index.get(first), b = index.get(second);
        link(eligible, a, b);
        if (score >= normalGate) link(strong, a, b);
    }

    static final class Metrics {
        final int comparable, common, potentialExtra, extraCapacity;
        final double similarity, coverage;

        Metrics(int comparable, int common, int union, int potentialExtra, int extraCapacity, int peers) {
            this.comparable = comparable;
            this.common = common;
            this.potentialExtra = potentialExtra;
            this.extraCapacity = extraCapacity;
            similarity = union == 0 ? 0 : (double) common / union;
            coverage = peers == 0 ? 0 : (double) comparable / peers;
        }

        double bonus(double neighborBonus, double potentialBonus) {
            double fraction = extraCapacity == 0 ? 0 : (double) potentialExtra / extraCapacity;
            return coverage * (neighborBonus * similarity + potentialBonus * fraction);
        }
    }

    Metrics metrics(String first, String second) {
        int a = index.get(first), b = index.get(second);
        // 两端各自的对角线都为空，交集自然排除种子自身和只有一侧评分的第三节点。
        comparable.clear();
        comparable.or(observed[a]);
        comparable.and(observed[b]);
        work.clear();
        work.or(eligible[a]);
        work.or(eligible[b]);
        work.and(comparable);
        int union = work.cardinality();
        work.and(eligible[a]);
        work.and(eligible[b]);
        int common = work.cardinality();
        work.and(strong[a]);
        work.and(strong[b]);
        return new Metrics(comparable.cardinality(), common, union,
                Math.min(work.cardinality(), extraCapacity), extraCapacity, index.size() - 2);
    }
}
