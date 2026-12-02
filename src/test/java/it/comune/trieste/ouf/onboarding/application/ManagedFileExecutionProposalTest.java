package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ManagedFileExecutionProposalTest {
  private static final String ASSET="6609b245-86ed-4315-8ce0-73f2a8555bf3",PROFILE="7984c39c-7396-4248-ab0a-f2efc390b49c";
  private static final String REVISION="00000000-0000-4000-8000-000000000001",PUBLICATION="00000000-0000-4000-8000-000000000002";
  private static final String SOURCE="fixture-source",CLASS="https://schema.org/PerformingArtsTheater",NAME="https://schema.org/name",CAP="urn:fixture:sourcePostalCode",ONTOLOGY="urn:fixture:imported-ontology";
  private final ObjectMapper json=new ObjectMapper();
  private record UnitReplacement(Map<String,Object> compiled, Map<String,Object> execution,
      Map<String,Object> previous, SourceUnitProfiles.Unit from, Map<String,Object> incoming,
      SourceUnitProfiles.Unit to, SourceUnitProfiles.Reference pin) {
    void replace(AcquisitionLimits limits) {
      ManagedUnitRevision.replace(compiled,previous,Map.of("profile_id",PROFILE),from,incoming,to,pin,2,null,limits);
    }
  }

  private UnitReplacement unitReplacement(boolean layer) {
    var c=config();var a=asset();var p=proposal();
    var runtime=object(object(c,"extractionProfile"),"runtime");
    runtime.remove("csvDelimiter");
    var parameters=layer?Map.of("geopackage",Map.of("layer","buildings","sourceCrs","EPSG:4326","geometryColumn","cap")):Map.of("xlsx",Map.of("sheet","south","sheetIndex",1,"headerRow",2,"dateSystem","1904","cellText",SourceUnitProfiles.XLSX_READER));
    String ref=layer?"layer:0":"sheet:1",kind=layer?"LAYER":"SHEET";
    runtime.put("unitRef",ref);runtime.put("unitKind",kind);
    object(object(c,"extractionProfile"),"selection").put("unitProfileRef",Map.of("unitRef",ref));
    runtime.put("readParameters",parameters);
    if(layer) {
      a.put("media_type","application/geopackage+sqlite3");runtime.put("recordModel","ONE_FEATURE_ONE_SOURCE_OBJECT");
      runtime.put("layer","buildings");runtime.put("geometryColumn","cap");runtime.put("sourceCrs","EPSG:4326");
      p.udp().put("spatial",Map.of("policyRef","policy://geometry","relationships",List.of(),"geometry",
          Map.of("sourceField",CAP,"expectedSourceCrs","EPSG:4326","canonicalSrid",4326,"accessLabel","RESTRICTED",
              "normalizationVersion","1","crsPolicy",Map.of("sourceAxisOrder","XY","mismatchAction","REJECT"))));
    } else {
      a.put("media_type","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");runtime.put("format","XLSX");
    }
    var profile=Map.<String,Object>of("unitKind",kind,layer?"featureCount":"rows",1,
        "inferred_schema",List.of(Map.of("name","nome_teatro"),Map.of("name","cap")));
    assertThatThrownBy(()->ManagedFileExecutionProposal.compile(c,a,profile,"fixture-tenant",p,AcquisitionLimitsTest.DEFAULTS)).hasMessage("ONB_MANAGED_EXECUTION_PROPOSAL_INVALID");
    var explicit=new ManagedFileExecutionProposal.Proposal(p.semanticBindings(),p.semanticPublicationSetRef(),p.udp(),
        new ManagedFileExecutionProposal.Limits(1,20,1000),ManagedFileExecutionProposal.UNIT_CONTRACT);
    assertThatThrownBy(()->ManagedFileExecutionProposal.compile(c,a,profile,"other-tenant",explicit,AcquisitionLimitsTest.DEFAULTS))
        .isInstanceOfSatisfying(ReviewValidationFailure.class,failure->assertThat(failure.properties()).isEqualTo(Map.of(
            "constraint","POLICY_TENANT","path","/executionProposal/udp/resolution/governedIdentity/tenantId")));
    var compiled=ManagedFileExecutionProposal.compile(c,a,profile,"fixture-tenant",explicit,AcquisitionLimitsTest.DEFAULTS);
    var execution=object(object(object(compiled,"extractionProfile"),"runtime"),"execution");
    assertThat(execution).containsEntry("adapterId",layer?"managed-geopackage-v1":"managed-xlsx-v1")
        .containsEntry("acquisitionMode",layer?"INTERNAL_MANAGED_GEOPACKAGE":"INTERNAL_MANAGED_XLSX")
        .containsEntry("readParameters",parameters).doesNotContainKey("csvDelimiter");
    if(layer)assertThat(execution).containsEntry("geometryColumn","cap").containsEntry("layer","buildings").containsEntry("sourceCrs","EPSG:4326");
    else assertThat(execution).doesNotContainKeys("sheet","headerRow");
    var evidence=new LinkedHashMap<String,Object>();
    evidence.put(layer?"featureCount":"rows",1);
    if(layer)evidence.putAll(Map.of("primaryKey","nome_teatro","geometryType","POINT","srsId",4326,
        "geometryColumn","cap","sourceCrs","EPSG:4326"));
    var first=Map.<String,Object>of("name","nome_teatro","dataType","STRING","nullable",false,"distinctValues",1);
    var before=Map.<String,Object>of("name","cap","dataType",layer?"GEOMETRY":"STRING","nullable",false,"distinctValues",1);
    var nextKey=new LinkedHashMap<>(first);nextKey.put("distinctValues",2);
    var after=new LinkedHashMap<>(before);after.put("nullable",true);after.put("distinctValues",2);
    var from=new SourceUnitProfiles.Unit(ref,kind,layer?"buildings":"south",evidence,List.of(first,before),
        List.of("nome_teatro"),new LinkedHashMap<>(parameters));
    var nextEvidence=new LinkedHashMap<>(evidence);nextEvidence.put(layer?"featureCount":"rows",2);
    var to=new SourceUnitProfiles.Unit(ref,kind,from.name(),nextEvidence,List.of(nextKey,after),
        List.of("nome_teatro"),new LinkedHashMap<>(parameters));
    var h=new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(json);
    assertThat(h.of(from.structure())).isNotEqualTo(h.of(to.structure()));
    var pin=new SourceUnitProfiles.Reference(UUID.randomUUID(),2,ref,h.of(to.structure()));
    var incoming=new LinkedHashMap<>(a);incoming.put("asset_id",UUID.randomUUID());
    assertThat(execution).containsEntry("maxRows",1).containsEntry("maxColumns",10).containsEntry("maxCellChars",1000);
    return new UnitReplacement(compiled,execution,a,from,incoming,to,pin);
  }

  @Test void f1_06_compileUnitsAndReplaceWithDifferentCounts() {
    for(boolean layer:List.of(false,true)) {
      var fixture=unitReplacement(layer);
      var tight=new AcquisitionLimits(1,10,1000,25,0,0,0);
      assertThatThrownBy(()->fixture.replace(tight)).hasMessage("ONB_REVISION_EXECUTION_LIMIT_EXCEEDED");
      fixture.replace(AcquisitionLimitsTest.DEFAULTS);
      assertThat(fixture.execution()).containsEntry("maxRows",102).containsEntry("maxColumns",10).containsEntry("maxCellChars",1_000_000);
      assertThat(fixture.execution()).containsEntry("sourceSchemaVersion","2").containsEntry("readParameters",fixture.to().readParameters());
    }
  }

  @ParameterizedTest
  @CsvSource({"SHEET,maxRows", "SHEET,maxColumns", "LAYER,maxRows", "LAYER,maxColumns"})
  void unitRevisionRejectsMissingParentBound(String kind, String missing) {
    var fixture=unitReplacement("LAYER".equals(kind));
    fixture.execution().put("maxRows",2);
    fixture.execution().remove(missing);
    var parent=clone(fixture.compiled());

    assertThatThrownBy(()->fixture.replace(AcquisitionLimitsTest.DEFAULTS))
        .isInstanceOfSatisfying(DomainFailure.class,
            failure->assertThat(failure.code()).isEqualTo("ONB_REVISION_EXECUTION_LIMIT_EXCEEDED"));
    assertThat(clone(fixture.compiled())).isEqualTo(parent);
  }

  @Test void f1_14_onlyAnAbsentContractSelectsTheHistoricalProposal() throws Exception {
    var node=(com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(proposal());
    assertThat(node.has("contract")).isFalse();
    assertThat(json.treeToValue(node,ManagedFileExecutionProposal.Proposal.class).contract()).isNull();
    var p=proposal();
    for(String contract:Arrays.asList(null,ManagedFileExecutionProposal.UNIT_CONTRACT)){
      var omitted=new ManagedFileExecutionProposal.Proposal(p.semanticBindings(),p.semanticPublicationSetRef(),p.udp(),null,contract);
      var wire=json.valueToTree(omitted);
      assertThat(wire.has("limits")).isFalse();
      assertThat(json.treeToValue(wire,ManagedFileExecutionProposal.Proposal.class)).isEqualTo(omitted);
    }
    node.putNull("contract");
    assertThatThrownBy(()->json.treeToValue(node,ManagedFileExecutionProposal.Proposal.class))
        .isInstanceOf(com.fasterxml.jackson.databind.JsonMappingException.class);
  }

  @Test void f1_02_csvDraftAndCompiledProposalFingerprints() {
    var hashes=new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(json);
    assertThat(hashes.of(config())).isEqualTo("sha256:7d207f8c86c7b87ca0fc0804655e702b080534dfe2e26a80081dcc5471628f85");
    var csv=proposal();
    var explicit=new ManagedFileExecutionProposal.Proposal(csv.semanticBindings(),csv.semanticPublicationSetRef(),csv.udp(),csv.limits(),
        ManagedFileExecutionProposal.UNIT_CONTRACT);
    for(var p:List.of(csv,explicit))
      assertThat(hashes.of(compile(config(),p))).isEqualTo("sha256:6e2a2b960c08375b69eea7039821dfef17f1e361bca4c396b0b25f9a013b9d9c");
  }

  @Test void importedOntologyCanContainExternalStandardTermsWithoutChangingOwnerIdentityOrProjection(){
    var existing=config();var before=clone(existing);var compiled=compile(existing,proposal());
    assertThat(existing).isEqualTo(before);
    for(String key:List.of("sourceObjectIdentityPolicy","semanticMapping","dataAccessPolicies","bundle","syncProfile","changeRepresentationProfile"))assertThat(compiled.get(key)).isEqualTo(existing.get(key));
    var extraction=object(compiled,"extractionProfile");
    assertThat(extraction.get("selection")).isEqualTo(object(existing,"extractionProfile").get("selection"));
    assertThat(extraction.get("projection")).isEqualTo(object(existing,"extractionProfile").get("projection"));
    var runtime=object(extraction,"runtime");
    assertThat(runtime).containsEntry("stagingRef","staging://fixture/source.csv").containsEntry("contentHash","sha256:fixture");
    assertThat(object(runtime,"execution")).containsEntry("acquisitionMode","INTERNAL_MANAGED_CSV").containsEntry("expectedSize",321L).containsEntry("semanticPublicationSetRef",PUBLICATION);
    assertThat(compiled).doesNotContainKeys("runtimeAuthorityIssued","compatibilityAttestation","approvedBy");
    assertThat((List<?>)compiled.get("semanticReferenceBindings")).hasSize(1);
  }
  @Test @SuppressWarnings("unchecked") void categoryMustAgreeAcrossMappingAndGovernedPolicy(){
    var config=config();var proposal=proposal();
    var mapping=object(config,"semanticMapping");
    var targets=(List<Map<String,Object>>)mapping.get("targetClasses");
    var target=targets.getFirst();
    var policy=object(object(proposal.udp(),"resolution"),"governedIdentity");
    var category=Map.of("schemeIri","urn:example:scheme","conceptIri","urn:example:concept");
    target.put("category",category);
    var compiled=compile(config,proposal);
    assertThat(object(compiled,"semanticMapping")).isEqualTo(mapping);
    policy.put("category",category);
    compiled=compile(config,proposal);
    var validator=new ConfigurationValidator();
    assertThat(validator.validate(SOURCE,compiled).findings()).extracting(ConfigurationValidator.Finding::code)
        .contains("ONB_GOVERNED_IDENTITY_PROPOSAL").doesNotContain("ONB_MAPPING_CATEGORY_CONFLICT","ONB_MAPPING_CATEGORY_INVALID");
    var absent=new LinkedHashMap<>(target);absent.remove("category");
    targets.add(absent);
    assertCategoryError(config,proposal,"ONB_MAPPING_CATEGORY_CONFLICT");
    targets.removeLast();
    target.remove("category");
    assertCategoryError(config,proposal,"ONB_MAPPING_CATEGORY_CONFLICT");
    target.put("category",Map.of("schemeIri","urn:example:other","conceptIri","urn:example:concept"));
    assertCategoryError(config,proposal,"ONB_MAPPING_CATEGORY_CONFLICT");
    for(Object invalid:Arrays.asList(null,Map.of(),Map.of("schemeIri","urn:example:scheme"),
        Map.of("schemeIri","relative","conceptIri","urn:example:concept"),
        Map.of("schemeIri","urn:example:scheme","conceptIri",""),
        Map.of("schemeIri","urn:example:scheme","conceptIri","urn:example:concept","label","extra"))){
      target.put("category",invalid);
      assertCategoryError(config,proposal,"ONB_MAPPING_CATEGORY_INVALID");
    }
  }

  private void assertCategoryError(Map<String,Object> config,ManagedFileExecutionProposal.Proposal proposal,String code){
    assertThatThrownBy(()->compile(config,proposal)).isInstanceOfSatisfying(
        it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,failure->assertThat(failure.code()).isEqualTo(code));
    object(object(config,"extractionProfile"),"runtime").put("udp",proposal.udp());
    assertThat(new ConfigurationValidator().validate(SOURCE,config).findings())
        .extracting(ConfigurationValidator.Finding::code).contains(code);
  }

  @Test void assetOrTenantDriftCannotBeCompiled(){
    for(String key:List.of("asset_id","source_id","staging_ref","content_hash")){
      var changed=asset();changed.put(key,"changed");
      assertThatThrownBy(()->ManagedFileExecutionProposal.compile(config(),changed,profile(2),"fixture-tenant",proposal(),AcquisitionLimitsTest.DEFAULTS)).hasMessage("ONB_MANAGED_EXECUTION_PROPOSAL_INVALID");
    }
    assertThatThrownBy(()->ManagedFileExecutionProposal.compile(config(),asset(),profile(2),"other-tenant",proposal(),AcquisitionLimitsTest.DEFAULTS))
        .isInstanceOfSatisfying(ReviewValidationFailure.class,failure->assertThat(failure.properties()).isEqualTo(Map.of(
            "constraint","POLICY_TENANT","path","/executionProposal/udp/resolution/governedIdentity/tenantId")));
  }
  @Test void everySemanticReferenceMustHaveOneExactBindingInTheSelectedSet(){
    var correct=proposal();
    for(var binding:List.of(new ManagedFileExecutionProposal.SemanticBinding(ONTOLOGY,"1","not-a-revision",PUBLICATION),
        new ManagedFileExecutionProposal.SemanticBinding(ONTOLOGY,"1",REVISION,REVISION))){
      var bad=new ManagedFileExecutionProposal.Proposal(List.of(binding),PUBLICATION,correct.udp(),correct.limits());
      assertThatThrownBy(()->compile(config(),bad)).hasMessage("ONB_MANAGED_EXECUTION_PROPOSAL_INVALID");
    }
    var bad=new ManagedFileExecutionProposal.Proposal(List.of(correct.semanticBindings().getFirst(),correct.semanticBindings().getFirst()),PUBLICATION,correct.udp(),correct.limits());
    assertThatThrownBy(()->compile(config(),bad)).isInstanceOfSatisfying(
        it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,failure->{
          assertThat(failure.code()).isEqualTo("ONB_SEMANTIC_REF_VERSION_MISMATCH");
          assertThat(failure.properties()).containsEntry("semanticRef",ONTOLOGY+"@1");
        });
  }

  @Test void task52cSharedValidatorsReturnTypedUnprocessableFailures(){
    var proposal=proposal();
    var config=config();
    object(object(config,"extractionProfile"),"runtime").remove("csvDelimiter");
    assertUnprocessable(()->compile(config,proposal),"ONB_MANAGED_EXECUTION_PROPOSAL_INVALID");
    object(object(proposal.udp(),"resolution"),"governedIdentity").put("sourceId","other-source");
    assertUnprocessable(()->compile(config(),proposal),"ONB_GOVERNED_IDENTITY_INVALID");
    assertUnprocessable(()->ValueReader.named("unknown"),"ONB_VALUE_READER_INVALID");
    assertUnprocessable(()->new ValueCompositions(List.of(Map.of()),Map.of(),null),"ONB_COMPOSITION_INVALID");
    assertThatThrownBy(()->ManagedFileService.retainedFileId("private-invalid-reference"))
        .isInstanceOfSatisfying(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,failure->{
          assertThat(failure.code()).isEqualTo("ONB_REVIEW_CONFIGURATION_DRIFT");
          assertThat(failure.status().value()).isEqualTo(409);
        });
  }

  private void assertUnprocessable(org.assertj.core.api.ThrowableAssert.ThrowingCallable call,String code){
    assertThatThrownBy(call).isInstanceOfSatisfying(ReviewValidationFailure.class,failure->{
      assertThat(failure.status().value()).isEqualTo(422);
      assertThat(failure.code()).isEqualTo(code);
    });
  }

  @Test void task52cMissingSectionsComeFromTheRetainedConfigurationInWireOrder(){
    var draft=config();
    assertThat(ManagedFileExecutionProposal.missingSections(draft)).containsExactly("semanticBindings",
        "semanticPublicationSetRef","udp.resolution","udp.materialization","limits");
    var compiled=compile(draft,proposal());
    assertThat(ManagedFileExecutionProposal.missingSections(compiled)).isEmpty();
    object(compiled,"semanticMapping").put("semanticRefs",List.of(ONTOLOGY+"@1","urn:extra@1"));
    assertThat(ManagedFileExecutionProposal.missingSections(compiled)).containsExactly("semanticBindings");
    object(compiled,"semanticMapping").put("semanticRefs",List.of(ONTOLOGY+"@1"));
    var runtime=object(object(compiled,"extractionProfile"),"runtime");
    object(runtime,"execution").remove("maxCellChars");
    object(runtime,"udp").remove("resolution");
    assertThat(ManagedFileExecutionProposal.missingSections(compiled)).containsExactly("udp.resolution","limits");
  }
  @Test void proposalCannotRelabelDataDropCanonicalPropertiesOrPretendCsvTypesAreConverted(){
    for(String change:List.of("label","datatype","drop","unknown")){
      var p=proposal();var properties=(List<Map<String,Object>>)object(p.udp(),"materialization").get("properties");
      if(change.equals("label"))properties.getFirst().put("accessLabel","OPEN");
      if(change.equals("datatype"))properties.getFirst().put("datatype","http://www.w3.org/2001/XMLSchema#integer");
      if(change.equals("drop"))properties.removeLast();
      if(change.equals("unknown"))p.udp().put("spatial",Map.of());
      assertThatThrownBy(()->compile(config(),p)).hasMessage("ONB_MANAGED_EXECUTION_PROPOSAL_INVALID");
    }
  }
  @Test void identityRuleAndSignalMustRemainScopedToAllOwnerPropertiesAndExactPublication(){
    var p=proposal();var policy=object(object(p.udp(),"resolution"),"governedIdentity");
    ((Map<String,Object>)((List<?>)policy.get("signals")).getFirst()).put("semanticRef",NAME+"@"+REVISION);
    assertThatThrownBy(()->compile(config(),p)).isInstanceOfSatisfying(ReviewValidationFailure.class,
        failure->assertThat(failure.properties()).isEqualTo(Map.of("constraint","SIGNAL_SEMANTIC_REF",
            "path","/executionProposal/udp/resolution/governedIdentity/signals/0/semanticRef","propertyIris",List.of(NAME),
            "propertyCount",1,"expectedSignals",List.of(Map.of("id",NAME,"semanticRef",NAME+"@"+PUBLICATION,"comparator","TEXT_V1")))));
    var other=proposal();object(object(other.udp(),"resolution"),"governedIdentity").put("sourceId","other-source");
    assertThatThrownBy(()->compile(config(),other)).hasMessage("ONB_GOVERNED_IDENTITY_INVALID");
  }
  @Test void boundedParserAndKnownDialectAreRequiredWithoutRereadingAssetBytes(){
    var p=proposal();var bad=new ManagedFileExecutionProposal.Proposal(p.semanticBindings(),PUBLICATION,p.udp(),new ManagedFileExecutionProposal.Limits(1_000_001,20,1000));
    assertThatThrownBy(()->compile(config(),bad)).hasMessage("ONB_MANAGED_EXECUTION_PROPOSAL_INVALID");
    var c=config();object(object(c,"extractionProfile"),"runtime").remove("csvDelimiter");
    assertThatThrownBy(()->compile(c,p)).hasMessage("ONB_MANAGED_EXECUTION_PROPOSAL_INVALID");
  }
  @Test void task59bOfficialNameNeedsBothMaterializedCoordinates(){
    var config=config();
    var proposal=proposal();
    var policy=object(object(proposal.udp(),"resolution"),"governedIdentity");
    String lat="urn:fixture:latitude",lon="urn:fixture:longitude";
    var mappings=new ArrayList<Map<String,Object>>();
    var materialized=new ArrayList<Map<String,Object>>();
    var labels=new ArrayList<Map<String,Object>>();
    for(var field:List.of(Map.entry("nome_teatro",NAME),Map.entry("longitude",lon),Map.entry("latitude",lat))){
      String id=field.getValue();
      boolean name=id.equals(NAME);
      mappings.add(Map.of("sourceField",field.getKey(),"targetPropertyIri",id,"transform",name?"IDENTITY":"DECIMAL_DOT_V1"));
      labels.add(Map.of("scope","PROPERTY","target",id,"label","RESTRICTED"));
      materialized.add(Map.of("sourceField",id,"propertyIri",id,"datatype",ValueReader.DATATYPES.get(name?"string":"decimal"),
          "accessLabel","RESTRICTED","authorityOrder",List.of(SOURCE)));
    }
    object(object(config,"extractionProfile"),"projection").put("FILE",List.of("nome_teatro","longitude","latitude"));
    object(config,"semanticMapping").put("propertyMappings",mappings);
    config.put("dataAccessPolicies",labels);
    object(proposal.udp(),"materialization").put("properties",materialized);
    var signals=new ArrayList<>((List<Map<String,Object>>)policy.get("signals"));
    signals.removeLast();
    policy.put("signals",signals);
    policy.put("sufficientRules",List.of(Map.of("id","by-name","signalIds",List.of(NAME),"assertionRef","urn:fixture:rule")));
    var failure=org.junit.jupiter.api.Assertions.assertThrows(ReviewValidationFailure.class,()->compile(config,proposal));
    var expected=List.of(lat,lon).stream().map(id->Map.of("id",id,"semanticRef",id+"@"+PUBLICATION,"comparator","DECIMAL_V1")).toList();
    assertThat(failure.properties()).isEqualTo(Map.of("constraint","SIGNALS_INCOMPLETE",
        "path","/executionProposal/udp/resolution/governedIdentity/signals","propertyIris",List.of(lat,lon),
        "propertyCount",2,"expectedSignals",expected));
    for(var suggestion:expected){
      var signal=new LinkedHashMap<>(signals.getFirst());
      signal.putAll(suggestion);
      signals.add(signal);
    }
    assertThatCode(()->compile(config,proposal)).doesNotThrowAnyException();
  }
  @Test void compiledProposalCopiesNestedPolicySoCallerCannotModifyReviewAfterCompilation(){
    var p=proposal();var compiled=compile(config(),p);p.udp().clear();
    assertThat(object(object(object(compiled,"extractionProfile"),"runtime"),"udp")).containsKeys("resolution","materialization");
  }

  @Test void onlyExplicitVersionedConversionsCanDeclareNumericOrDateProperties(){
    for(String rule:List.of("DECIMAL_DOT_V1","DECIMAL_COMMA_V1","DATE_ISO_V1","DATE_DMY_V1")){
      var c=config();var p=proposal();
      var mappings=(List<Map<String,Object>>)object(c,"semanticMapping").get("propertyMappings");
      mappings.get(1).put("transform",rule);
      var props=(List<Map<String,Object>>)object(p.udp(),"materialization").get("properties");
      String datatype="http://www.w3.org/2001/XMLSchema#"+(rule.startsWith("DECIMAL")?"decimal":"date");
      props.get(1).put("datatype",datatype);
      var policy=object(object(p.udp(),"resolution"),"governedIdentity");
      ((List<Map<String,Object>>)policy.get("signals")).get(1).put("comparator",rule.startsWith("DECIMAL")?"DECIMAL_V1":"TEXT_V1");
      var compiled=compile(c,p);
      assertThat(compiled.get("semanticMapping")).isEqualTo(c.get("semanticMapping"));
      var runtime=object(object(compiled,"extractionProfile"),"runtime");
      var actual=(List<Map<String,Object>>)object(object(runtime,"udp"),"materialization").get("properties");
      assertThat(actual.get(1)).containsEntry("datatype",datatype);
      assertThat(compiled).doesNotContainKeys("runtimeAuthorityIssued","approvedBy","compatibilityAttestation");
      props.get(1).put("datatype","http://www.w3.org/2001/XMLSchema#string");
      assertThatThrownBy(()->compile(c,p)).hasMessage("ONB_MANAGED_EXECUTION_PROPOSAL_INVALID");
    }
  }

  @Test void inferredOrUnversionedConversionNamesAreNotAccepted(){
    for(String rule:List.of("AUTO","DECIMAL","DATE","DATE_DMY_V2")){
      var c=config();
      ((List<Map<String,Object>>)object(c,"semanticMapping").get("propertyMappings")).get(1).put("transform",rule);
      assertThatThrownBy(()->compile(c,proposal())).hasMessage("ONB_MANAGED_EXECUTION_PROPOSAL_INVALID");
    }
  }

  @Test void mappedRevisionExtendsGovernedComparisonOnThePinnedPublication(){
    var p=proposal();
    var compiled=compile(config(),new ManagedFileExecutionProposal.Proposal(p.semanticBindings(),PUBLICATION,p.udp(),
        new ManagedFileExecutionProposal.Limits(100,2,1000)));
    var previous=asset();previous.put("media_type","text/csv");
    var next=new LinkedHashMap<>(previous);next.put("asset_id",UUID.randomUUID());
    var schema=List.of(Map.of("name","nome_teatro","dataType","STRING"),Map.of("name","cap","dataType","STRING"));
    var before=Map.<String,Object>of("profile_id",PROFILE,"format","CSV","metadata",Map.of("rows",1,"delimiter",";"),"inferred_schema",schema);
    var extended=new ArrayList<>(schema);
    extended.add(Map.of("name","fee","dataType","LONG"));
    var after=new LinkedHashMap<>(before);
    after.put("profile_id",UUID.randomUUID());after.put("inferred_schema",extended);after.put("candidate_keys",List.of("nome_teatro"));
    var rule=Map.<String,Object>of("policyRef","urn:ouf:policy:linked-object-property-reconciliation:v1",
        "cardinality","SINGLE","normalizerRef","EXACT_TYPED","normalizerVersion",1,"validity","UNBOUNDED");
    var comparison=new ManagedCsvRevision.Comparison("DECIMAL_V1","urn:fixture:fee-assertion");
    var m=new ManagedCsvRevision.Mapping("urn:fixture:fee","DECIMAL_DOT_V1",rule,null,null,comparison);
    var decision=new ManagedCsvRevision.NewColumn("fee","MAP",m);
    var missing=new ManagedCsvRevision.Mapping(m.propertyIri(),m.transform(),rule,null,null,null);
    assertThatThrownBy(()->ManagedCsvRevision.replace(compiled,previous,before,next,after,2,
        List.of(new ManagedCsvRevision.NewColumn("fee","MAP",missing)),AcquisitionLimitsTest.DEFAULTS))
        .isInstanceOfSatisfying(ManagedCsvRevision.Incompatible.class,e->assertThat(e.diagnostics())
            .extracting(ManagedCsvRevision.Finding::code).containsExactly("INVALID_NEW_COLUMN_COMPARISON"));
    var narrowInstallation=new AcquisitionLimits(1000,2,1000,25,100,8,1024);
    assertThatThrownBy(()->ManagedCsvRevision.replace(compiled,previous,before,next,after,2,List.of(decision),narrowInstallation))
        .isInstanceOfSatisfying(ManagedCsvRevision.Incompatible.class,e->assertThat(e.diagnostics())
            .extracting(ManagedCsvRevision.Finding::code).containsExactly("EXECUTION_LIMIT_EXCEEDED"));
    ManagedCsvRevision.replace(compiled,previous,before,next,after,2,List.of(decision),AcquisitionLimitsTest.DEFAULTS);
    var runtime=object(object(compiled,"extractionProfile"),"runtime");
    assertThat(object(runtime,"execution")).containsEntry("maxColumns",11).containsEntry("maxCellChars",1_000_000);
    var resolution=object(object(runtime,"udp"),"resolution");
    var policy=object(resolution,"governedIdentity");
    GovernedIdentityProposal.validate(resolution,policy,SOURCE,Set.of(CLASS),Set.of(NAME,CAP,m.propertyIri()));
    assertThat(((List<?>)policy.get("signals")).getLast()).isEqualTo(Map.of("id",m.propertyIri(),
        "semanticRef",m.propertyIri()+"@"+PUBLICATION,"comparator",comparison.comparator(),"assertionRef",comparison.assertionRef(),
        "uniqueWithinScope",false,"excludesOnDisagreement",false));
    assertThat(policy.get("sufficientRules")).isEqualTo(object(object(proposal().udp(),"resolution"),"governedIdentity").get("sufficientRules"));
  }

  @Test void replacementRetainsParentOrRecomputesAllLimitsWithinInstallation() {
    var parent=compile(config(),proposal());
    var previous=asset();previous.put("media_type","text/csv");
    var next=new LinkedHashMap<>(previous);next.put("asset_id",UUID.randomUUID());
    var schema=List.of(Map.of("name","nome_teatro","dataType","STRING"),Map.of("name","cap","dataType","STRING"));
    var before=Map.<String,Object>of("profile_id",PROFILE,"format","CSV","metadata",Map.of("rows",1,"delimiter",";"),
        "inferred_schema",schema);
    var after=new LinkedHashMap<>(before);
    after.put("profile_id",UUID.randomUUID());after.put("candidate_keys",List.of("nome_teatro"));
    var installation=new AcquisitionLimits(200,10,1200,25,10,1,30);
    record Replacement(int rows,int chars,int maxRows,int maxColumns,int maxCellChars) {}
    for(var sample:List.of(new Replacement(100,1000,100,10,1000),new Replacement(101,10,127,3,40),
        new Replacement(2,1001,12,3,1200))){
      after.put("metadata",Map.of("rows",sample.rows(),"maxCellChars",sample.chars(),"delimiter",";"));
      var draft=clone(parent);
      ManagedCsvRevision.replace(draft,previous,before,next,after,2,List.of(),installation);
      assertThat(object(object(object(draft,"extractionProfile"),"runtime"),"execution"))
          .containsEntry("maxRows",sample.maxRows()).containsEntry("maxColumns",sample.maxColumns()).containsEntry("maxCellChars",sample.maxCellChars());
    }
    for(var sample:List.of(List.of(201,10),List.of(2,1201))){
      after.put("metadata",Map.of("rows",sample.get(0),"maxCellChars",sample.get(1),"delimiter",";"));
      var draft=clone(parent);
      assertThatThrownBy(()->ManagedCsvRevision.replace(draft,previous,before,next,after,2,List.of(),installation))
          .isInstanceOfSatisfying(ManagedCsvRevision.Incompatible.class,e->assertThat(e.diagnostics())
              .extracting(ManagedCsvRevision.Finding::code).containsExactly("EXECUTION_LIMIT_EXCEEDED"));
      assertThat(draft).isEqualTo(clone(parent));
    }
  }

  @Test void historicalCsvRevisionRecoversMissingParentRowLimit() {
    var parent=compile(config(),proposal());
    var execution=object(object(object(parent,"extractionProfile"),"runtime"),"execution");
    execution.remove("maxRows");
    var previous=asset();
    previous.put("media_type","text/csv");
    var next=new LinkedHashMap<>(previous);
    next.put("asset_id",UUID.randomUUID());
    var schema=List.of(Map.of("name","nome_teatro","dataType","STRING"),Map.of("name","cap","dataType","STRING"));
    var before=Map.<String,Object>of("profile_id",PROFILE,"format","CSV","metadata",Map.of("rows",1,"delimiter",";"),
        "inferred_schema",schema);
    var after=new LinkedHashMap<>(before);
    after.put("profile_id",UUID.randomUUID());
    after.put("candidate_keys",List.of("nome_teatro"));

    ManagedCsvRevision.replace(parent,previous,before,next,after,2,List.of(),AcquisitionLimitsTest.DEFAULTS);

    assertThat(execution).containsEntry("maxRows",101).containsEntry("maxColumns",10).containsEntry("maxCellChars",1_000_000);
  }

  @Test void wideExecutionPreservesAllPropertiesAndRejectsThe1025th() {
    for(int count:List.of(300,400,1024,1025)){
      var c=config();var p=proposal();
      var fields=new ArrayList<String>();var mappings=new ArrayList<Map<String,Object>>();
      var labels=new ArrayList<Map<String,Object>>();var properties=new ArrayList<Map<String,Object>>();
      for(int n=0;n<count;n++){
        String field=n==0?"nome_teatro":n==1?"cap":"campo_"+n;
        String iri=n==0?NAME:n==1?CAP:"urn:fixture:property:"+n;
        fields.add(field);
        mappings.add(Map.of("sourceField",field,"targetPropertyIri",iri,"transform","IDENTITY"));
        labels.add(Map.of("scope","PROPERTY","target",iri,"label","RESTRICTED"));
        properties.add(Map.of("sourceField",iri,"propertyIri",iri,"datatype","http://www.w3.org/2001/XMLSchema#string","accessLabel","RESTRICTED","authorityOrder",List.of(SOURCE)));
      }
      object(object(c,"extractionProfile"),"projection").put("FILE",fields);
      object(c,"semanticMapping").put("propertyMappings",mappings);c.put("dataAccessPolicies",labels);
      object(p.udp(),"materialization").put("properties",properties);
      var signals=new ArrayList<Map<String,Object>>();
      for(var property:properties){
        String iri=(String)property.get("propertyIri");
        signals.add(Map.of("id",iri,"semanticRef",iri+"@"+PUBLICATION,"comparator","TEXT_V1","excludesOnDisagreement",false,"uniqueWithinScope",false,"assertionRef","urn:fixture:reviewed-assertion"));
      }
      object(object(p.udp(),"resolution"),"governedIdentity").put("signals",signals);
      var wide=new ManagedFileExecutionProposal.Proposal(p.semanticBindings(),PUBLICATION,p.udp(),new ManagedFileExecutionProposal.Limits(100,count,1000));
      if(count>1024){
        assertThatThrownBy(()->compile(c,wide)).hasMessage("ONB_ACQUISITION_LIMIT_INSTALLATION_EXCEEDED");
        // Allow this profile through the installation check to exercise the proposal's own cap.
        var widerInstallation=new AcquisitionLimits(1_000_000,count,1_000_000,25,100,8,1024);
        assertThatThrownBy(()->ManagedFileExecutionProposal.compile(c,asset(),profile(count),"fixture-tenant",wide,widerInstallation))
            .hasMessage("ONB_MANAGED_EXECUTION_PROPOSAL_INVALID");
        continue;
      }
      var compiled=compile(c,wide);var runtime=object(object(compiled,"extractionProfile"),"runtime");
      assertThat((List<?>)object(object(runtime,"udp"),"materialization").get("properties")).hasSize(count);
      assertThat(object(runtime,"execution")).containsEntry("maxColumns",count);
      assertThat(compiled.get("dataAccessPolicies")).isEqualTo(labels);
    }
  }

  @Test @SuppressWarnings("unchecked") void d084_07_composedPropertiesRequireTheirPinLabelAndTypedIdentity(){
    var c=config();var proposal=proposal();var semantic=object(c,"semanticMapping");
    var rule=Map.of("kind","CONSTRUCTOR","constructorId","LIST_SPLIT_V1","targetPropertyIri",CAP,"dataAccessLabel","RESTRICTED",
        "inputs",List.of(Map.of("role","value","fieldName","cap","reader","IDENTITY")),
        "params",Map.of("itemReader","INTEGER_V1","separator",","));
    semantic.put("compositions",List.of(rule));
    ((List<?>)semantic.get("propertyMappings")).removeLast();
    var properties=(List<Map<String,Object>>)object(proposal.udp(),"materialization").get("properties");
    properties.getLast().put("datatype","list");
    var signals=(List<Map<String,Object>>)object(object(proposal.udp(),"resolution"),"governedIdentity").get("signals");
    signals.getLast().put("comparator","JSON_V1");
    assertThatThrownBy(()->compile(c,proposal)).hasMessage("ONB_MANAGED_EXECUTION_PROPOSAL_INVALID");
    semantic.put("semanticRefs",List.of(ONTOLOGY+"@1",CAP+"@1"));
    var pinned=new ManagedFileExecutionProposal.Proposal(List.of(proposal.semanticBindings().getFirst(),
        new ManagedFileExecutionProposal.SemanticBinding(CAP,"1",UUID.randomUUID().toString(),PUBLICATION)),PUBLICATION,proposal.udp(),proposal.limits());
    assertThat(compile(c,pinned)).containsEntry("semanticMapping",semantic);
    signals.getLast().put("comparator","TEXT_V1");
    assertThatThrownBy(()->compile(c,pinned)).isInstanceOfSatisfying(ReviewValidationFailure.class,
        failure->assertThat(failure.properties()).isEqualTo(Map.of("constraint","SIGNAL_COMPARATOR",
            "path","/executionProposal/udp/resolution/governedIdentity/signals/1/comparator","propertyIris",List.of(CAP),
            "propertyCount",1,"expectedSignals",List.of(Map.of("id",CAP,"semanticRef",CAP+"@"+PUBLICATION,"comparator","JSON_V1")))));
    signals.getLast().put("comparator","JSON_V1");properties.getLast().put("accessLabel","OPEN");
    assertThatThrownBy(()->compile(c,pinned)).hasMessage("ONB_MANAGED_EXECUTION_PROPOSAL_INVALID");
  }

  @Test @SuppressWarnings("unchecked") void d084_09_revisionUsesPublishedDestinationsAndRecomputesIdentity(){
    var compiled=compile(config(),proposal());
    var revised=SourceRevisionService.revise(compiled,List.of(new SourceRevisionService.Change(CAP,CAP,null,"WKT_V1",Map.of("crs","EPSG:32633"))));
    var mapping=object(revised,"semanticMapping");
    var properties=(List<Map<String,Object>>)mapping.get("propertyMappings");
    assertThat(properties.getLast()).containsEntry("transformParams",Map.of("crs","EPSG:32633"));
    var udp=object(object(object(revised,"extractionProfile"),"runtime"),"udp");
    var signals=(List<Map<String,Object>>)object(object(udp,"resolution"),"governedIdentity").get("signals");
    assertThat(signals.getLast()).containsEntry("comparator","JSON_V1");
    assertThat(((List<?>)object(compiled,"semanticMapping").get("propertyMappings")).getLast()).isNotEqualTo(properties.getLast());
    var composition=Map.<String,Object>of("kind","CONSTRUCTOR","constructorId","TEXT_JOIN_V1","targetPropertyIri",CAP,
        "dataAccessLabel","RESTRICTED","inputs",List.of(Map.of("role","part","fieldName","cap","reader","IDENTITY"),
        Map.of("role","part","fieldName","nome_teatro","reader","TEXT_NFC_TRIM_V1")),"params",Map.of("separator"," "));
    SourceRevisionService.reviseCompositions(revised,List.of(composition));
    assertThat(mapping).containsEntry("compositions",List.of(composition));
    assertThat((List<?>)mapping.get("propertyMappings")).hasSize(1);
    assertThat(signals.getLast()).containsEntry("comparator","TEXT_V1");
    assertThat(revised).containsEntry("compositionInputLabels",Map.of("cap","RESTRICTED"));
  }

  private Map<String,Object> profile(int columns){
    return Map.of("metadata",Map.of("rows",1),"inferred_schema",Collections.nCopies(columns,Map.of()));
  }
  private Map<String,Object> compile(Map<String,Object> c,ManagedFileExecutionProposal.Proposal p){
    int columns=((List<?>)object(object(c,"extractionProfile"),"projection").get("FILE")).size();
    return ManagedFileExecutionProposal.compile(c,asset(),profile(columns),"fixture-tenant",p,AcquisitionLimitsTest.DEFAULTS);
  }
  private Map<String,Object> asset(){return new LinkedHashMap<>(Map.of("asset_id",UUID.fromString(ASSET),"source_id",SOURCE,"staging_ref","staging://fixture/source.csv","content_hash","sha256:fixture","size_bytes",321L));}
  private ManagedFileExecutionProposal.Proposal proposal(){
    var signals=new ArrayList<Map<String,Object>>();var props=new ArrayList<Map<String,Object>>();
    for(String iri:List.of(NAME,CAP)){
      signals.add(new LinkedHashMap<>(Map.of("id",iri,"semanticRef",iri+"@"+PUBLICATION,"comparator","TEXT_V1","excludesOnDisagreement",false,"uniqueWithinScope",false,"assertionRef","urn:fixture:reviewed-assertion")));
      props.add(new LinkedHashMap<>(Map.of("sourceField",iri,"propertyIri",iri,"datatype","http://www.w3.org/2001/XMLSchema#string","accessLabel","RESTRICTED","authorityOrder",List.of(SOURCE))));
    }
    var policy=new LinkedHashMap<String,Object>(Map.of("ref","urn:fixture:identity-policy","version","1","tenantId","fixture-tenant","canonicalClass",CLASS,"sourceId",SOURCE,"maxCandidates",10,"allowAutoNew",true,"signals",signals,"sufficientRules",List.of(Map.of("id","reviewed-pair","signalIds",List.of(NAME,CAP),"assertionRef","urn:fixture:rule-assertion"))));
    var udp=new LinkedHashMap<String,Object>(Map.of("resolution",new LinkedHashMap<>(Map.of("strategyId","GOVERNED_IDENTITY","strategyVersion","1","policyRef","urn:fixture:identity-policy","governedIdentity",policy)),"materialization",new LinkedHashMap<>(Map.of("policyRef","urn:fixture:authority-policy","properties",props,"bitemporalProperties",List.of(),"checkpointInterval",1))));
    return new ManagedFileExecutionProposal.Proposal(List.of(new ManagedFileExecutionProposal.SemanticBinding(ONTOLOGY,"1",REVISION,PUBLICATION)),PUBLICATION,udp,new ManagedFileExecutionProposal.Limits(100,20,1000));
  }
  private Map<String,Object> config(){
    Map<String,Object> runtime=Map.of("mode","MANAGED","recordModel","ONE_ROW_ONE_SOURCE_OBJECT","rowIdentityBasis","APPROVED_SOURCE_FIELDS","assetId",ASSET,"fileProfileId",PROFILE,"stagingRef","staging://fixture/source.csv","contentHash","sha256:fixture","csvDelimiter",";");
    var semantic=Map.of("mappingId","sm-"+SOURCE,"sourceType",Map.of("sourceId",SOURCE,"typeCode","FILE"),"targetClasses",List.of(Map.of("classIri",CLASS,"ontologyId",ONTOLOGY,"ontologyVersion","1")),"propertyMappings",List.of(Map.of("sourceField","nome_teatro","targetPropertyIri",NAME,"transform","IDENTITY"),Map.of("sourceField","cap","targetPropertyIri",CAP,"transform","IDENTITY")),"semanticRefs",List.of(ONTOLOGY+"@1"),"vocabularyMappings",List.of());
    return clone(Map.of("sourceObjectIdentityPolicy",Map.of("strategy","NATIVE_KEY","sourceFields",List.of("nome_teatro")),"syncProfile",Map.of("incremental","NONE"),"changeRepresentationProfile",Map.of("mode","FULL_SNAPSHOT"),"semanticMapping",semantic,"dataAccessPolicies",List.of(Map.of("scope","PROPERTY","target",NAME,"label","RESTRICTED"),Map.of("scope","PROPERTY","target",CAP,"label","RESTRICTED")),"extractionProfile",Map.of("sourceId",SOURCE,"version","1","selection",Map.of("assetId",ASSET,"fileProfileId",PROFILE),"projection",Map.of("FILE",List.of("nome_teatro","cap")),"runtime",runtime),"bundle",Map.of("source",Map.of("sourceId",SOURCE,"sourceKind","INTERNAL_MANAGED","acquisitionMode","MANAGED"),"schemaRef","profile://managed-files/"+ASSET+"/profiles/"+PROFILE)));
  }
  @SuppressWarnings("unchecked") private Map<String,Object> clone(Map<String,Object> c){return json.convertValue(c,Map.class);}
  @SuppressWarnings("unchecked") private static Map<String,Object> object(Map<String,Object> m,String key){return (Map<String,Object>)m.get(key);}
}
