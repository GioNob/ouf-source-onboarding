package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.CsvHuman.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.*;
import java.net.URI;
import java.text.Normalizer;

/** Closed documents for the private reference channel. The binding never contains samples. */
final class ReferenceBindingV1 {
  static final int LIMIT=1<<20;
  static final String BAD="REFERENCE_ARGUMENTS", PROFILE="REFERENCE_PROFILE_INVALID",
      COMPONENT="REFERENCE_COMPONENT_INVALID", DEFINITION="REFERENCE_DEFINITION_INVALID",
      CHANGED="REFERENCE_PREVIEW_CHANGED", CONFLICT="REFERENCE_VERSION_CONFLICT";
  private ReferenceBindingV1() {}

  static String text(JsonNode n,int max) {
    require(n.isTextual() && !n.textValue().isEmpty() && n.textValue().codePointCount(0,n.textValue().length())<=max
        && n.textValue().chars().noneMatch(Character::isISOControl),BAD);
    return n.textValue();
  }
  static String iri(JsonNode n) {
    String value=text(n,256);
    try { require(URI.create(value).isAbsolute(),BAD); }
    catch(IllegalArgumentException invalid) { throw new IllegalArgumentException(BAD); }
    return value;
  }
  static void digest(JsonNode n) { require(n.asText("").matches("sha256:[0-9a-f]{64}"),BAD); }
  static void source(JsonNode n) {
    String value=text(n,40);
    require(value.startsWith("csv-"),BAD);
    id(value.substring(4));
  }
  static void array(JsonNode n,int min,int max) {
    require(n.isArray() && n.size()>=min && n.size()<=max,BAD);
  }
  private static String token(JsonNode n) {
    String s=text(n,64);
    require(Normalizer.isNormalized(s,Normalizer.Form.NFC),PROFILE);
    return s;
  }

  static void keysRequest(JsonNode query) {
    fields(query,"contract","binding","recordType","targetType","targetSourceId","relationIri","cursor");
    require("ReferenceKeysV1".equals(query.path("contract").textValue()),BAD);
    var b=query.get("binding");
    fields(b,"tenant","sourceId","practiceRef","revision","configurationHash","ruleId");
    text(b.get("tenant"),256);
    source(b.get("sourceId"));
    id(b.get("practiceRef").textValue());
    number(b.get("revision"),1,Integer.MAX_VALUE);
    digest(b.get("configurationHash"));
    id(b.get("ruleId").textValue());
    iri(query.get("recordType"));
    for(var k:List.of("targetType","relationIri")) if(query.hasNonNull(k)) iri(query.get(k));
    if(query.hasNonNull("targetSourceId")) source(query.get("targetSourceId"));
    if(query.hasNonNull("cursor")) text(query.get("cursor"),512);
  }

  static void candidatesRequest(JsonNode query) {
    fields(query,"contract","recordType","properties","links","targetType","key","cursor");
    require("ReferenceCandidatesV1".equals(query.path("contract").textValue()),BAD);
    iri(query.get("recordType"));
    boolean target=query.hasNonNull("targetType");
    if(target) iri(query.get("targetType"));
    array(query.get("properties"),1,512);
    array(query.get("key"),target?1:0,target?16:0);
    for(var k:List.of("properties","key")) {
      var seen=new HashSet<String>();
      for(var p:query.get(k)) require(seen.add(iri(p)),BAD);
    }
    array(query.get("links"),0,512);
    for(var link:query.get("links")) {
      fields(link,"property","relation","targetType");
      for(var k:List.of("property","relation","targetType")) iri(link.get(k));
    }
    if(query.hasNonNull("cursor")) text(query.get("cursor"),512);
  }

  static void command(JsonNode c) {
    fields(c,"commandKey","expectedVersion","revision","ruleId","previewHash","decision");
    id(c.get("commandKey").textValue());
    id(c.get("ruleId").textValue());
    number(c.get("expectedVersion"),1,MAX);
    number(c.get("revision"),1,Integer.MAX_VALUE);
    digest(c.get("previewHash"));
    require(Set.of("CONFIRM","NOT_A_REFERENCE","REVOKE").contains(c.get("decision").asText("")),BAD);
  }

  static void shape(JsonNode b) {
    fields(b,"contract","tenant","sourceId","practiceRef","revision","configurationHash","ruleId","expectedVersion","spec");
    require("ReferenceBindingV1".equals(b.get("contract").textValue()),BAD);
    text(b.get("tenant"),256);
    source(b.get("sourceId"));
    id(b.get("practiceRef").textValue());
    number(b.get("revision"),1,Integer.MAX_VALUE);
    digest(b.get("configurationHash"));
    id(b.get("ruleId").textValue());
    number(b.get("expectedVersion"),0,MAX-1);
    var s=b.get("spec");
    fields(s,"definitionId","definitionVersion","definitionHash","direction","target","profileId","components",
        "separator","placeholders","visibility","precisionConfirmed");
    id(s.get("definitionId").textValue());
    number(s.get("definitionVersion"),1,MAX);
    digest(s.get("definitionHash"));
    require(Set.of("OUTBOUND","INBOUND").contains(s.get("direction").asText("")) &&
        Set.of("RESTRICTED","FOLLOW_COLUMNS").contains(s.get("visibility").asText("")) &&
        s.get("precisionConfirmed").isBoolean() && s.get("profileId").asText("").matches("[a-z][a-z0-9_-]{0,31}"),BAD);
    var target=s.get("target");
    fields(target,"sourceId","type");
    if(!target.get("sourceId").isNull()) source(target.get("sourceId"));
    iri(target.get("type"));
    var components=s.get("components");
    array(components,1,16);
    var seen=new HashSet<Long>();
    for(var part:components) {
      fields(part,"ordinal","from","to");
      require(seen.add(number(part.get("ordinal"),0,511)),COMPONENT);
      iri(part.get("from"));
      iri(part.get("to"));
    }
    if(!s.get("separator").isNull())
      require(components.size()==1 && text(s.get("separator"),8).length()<=8,PROFILE);
    array(s.get("placeholders"),0,32);
    var unique=new HashSet<String>();
    for(var p:s.get("placeholders")) require(unique.add(token(p)),PROFILE);
  }

  static JsonNode validate(JsonNode b,JsonNode def) {
    shape(b);
    var s=b.get("spec");
    fields(def,"contract","definitionId","version","revisionId","origin","iri","inverseIri","domain","range","maxOut","maxIn","profiles");
    require("ReferenceDefinitionV1".equals(def.get("contract").textValue()) &&
        def.get("definitionId").equals(s.get("definitionId")) && def.get("version").asLong()==s.get("definitionVersion").longValue()
        && hash(def).equals(s.get("definitionHash").textValue()) &&
        Set.of("ouf","ontopia").contains(def.get("origin").asText("")),DEFINITION);
    id(def.get("revisionId").textValue());
    number(def.get("version"),1,MAX);
    boolean outbound="OUTBOUND".equals(s.get("direction").asText());
    require(s.at("/target/type").equals(def.get(outbound?"range":"domain")),DEFINITION);
    var selected=profile(def,s.get("profileId").textValue(),s.get("components").size());
    require(!selected.get("precise").booleanValue() || s.get("precisionConfirmed").booleanValue(),"REFERENCE_PRECISION_REQUIRED");
    return selected;
  }

  static JsonNode profile(JsonNode def,String profileId,int width) {
    require(Set.of("ouf","ontopia").contains(def.path("origin").asText("")),DEFINITION);
    for(String k:List.of("iri","inverseIri","domain","range")) iri(def.get(k));
    for(String k:List.of("maxOut","maxIn")) if(!def.get(k).isNull()) number(def.get(k),0,Integer.MAX_VALUE);
    array(def.get("profiles"),1,32);
    var names=new HashSet<String>();
    JsonNode selected=null;
    for(var p:def.get("profiles")) {
      fields(p,"id","modes","context","aliases","precise");
      var name=p.get("id").asText("");
      require(name.matches("[a-z][a-z0-9_-]{0,31}") && names.add(name) && p.get("precise").isBoolean(),PROFILE);
      array(p.get("modes"),1,16);
      int count=p.get("modes").size();
      for(var mode:p.get("modes")) require(Set.of("identico","normalizzato","nome").contains(mode.asText("")),PROFILE);
      array(p.get("context"),0,count);
      long previous=-1;
      for(var index:p.get("context")) previous=number(index,previous+1,count-1);
      array(p.get("aliases"),0,256);
      var aliases=new HashMap<List<Object>,String>();
      for(var alias:p.get("aliases")) {
        fields(alias,"component","from","to");
        long index=number(alias.get("component"),0,count-1);
        String from=token(alias.get("from")),to=token(alias.get("to"));
        String old=aliases.put(List.of(index,from),to);
        require(old==null || old.equals(to),PROFILE);
      }
      for(var entry:aliases.entrySet()) require(!aliases.containsKey(List.of(entry.getKey().getFirst(),entry.getValue())),PROFILE);
      if(name.equals(profileId)) selected=p;
    }
    require(selected!=null && selected.get("modes").size()==width,PROFILE);
    return selected;
  }

  static String compatibility(JsonNode b,JsonNode def) {
    var profile=validate(b,def);
    var doc=JSON.createObjectNode();
    doc.set("sourceId",b.get("sourceId"));
    for(String key:List.of("definitionId","direction","target","separator","placeholders","visibility","precisionConfirmed"))
      doc.set(key,b.get("spec").get(key));
    doc.set("profile",profile);
    var properties=doc.putArray("componentProperties");
    for(var part:b.at("/spec/components")) properties.addObject().put("from",part.get("from").textValue()).put("to",part.get("to").textValue());
    for(String key:List.of("domain","range","maxOut","maxIn")) doc.set(key,def.get(key));
    return hash(doc);
  }

  static int tokenCount(String value,String separator) {
    if(separator==null) return 1;
    require(!separator.isEmpty(),PROFILE);
    int count=1;
    for(int pos=0;(pos=value.indexOf(separator,pos))>=0;pos+=separator.length()) if(++count>1024) break;
    return count;
  }

  /** Interpret a cell locally. Only the publisher can establish a match. */
  static ArrayNode examples(JsonNode spec,ArrayNode samples,JsonNode profile) {
    array(samples,0,20);
    var out=JSON.createArrayNode();
    String separator=spec.path("separator").textValue();
    var placeholders=new HashSet<String>();
    spec.path("placeholders").forEach(p->placeholders.add(p.asText()));
    for(var sample:samples) {
      fields(sample,"row","values");
      number(sample.get("row"),0,9999);
      var values=sample.get("values");
      array(values,profile.path("modes").size(),profile.path("modes").size());
      var row=out.addObject().put("row",sample.path("row").intValue());
      row.set("values",values);
      var citations=row.putArray("citations");
      if(separator==null) citation(values,profile,placeholders,citations);
      else {
        require(values.size()==1 && tokenCount(values.get(0).asText(),separator)<=1024,COMPONENT);
        for(String part:values.get(0).asText().split(java.util.regex.Pattern.quote(separator),-1))
          citation(JSON.createArrayNode().add(part.strip()),profile,placeholders,citations);
      }
    }
    return out;
  }

  private static void citation(JsonNode values,JsonNode profile,Set<String> placeholders,ArrayNode citations) {
    var entry=citations.addObject();
    var parts=entry.putArray("parts");
    int missing=0;
    for(int i=0;i<values.size();i++) {
      var value=values.get(i);
      require(value.isValueNode(),COMPONENT);
      if(value.isNull() || value.asText().isBlank() || placeholders.contains(value.asText())) {
        missing++;
        parts.add(value);
      } else if(value.isTextual()) {
        String mode=profile.path("modes").get(i).asText();
        String normalized=value.asText();
        if(!"identico".equals(mode))
          normalized=Normalizer.normalize(normalized,Normalizer.Form.NFC).strip().replaceAll("(?U)\\s+"," ").toLowerCase(Locale.ROOT);
        for(var alias:profile.path("aliases")) if(i==alias.path("component").intValue()
            && normalized.equals(alias.path("from").textValue())) { normalized=alias.path("to").textValue(); break; }
        parts.add(normalized);
      } else parts.add(value);
    }
    entry.put("effect",missing==0?"LOOKUP":missing==values.size()?"IGNORED":"INCOMPLETE");
  }

  static ObjectNode preview(ObjectNode binding,ArrayNode samples,ObjectNode response) {
    fields(response,"snapshotHash","effects");
    digest(response.get("snapshotHash"));
    array(samples,0,20);
    array(response.get("effects"),samples.size(),samples.size());
    var doc=JSON.createObjectNode();
    doc.set("binding",binding);
    doc.set("snapshotHash",response.get("snapshotHash"));
    var examples=doc.putArray("examples");
    for(int i=0;i<samples.size();i++) {
      var row=samples.get(i);
      var result=response.get("effects").get(i);
      fields(result,"row","effects");
      require(row.get("row").equals(result.get("row")),CHANGED);
      String separator=binding.at("/spec/separator").textValue();
      int tokens=tokenCount(row.at("/values/0").asText(""),separator);
      require(tokens<=1024,CHANGED);
      array(result.get("effects"),tokens,tokens);
      for(var effect:result.get("effects"))
        require(Set.of("MATCH","OPEN","MULTIPLE","TYPE","CONTRADICTED","IGNORED").contains(effect.asText("")),CHANGED);
      examples.addObject().put("row",row.get("row").intValue()).set("values",row.get("values"));
      ((ObjectNode)examples.get(i)).set("effects",result.get("effects"));
    }
    return doc;
  }
}
