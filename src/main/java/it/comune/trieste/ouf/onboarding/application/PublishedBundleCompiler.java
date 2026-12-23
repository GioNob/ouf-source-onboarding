package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class PublishedBundleCompiler {
  private static final DateTimeFormatter PUBLICATION_TIME = new DateTimeFormatterBuilder().appendInstant(9).toFormatter();
  private final CanonicalHashAdapter hashes;
  @org.springframework.beans.factory.annotation.Value(
      "#{${ouf.onboarding.row-model.enabled:false} && ${ouf.onboarding.row-model.v2-enabled:false} && ${ouf.onboarding.row-model.codelist-v1-enabled:false}}")
  private boolean codelists;
  public PublishedBundleCompiler(it.comune.trieste.ouf.onboarding.domain.CanonicalHash hashes){this.hashes=new CanonicalHashAdapter(hashes);}

  @SuppressWarnings("unchecked")
  public Map<String,Object> compile(String sourceId,UUID versionId,Object versionNumber,String configurationHash,Map<String,Object> configuration){
    return compile(sourceId,versionId,versionNumber,configurationHash,configuration,Instant.now());
  }

  Map<String,Object> compile(String sourceId,UUID versionId,Object versionNumber,String configurationHash,
      Map<String,Object> configuration,Instant publicationTime){
    boolean controlled=codelists && configuration.get("rowModel") instanceof Map<?,?> row
        && row.containsKey("model") && CodelistPractice.present(RowJson.JSON.valueToTree(row.get("model")));
    return compile(sourceId,versionId,versionNumber,configurationHash,configuration,publicationTime,controlled);
  }

  Map<String,Object> compile(String sourceId,UUID versionId,Object versionNumber,String configurationHash,
      Map<String,Object> configuration,Instant publicationTime,boolean controlled){
    return compile(sourceId,versionId,versionNumber,configurationHash,configuration,publicationTime,
        controlled?CodelistPractice.PROFILE:null);
  }

  Map<String,Object> compile(String sourceId,UUID versionId,Object versionNumber,String configurationHash,
      Map<String,Object> configuration,Instant publicationTime,String profile){
    Map<String,Object> template=object(configuration,"bundle");Map<String,Object> source=object(template,"source");
    require(sourceId.equals(source.get("sourceId")),"bundle sourceId does not match the aggregate");
    Map<String,Object> extraction=object(configuration,"extractionProfile");Map<String,Object> semantic=object(configuration,"semanticMapping");
    MappingCategory.validateConfiguration(configuration);
    ProvenanceMappings.validate(configuration,source);
    Map<String,Object> out=new LinkedHashMap<>();
    out.put("bundleId",text(template,"bundleId"));out.put("bundleVersion",String.valueOf(template.getOrDefault("bundleVersion",versionNumber)));
    out.put("environment",text(template,"environment"));out.put("source",Map.copyOf(source));
    copy(template,out,"sourceDefinitionRef","bindingRef","sourceRuntimeProfileRef");
    out.put("extractionProfileRef",Objects.toString(template.get("extractionProfileRef"),"onboarding://extraction-profiles/"+text(extraction,"profileId")+"/versions/"+extraction.get("version")));
    out.put("extractionProfile",extraction);out.put("syncProfile",object(configuration,"syncProfile"));
    copy(configuration,out,"sourceObjectIdentityPolicy","temporalMapping","changeRepresentationProfile","deltaPatchContract","relationshipMappings","authorityPolicies","dataAccessPolicies","semanticReferenceBindings");
    if(configuration.get(ProvenanceMappings.KEY) instanceof List<?>)out.put(ProvenanceMappings.KEY,
        ManagedReviewSnapshot.list(configuration.get(ProvenanceMappings.KEY)).stream()
            .map(ManagedReviewSnapshot::object).map(Map::copyOf).toList());
    else copy(configuration,out,"provenanceMappings");
    copy(configuration,out,"retiredPropertyMappings");
    List<String> semanticRefs=listOfStrings(semantic.get("semanticRefs"));out.put("semanticRefs",semanticRefs);out.put("semanticMapping",semantic);
    Map<String,Object> sourceType=object(semantic,"sourceType");String typeCode=text(sourceType,"typeCode");
    String schemaRef=Objects.toString(template.get("schemaRef"),"onboarding://sources/"+sourceId+"/schemas/"+typeCode);
    Map<String,Object> objectType=new LinkedHashMap<>();objectType.put("typeCode",typeCode);objectType.put("schemaRef",schemaRef);objectType.put("semanticMappingRef","onboarding://semantic-mappings/"+text(semantic,"mappingId"));if(configuration.get("relationshipMappings") instanceof List<?> relationships)objectType.put("relationshipMappingRefs",relationships.stream().filter(Map.class::isInstance).map(Map.class::cast).map(m->String.valueOf(m.get("mappingId"))).toList());out.put("objectTypes",List.of(objectType));
    // Preview and publication use the same timestamp width when measuring the runtime body.
    String now=PUBLICATION_TIME.format(publicationTime);
    out.put("createdFromOnboardingVersion",versionId.toString());out.put("effectiveFrom",now);out.put("activatedAt",now);
    out.put("configurationHash",configurationHash);out.put("status","ACTIVE");
    if (profile!=null) out.put("extensions",List.of(profile));
    out.put("checksum",hashes.of(out));validate(out);return Collections.unmodifiableMap(out);
  }

  public void validate(Map<String,Object> bundle){
    for(String key:List.of("bundleId","bundleVersion","environment","createdFromOnboardingVersion","effectiveFrom","checksum","status"))text(bundle,key);
    require("ACTIVE".equals(bundle.get("status")),"published bundle status must be ACTIVE");Map<String,Object> source=object(bundle,"source");
    for(String key:List.of("sourceId","sourceKind","acquisitionMode"))text(source,key);
    require(Set.of("EXTERNAL_API","OGC_SERVICE","INTERNAL_MANAGED").contains(source.get("sourceKind")),"unsupported frozen sourceKind");
    require(Set.of("PULL","MANAGED").contains(source.get("acquisitionMode")),"unsupported acquisitionMode");
    if("PULL".equals(source.get("acquisitionMode")))require(bundle.get("bindingRef") instanceof String&&!String.valueOf(bundle.get("bindingRef")).isBlank(),"PULL bundle requires bindingRef");
    require(bundle.get("extractionProfileRef") instanceof String,"bundle requires extractionProfileRef");
    Object types=bundle.get("objectTypes");require(types instanceof List<?> l&&!l.isEmpty(),"bundle requires objectTypes");
  }

  private static void copy(Map<String,Object> from,Map<String,Object> to,String...keys){for(String key:keys)if(from.containsKey(key))to.put(key,from.get(key));}
  @SuppressWarnings("unchecked") private static Map<String,Object> object(Map<String,Object> parent,String key){Object value=parent.get(key);if(value instanceof Map<?,?> raw){Map<String,Object> out=new LinkedHashMap<>();raw.forEach((k,v)->out.put(String.valueOf(k),v));return out;}throw invalid("required object missing: "+key);}
  private static String text(Map<String,Object> map,String key){Object value=map.get(key);if(value instanceof String s&&!s.isBlank())return s;throw invalid("required text missing: "+key);}
  private static List<String> listOfStrings(Object value){if(!(value instanceof List<?> list)||list.isEmpty())throw invalid("semanticRefs must not be empty");return list.stream().map(String::valueOf).toList();}
  private static void require(boolean condition,String message){if(!condition)throw invalid(message);}
  private static DomainFailure invalid(String message){return new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_BUNDLE_CONTRACT_INVALID",message);}
  private record CanonicalHashAdapter(it.comune.trieste.ouf.onboarding.domain.CanonicalHash delegate){String of(Object value){return delegate.of(value);}}
}
