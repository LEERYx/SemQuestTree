package org.example;

import java.io.IOException;
import java.util.*;
import static org.example.SemQuestTree.*;

/** Compare the evidence for actual terminal routes, independently of their depth. */
final class MultiPlacement {
    final List<Map<String,Object>> evidence=new ArrayList<>();
    final Set<SemNode> rejected=new LinkedHashSet<>();
    String kind="保留原路径";

    private static String criterion(SemNode n) {
        return n.name+" "+withSubject(n.subject,n.add);
    }

    private static void question(Map<String,NoulSpec> qs,Prompts ps,String text) {
        qs.put("q"+qs.size(),new NoulSpec(null,text,text,ps.noulNoHan,ps.noulNoLatin));
    }

    static Map<String,Object> evidence(String path,String stage,Map<String,Double> scores) {
        Map<String,Object> row=new LinkedHashMap<>();
        row.put("parent",path);
        row.put("stage",stage);
        row.put("scores",scores);
        return row;
    }

    static MultiPlacement check(SemQuestTree tree,List<SemNode> leaves,String text,
                                String overlap,String independent,List<Step> steps) throws IOException {
        MultiPlacement result=new MultiPlacement();
        if (leaves.size()<2 || leaves.size()>3) {
            result.kind=leaves.size()>3?"超过三条路径，保留待查":"无多挂";
            return result;
        }
        if (!overlap.contains("{anchor}") || !overlap.contains("{candidate}")
                || !independent.contains("{a}") || !independent.contains("{b}"))
            throw new IllegalStateException("多挂提示词缺少占位符");
        LinkedHashMap<String,NoulSpec> qs=new LinkedHashMap<>();
        List<SemNode[]> pairs=new ArrayList<>();
        List<String> labels=new ArrayList<>();
        Prompts ps=tree.prompts();
        for (int j=1;j<leaves.size();j++) for (int i=0;i<j;i++) {
            SemNode a=leaves.get(i),b=leaves.get(j);
            String label=tree.routeLabel(a)+" ↔ "+tree.routeLabel(b);
            String skip=null;
            if (a.other || b.other) skip="兜底缺少独立判据，保留待查";
            else if (a.add==null || b.add==null || a.checksAdmission() || b.checksAdmission())
                skip="保留受保护路径";
            else if (!Objects.equals(a.subject,b.subject) || tree.zoneRootOf(a)!=tree.zoneRootOf(b))
                skip="不同主语，保留";
            if (skip!=null) {
                result.evidence.add(evidence(label,skip,Collections.emptyMap()));
                result.kind=skip;
                continue;
            }
            labels.add(label);
            pairs.add(new SemNode[]{a,b});
            String x=criterion(a),y=criterion(b);
            question(qs,ps,overlap.replace("{anchor}",x).replace("{candidate}",y));
            question(qs,ps,overlap.replace("{anchor}",y).replace("{candidate}",x));
            question(qs,ps,independent.replace("{a}",x).replace("{b}",y));
        }
        if (pairs.isEmpty()) return result;
        Map<String,Double> scores=tree.placementQuestions("多挂事实验收",text,qs,steps);
        // A witness must survive the review. Do not use a discarded B to discard C.
        Map<SemNode,Set<SemNode>> witnesses=new LinkedHashMap<>();
        boolean uncertain=false;
        for (int i=0;i<pairs.size();i++) {
            SemNode[] pair=pairs.get(i);
            double a=scores.get("q"+3*i), b=scores.get("q"+(3*i+1)), distinct=scores.get("q"+(3*i+2));
            Map<String,Double> details=new LinkedHashMap<>();
            details.put("仅甲足够",a);
            details.put("仅乙足够",b);
            details.put("独立事实",distinct);
            String status;
            if (distinct>=.7) status="独立事实";
            else if (distinct<=.30 && Math.max(a,b)>=.85 && Math.min(a,b)<=.35) {
                int keep=a>b?0:1;
                witnesses.computeIfAbsent(pair[1-keep],k->new LinkedHashSet<>()).add(pair[keep]);
                status=keep==0?"甲覆盖乙":"乙覆盖甲";
            } else {
                uncertain=true;
                status=distinct<=.30?"疑似同一事实，方向不明":"证据不足";
            }
            result.evidence.add(evidence(labels.get(i),status,details));
        }
        witnesses.forEach((node,proof)->{
            if (!witnesses.keySet().containsAll(proof)) result.rejected.add(node);
        });
        if (!result.rejected.isEmpty()) result.kind="清理重复落位";
        else if (uncertain || !witnesses.isEmpty()) result.kind="保留待查";
        else if (pairs.size()==result.evidence.size()) result.kind="独立事实，保留";
        return result;
    }
}
