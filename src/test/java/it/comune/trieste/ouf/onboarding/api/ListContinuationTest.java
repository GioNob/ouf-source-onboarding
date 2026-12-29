package it.comune.trieste.ouf.onboarding.api;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.authorization.TestAuthorization;
import it.comune.trieste.ouf.onboarding.application.OnboardingService;
import it.comune.trieste.ouf.onboarding.application.PageWindow;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationAdminService;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class ListContinuationTest {
  @Test void sourcesStillReturnAnArrayAndAnUnambiguousLastPage() throws Exception {
    var db=mock(JdbcClient.class);
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(anyString())).thenReturn(statement);
    var result=mock(JdbcClient.ResultQuerySpec.class);
    when(statement.query()).thenReturn(result);
    var a=Map.<String,Object>of("source_id","a","name","same");
    var b=Map.<String,Object>of("source_id","b","name","same");
    var hidden=Map.<String,Object>of("source_id","hidden","metadata",Map.of("managedTenantId","tenant-b"));
    var query=when(result.listOfRows());
    for(int batch=0;batch<51;batch++) {
      int start=batch*200;
      query=query.thenReturn(java.util.stream.IntStream.range(start,start+200).mapToObj(i->
          Map.<String,Object>of("source_id","A"+String.format("%05d",i),"metadata",hidden.get("metadata"))).toList());
    }
    query.thenReturn(List.of(a,b)).thenReturn(List.of(b,hidden));
    var service=new OnboardingService(db,new ObjectMapper(),null,null,null,null,null,null,Duration.ofHours(1),null,null,null);
    var mvc=MockMvcBuilders.standaloneSetup(new OnboardingApi(service,null,null)).build();
    org.springframework.test.web.servlet.request.RequestPostProcessor allowed=r->{
      TestAuthorization.bind(r,"agent","HUMAN",Set.of("ouf.source.list"));
      return r;
    };
    var url="/api/onboarding/v1/sources";
    mvc.perform(get(url).with(allowed).param("limit","1")).andExpect(status().isOk()).andExpect(header().string("X-OUF-Has-More","true"))
        .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].source_id").value("a"));
    mvc.perform(get(url).with(allowed).param("limit","1").param("after","a")).andExpect(header().string("X-OUF-Has-More","false"))
        .andExpect(jsonPath("$[0].source_id").value("b"));
    mvc.perform(get(url).param("after","a").with(r->{
      TestAuthorization.bind(r,"agent","HUMAN",Set.of());
      return r;
    })).andExpect(status().isForbidden());
  }

  @Test void capabilityPageRetainsTheAdminCheck() throws Exception {
    var service=mock(AuthorizationAdminService.class);
    var user=TestAuthorization.principal("admin","HUMAN",Set.of());
    when(service.isSuperadmin(user.context())).thenReturn(true);
    var row=Map.<String,Object>of("capability_id","id","revision",1);
    when(service.capabilityPage(1,0)).thenReturn(PageWindow.of(List.of(row),1));
    var mvc=MockMvcBuilders.standaloneSetup(new AuthorizationAdminApi(service,new ObjectMapper(),null)).build();
    var url="/api/trusted-human/v1/authorization/capabilities";
    mvc.perform(get(url).param("limit","1").requestAttr(ServletAuthorization.TRUSTED_PRINCIPAL,user))
        .andExpect(status().isOk()).andExpect(header().string("X-OUF-Has-More","false"))
        .andExpect(jsonPath("$[0].revision").value(1));
    mvc.perform(get(url).param("offset","1")).andExpect(status().isForbidden());
  }
}
