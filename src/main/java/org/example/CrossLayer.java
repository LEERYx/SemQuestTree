package org.example;

import java.io.IOException;
import java.util.*;
import static org.example.SemQuestTree.*;

/** Read-only screening of terminal predicates on different branches. */
final class CrossLayer {
    private static final class Entry {
        final SemNode node,parent,zone;
        final Set<String> grams=new HashSet<>();
        Entry(SemNode n,SemNode parent,SemNode zone) {
            node=n; this.parent=parent;this.zone=zone;
            String s=n.add.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]","");
            for(int i=1;i<s.length();i++) grams.add(s.substring(i-1,i+1));
        }
    }
    private static final class Pair {
        final Entry a,b;
        final String reason;
        Pair(Entry a,Entry b,String reason) { this.a=a; this.b=b; this.reason=reason; }
    }
    private final Map<String,List<Entry>> index=new HashMap<>();
    private final List<Pair> pairs=new ArrayList<>();
    private final SemNode root;
    private boolean capped;
    private CrossLayer(SemNode root) { this.root=root; }

    private void visit(SemNode parent,SemNode zone) {
        for(SemNode n:parent.children) {
            if (pairs.size()>=1000) { capped=true; return; }
            if (!n.isLeaf()) {
                visit(n,parent==root && n.add==null?n:zone);
                continue;
            }
            if (n.add==null || n.other) continue;
            Entry e=new Entry(n,parent,zone);
            Set<String> keys=new LinkedHashSet<>();
            keys.add("name:"+n.name);
            keys.add("rule:"+n.add);
            for (Doc d:n.docs) if (d.leaves.size()>1) keys.add("doc:"+d.id);
            for (String gram:e.grams) keys.add("text:"+gram);
            Map<Entry,Integer> shared=new LinkedHashMap<>();
            Map<Entry,String> reasons=new LinkedHashMap<>();
            for (String key:keys) {
                List<Entry> bucket=index.computeIfAbsent(key,k->new ArrayList<>());
                for(Entry prior:bucket) {
                    if (prior.parent==parent || prior.zone!=zone ||
                            !Objects.equals(prior.node.subject,n.subject)) continue;
                    if (key.startsWith("text:")) shared.merge(prior,1,Integer::sum);
                    else reasons.put(prior,key.startsWith("doc:")?"共同落位":key.startsWith("rule:")?"同判据":"同名");
                }
                if (bucket.size()<64) bucket.add(e);
                else capped=true;
            }
            shared.forEach((k,hits)->{
                if (2.0*hits/(e.grams.size()+k.grams.size())>=.42) reasons.putIfAbsent(k,"判据文字相似");
            });
            for (Map.Entry<Entry,String> match:reasons.entrySet()) {
                if (pairs.size()>=1000) { capped=true; return; }
                pairs.add(new Pair(match.getKey(),e,match.getValue()));
            }
        }
    }

    static void scan(PlacementReview.Plan plan,int offset,int limit,int budget) throws IOException {
        SemQuestTree tree=plan.tree;
        CrossLayer scan=new CrossLayer(tree.placementRoot());
        scan.visit(scan.root,scan.root);
        scan.pairs.sort(Comparator.comparingInt(p->"判据文字相似".equals(p.reason)?1:0));
        plan.total=scan.pairs.size();
        plan.capped=scan.capped;
        Prompts ps=tree.prompts();
        if (ps.reduceContainTemplate==null) throw new IllegalStateException("缺少包含判据模板");
        int end=Math.min(plan.total,offset+limit);
        for (int i=offset;i<end && plan.tokens<budget;i++) {
            Pair pair=scan.pairs.get(i);
            SemNode a=pair.a.node,b=pair.b.node;
            LinkedHashMap<String,NoulSpec> qs=new LinkedHashMap<>();
            qs.put("甲包含乙",new NoulSpec(null,ps.reduceContain(a.add,b.add),b.add,ps.noulNoHan,ps.noulNoLatin));
            qs.put("乙包含甲",new NoulSpec(null,ps.reduceContain(b.add,a.add),a.add,ps.noulNoHan,ps.noulNoLatin));
            List<Step> steps=new ArrayList<>();
            Map<String,Double> scores=tree.placementQuestions("跨层范围复核",null,qs,steps);
            plan.meter(steps);
            double gate=tree.dimContainGate();
            boolean left=scores.get("甲包含乙")>=gate,right=scores.get("乙包含甲")>=gate;
            Map<String,Object> row=new LinkedHashMap<>();
            row.put("id","分支对 "+(i+1));
            row.put("kind",left&&right?"疑似等价":left?"甲包含乙":right?"乙包含甲":"未确认包含");
            row.put("content",pair.reason);
            row.put("before",Arrays.asList("甲 "+tree.routeLabel(a),"乙 "+tree.routeLabel(b)));
            row.put("evidence",Collections.singletonList(MultiPlacement.evidence(a.add,b.add,scores)));
            plan.rows.add(row);
        }
    }
}
