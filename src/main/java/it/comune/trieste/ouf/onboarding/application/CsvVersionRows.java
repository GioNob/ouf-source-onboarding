package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.math.BigDecimal;

/** One instance covers one source, root role and LOT. The existing partition reads the original cells. */
final class CsvVersionRows {
  private final RowCsv.Frozen file;
  private final Map<String,JsonNode> groups;
  private final JsonNode nodes;
  private final Map<String,List<String>> below=new HashMap<>();
  final ArrayNode outcomes;
  final ObjectNode counts=JSON.createObjectNode();
  final boolean minimal;

  private final Map<String,String> readers=new HashMap<>();
  private final Set<List<String>> proved=new HashSet<>();

  private record Part(String type,Object value) {
    @Override public String toString() { return "[private]"; }
  }

  CsvVersionRows(JsonNode model,RowCsv.Frozen file,JsonNode plan) { this(model,file,plan,null); }

  /** An inherited key keeps its proof: a file that needs fewer columns must not close the list. */
  CsvVersionRows(JsonNode model,RowCsv.Frozen file,JsonNode plan,JsonNode basePlan) {
    this.file=file;
    if(basePlan!=null) for(var entries:List.of(basePlan.get("groups"),basePlan.at("/retired/groups")))
      for(var entry:entries) proved.add(CsvIdentityPlan.types(entry));
    for(var leaf:model.at("/plan/leaves")) readers.put(leaf.get("field").asText(),leaf.path("reader").asText());
    groups=RowModel.index(plan.get("groups"),"group");
    nodes=plan.get("nodes");
    outcomes=file.rows().outcome().deepCopy();
    var parents=RowModel.index(model.at("/plan/nodes"),"id");
    for(var leaf:model.at("/plan/leaves")) if("INCLUDE".equals(leaf.path("action").asText())) {
      String id=leaf.at("/target/node").asText();
      while(parents.containsKey(id)) {
        below.computeIfAbsent(id,k->new ArrayList<>()).add(leaf.get("field").asText());
        id=parents.get(id).get("parent").asText();
      }
    }
    minimal=classify();
  }

  private JsonNode group(int row) {
    var member=file.rows().member(row);
    return member==null?null:groups.get(member.get("id").asText());
  }

  private List<Part> parts(JsonNode key,int row) {
    var parts=new ArrayList<Part>(key.size());
    for(var part:key) {
      String field=part.get("field").asText();
      Object value=RowKeyPart.strict(file.columns().get(field).get(row),readers.get(field));
      if(value==null) return null;
      parts.add(new Part(part.get("type").asText(),value instanceof BigDecimal d?d.toPlainString():
          value instanceof java.math.BigInteger n?n.toString():value));
    }
    return parts;
  }

  /** A composite key whose need is still to be proved. */
  private boolean fresh(List<Part> key) {
    return key.size()>1 && (proved.isEmpty() || !proved.contains(key.stream().map(Part::type).toList()));
  }

  private void hold(int row,String reason) { outcomes.set(row,TextNode.valueOf(reason)); }

  private boolean classify() {
    var first=new HashMap<List<Part>,Integer>();
    var widths=new HashSet<Integer>();
    var copies=new BitSet();
    for(int i=0;i<outcomes.size();i++) {
      var role=group(i);
      if(role==null) continue;
      var key=parts(role.get("key"),i);
      if(key==null) {
        hold(i,"!KEY_MISSING");
        continue;
      }
      // Only the native all-column equality test and a confirmed guarantee may remove a copy.
      if("!IDENTICAL_COPY".equals(outcomes.get(i).asText())) {
        copies.set(i);
        continue;
      }
      if(fresh(key)) widths.add(key.size());
      Integer previous=first.putIfAbsent(key,i);
      if(previous!=null) {
        hold(previous,"!KEY_REPEATED");
        hold(i,"!KEY_REPEATED");
      }
    }
    // A copy is counted only if the representative actually enters, also after cross-group checks.
    for(int i=0;i<outcomes.size();i++) if(groups.containsKey(outcomes.get(i).asText())) {
      String reason=links(i,null);
      if(reason!=null) hold(i,reason);
    }
    // A held row can still have an identity. Check its actual wire item too.
    for(int i=0;i<outcomes.size();i++) if(group(i)!=null && !CsvComparison.fits(i,item(i))) {
      hold(i,"!KEY_MISSING");
      copies.clear(i);
    }
    ambiguousChildren();
    for(int i=copies.nextSetBit(0);i>=0;i=copies.nextSetBit(i+1)) {
      var original=outcomes.get(file.rows().related().get(i).getFirst()).asText();
      if(original.startsWith("!")) hold(i,original);
    }
    counts.put("rows",outcomes.size());
    for(String name:List.of("represented","heldRows","excluded","identicalCopies","notRecords")) counts.put(name,0);
    for(var outcome:outcomes) {
      String id=outcome.asText();
      String field=switch(id) {
        case "!NOT_A_RECORD" -> "notRecords";
        case "!IDENTICAL_COPY" -> "identicalCopies";
        default -> id.startsWith("!")?"heldRows":groups.containsKey(id)?"represented":"excluded";
      };
      counts.put(field,counts.get(field).intValue()+1);
    }
    if(counts.get("heldRows").intValue()>0) return true;
    for(int width:widths) for(int skip=0;skip<width;skip++) {
      var reduced=new HashSet<List<Part>>();
      boolean needed=false;
      for(var key:first.keySet()) if(key.size()==width && fresh(key)) {
        var rest=new ArrayList<>(key);
        rest.remove(skip);
        if(first.containsKey(rest) || !reduced.add(rest)) {
          needed=true;
          break;
        }
      }
      if(!needed) return false;
    }
    return true;
  }

  // A repeated keyed parent can occur under several roots. An unkeyed child of that
  // parent must have only one occurrence across all those rows, even through intermediate roles.
  private void ambiguousChildren() {
    var ancestors=new HashMap<String,JsonNode>();
    var ambiguous=new BitSet();
    for(var step:nodes) {
      String role=step.get("roleRef").asText();
      if(step.has("key")) {
        ancestors.put(role,step);
        continue;
      }
      var parent=ancestors.get(step.get("parentRoleRef").asText());
      if(parent==null) continue; // already unique by root
      ancestors.put(role,parent);
      var seen=new HashMap<List<Part>,Integer>();
      for(int row=0;row<outcomes.size();row++) {
        if(!groups.containsKey(outcomes.get(row).asText()) || !content(step.get("node").asText(),row)) continue;
        var key=parts(parent.get("key"),row);
        if(key==null) continue;
        var previous=seen.putIfAbsent(key,row);
        if(previous!=null) {
          ambiguous.set(previous);
          ambiguous.set(row);
        }
      }
    }
    ambiguous.stream().forEach(row->hold(row,"!NODE_IDENTITY_AMBIGUOUS"));
  }

  private static ObjectNode identity(JsonNode role,List<Part> parts) {
    var identity=JSON.createObjectNode().put("roleRef",role.get("roleRef").asText())
        .put("scope",role.has("scope")?role.get("scope").asText():role.required("identityScope").asText());
    var list=identity.putArray("parts");
    for(var part:parts) {
      var entry=list.addObject().put("type",part.type());
      if(part.value() instanceof Boolean b) entry.put("value",b.booleanValue());
      else entry.put("value",part.value().toString());
    }
    return identity;
  }

  private boolean content(String node,int row) {
    for(String field:below.getOrDefault(node,List.of()))
      if(!RowKeyPart.blank(file.columns().get(field).get(row))) return true;
    return false;
  }

  private String links(int row,ArrayNode output) {
    var absent=new HashSet<String>();
    for(var step:nodes) {
      String role=step.get("roleRef").asText(),node=step.get("node").asText();
      if(absent.contains(step.get("parentRoleRef").asText())) {
        absent.add(role);
        continue;
      }
      ObjectNode identity=null;
      if(step.has("key")) {
        var key=step.get("key");
        var components=parts(key,row);
        if(components==null) {
          if(!step.path("optionalKey").asBoolean()) return "!NODE_KEY_MISSING";
          for(var part:key)
            if(!RowKeyPart.blank(file.columns().get(part.get("field").asText()).get(row))) return "!NODE_KEY_MISSING";
          absent.add(role);
          continue;
        }
        if(output!=null)
          identity=identity(step.has("recordGroup")?groups.get(step.get("recordGroup").asText()):step,components);
      } else {
        if(!content(node,row)) {
          absent.add(role);
          continue;
        }
        if(!step.path("singlePerParent").asBoolean()) return "!NODE_IDENTITY_AMBIGUOUS";
      }
      if(output!=null) output.addObject().put("node",node).put("step",step.get("step").intValue())
          .put("roleRef",role).set("identity",identity);
    }
    return null;
  }

  /** Construct one private UDP item on demand. No collection of the wire rows is retained. */
  ObjectNode item(int row) {
    String outcome=outcomes.get(row).asText();
    var item=JSON.createObjectNode().put("ordinal",row).put("group",outcome)
        .put("rowHash",file.asset().get("rowHashes").get(row).asText()).putNull("identity");
    var links=item.putArray("nodes");
    var role=group(row);
    if(role!=null && !"!KEY_MISSING".equals(outcome)) {
      var key=parts(role.get("key"),row);
      if(key!=null) item.set("identity",identity(role,key));
      if(groups.containsKey(outcome)) require(links(row,links)==null,"CSV_DRIFT");
    }
    return item;
  }
}
