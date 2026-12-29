package it.comune.trieste.ouf.onboarding.application;

import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.http.HttpUtils;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="ouf.onboarding.staging.bucket")
public class MinioManagedFileStagingStore implements ManagedFileStagingStore,Configured.Owner {
  private static final int MAX_BYTES=ManagedFileContentInspector.CEILING;
  private static final String PREFIX="object://managed-files/";
  private final Configured<MinioClient> minio;
  private volatile Credentials current;

  private record Credentials(String access,String secret,MinioClient client) {}
  private final String bucket;
  private final StagingJournal journal;
  private final Duration callTimeout;
  private final java.util.concurrent.atomic.AtomicBoolean recovering=new java.util.concurrent.atomic.AtomicBoolean();

  @org.springframework.scheduling.annotation.Scheduled(fixedDelay=5000,initialDelay=10000)
  void reconcileWrites() {
    if(recovering.compareAndSet(false,true)) Thread.startVirtualThread(()->{
      try { journal.recover(this,callTimeout); }
      catch(RuntimeException unavailable) {
        org.slf4j.LoggerFactory.getLogger(getClass()).warn("ONB_STAGING_RECONCILIATION_DELAYED");
      } finally { recovering.set(false); }
    });
  }
  private final ManagedFileContentInspector inspector;

  @Autowired
  public MinioManagedFileStagingStore(
      @Value("${ouf.onboarding.staging.endpoint}") String endpoint,
      @Value("${ouf.onboarding.staging.bucket}") String bucket,
      @Value("${ouf.onboarding.staging.access-key-file}") Path accessKeyFile,
      @Value("${ouf.onboarding.staging.secret-key-file}") Path secretKeyFile,
      @Value("${ouf.onboarding.staging.connect-timeout:PT5S}") Duration connect,
      @Value("${ouf.onboarding.staging.idle-timeout:PT10S}") Duration idle,
      @Value("${ouf.onboarding.staging.call-timeout:PT2M}") Duration call, ManagedFileContentInspector inspector,StagingJournal journal) throws Exception {
    this.journal=journal;
    this.callTimeout=call;
    this.inspector=inspector;
    this.bucket=bucket;
    if(!bucket.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]"))throw new IllegalArgumentException("invalid staging bucket");
    var http=bounded(connect,idle,call);
    MinioClient.builder().endpoint(endpoint);
    this.minio=Configured.each("FILE_STORAGE",()->{
      String access=Configured.text(accessKeyFile,4096),secret=Configured.text(secretKeyFile,4096);
      if(access.isEmpty()||secret.isEmpty())throw new IllegalArgumentException("staging credentials must not be empty");
      var known=current;
      if(known==null||!known.access.equals(access)||!known.secret.equals(secret))
        current=known=new Credentials(access,secret,MinioClient.builder().endpoint(endpoint).credentials(access,secret)
            .httpClient(http).build());
      return known.client;
    });
  }

  @Override public List<Configured<?>> configured() { return List.of(minio); }

  // The defaults of the library wait five minutes for every read and set no end to the whole call:
  // a store that accepts and says nothing would keep the only place where files are read.
  private static OkHttpClient bounded(Duration connect,Duration idle,Duration call) {
    for (var limit:List.of(connect,idle,call))
      if (limit.toMillis()<1) throw new IllegalArgumentException("staging timeouts must be positive");
    return HttpUtils.newDefaultHttpClient(connect.toMillis(),idle.toMillis(),idle.toMillis())
        .newBuilder().callTimeout(call).build();
  }

  // Visible for storage tests without reading any real credentials.
  MinioManagedFileStagingStore(MinioClient minio,String bucket,ManagedFileContentInspector inspector,StagingJournal journal){
    this.journal=journal;
    this.callTimeout=Duration.ofMinutes(2);
    this.inspector=inspector;
    this.minio=Configured.once("FILE_STORAGE",()->minio);
    this.bucket=bucket;
  }

  @Override public String put(InputStream content,long size,String mediaType) throws IOException {
    var format=inspector.requireFormat(mediaType);
    inspector.checkSize(format,size);
    if(content==null||size<=0)throw new IllegalArgumentException("file exceeds staging limit");
    String id=UUID.randomUUID().toString();
    var client=minio.get();
    journal.reserve(PREFIX+id,callTimeout);
    try {
      client.putObject(PutObjectArgs.builder().bucket(bucket).object("managed-files/"+id)
          .stream(content,size,-1).contentType(mediaType).build());
      return PREFIX+id;
    } catch(Exception e){throw new DomainFailure(HttpStatus.BAD_GATEWAY,"ONB_STAGING_WRITE_FAILED","Managed file staging write failed");}
  }

  @Override public byte[] get(String ref){
    String id=objectId(ref);
    try(var stream=minio.get().getObject(GetObjectArgs.builder().bucket(bucket).object("managed-files/"+id).build())){
      byte[] result=stream.readNBytes(MAX_BYTES+1);
      if(result.length==0||result.length>MAX_BYTES)throw new DomainFailure(HttpStatus.BAD_GATEWAY,"ONB_STAGING_SIZE_INVALID","Staged file size is outside limits");
      return result;
    } catch(DomainFailure e){throw e;}
      catch(Exception e){throw new DomainFailure(HttpStatus.BAD_GATEWAY,"ONB_STAGING_READ_FAILED","Managed file staging read failed");}
  }

  @Override public boolean missing(String ref){
    String id=objectId(ref);
    try{minio.get().statObject(StatObjectArgs.builder().bucket(bucket).object("managed-files/"+id).build());return false;}
    catch(ErrorResponseException e){return "NoSuchKey".equals(e.errorResponse().code());}
    catch(Exception e){return false;}
  }

  @Override public void discard(String ref) {
    objectId(ref);
    journal.discard(ref);
  }

  @Override public void delete(String ref){
    String id=objectId(ref);
    var client=minio.get();
    try{client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object("managed-files/"+id).build());}
    catch(Exception e){
      var response=e instanceof ErrorResponseException error?error.response():null;
      boolean retryable=response==null?RowRetry.interruptedTransport(e):RowRetry.temporary(response.code());
      int after=response==null?0:RowRetry.hint(response.headers("Retry-After"));
      throw new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ONB_STAGING_DELETE_FAILED","Managed file staging delete failed",
          java.util.Map.of("retryable",retryable,"retryAfter",after));
    }
  }

  static String objectId(String ref){
    if(ref==null||!ref.matches("object://managed-files/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
      throw new IllegalArgumentException("invalid managed file reference");
    return ref.substring(PREFIX.length());
  }
}
