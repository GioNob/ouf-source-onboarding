package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.application.CsvResponseTime;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import it.comune.trieste.ouf.onboarding.application.ManagedOnboardingReviewService;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientException;

@RestController
@RequestMapping("/api/internal/v1/onboarding/managed-file-mcp")
public class ManagedOnboardingReviewApi {
  private static final Logger LOG=LoggerFactory.getLogger(ManagedOnboardingReviewApi.class);
  private static final String INVALID="ONB_REVIEW_ARGUMENTS_INVALID";
  private static final String INTERNAL="ONB_REVIEW_INTERNAL_ERROR";
  // Only schema names and array indices may appear in diagnostic paths.
  private static final Set<String> FIELDS=Set.of("sourceId","onboardingVersionId","view","ifObservationVersion",
      "expectedVersion","commandKey","candidateAction","executionProposal","semanticBindings","semanticPublicationSetRef",
      "semanticId","semanticVersion","revisionId","publicationSetId","reviewTerms","iri","labelIt","descriptionIt",
      "license","udp","limits","maxRows","maxColumns","maxCellChars");
  private final PermissionDelegationVerifier receipts;
  private final ManagedOnboardingReviewService reviews;
  private final ObjectMapper json;
  @org.springframework.beans.factory.annotation.Autowired private it.comune.trieste.ouf.onboarding.application.SourceApiConversation conversation;
  public record Read(String sourceId,UUID onboardingVersionId,String ifObservationVersion){}
  public ManagedOnboardingReviewApi(PermissionDelegationVerifier receipts,ManagedOnboardingReviewService reviews,ObjectMapper json){
    this.receipts=receipts;
    this.reviews=reviews;
    this.json=json.copy().enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
        DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);
    for(var shape:List.of(CoercionInputShape.Integer,CoercionInputShape.Float,CoercionInputShape.Boolean))
      this.json.coercionConfigFor(LogicalType.Textual).setCoercion(shape,CoercionAction.Fail);
  }
  private static final class InvalidArguments extends IllegalArgumentException {
    final String path;
    InvalidArguments(String path){super(INVALID);this.path=path;}
  }

  private JsonNode arguments(byte[] raw){
    try{
      var envelope=json.readTree(raw);
      if(envelope==null || !envelope.path("Arguments").isObject())throw new InvalidArguments("Arguments");
      var args=envelope.get("Arguments");
      requireText(args,"sourceId");
      return args;
    }catch(java.io.IOException malformed){throw new InvalidArguments("Arguments");}
  }
  private static void requireText(JsonNode args,String field){
    if(!args.path(field).isTextual())throw new InvalidArguments("Arguments."+field);
  }
  private <T>T decode(JsonNode args,Class<T> type){
    try{return json.treeToValue(args,type);}
    catch(JsonMappingException malformed){
      var path=new StringBuilder("Arguments");
      for(var part:malformed.getPath()){
        if(part.getIndex()>=0)path.append('[').append(part.getIndex()).append(']');
        else path.append('.').append(part.getFieldName()!=null && FIELDS.contains(part.getFieldName())?part.getFieldName():"*");
      }
      throw new InvalidArguments(path.toString());
    }catch(com.fasterxml.jackson.core.JsonProcessingException malformed){throw new InvalidArguments("Arguments");}
  }

  private static <T>T invoke(String phase,String correlation,Supplier<T> operation){
    try{return operation.get();}
    catch(InvalidArguments invalid){
      if(invalid.path.equals("Arguments.executionProposal.limits") || invalid.path.startsWith("Arguments.executionProposal.limits.")){
        String code="ONB_MANAGED_EXECUTION_PROPOSAL_INVALID";
        LOG.warn("code={} phase=decode correlationId={} path={}",code,correlation,invalid.path);
        throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,code,code);
      }
      LOG.warn("code={} phase=decode correlationId={} path={}",INVALID,correlation,invalid.path);
      throw invalid;
    }catch(DomainFailure | SecurityException | DataAccessException | RestClientException expected){
      throw expected;
    }catch(RuntimeException unexpected){
      LOG.error("code={} phase={} correlationId={} class={}",INTERNAL,phase,correlation,unexpected.getClass().getName());
      throw new DomainFailure(HttpStatus.INTERNAL_SERVER_ERROR,INTERNAL,"Unexpected review error");
    }
  }

  @PostMapping("/review-prepare") public Map<String,Object> prepare(@RequestBody(required=false) byte[] raw,HttpServletRequest request){
    var window=OwnerWindow.csv(request);
    var proof=request.getHeader("X-OUF-Managed-File-Receipt");
    var path=request.getRequestURI();
    var correlation=CorrelationFilter.get(request);
    return window.call(()->prepareSigned(raw,proof,path,correlation));
  }
  private Map<String,Object> prepareSigned(byte[] raw,String proof,String path,String correlation) {
    byte[] body=raw==null?new byte[0]:raw;
    return invoke("prepare",correlation,()->{
      var caller=receipts.verifyManagedFile(proof,path,ManagedOnboardingReviewService.PREPARE,body);
      CsvResponseTime.check();
      var args=arguments(body);
      requireText(args,"onboardingVersionId");
      requireText(args,"commandKey");
      if(!args.path("expectedVersion").isIntegralNumber() || !args.path("expectedVersion").canConvertToLong())
        throw new InvalidArguments("Arguments.expectedVersion");
      var limits=args.path("executionProposal").path("limits");
      if(!limits.isMissingNode()){
        if(!limits.isObject())throw new InvalidArguments("Arguments.executionProposal.limits");
        for(String key:List.of("maxRows","maxColumns","maxCellChars")){
          if(limits.has(key) && (!limits.get(key).isIntegralNumber() || !limits.get(key).canConvertToInt()))
            throw new InvalidArguments("Arguments.executionProposal.limits."+key);
        }
      }
      if(args.has("rowModelBinding")){
        var binding=args.path("rowModelBinding");
        if(body.length>65536 || !binding.isObject() || binding.size()!=3
            || !binding.path("analysisId").isTextual() || !binding.path("contract").isTextual()
            || !binding.path("batchId").isTextual())throw new InvalidArguments("Arguments.rowModelBinding");
      }
      var command = decode(args,ManagedOnboardingReviewService.Prepare.class);
      Map<String,Object> result;
      try { result=reviews.prepare(caller.principal(),command,correlation); }
      catch (IllegalArgumentException invalid) {
        if (command.rowModelBinding()!=null || "ROW_BINDING".equals(invalid.getMessage())
            || "ROW_PROFILE_REQUIRED".equals(invalid.getMessage())) throw new InvalidArguments("Arguments.rowModelBinding");
        throw invalid;
      }
      return conversation == null ? result : conversation.projectReview(caller.principal(), command.sourceId(), result);
    });
  }

  @PostMapping("/review-read") public Map<String,Object> read(@RequestBody(required=false) byte[] raw,HttpServletRequest request){
    var window=OwnerWindow.csv(request);
    var proof=request.getHeader("X-OUF-Managed-File-Receipt");
    var path=request.getRequestURI();
    var correlation=CorrelationFilter.get(request);
    return window.call(()->readSigned(raw,proof,path,correlation));
  }
  private Map<String,Object> readSigned(byte[] raw,String proof,String path,String correlation) {
    byte[] body=raw==null?new byte[0]:raw;
    return invoke("read",correlation,()->{
      var caller=receipts.verifyManagedFile(proof,path,ManagedOnboardingReviewService.READ,body);
      CsvResponseTime.check();
      var args=arguments(body);
      var validator=args.path("ifObservationVersion");
      if(!validator.isMissingNode()&&(!validator.isTextual()||!validator.textValue().matches("sha256:[a-f0-9]{64}")))
        throw new InvalidArguments("Arguments.ifObservationVersion");
      if(args.has("view")){
        if(!"LATEST".equals(args.path("view").textValue()))throw new InvalidArguments("Arguments.view");
        for(var keys=args.fieldNames();keys.hasNext();){
          var key=keys.next();
          if(!Set.of("sourceId","view","ifObservationVersion").contains(key))
            throw new InvalidArguments("Arguments."+(FIELDS.contains(key)?key:"*"));
        }
        String source = args.path("sourceId").textValue();
        var result = validator.isMissingNode()?reviews.readLatest(caller.principal(),source)
            :reviews.readLatest(caller.principal(),source,validator.textValue());
        return conversation == null || !validator.isMissingNode() ? result : conversation.projectLatest(caller.principal(), source, result);
      }
      requireText(args,"onboardingVersionId");
      var command=decode(args,Read.class);
      return command.ifObservationVersion()==null?reviews.read(caller.principal(),command.sourceId(),command.onboardingVersionId())
          :reviews.read(caller.principal(),command.sourceId(),command.onboardingVersionId(),command.ifObservationVersion());
    });
  }
  @ExceptionHandler(InvalidArguments.class) ResponseEntity<?> invalid(){return ResponseEntity.unprocessableEntity().body(Map.of("code",INVALID));}
  @ExceptionHandler(SecurityException.class) ResponseEntity<?> denied(){return ResponseEntity.status(403).body(Map.of("code","ONB_MANAGED_FILE_RECEIPT_INVALID"));}
}
