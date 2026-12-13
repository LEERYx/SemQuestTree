package org.example;

import java.util.*;
import static org.example.SemQuestTree.*;

/** Zero-call analysis. A plan is used only while the server holds the table lock. */
final class LayerCompression {
    final SemNode parent, middle;
    final int residents, traffic;
    final long saving;
    final String version;

    private LayerCompression(SemNode parent, SemNode middle, int residents, int traffic, long saving) {
        this.parent=parent;
        this.middle=middle;
        this.residents=residents;
        this.traffic=traffic;
        this.saving=saving;
        List<Object> branches=new ArrayList<>();
        for (SemNode layer : Arrays.asList(parent,middle))
            for (SemNode n : layer.children) branches.add(Arrays.asList(n.id,n.name,n.add));
        version=ReductionMemory.fingerprint(parent.id,parent.name,middle.id,branches,residents,traffic,saving);
    }

    Map<String,Object> summary() {
        Map<String,Object> row=new LinkedHashMap<>();
        row.put("version",version);
        row.put("parent",parent.name);
        row.put("middle",middle.name);
        row.put("nodeId",middle.id);
        List<String> names=new ArrayList<>();
        for (SemNode c : middle.children) names.add(c.name);
        row.put("children",names);
        row.put("before",parent.children.size());
        row.put("after",parent.children.size()+names.size()-1);
        row.put("residents",residents);
        row.put("traffic",traffic);
        row.put("savedChars",saving);
        return row;
    }

    static final class Scan {
        final Map<String,Integer> skipped=new LinkedHashMap<>();
        LayerCompression best;

        Map<String,Object> summary() {
            Map<String,Object> result=new LinkedHashMap<>();
            result.put("candidate",best==null ? null : best.summary());
            result.put("skipped",skipped);
            return result;
        }

        void skip(String reason) { skipped.merge(reason,1,Integer::sum); }
    }

    static Scan scan(SemQuestTree tree,int target) {
        Scan scan=new Scan();
        if (!tree.choiceMode()) visit(tree.placementRoot(),tree.prompts(),target,scan);
        return scan;
    }

    // Residents are unique within a subtree, including its fallback. Merge the
    // smaller set into the larger one to avoid copying deep subtrees repeatedly.
    private static Set<Doc> visit(SemNode parent,Prompts prompts,int target,Scan scan) {
        Set<Doc> all=new HashSet<>(parent.docs);
        if (parent.existingOther()!=null) all.addAll(parent.existingOther().docs);
        Map<SemNode,Integer> sizes=new LinkedHashMap<>();
        for (SemNode child : parent.children) {
            Set<Doc> part=visit(child,prompts,target,scan);
            if (child.add!=null && !child.isLeaf()) sizes.put(child,part.size());
            if (part.size()>all.size()) {
                Set<Doc> swap=all;
                all=part;
                part=swap;
            }
            all.addAll(part);
        }
        for (Map.Entry<SemNode,Integer> e : sizes.entrySet())
            consider(parent,e.getKey(),e.getValue(),all.size(),prompts,target,scan);
        return all;
    }

    private static int size(Prompts ps,SemNode n) {
        return ps.addCriterion(withSubject(n.subject,n.add),n.name).length();
    }

    private static void consider(SemNode p,SemNode n,int count,int traffic,Prompts ps,int target,Scan scan) {
        if (n.ruleAdd!=null || n.ruleSearch!=null || n.admission!=null || !n.docs.isEmpty()
                || (n.existingOther()!=null && !n.existingOther().docs.isEmpty())) {
            scan.skip("保留规则或兜底记忆"); return;
        }
        if (p.children.size()+n.children.size()-1>target && n.children.size()>1) {
            scan.skip("超过目标层宽"); return;
        }
        Set<String> names=new HashSet<>();
        for (SemNode peer : p.children) {
            if (peer.add==null) { scan.skip("主语分区"); return; }
            if (peer!=n) names.add(peer.name);
        }
        long children=0;
        for (SemNode c : n.children) {
            if (c.add==null || !Objects.equals(n.subject,c.subject) || !names.add(c.name)) {
                scan.skip("主语变化或同名冲突"); return;
            }
            children+=size(ps,c);
        }
        // Before: all see n, residents also see children. After: all see children.
        // Ignore the fixed cost of the removed call for a conservative estimate.
        long saving=(long)traffic*size(ps,n)-(traffic-count)*children;
        if (saving<=0 || count==0 || (n.children.size()>1 && (count<2 || count*2L<traffic))) {
            scan.skip("预计收益不足"); return;
        }
        if (scan.best==null || saving>scan.best.saving)
            scan.best=new LayerCompression(p,n,count,traffic,saving);
    }

    void apply(SemQuestServer.Table table) {
        SemQuestTree tree=table.tree;
        int index=parent.children.indexOf(middle);
        if (index<0) throw new IllegalStateException("节点已移动");
        tree.liftChildren(parent,middle,index);
        for (Iterator<Map<String,Object>> it=table.grown.iterator();it.hasNext();) {
            Map<String,Object> g=it.next();
            if (middle.id.equals(g.get("nodeId"))) it.remove();
            else if (middle.id.equals(g.get("parentId"))) {
                g.put("parent",parent.name);
                g.put("parentId",parent.id);
            }
        }
        table.edits.removeIf(e->middle.id.equals(e.get("nodeId")));
        table.failedSeeds.compressed(parent,middle);
        table.review.bind(null);
        table.review.bind(tree);
    }
}
