package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import java.io.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

class RowControlRefusalTest {
  @Test void incompleteConflictReleasesTheDeliveryWorker() throws Exception {
    var stop=new CountDownLatch(1);
    var stream=new InputStream(){
      int n;
      @Override public int read() throws IOException {
        if(n++==0)return '{';
        try {stop.await();} catch(InterruptedException e){throw new InterruptedIOException();}
        return -1;
      }
      @Override public void close(){stop.countDown();}
    };
    var worker=Executors.newSingleThreadExecutor();
    try {
      var pending=worker.submit(()->catchThrowable(()->{
        try(stream){RowControlGateway.refused(409,stream);}
      }));
      var next=worker.submit(()->catchThrowable(()->RowControlGateway.refused(409,
          new ByteArrayInputStream("{\"code\":\"UDP_AUTHORITY_NOT_CURRENT\"}".getBytes()))));
      assertThat(pending.get(11,TimeUnit.SECONDS)).isInstanceOf(RowDelivery.Transient.class);
      assertThat(next.get(1,TimeUnit.SECONDS)).isInstanceOfSatisfying(RowDelivery.Transient.class,t->assertThat(t.status).isEqualTo(425));
    } finally {stream.close();worker.shutdownNow();}
  }

  @Test void brokenConflictCannotProveARefusal() {
    for(var body:new InputStream[]{new ByteArrayInputStream("{".getBytes()),new InputStream(){
      public int read() throws IOException {throw new EOFException();}
    }}) assertThatThrownBy(()->RowControlGateway.refused(409,body)).isInstanceOf(RowDelivery.Transient.class);
    assertThatThrownBy(()->RowControlGateway.refused(409,new ByteArrayInputStream("{\"code\":\"CONFLICT\"}".getBytes())))
        .isInstanceOf(SourceApiFetchPort.Failure.class);
  }
}
