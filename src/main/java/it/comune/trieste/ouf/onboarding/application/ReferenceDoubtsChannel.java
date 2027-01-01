package it.comune.trieste.ouf.onboarding.application;

import java.io.IOException;
import java.net.http.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** The Gateway serves the doubts only on its private host, to the certificate of Onboarding. */
@Component
@ConditionalOnProperty(name={"ouf.onboarding.row-model.references-enabled","ouf.onboarding.row-control.enabled"},havingValue="true")
public class ReferenceDoubtsChannel {
  private final RowControlGateway gateway;
  ReferenceDoubtsChannel(RowControlGateway gateway) { this.gateway=gateway; }

  public <T> HttpResponse<T> send(String tenant,boolean write,HttpRequest.Builder request,HttpResponse.BodyHandler<T> body)
      throws IOException,InterruptedException {
    return gateway.doubts(tenant,write,request,body);
  }
}
