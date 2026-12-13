package org.example;

import java.io.IOException;
import java.util.*;
import org.example.SemQuestTree.Doc;
import org.example.SemQuestTree.SemNode;
import org.example.SemQuestTree.Step;

/** Per-table state, called under the table lock. No placement changes during scoring. */
final class PlacementReview {
    static final class Change {
        final Doc doc;
        final List<SemNode> before, after;
        final String kind;
        final Map<String,Object> row;

        Change(Doc doc, List<SemNode> before, List<SemNode> after, String kind, Map<String,Object> row) {
            this.doc=doc;
            this.before=before;
            this.after=after;
            this.kind=kind;
            this.row=row;
        }

        void move(boolean reverse) {
            List<SemNode> from = reverse ? after : before, to = reverse ? before : after;
            for (SemNode n : from) if (!to.contains(n)) n.docs.remove(doc);
            doc.leaves.clear();
            for (SemNode n : to) {
                if (!from.contains(n)) n.docs.add(doc);
                doc.leaves.add(n.id);
            }
        }
    }

    static final class Plan {
        final String id = UUID.randomUUID().toString();
        final long revision;
        final SemQuestTree tree;
        final String policy;
        final Map<String,Change> changes = new LinkedHashMap<>();
        final List<Map<String,Object>> rows = new ArrayList<>();
        int tokens, calls, total;
        boolean capped;
        String mode="preview";
        int offset;
        List<String> requested=Collections.emptyList();
        void meter(List<Step> steps) {
            for (Step s:steps) {
                tokens+=s.inputTokens+s.outputTokens;
                calls++;
            }
        }

        Plan(SemQuestTree tree, String policy) {
            this.tree=tree;
            this.policy=policy;
            this.revision=tree.placementRevision();
        }

        Map<String,Object> report() {
            Map<String,Object> data = new LinkedHashMap<>();
            data.put("plan",id);
            data.put("mode",mode);
            data.put("total",total);
            data.put("capped",capped);
            data.put("next",offset+rows.size());
            data.put("requested",requested);
            data.put("rows",rows);
            data.put("proposed",changes.size());
            data.put("tokens",tokens);
            data.put("calls",calls);
            return data;
        }

        List<Change> select(SemQuestTree current, String policy, String plan, Collection<?> ids) {
            if (tree!=current || tree.placementRevision()!=revision || !this.policy.equals(policy)
                    || !id.equals(plan)) throw new IllegalStateException("树或配置已变化，请重新复核");
            if (ids.isEmpty()) throw new IllegalArgumentException("未选择文档");
            List<Change> selected = new ArrayList<>();
            for (Object key : new LinkedHashSet<>(ids)) {
                Change c = changes.get(key);
                if (c==null) throw new IllegalArgumentException("文档不在建议清单中");
                if (current.docOf(c.doc.id)!=c.doc || !c.doc.leaves.equals(idsOf(c.before)))
                    throw new IllegalStateException("原落位已变化");
                for (SemNode n : c.after)
                    if (current.nodeById(n.id)!=n || !n.isLeaf()) throw new IllegalStateException("目标已变化");
                selected.add(c);
            }
            return selected;
        }
    }

    private static Set<String> idsOf(List<SemNode> leaves) {
        Set<String> ids = new LinkedHashSet<>();
        for (SemNode n : leaves) ids.add(n.id);
        return ids;
    }

    private static List<String> names(List<SemNode> leaves) {
        List<String> names = new ArrayList<>();
        for (SemNode n : leaves) names.add(n.name);
        return names;
    }

    private final LinkedHashMap<String,String> dirty = new LinkedHashMap<>();
    private final Set<String> checked = new LinkedHashSet<>();
    private SemQuestTree owner;
    int writes;
    Plan pending;

    void bind(SemQuestTree tree) {
        if (tree == owner) return;
        owner=tree;
        pending=null;
        writes=0;
        dirty.clear();
        checked.clear();
    }

    // Prioritize edited branch residents and parent fallback. Bound the backlog.
    void changed(SemQuestTree tree, SemNode child) {
        bind(tree);
        pending=null;
        SemNode parent=tree.parentNodeOf(child);
        if (parent==null || child==null || child.add==null) return;
        if (parent.existingOther()!=null) enqueue(parent.existingOther(),parent.id);
        enqueue(child,parent.id);
    }

    boolean due(int interval) {
        return !dirty.isEmpty() || writes>=interval;
    }

    private void enqueue(SemNode n, String scope) {
        if (dirty.size()>=256) return;
        for (Doc d : n.docs) {
            dirty.put(d.id,scope);
            if (dirty.size()>=256) return;
        }
        for (SemNode c : n.children) enqueue(c,scope);
        if (n.existingOther()!=null) enqueue(n.existingOther(),scope);
    }

    int queued() { return dirty.size(); }

    private static void fallbackIds(SemNode n, Set<String> ids) {
        if (n.existingOther()!=null) ids.add(n.existingOther().id);
        for (SemNode child : n.children) fallbackIds(child,ids);
    }

    private List<SemNode> leaves(Doc d) {
        List<SemNode> leaves = new ArrayList<>();
        for (String id : d.leaves) {
            SemNode n=owner.nodeById(id);
            if (n==null || !n.isLeaf() || !n.docs.contains(d)) return Collections.emptyList();
            leaves.add(n);
        }
        return leaves;
    }

    private SemNode branch(SemNode parent, SemNode leaf) {
        for (SemNode n=leaf;n!=null;) {
            SemNode p=owner.parentNodeOf(n);
            if (p==parent) return n;
            n=p;
        }
        return null;
    }

    private SemNode scope(List<SemNode> leaves, String preferred) {
        if (leaves.isEmpty()) return null;
        SemNode p=owner.nodeById(preferred);
        if (p!=null && !p.isLeaf())
            for (SemNode n : leaves) if (branch(p,n)!=null) return p;
        for (SemNode n : leaves) if (n.other) return owner.parentNodeOf(n);
        p=owner.parentNodeOf(leaves.get(0));
        while (p!=null) {
            boolean all=true;
            for (SemNode n : leaves) if (branch(p,n)==null) all=false;
            if (all) return p;
            p=owner.parentNodeOf(p);
        }
        return null;
    }

    private static boolean supported(SemNode parent) {
        if (parent==null || parent.children.isEmpty()) return false;
        for (SemNode n : parent.children) if (n.add==null) return false;
        return true;
    }

    private Map<String,Double> ask(Plan plan, SemNode parent, Doc d, String strict,
                                    List<Object> evidence) throws IOException {
        List<Step> steps = new ArrayList<>();
        Map<String,Double> scores = owner.placementScores(parent,d,strict,steps);
        Step step=steps.get(0);
        plan.tokens+=step.inputTokens+step.outputTokens;
        plan.calls++;
        Map<String,Object> entry=new LinkedHashMap<>();
        entry.put("parent",parent.name);
        entry.put("stage",strict==null ? "普通" : "严格");
        entry.put("scores",scores);
        evidence.add(entry);
        return scores;
    }

    private static double min(SemNode n, Map<String,Double> a, Map<String,Double> b) {
        return Math.min(a.get(n.name),b.get(n.name));
    }

    private static SemNode unique(SemNode p, Map<String,Double> a, Map<String,Double> b, double gate) {
        SemNode result=null;
        for (SemNode n : p.children) if (Math.max(a.get(n.name),b.get(n.name))>=gate) {
            if (min(n,a,b)<gate) return null;
            if (result!=null) return null;
            result=n;
        }
        return result;
    }

    private void inspect(Plan plan, Doc doc, SemNode parent, List<SemNode> old,
                         String strict, int budget) throws IOException {
        List<Object> evidence=new ArrayList<>();
        Map<String,Object> row=new LinkedHashMap<>();
        row.put("id",doc.id);
        row.put("content",doc.content.length()>120 ? doc.content.substring(0,120)+"…" : doc.content);
        row.put("scope",parent.name);
        row.put("before",names(old));
        row.put("evidence",evidence);
        row.put("kind","保留");
        plan.rows.add(row);
        double gate=Math.max(.85,owner.addGate());
        Map<String,Double> a=ask(plan,parent,doc,null,evidence);
        if (Collections.max(a.values())<gate) return;
        if (plan.tokens>=budget) { row.put("kind","预算暂停"); return; }
        Map<String,Double> b=ask(plan,parent,doc,strict,evidence);
        List<SemNode> next=new ArrayList<>(old);
        Set<SemNode> occupied=new LinkedHashSet<>();
        boolean anchor=false;
        for (SemNode n : old) {
            SemNode c=branch(parent,n);
            if (c==null || c.other) continue;
            occupied.add(c);
            if (min(c,a,b)>=gate) anchor=true;
        }
        String kind=null;
        if (anchor) {
            for (SemNode n : old) {
                SemNode c=branch(parent,n);
                if (c!=null && !c.other && Math.max(a.get(c.name),b.get(c.name))<.2) {
                    next.remove(n);
                    kind="清理弱挂";
                }
            }
        }
        SemNode fallback=parent.existingOther();
        if (fallback!=null && old.contains(fallback)) {
            SemNode target=unique(parent,a,b,gate);
            if (target==null) return;
            if (!target.isLeaf()) {
                if (!supported(target)) return;
                if (plan.tokens>=budget) { row.put("kind","预算暂停"); return; }
                Map<String,Double> x=ask(plan,target,doc,null,evidence);
                if (plan.tokens>=budget) { row.put("kind","预算暂停"); return; }
                Map<String,Double> y=ask(plan,target,doc,strict,evidence);
                SemNode child=unique(target,x,y,gate);
                if (child==null && Math.max(Collections.max(x.values()),Collections.max(y.values()))<owner.addGate())
                    child=target.existingOther();
                if (child==null || !child.isLeaf()) return;
                target=child;
            }
            next.remove(fallback);
            if (!next.contains(target)) next.add(target);
            kind=target.other ? "细化兜底" : "兜底迁移";
        } else if (kind==null) {
            // Never auto-apply an additional path. Keep unrelated placements intact.
            List<SemNode> missing=new ArrayList<>();
            for (SemNode c : parent.children)
                if (c.isLeaf() && !occupied.contains(c) && min(c,a,b)>=Math.max(.95,gate)) missing.add(c);
            if (missing.size()==1) {
                next.add(missing.get(0));
                kind="建议补挂";
            }
        }
        if (kind==null || next.isEmpty() || idsOf(old).equals(idsOf(next))) return;
        // Do not let a later fallback migration silently undo an admission veto.
        for (SemNode leaf : next) {
            if (old.contains(leaf) || !leaf.checksAdmission()) continue;
            if (plan.tokens>=budget) { row.put("kind","预算暂停"); return; }
            List<Step> steps=new ArrayList<>();
            SemNode layer=owner.parentNodeOf(leaf);
            double score=owner.admissionScore(layer,leaf,doc.content,steps);
            Step step=steps.get(0);
            plan.tokens+=step.inputTokens+step.outputTokens;
            plan.calls++;
            Map<String,Object> entry=new LinkedHashMap<>();
            entry.put("parent",layer.name);
            entry.put("stage","收编门槛 "+leaf.admission.gate);
            entry.put("scores",Collections.singletonMap(leaf.name,score));
            evidence.add(entry);
            if (score<leaf.admission.gate) return;
        }
        row.put("kind",kind);
        row.put("after",names(next));
        row.put("afterIds",idsOf(next));
        plan.changes.put(doc.id,new Change(doc,old,next,kind,row));
    }

    Plan audit(SemQuestTree tree,String policy,String mode,List<String> ids,int offset,
               int limit,int budget,String overlap,String independent) throws IOException {
        bind(tree);
        if (tree.choiceMode()) throw new IllegalArgumentException("仅支持 noul 树");
        Plan plan=new Plan(tree,policy);
        plan.mode=mode;
        plan.offset=offset;
        if ("cross".equals(mode)) {
            CrossLayer.scan(plan,offset,limit,budget);
        } else {
            plan.requested=new ArrayList<>(ids);
            Set<String> selected=new LinkedHashSet<>(ids);
            for (Doc d:tree.placementDocs()) {
                if (selected.isEmpty()?d.leaves.size()<2:!selected.contains(d.id)) continue;
                if (plan.total++<offset || plan.rows.size()>=limit || plan.tokens>=budget) continue;
                List<SemNode> old=leaves(d);
                List<Step> steps=new ArrayList<>();
                MultiPlacement result=MultiPlacement.check(tree,old,d.content,overlap,independent,steps);
                plan.meter(steps);
                Map<String,Object> row=new LinkedHashMap<>();
                row.put("id",d.id);
                row.put("kind",result.kind);
                row.put("content",d.content.substring(0,Math.min(120,d.content.length())));
                row.put("before",paths(old));
                row.put("evidence",result.evidence);
                plan.rows.add(row);
                if (!result.rejected.isEmpty()) {
                    List<SemNode> next=new ArrayList<>(old);
                    next.removeAll(result.rejected);
                    if (next.isEmpty()) throw new IllegalStateException("不可清空记忆落位");
                    row.put("after",paths(next));
                    row.put("afterIds",idsOf(next));
                    plan.changes.put(d.id,new Change(d,old,next,result.kind,row));
                }
            }
        }
        pending=plan;
        return plan;
    }

    private List<String> paths(List<SemNode> leaves) {
        List<String> labels=new ArrayList<>();
        for (SemNode n:leaves) labels.add(owner.routeLabel(n));
        return labels;
    }

    Plan preview(SemQuestTree tree, String policy, String strict, List<String> explicit,
                 int limit, int budget) throws IOException {
        bind(tree);
        if (tree.choiceMode()) throw new IllegalArgumentException("仅支持 noul 树");
        if (strict==null || !strict.contains("{add}") || strict.equals(tree.prompts().noulAddCriterion))
            throw new IllegalArgumentException("二次验收需要独立判据");
        if (explicit.size()>limit) throw new IllegalArgumentException("指定文档超过上限");
        Plan plan=new Plan(tree,policy);
        LinkedHashSet<String> work=new LinkedHashSet<>(explicit);
        if (work.isEmpty()) {
            for (String id : dirty.keySet()) {
                work.add(id);
                if (work.size()>=limit) break;
            }
            Set<String> fallback=new HashSet<>();
            if (work.size()<limit) fallbackIds(tree.placementRoot(),fallback);
            for (int pass=0;pass<2 && work.size()<limit;pass++) {
                for (Doc d : tree.placementDocs()) {
                    if (checked.contains(d.id) || work.contains(d.id)) continue;
                    if (pass==0 && d.leaves.size()==1) {
                        if (!fallback.contains(d.leaves.iterator().next())) continue;
                    }
                    work.add(d.id);
                    if (work.size()>=limit) break;
                }
            }
        }
        if (work.isEmpty()) checked.clear();
        for (String id : work) {
            if (plan.tokens>=budget) break;
            Doc doc=tree.docOf(id);
            if (doc==null) {
                if (!explicit.isEmpty()) throw new IllegalArgumentException("文档不存在 "+id);
                dirty.remove(id);
                continue;
            }
            List<SemNode> old=leaves(doc);
            SemNode parent=scope(old,dirty.get(id));
            if (supported(parent)) inspect(plan,doc,parent,old,strict,budget);
            else {
                Map<String,Object> row=new LinkedHashMap<>();
                row.put("kind","跳过不支持的层或无落位");
                row.put("id",id);
                plan.rows.add(row);
            }
            if ("预算暂停".equals(plan.rows.get(plan.rows.size()-1).get("kind"))) break;
            dirty.remove(id);
            checked.add(id);
        }
        pending=plan;
        return plan;
    }
}
