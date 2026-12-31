package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.CsvDiscoveryClassification.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.util.*;
import java.util.function.Supplier;

/** Discovery has no authority over the access label, the executable model or the HUMAN selection. */
final class CsvDiscoveryEligibility {
  private static final String COMMAND="ouf.csv.discovery-meaning.v1";
  private static final String BAD="SEM_DISCOVERY_ARGUMENTS_INVALID";
  record Command(String configurationHash,int expectedVersion,UUID key,UUID challenge,int ordinal,String version,
                 UUID entry,String digest) implements RowCsvAccess.ReviewCommand {
    ObjectNode recorded(int generation) {
      return JSON.createObjectNode().put("contract",COMMAND).put("state","RECORDED").put("ordinal",ordinal)
          .put("classificationGeneration",generation).put("searchState","QUEUED").put("practiceVersion",expectedVersion);
    }
  }

  static Command parseCommand(byte[] bytes) {
    require(bytes.length<=4096,BAD);
    var body=parse(bytes);
    var version=body.path("expectedVersion");
    var ordinal=body.path("ordinal");
    var config=body.path("configurationHash").asText("");
    var lexicon=body.path("lexiconVersion").textValue();
    require(body.size()==9 && COMMAND.equals(body.path("contract").textValue())
        && "CONFIRM_MEANING".equals(body.path("action").textValue()) && version.isInt() && version.intValue()>0
        && ordinal.isInt() && ordinal.intValue()>=0 && ordinal.intValue()<512
        && config.matches("sha256:[a-f0-9]{64}") && CsvDiscoveryLexicon.validVersion(lexicon),BAD);
    return new Command(config,version.intValue(),VisibilityWire.uuid(body.path("commandKey")),
        VisibilityWire.uuid(body.path("challengeId")),ordinal.intValue(),lexicon,
        VisibilityWire.uuid(body.path("lexiconEntryId")),hash(body));
  }

  interface Progress {
    int completed();
    void save(int rows);
  }

  static CsvDiscoveryClassification classify(JsonNode model,int ordinal,String use,JsonNode warnings,JsonNode choice,
      CsvDiscoveryLexicon lexicon,UUID confirmed,String verified,Supplier<byte[]> bytes) {
    return classify(model,ordinal,use,warnings,choice,lexicon,confirmed,verified,bytes,null);
  }

  static CsvDiscoveryClassification classify(JsonNode model,int ordinal,String use,JsonNode warnings,JsonNode choice,
      CsvDiscoveryLexicon lexicon,UUID confirmed,String verified,Supplier<byte[]> bytes,Progress progress) {
    var source=model.required("source");
    var name=source.at("/projection/header").path(ordinal).textValue();
    if(name==null) throw RowModelArchive.stale();
    var leaf=RowModel.index(model.at("/plan/leaves"),"field").get(name);
    if(leaf==null || warnings==null || !warnings.isObject()) return pending();
    if(warnings.has(name) || RowCsvAccess.warning(RowCsvSignals.plain(name),Collections.emptyIterator())!=null)
      return denied("PERSONAL_DATA_RISK");
    if(choice!=null) {
      if("EXCLUDE".equals(choice.path("action").textValue())) return denied("HUMAN_EXCLUDED");
      if(!choice.path("open").asBoolean()) return denied("COLUMN_RESTRICTED");
    }
    if(!"VALUE".equals(use) || RowLocalKey.technical(leaf)
        || Set.of("IDENTITY","METADATA","RELATIONSHIP").contains(leaf.at("/target/role").asText())
        || RowV2.LIST_IDENTIFIER.equals(leaf.at("/target/propertyIri").textValue()))
      return denied("TECHNICAL_OR_IDENTITY_COLUMN");
    if(!RowV2.CSV_POLICY.equals(leaf.path("policyRef").textValue())
        || !Set.of("INCLUDE","EXCLUDE").contains(leaf.path("action").asText())
        || !Set.of("RESTRICTED","OPEN").contains(leaf.path("dataAccessLabel").asText()))
      return denied("COLUMN_RESTRICTED");
    if(lexicon==null) return denied("DISCOVERY_NOT_AUTHORIZED");
    var rule=lexicon.rules().get(name);
    if(rule!=null && rule.kind()==CsvDiscoveryLexicon.Kind.RESTRICTED) return denied("COLUMN_RESTRICTED");
    if(rule==null && lexicon.awaitingLabels()) return pending();
    var candidates=lexicon.candidates(name);
    if(confirmed!=null && (rule!=null && rule.automatic()!=null || !candidates.contains(confirmed))) throw new SecurityException();
    var selected=confirmed==null && rule!=null?rule.automatic():confirmed;
    String field=confirmed==null?"APPROVED_LEXICON_TERM":"HUMAN_CONFIRMED_LEXICON_TERM";
    if(rule!=null && selected==null && verified!=null) {
      var matches=rule.entries().stream().filter(id->lexicon.entries().get(id).meaning().equals(List.of(verified))).toList();
      if(matches.size()==1) {
        selected=matches.getFirst();
        field="VERIFIED_PROPERTY_LABEL";
      }
    }
    var entry=selected==null?null:lexicon.entries().get(selected);
    var result=candidates.isEmpty()?denied("DISCOVERY_NOT_AUTHORIZED"):positive(lexicon.version(),entry,field);
    return scan(source,ordinal,rule,result,bytes.get(),progress);
  }

  private static CsvDiscoveryClassification scan(JsonNode source,int ordinal,CsvDiscoveryLexicon.Rule rule,
      CsvDiscoveryClassification positive,byte[] bytes,Progress progress) {
    CsvResponseTime.check();
    var projection=source.required("projection");
    if(bytes.length>CsvLimits.BYTES || !"UTF-8".equals(projection.path("encoding").textValue())
        || !RowCsv.digest(bytes).equals(source.at("/observed/fileHash").textValue())) throw RowModelArchive.stale();
    int expected=source.at("/observed/rowCount").asInt(-1);
    if(expected<=0) return pending();
    int completed=progress==null?0:progress.completed();
    if(completed<0 || completed>=expected) throw RowModelArchive.stale();
    boolean seen=completed>0, valid=true, unsafe=false;
    try(var parser=new CsvRecords(CsvFormatAdapter.decode(bytes),RowCsv.format(projection))) {
      var header=parser.getHeaderNames();
      if(!JSON.valueToTree(header).equals(projection.get("header"))) throw RowModelArchive.stale();
      for(var row:parser) {
        CsvResponseTime.check();
        int n=parser.count();
        if(n<=completed) continue;
        if(n>expected || !CsvLimits.readable(n,header.size()) || RowCsvRows.unreadable(row,header)!=null)
          return pending();
        String cell=RowCsvSignals.plain(row.get(ordinal)).strip();
        if(!cell.isEmpty()) {
          if(RowCsvAccess.warning("",Collections.singleton(cell).iterator())!=null) return denied("PERSONAL_DATA_RISK");
          seen=true;
          valid&=rule==null || rule.accepts(cell);
        }
        if(positive.entry()!=null && !unsafe) for(String value:row)
          if(MeaningMetadata.matches(positive.entry().comparisons(),RowCsvSignals.plain(value))) {
            unsafe=true;
            break;
          }
        // Only a fully validated, non-empty prefix is reusable. Its key covers the entire file and term set.
        if(progress!=null && n%2048==0 && seen && valid && !unsafe && n<expected) progress.save(n);
      }
      CsvResponseTime.check();
      if(parser.count()!=expected || !valid) return pending();
      if(!seen) return rule==null?denied("COLUMN_RESTRICTED"):pending();
    } catch(IOException | UncheckedIOException invalid) {
      throw RowModelArchive.stale();
    }
    return unsafe?denied("UNSAFE_MEANING_TERMS"):positive;
  }

  private CsvDiscoveryEligibility() {}
}
