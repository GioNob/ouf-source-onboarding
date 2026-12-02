import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.ingestion.ExecutionBundle;
import it.comune.trieste.ouf.ingestion.PublishedExecutionMapper;
import java.io.File;
import java.util.Map;

/** Runs with exactly the predecessor's classes. A positive control reaches the external-mode branch. */
public class CollectionPredecessor {
  @SuppressWarnings("unchecked")
  public static void main(String[] args) throws Exception {
    Map<String,Object> bundle=new ObjectMapper().readValue(new File("bundle.json"),Map.class);
    var source=(Map<?,?>)bundle.get("source");
    var candidate=new ExecutionBundle((String)bundle.get("bundleId"),(String)bundle.get("bundleVersion"),(String)bundle.get("checksum"),
        (String)source.get("sourceId"),"PULL",(String)bundle.get("bindingRef"),Map.of("publishedBundle",bundle));
    var profile=(Map<?,?>)bundle.get("extractionProfile");
    var execution=(Map<String,Object>)((Map<?,?>)profile.get("runtime")).get("execution");
    if(!"VERTICAL_SOURCE_V1".equals(execution.get("acquisitionMode"))) throw new AssertionError("Missing candidate mode");
    try {
      PublishedExecutionMapper.map(candidate);
      throw new AssertionError("Predecessor accepted COLLECTION");
    } catch(IllegalArgumentException expected) {
      if(!"ING_EXECUTION_PROFILE_INVALID".equals(expected.getMessage())) throw expected;
    }
    execution.put("acquisitionMode","REST_JSON");
    if(!"REST_JSON".equals(PublishedExecutionMapper.map(candidate).acquisitionMode())) throw new AssertionError("Control failed");
  }
}
