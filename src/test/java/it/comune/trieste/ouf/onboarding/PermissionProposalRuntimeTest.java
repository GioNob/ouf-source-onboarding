package it.comune.trieste.ouf.onboarding;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.onboarding.authorization.*;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.time.Instant;
import java.util.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.MessageDigest;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.client.*;
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.security.oauth2.client.registration.*;
import org.springframework.security.oauth2.core.*;
import org.springframework.transaction.*;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties={"ouf.authorization.ths.public-origin=https://ouf.test","ouf.authorization.bootstrap.admin-issuer=https://fixture/realms/ouf","ouf.authorization.bootstrap.superadmin-role=ente:bootstrap","ouf.authorization.bootstrap.admin-tenant=tenant-a","ouf.iam.enabled=true","ouf.iam.issuer=https://fixture/realms/ouf","ouf.iam.audience=gateway","ouf.authorization.ths.enabled=true","spring.security.oauth2.client.registration.ouf-ths.provider=fixture","spring.security.oauth2.client.registration.ouf-ths.client-id=ouf-ths","spring.security.oauth2.client.registration.ouf-ths.client-secret=test-only","spring.security.oauth2.client.registration.ouf-ths.authorization-grant-type=authorization_code","spring.security.oauth2.client.registration.ouf-ths.redirect-uri={baseUrl}/login/oauth2/code/{registrationId}","spring.security.oauth2.client.registration.ouf-ths.scope=openid,authorization.policy.admin","spring.security.oauth2.client.provider.fixture.authorization-uri=https://fixture/authorize","spring.security.oauth2.client.provider.fixture.token-uri=https://fixture/token","spring.security.oauth2.client.provider.fixture.jwk-set-uri=https://fixture/jwks","spring.security.oauth2.client.provider.fixture.user-info-uri=https://fixture/userinfo","spring.security.oauth2.client.provider.fixture.user-name-attribute=sub"})
@AutoConfigureMockMvc
@TestPropertySource(properties="ouf.onboarding.source-api.conversation-enabled=true")
class PermissionProposalRuntimeTest {
 static final String KEY="ab".repeat(32), ISSUER="https://fixture/realms/ouf", API="/api/internal/v1/authorization/permissions/", THS="/trusted-human/authorization/api/proposals/";
 static final Path KEYFILE;
 static {try{KEYFILE=Files.createTempFile("ouf-owner-test-",".key");Files.writeString(KEYFILE,KEY);KEYFILE.toFile().deleteOnExit();}catch(Exception e){throw new ExceptionInInitializerError(e);}}
 @DynamicPropertySource static void database(DynamicPropertyRegistry r){r.add("spring.datasource.url",()->System.getenv("OUF_ONB_DB_URL"));r.add("spring.datasource.username",()->System.getenv("OUF_ONB_DB_USER"));r.add("spring.datasource.password",()->System.getenv("OUF_ONB_DB_PASSWORD"));r.add("ouf.authorization.delegation.key-file",()->KEYFILE.toString());}
 @Autowired JdbcClient db;@Autowired ObjectMapper json;@Autowired MockMvc http;@Autowired PermissionProposalService proposals;@Autowired AuthorizationAdminService admin;@Autowired AuthorizationPolicyRegistry registry;@Autowired ClientRegistrationRepository registrations;@Autowired PlatformTransactionManager transactions;
 @Autowired ReleaseCapabilityRegistration release;
 static final String DISCOVERY="ouf.semantic.discovery";
 static final String SEARCH="ouf.semantic.search";
 static final CapabilityDescriptor BATCH_SEARCH=new CapabilityDescriptor(
     SEARCH+".batch","READ",SEARCH,Set.of(PrincipalContext.ActorType.HUMAN));
 static final List<CapabilityDescriptor> DISCOVERY_DESCRIPTORS=List.of(
     new CapabilityDescriptor(DISCOVERY,"COMMAND",DISCOVERY,Set.of(PrincipalContext.ActorType.HUMAN)),
     new CapabilityDescriptor(DISCOVERY+".adopt","COMMAND",DISCOVERY,Set.of(PrincipalContext.ActorType.HUMAN)),
     new CapabilityDescriptor(DISCOVERY+".candidates","READ",DISCOVERY,Set.of(PrincipalContext.ActorType.HUMAN)),
     new CapabilityDescriptor(DISCOVERY+".status","READ",DISCOVERY,Set.of(PrincipalContext.ActorType.HUMAN)));
 @MockitoBean JwtDecoder decoder;@MockitoBean OAuth2AuthorizedClientService clients;@MockitoBean AuthorizationRuntimeSynchronizer runtime;
 @MockitoBean(name="thsRefreshClient") OAuth2AccessTokenResponseClient<OAuth2RefreshTokenGrantRequest> refreshClient;
 @Autowired org.springframework.security.web.authentication.AuthenticationSuccessHandler thsLoginSuccess;
 PrincipalContext root,proposer;Instant now;List<CapabilityDescriptor> descriptors;ClientRegistration registration;
 AuthorizationAdminService.Actor actor(PrincipalContext p){return new AuthorizationAdminService.Actor(p.subjectId(),p.tenantId(),"HUMAN","fixture:admin",UUID.randomUUID().toString(),p);}
 PrincipalContext person(String subject,String tenant,Set<String> roles,Set<String> scopes){return new PrincipalContext(subject,tenant,PrincipalContext.ActorType.HUMAN,null,"1",ISSUER,"gateway",scopes,new PrincipalContext.IdentityClaims(roles,"1",Set.of(),Instant.now()));}
 @BeforeEach void setup(TestInfo test){
  db.sql("truncate ouf_authorization.role_catalogue,ouf_authorization.permission_proposal,ouf_authorization.superadmin_history,ouf_authorization.superadmin_transfer,ouf_authorization.superadmin_binding,ouf_authorization.admin_audit,ouf_authorization.policy_draft,ouf_authorization.capability_registration,ouf_authorization.authorization_decision_audit,ouf_authorization.active_policy_bundle,ouf_authorization.policy_bundle,ouf_authorization.bootstrap_latch cascade").update();db.sql("insert into ouf_authorization.bootstrap_latch(singleton_key,completed) values(true,false)").update();
  now=Instant.now();root=person("admin","tenant-a",Set.of("ente:bootstrap"),Set.of("authorization.bootstrap","authorization.policy.admin"));proposer=person("giovanni","tenant-a",Set.of(),Set.of(PermissionProposalService.READ,PermissionProposalService.PROPOSE,PermissionProposalService.STATUS));
  descriptors=List.of(AuthorizationCapabilities.POLICY_ADMIN,new CapabilityDescriptor(PermissionProposalService.READ,"READ",PermissionProposalService.READ,Set.of(PrincipalContext.ActorType.HUMAN)),new CapabilityDescriptor(PermissionProposalService.PROPOSE,"COMMAND",PermissionProposalService.PROPOSE,Set.of(PrincipalContext.ActorType.HUMAN)),new CapabilityDescriptor(PermissionProposalService.STATUS,"READ",PermissionProposalService.STATUS,Set.of(PrincipalContext.ActorType.HUMAN)),new CapabilityDescriptor("ouf.system.status","READ","operations.status.read",Set.of(PrincipalContext.ActorType.HUMAN)));
  if(test.getTags().contains("installation")){
   descriptors=List.of(AuthorizationCapabilities.POLICY_ADMIN,descriptors.getLast());
   proposer=person("giovanni","tenant-a",Set.of(),Set.of());
  }
  for(var c:descriptors)admin.register("authorization",c,actor(root));
  var grants=new ArrayList<Grant>();for(String cap:proposer.scopes())grants.add(new Grant(cap,cap,"tenant-a","giovanni",null,null,now.minusSeconds(60),now.plusSeconds(3600)));
  var d=admin.create(new PolicyBundle("permissions",1,now,descriptors,grants),actor(root));admin.publish(d.id(),0,actor(root));
  registration=registrations.findByRegistrationId("ouf-ths");
  when(clients.loadAuthorizedClient(eq("ouf-ths"),anyString())).thenReturn(new OAuth2AuthorizedClient(registration,"admin",new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,"human-session-only",now,now.plusSeconds(300))));
  when(decoder.decode("human-session-only")).thenReturn(Jwt.withTokenValue("human-session-only").header("alg","RS256").issuer(ISSUER).subject("admin").audience(List.of("gateway")).issuedAt(now).expiresAt(now.plusSeconds(300)).claim("tenant_id","tenant-a").claim("ouf_actor_type","HUMAN").claim("acr","1").claim("scope","authorization.policy.admin").claim("externalRoleRefs",List.of("ente:bootstrap")).build());
 }
 PermissionProposalService.Change change(){return new PermissionProposalService.Change("UPSERT","status-grant",new Grant("status-grant","ouf.system.status","tenant-a","giovanni",null,null,now.minusSeconds(5),now.plusSeconds(3600)),"Concedere lettura stato");}
 @Test void grantUntilRevokedIsPublishedAndRevokedFromTheSameReviewPage(){
  var grant=new Grant("status-grant","ouf.system.status","tenant-a","giovanni",null,null,
      now.minus(java.time.Duration.ofDays(366)),it.comune.trieste.ouf.authorization.PermissionValidity.UNTIL_REVOKED);
  var change=new PermissionProposalService.Change("UPSERT",grant.grantId(),grant,"Concedere lettura stato");
  var proposal=proposals.propose(proposer,change,"permanent");
  var card=proposals.card(root,proposal.proposalId());
  assertThat(card.after()).isEqualTo(grant);
  proposals.decide(root,card.proposalId(),0,new PermissionProposalService.Confirmation(card.proposedHash()),true);
  var page=proposals.permissions(root,null,null);
  assertThat(page.rows()).extracting(row->row.grant()).contains(grant);
  assertThatThrownBy(()->proposals.permissions(proposer,null,null)).hasMessage("AUTH_ADMIN_REQUIRED");
  var request=new PermissionProposalService.RevocationRequest(page.policyRef(),grant.grantId(),"Fine incarico",UUID.randomUUID());
  var revoke=proposals.proposeRevocation(root,request);
  assertThat(proposals.proposeRevocation(root,request).proposalId()).isEqualTo(revoke.proposalId());
  assertThat(proposals.permissions(root,null,null).policyRef()).isEqualTo(page.policyRef());
  var review=proposals.card(root,revoke.proposalId());
  assertThat(review.before()).isEqualTo(grant);
  assertThat(review.after()).isNull();
  proposals.decide(root,review.proposalId(),0,new PermissionProposalService.Confirmation(review.proposedHash()),true);
  assertThat(proposals.permissions(root,null,null).rows()).extracting(row->row.grant()).doesNotContain(grant);
  assertThatThrownBy(()->proposals.proposeRevocation(root,request)).hasMessage("AUTH_ACTIVE_CHANGED_NEW_PROPOSAL_REQUIRED");
 }

 @Test void renewalRejectsAdditionalArgumentsBeforeBinding()throws Exception{
  var args=json.createObjectNode().put("operation","RENEW_EXPIRY").put("until",now.plusSeconds(86400).toString());
  for(String field:List.of("subjectId","roleCatalogue","grant","capabilityRevisions","resourceId","constraints","reason","from")){
   var body=json.writeValueAsBytes(Map.of("Arguments",args.deepCopy().putNull(field)));
   http.perform(post(API+"propose").header("X-OUF-Authorization-Receipt",
       receipt("propose",PermissionProposalService.PROPOSE,body,now.plusSeconds(30).getEpochSecond()))
       .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
  }
  var body=json.writeValueAsBytes(Map.of("Arguments",args));
  http.perform(post(API+"propose").header("X-OUF-Authorization-Receipt",
      receipt("propose",PermissionProposalService.PROPOSE,body,now.plusSeconds(30).getEpochSecond()))
      .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk());
 }
 @Test void renewalKeepsExpiredGrantsAndListsRemovedGrants(){
  var active=registry.load("permissions",1);
  var expired=new Grant("expired","ouf.system.status","tenant-a","giovanni",null,null,now.minusSeconds(120),now.minusSeconds(60));
  var grants=new ArrayList<>(active.grants());
  grants.add(expired);
  grants.add(change().grant());
  var draft=admin.create(new PolicyBundle("permissions",2,now,descriptors,grants),actor(root));
  admin.publish(draft.id(),0,actor(root));
  var revoke=new PermissionProposalService.Change("REVOKE","status-grant",null,"Rimuovere la lettura");
  var removal=proposals.propose(proposer,revoke,"remove").proposalId();
  proposals.decide(root,removal,0,new PermissionProposalService.Confirmation(proposals.card(root,removal).proposedHash()),true);
  var request=new PermissionProposalService.Change("RENEW_EXPIRY",null,null,null,null,Map.of(),now.plusSeconds(86400));
  var id=proposals.propose(proposer,request,"after-removal").proposalId();
  var card=proposals.card(root,id);
  assertThat(card.renewal().excluded()).contains("status-grant (revocato)").anyMatch(s->s.contains("scaduto"));
  proposals.decide(root,id,0,new PermissionProposalService.Confirmation(card.proposedHash()),true);
  assertThat(registry.load("permissions",4).grants()).contains(expired).noneMatch(g->g.grantId().equals("status-grant"));
 }
 @Test void renewalIsDateOnlyAtomicAndReplayable(){
  var until=now.plusSeconds(864000);
  var request=new PermissionProposalService.Change("RENEW_EXPIRY",null,null,null,null,Map.of(),until);
  for(var invalid:List.of(
      new PermissionProposalService.Change("RENEW_EXPIRY","status-grant",change().grant(),null,null,Map.of(),until),
      new PermissionProposalService.Change("RENEW_EXPIRY",null,null,null,null,Map.of(SEARCH,2L),until),
      new PermissionProposalService.Change("RENEW_EXPIRY",null,null,null,null,Map.of(),now.plusSeconds(60)),
      new PermissionProposalService.Change("RENEW_EXPIRY",null,null,null,null,Map.of(),now.plusSeconds(401*86400L))))
   assertThatIllegalArgumentException().isThrownBy(()->proposals.propose(proposer,invalid,"bad-renew"));
  var first=proposals.propose(proposer,request,"renew");
  assertThat(proposals.propose(proposer,request,"renew")).isEqualTo(first);
  var other=proposals.propose(proposer,request,"other");
  var card=proposals.card(root,first.proposalId());
  assertThat(card.renewal().count()).isEqualTo(3);
  var confirmation=new PermissionProposalService.Confirmation(card.proposedHash());
  var result=proposals.decide(root,first.proposalId(),0,confirmation,true);
  assertThat(proposals.decide(root,first.proposalId(),0,confirmation,true)).isEqualTo(result);
  var stale=new PermissionProposalService.Confirmation(proposals.card(root,other.proposalId()).proposedHash());
  assertThatThrownBy(()->proposals.decide(root,other.proposalId(),0,stale,true))
      .isInstanceOf(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class);
  assertThat(proposals.expiry(proposer).level()).isEqualTo(14);
  assertThat(registry.load("permissions",2).grants()).allMatch(g->g.validUntil().equals(until));
 }
 @Test void capabilityViewEnumeratesTheActiveHumanDescriptorSet()throws Exception{
  var envelope=json.createObjectNode();
  envelope.put("GatewayBindingRef","capability://"+PermissionProposalService.READ);
  envelope.put("CapabilityID",PermissionProposalService.READ).put("Owner","authorization").put("OperationClass","READ");
  envelope.putObject("Arguments").put("view","CAPABILITIES");
  envelope.putObject("Identity").put("PrincipalID",proposer.subjectId()).put("TenantID",proposer.tenantId())
      .put("ActorType","HUMAN").put("AuthenticationContextRef","1").put("ServicePrincipalID","fixture-client");
  envelope.put("AuthorizationDecisionRef","decision-read").put("CorrelationID","read-catalogue")
      .put("IdempotencyKey","tool-attempt").put("AttemptID",UUID.randomUUID().toString())
      .put("RequestHash","a".repeat(64)).put("MaxResultBytes",1048576);
  byte[] body=json.writeValueAsBytes(envelope);
  http.perform(post(API+"read").header("X-OUF-Authorization-Receipt",receipt("read",PermissionProposalService.READ,body,now.plusSeconds(30).getEpochSecond()))
      .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk())
      .andExpect(jsonPath("$.length()").value(descriptors.size()))
      .andExpect(jsonPath("$[0].capabilityId").value("authorization.permissions.propose"));
  assertThat(proposals.humanCapabilities(proposer)).extracting(CapabilityDescriptor::capabilityId)
      .containsExactlyElementsOf(descriptors.stream().map(CapabilityDescriptor::capabilityId).sorted().toList());
 }
 String receipt(String mode,String cap,byte[] body,long expiry)throws Exception{
  var map=new LinkedHashMap<String,Object>();map.put("v",1);map.put("purpose","authorization-proposal-owner");map.put("method","POST");map.put("path",API+mode);map.put("bodyHash",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)));map.put("capability",cap);map.put("iat",now.getEpochSecond());map.put("exp",expiry);map.put("issuer",ISSUER);map.put("audience","gateway");map.put("workload","ouf-mcp-server");map.put("subject","giovanni");map.put("tenant","tenant-a");map.put("acr","1");map.put("roles","");map.put("scope",String.join(" ",proposer.scopes()));map.put("idempotencyKey","tool-attempt");
  String payload=Base64.getUrlEncoder().withoutPadding().encodeToString(json.writeValueAsBytes(map));Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(KEY.getBytes(StandardCharsets.US_ASCII),"HmacSHA256"));return payload+"."+Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(("ouf-authorization-owner-v1."+payload).getBytes(StandardCharsets.US_ASCII)));
 }
 private void expiredClient(){
  var access=new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,"fixture-expired",now.minusSeconds(300),now.minusSeconds(120));
  var refresh=new OAuth2RefreshToken("fixture-refresh",now.minusSeconds(300));
  when(clients.loadAuthorizedClient(eq("ouf-ths"),anyString())).thenReturn(new OAuth2AuthorizedClient(registration,"admin",access,refresh));
 }
 @Test void expiredAccessIsRenewedPersistedAndValidatedBeforeServingThePage()throws Exception{
  expiredClient();
  when(refreshClient.getTokenResponse(any())).thenReturn(OAuth2AccessTokenResponse.withToken("human-session-only")
      .tokenType(OAuth2AccessToken.TokenType.BEARER).expiresIn(300).refreshToken("fixture-rotated").build());
  http.perform(get("/trusted-human/authorization/").with(oauth2Login().clientRegistration(registration)).accept(MediaType.TEXT_HTML))
      .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
      .andExpect(result->assertThat(result.getResponse().getContentAsString()).doesNotContain("human-session-only","fixture-refresh","fixture-rotated"));
  verify(decoder).decode("human-session-only");verify(decoder,never()).decode("fixture-expired");
  verify(clients).saveAuthorizedClient(argThat(c->c.getAccessToken().getTokenValue().equals("human-session-only")
      && c.getRefreshToken().getTokenValue().equals("fixture-rotated")),any());
 }
 @Test void failedRefreshShowsNoticesBeforeReturningToTheRequestedChallenge()throws Exception{
  OAuth2AuthorizedClient active=clients.loadAuthorizedClient("ouf-ths","admin");
  expiredClient();
  when(refreshClient.getTokenResponse(any())).thenThrow(new OAuth2AuthorizationException(new OAuth2Error("invalid_grant")));
  String page="/trusted-human/semantic/?challenge="+UUID.randomUUID();
  var request=http.perform(get(page).with(oauth2Login().clientRegistration(registration)).accept(MediaType.TEXT_HTML))
      .andExpect(redirectedUrl("/oauth2/authorization/ouf-ths")).andReturn().getRequest();
  var session=(org.springframework.mock.web.MockHttpSession)request.getSession(false);
  http.perform(get("/trusted-human/semantic/review.js").session(session))
      .andExpect(status().isUnauthorized());
  var afterLogin=new org.springframework.mock.web.MockHttpServletResponse();
  thsLoginSuccess.onAuthenticationSuccess(request,afterLogin,null);
  String noticesPage="/trusted-human/onboarding/source-api/notices";
  assertThat(afterLogin.getRedirectedUrl()).isEqualTo(noticesPage);
  when(clients.loadAuthorizedClient(eq("ouf-ths"),anyString())).thenReturn(active);
  http.perform(get(noticesPage).session(session).with(oauth2Login().clientRegistration(registration)))
      .andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.containsString("href=\""+page+"\"")));
  http.perform(get(noticesPage).session(session).with(oauth2Login().clientRegistration(registration)))
      .andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(page))));
  verify(decoder,never()).decode("fixture-expired");
 }
 @Test void expiredSessionOnApiReadOrWriteIsJsonEvenWithStaleCsrf()throws Exception{
  expiredClient();
  when(refreshClient.getTokenResponse(any())).thenThrow(new OAuth2AuthorizationException(new OAuth2Error("invalid_grant")));
  String api="/trusted-human/semantic/api/"+UUID.randomUUID();
  http.perform(get(api).with(oauth2Login().clientRegistration(registration)).accept(MediaType.TEXT_HTML))
      .andExpect(status().isUnauthorized()).andExpect(content().json("{\"code\":\"THS_SESSION_EXPIRED\"}"));
  http.perform(post(api+"/decision").header("X-CSRF-TOKEN","stale").accept(MediaType.TEXT_HTML))
      .andExpect(status().isUnauthorized()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
      .andExpect(content().json("{\"code\":\"THS_SESSION_EXPIRED\"}"));
 }
 @Test void authenticatedNonHumanSeesItalianDenialWithoutAnotherLogin()throws Exception{
  when(decoder.decode("human-session-only")).thenReturn(Jwt.withTokenValue("human-session-only")
      .header("alg","RS256").issuer(ISSUER).subject("fixture-service").audience(List.of("gateway"))
      .claim("tenant_id","tenant-a").claim("ouf_actor_type","SERVICE").claim("client_id","fixture-service").claim("acr","1").build());
  http.perform(get("/trusted-human/authorization/").with(oauth2Login().clientRegistration(registration)).accept(MediaType.TEXT_HTML))
      .andExpect(status().isForbidden()).andExpect(header().doesNotExist("Location"))
      .andExpect(result -> assertThat(result.getResponse().getContentAsString()).contains("Accesso negato","403")
          .doesNotContain("human-session-only","fixture-service","Whitelabel"));
 }
 @Test void workflowHumanActionsRequireSessionCsrfBeforeReachingAnOwner()throws Exception{
  for(String flow:List.of("onboarding","semantic"))
   http.perform(post("/trusted-human/"+flow+"/api/"+UUID.randomUUID()+"/confirm")
       .with(oauth2Login().clientRegistration(registration)).contentType(MediaType.APPLICATION_JSON).content("{}"))
       .andExpect(status().isForbidden());
 }
 @Test void confidentialThsLoginUsesS256AndKeepsVerifierForTokenExchange()throws Exception{
  assertThat(registration.getClientSecret()).isNotBlank();
  assertThat(registration.getClientAuthenticationMethod()).isEqualTo(ClientAuthenticationMethod.CLIENT_SECRET_BASIC);
  var response=http.perform(get("/oauth2/authorization/ouf-ths")).andExpect(status().is3xxRedirection()).andReturn();
  String location=response.getResponse().getRedirectedUrl();
  var query=org.springframework.web.util.UriComponentsBuilder.fromUriString(location).build().getQueryParams();
  assertThat(query.getFirst("code_challenge_method")).isEqualTo("S256");
  assertThat(query.getFirst("state")).isNotBlank();
  assertThat(query).doesNotContainKey("code_verifier").doesNotContainKey("client_secret");
  var callback=new org.springframework.mock.web.MockHttpServletRequest();
  callback.setSession(response.getRequest().getSession(false));
  callback.setParameter("state",java.net.URLDecoder.decode(query.getFirst("state"),StandardCharsets.UTF_8));
  var saved=new org.springframework.security.oauth2.client.web.HttpSessionOAuth2AuthorizationRequestRepository().loadAuthorizationRequest(callback);
  assertThat(saved).isNotNull();
  String verifier=saved.getAttribute("code_verifier");
  assertThat(verifier).matches("[A-Za-z0-9._~-]{43,128}");
  String challenge=Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
  assertThat(query.getFirst("code_challenge")).isEqualTo(challenge);
  assertThat(location).doesNotContain(verifier).doesNotContain(registration.getClientSecret());
  var authorizationResponse=org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationResponse.success("fixture-code")
    .redirectUri(saved.getRedirectUri()).state(saved.getState()).build();
  var exchange=new org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationExchange(saved,authorizationResponse);
  var grant=new org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest(registration,exchange);
  var form=new org.springframework.security.oauth2.client.endpoint.DefaultOAuth2TokenRequestParametersConverter<org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest>().convert(grant);
  assertThat(form).isNotNull();
  assertThat(form.get("code_verifier")).isEqualTo(List.of(verifier));
  var second=http.perform(get("/oauth2/authorization/ouf-ths")).andExpect(status().is3xxRedirection()).andReturn();
  var nextQuery=org.springframework.web.util.UriComponentsBuilder.fromUriString(second.getResponse().getRedirectedUrl()).build().getQueryParams();
  assertThat(nextQuery.getFirst("code_challenge")).isNotEqualTo(challenge);
 }
 @Test void delegatedHttpProposalThenSessionThsConfirmationPublishesExactlyOnce()throws Exception{
  byte[] body=json.writeValueAsBytes(Map.of("Arguments",change()));String proof=receipt("propose",PermissionProposalService.PROPOSE,body,now.plusSeconds(30).getEpochSecond());
  var response=http.perform(post(API+"propose").header("X-OUF-Authorization-Receipt",proof).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn();
  var result=json.readTree(response.getResponse().getContentAsString());UUID id=UUID.fromString(result.get("proposalId").asText());assertThat(registry.active().orElseThrow().version()).isEqualTo(1);
  http.perform(get(THS+id).with(oauth2Login().clientRegistration(registration))).andExpect(status().isOk()).andExpect(jsonPath("$.card.after.subjectId").value("giovanni")).andExpect(jsonPath("$.csrfToken").isNotEmpty());
  var card=proposals.card(root,id);var confirm=json.writeValueAsString(new PermissionProposalService.Confirmation(card.proposedHash()));
  http.perform(post(THS+id+"/confirm").with(oauth2Login().clientRegistration(registration)).header("If-Match","\"0\"").contentType(MediaType.APPLICATION_JSON).content(confirm)).andExpect(status().isForbidden());
  http.perform(post(THS+id+"/confirm").with(oauth2Login().clientRegistration(registration)).with(csrf()).header("If-Match","\"0\"").contentType(MediaType.APPLICATION_JSON).content(confirm)).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("PUBLISHED"));
  assertThat(registry.active().orElseThrow().version()).isEqualTo(2);assertThat(registry.load("permissions",2).grants()).anyMatch(g->g.grantId().equals("status-grant"));
  http.perform(post(THS+id+"/confirm").with(oauth2Login().clientRegistration(registration)).with(csrf()).header("If-Match","\"0\"").contentType(MediaType.APPLICATION_JSON).content(confirm)).andExpect(status().isPreconditionFailed());
  assertThat(proposals.status(proposer,id).finalPolicyRef()).isEqualTo("permissions:2");
 }
 @Test void receiptCannotBeForgedMovedOrReusedWithDifferentArguments()throws Exception{
  byte[] body=json.writeValueAsBytes(Map.of("Arguments",change()));var proof=receipt("propose",PermissionProposalService.PROPOSE,body,now.plusSeconds(30).getEpochSecond());
  http.perform(post(API+"propose").contentType(MediaType.APPLICATION_JSON).content(body).header("X-OUF-Gateway-Verified","true")).andExpect(status().isForbidden());
  http.perform(post(API+"propose").header("X-OUF-Authorization-Receipt",proof).contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
  http.perform(post(API+"read").header("X-OUF-Authorization-Receipt",proof).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
  http.perform(post(API+"propose").header("X-OUF-Authorization-Receipt",receipt("propose",PermissionProposalService.PROPOSE,body,now.minusSeconds(1).getEpochSecond())).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
  http.perform(post(API+"confirm").header("X-OUF-Authorization-Receipt",proof).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isNotFound());
  http.perform(post(THS+UUID.randomUUID()+"/confirm").with(csrf()).header("X-OUF-Authorization-Receipt",proof).contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("THS_SESSION_EXPIRED"));
  assertThat(registry.active().orElseThrow().version()).isEqualTo(1);
 }
 @Test void idempotencyHashAndActivePinProtectTheProposal(){
  var r=proposals.propose(proposer,change(),"same");assertThat(proposals.propose(proposer,change(),"same").proposalId()).isEqualTo(r.proposalId());
  assertThatThrownBy(()->proposals.propose(proposer,new PermissionProposalService.Change("REVOKE",PermissionProposalService.READ,null,"different"),"same")).hasMessage("AUTH_IDEMPOTENCY_CONFLICT");
  var c=proposals.card(root,r.proposalId());assertThatThrownBy(()->proposals.decide(root,r.proposalId(),0,new PermissionProposalService.Confirmation("wrong"),true)).hasMessage("AUTH_PROPOSAL_HASH_MISMATCH");
  var active=registry.load("permissions",1);registry.publishAndActivate(new PolicyBundle("permissions",2,now,active.capabilities(),active.grants()),"fixture");
  assertThatThrownBy(()->proposals.decide(root,r.proposalId(),0,new PermissionProposalService.Confirmation(c.proposedHash()),true)).hasMessage("AUTH_ACTIVE_CHANGED_NEW_PROPOSAL_REQUIRED");
  assertThat(proposals.decide(root,r.proposalId(),0,new PermissionProposalService.Confirmation(c.proposedHash()),false).state()).isEqualTo("REJECTED");
 }
 @Test void tenantAndAdminChecksRemainIndependentOfProposeGrant(){
  var r=proposals.propose(proposer,change(),"tenant");
  assertThatThrownBy(()->proposals.card(proposer,r.proposalId())).hasMessage("AUTH_ADMIN_REQUIRED");
  assertThatThrownBy(()->proposals.access(person("giovanni","tenant-b",Set.of(),proposer.scopes()),"giovanni",null,10,null,null)).hasMessage("AUTH_PROPOSAL_DENIED");
  var bad=change().grant();var foreign=new Grant(bad.grantId(),bad.capabilityId(),"tenant-b",bad.subjectId(),null,null,bad.validFrom(),bad.validUntil());
  assertThatThrownBy(()->proposals.propose(proposer,new PermissionProposalService.Change("UPSERT",bad.grantId(),foreign,"foreign"),"foreign")).hasMessage("AUTH_PROPOSAL_GRANT_INVALID");
  assertThatThrownBy(()->db.sql("delete from ouf_authorization.permission_proposal").update()).hasStackTraceContaining("append-only");
 }
 @Test void rollbackAndConcurrentConfirmationNeverPartiallyPublish()throws Exception{
  var r=proposals.propose(proposer,change(),"concurrency");var c=proposals.card(root,r.proposalId());var confirmation=new PermissionProposalService.Confirmation(c.proposedHash());
  new TransactionTemplate(transactions).executeWithoutResult(tx->{proposals.decide(root,r.proposalId(),0,confirmation,true);tx.setRollbackOnly();});
  assertThat(registry.active().orElseThrow().version()).isEqualTo(1);assertThat(proposals.status(proposer,r.proposalId()).state()).isEqualTo("PENDING");
  var start=new java.util.concurrent.CountDownLatch(1);try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)){
   var futures=new ArrayList<java.util.concurrent.Future<Boolean>>();for(int i=0;i<2;i++)futures.add(pool.submit(()->{start.await();try{proposals.decide(root,r.proposalId(),0,confirmation,true);return true;}catch(it.comune.trieste.ouf.onboarding.domain.DomainFailure e){return false;}}));start.countDown();int wins=0;for(var f:futures)if(f.get(10,java.util.concurrent.TimeUnit.SECONDS))wins++;assertThat(wins).isEqualTo(1);
  }
  assertThat(registry.active().orElseThrow().version()).isEqualTo(2);
 }
 @Test void revokedAdministratorCannotConfirm() {
  var r=proposals.propose(proposer,change(),"revocation");var c=proposals.card(root,r.proposalId());
  var former=person("admin","tenant-a",Set.of(),Set.of("authorization.policy.admin"));
  assertThatThrownBy(()->proposals.decide(former,r.proposalId(),0,new PermissionProposalService.Confirmation(c.proposedHash()),true)).hasMessage("AUTH_ADMIN_REQUIRED");
 }
 @Test void gatewayLuaReceiptIsAcceptedByJvmOwner() throws Exception {
  String repo=System.getenv("OUF_GATEWAY_PAIRWISE_ROOT");
  org.junit.jupiter.api.Assumptions.assumeTrue(repo!=null,"Gateway pairwise fixture runs in CI");
  var builder=new ProcessBuilder("python3",repo+"/tests/permission_receipt_fixture.py");builder.environment().put("PYTHONPATH",repo);builder.redirectError(ProcessBuilder.Redirect.INHERIT);
  var process=builder.start();try(var input=process.getOutputStream()){input.write(json.writeValueAsBytes(Map.of("issuer",ISSUER,"change",change())));}
  var output=process.getInputStream().readAllBytes();assertThat(process.waitFor()).isZero();var fixture=json.readTree(output);
  http.perform(post(API+"propose").header("X-OUF-Authorization-Receipt",fixture.get("receipt").asText()).contentType(MediaType.APPLICATION_JSON).content(fixture.get("body").asText())).andExpect(status().isOk()).andExpect(jsonPath("$.approvalPath").value(org.hamcrest.Matchers.startsWith("https://ouf.test/trusted-human/authorization/")));
  assertThat(registry.active().orElseThrow().version()).isEqualTo(1);
 }
 @Test void expiredProposalCannotPublish() {
  var original=proposals.propose(proposer,change(),"expiry");UUID expired=UUID.randomUUID();
  db.sql("insert into ouf_authorization.permission_proposal select (jsonb_populate_record(null::ouf_authorization.permission_proposal,to_jsonb(p)||jsonb_build_object('proposal_id',cast(:id as text),'idempotency_key','expired-copy','expires_at',clock_timestamp()-interval '1 second'))).* from ouf_authorization.permission_proposal p where proposal_id=:old").param("id",expired).param("old",original.proposalId()).update();
  var card=proposals.card(root,expired);assertThat(card.state()).isEqualTo("EXPIRED");
  assertThatThrownBy(()->proposals.decide(root,expired,0,new PermissionProposalService.Confirmation(card.proposedHash()),true)).hasMessage("AUTH_PROPOSAL_EXPIRED");assertThat(registry.active().orElseThrow().version()).isEqualTo(1);
 }


 OufRoleCatalogue.Snapshot catalogue(boolean assigned){
  var role=new OufRoleCatalogue.Role("operator","Operatore",List.of(new OufRoleCatalogue.Permission("ouf.system.status",null)));
  return new OufRoleCatalogue.Snapshot(ISSUER,List.of(role),assigned?List.of(new OufRoleCatalogue.Assignment("giovanni","operator","giovanni",null,now.minusSeconds(5),now.plusSeconds(3600)),new OufRoleCatalogue.Assignment("it-staff","operator",null,"ente:it",now.minusSeconds(5),now.plusSeconds(3600))):List.of());
 }
 PermissionProposalService.Change adminRole(List<String> ids){
  var permissions=ids.stream().map(id->new OufRoleCatalogue.Permission(id,null)).toList();
  var role=new OufRoleCatalogue.Role("admin","Amministratore",permissions);
  var assignment=new OufRoleCatalogue.Assignment("admin-person","admin","giovanni",null,now.minusSeconds(5),now.plusSeconds(3600));
  return new PermissionProposalService.Change("REPLACE_ROLES",null,null,"Aggiornare i permessi del ruolo admin",
      new OufRoleCatalogue.Snapshot(ISSUER,List.of(role),List.of(assignment)));
 }
 PermissionProposalService.Change discoveryRole(){
  return adminRole(DISCOVERY_DESCRIPTORS.stream().map(CapabilityDescriptor::capabilityId).toList());
 }
 private static final GrantConstraints LABELS_AND_LEVELS=new GrantConstraints("ALLOW",null,null,null,Map.of(),
     Set.of("ANONYMOUS","OPEN","PERSONAL","RESTRICTED","SENSITIVE"),
     Set.of("PUBLIC_OPERATIONAL","RESTRICTED_OPERATIONAL","SECURITY_SENSITIVE","TENANT_OPERATIONAL"),null,Set.of(),null);

 private PermissionProposalService.Change semanticRole(List<OufRoleCatalogue.Permission> permissions){
  var role=new OufRoleCatalogue.Role("admin","Amministratore",permissions);
  var assignment=new OufRoleCatalogue.Assignment("reader","admin",proposer.subjectId(),null,
      now.minusSeconds(5),now.plusSeconds(3600));
  return new PermissionProposalService.Change("REPLACE_ROLES",null,null,"Aggiornare i permessi di ricerca",
      new OufRoleCatalogue.Snapshot(ISSUER,List.of(role),List.of(assignment)));
 }

 private org.springframework.test.web.servlet.ResultActions delegatedPost(String path,String capability,Object arguments)throws Exception{
  byte[] body=json.writeValueAsBytes(Map.of("Arguments",arguments));
  return http.perform(post(API+path).contentType(MediaType.APPLICATION_JSON).content(body)
      .header("X-OUF-Authorization-Receipt",receipt(path,capability,body,now.plusSeconds(30).getEpochSecond())));
 }

 @Test void batchConstraintsRejectBothFieldsBeforeWritingAndTheSameKeyCanBeCorrected()throws Exception{
  release.run(null);
  var invalid=semanticRole(List.of(new OufRoleCatalogue.Permission(BATCH_SEARCH.capabilityId(),LABELS_AND_LEVELS)));
  for(int i=0;i<2;i++){
   var result=delegatedPost("propose",PermissionProposalService.PROPOSE,invalid)
       .andExpect(status().isUnprocessableEntity()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
       .andExpect(jsonPath("$.code").value("AUTH_GRANT_CONSTRAINTS_INAPPLICABLE"))
       .andExpect(jsonPath("$.title").isNotEmpty()).andExpect(jsonPath("$.truncated").value(false)).andReturn();
   var violations=json.readTree(result.getResponse().getContentAsByteArray()).required("violations");
   assertThat(violations.size()).isEqualTo(2);
   for(var violation:violations){
    assertThat(violation.required("role").asText()).isEqualTo("admin");
    assertThat(violation.required("grantId").isNull()).isTrue();
    assertThat(violation.required("capabilityId").asText()).isEqualTo(BATCH_SEARCH.capabilityId());
    assertThat(violation.has("kind")).isFalse();
   }
   assertThat(violations.get(0).required("field").asText()).isEqualTo("allowedDataLabels");
   assertThat(violations.get(0).required("missingResourceAttribute").asText()).isEqualTo("dataAccessLabel");
   assertThat(violations.get(1).required("field").asText()).isEqualTo("allowedDetailLevels");
   assertThat(violations.get(1).required("missingResourceAttribute").asText()).isEqualTo("detailLevel");
  }
  assertThat(db.sql("select count(*) from ouf_authorization.permission_proposal").query(Long.class).single()).isZero();
  var corrected=semanticRole(List.of(new OufRoleCatalogue.Permission(BATCH_SEARCH.capabilityId(),null)));
  delegatedPost("propose",PermissionProposalService.PROPOSE,corrected).andExpect(status().isOk())
      .andExpect(jsonPath("$.constraintWarnings.length()").value(0));
  assertThat(registry.active().orElseThrow().version()).isEqualTo(1);
 }

 @Test void unchangedRoleConstraintIsVisibleOnReceiptReplayStatusAndThsCard()throws Exception{
  release.run(null);
  var legacy=new OufRoleCatalogue.Permission(SEARCH,LABELS_AND_LEVELS);
  var base=semanticRole(List.of(legacy)).roleCatalogue();
  // Import a role catalogue and its compiled grants as published by an earlier release.
  var caps=new ArrayList<>(descriptors);
  caps.add(new CapabilityDescriptor(SEARCH,"READ",SEARCH,Set.of(PrincipalContext.ActorType.HUMAN)));
  db.sql("insert into ouf_authorization.role_catalogue(tenant_id,payload,policy_ref,changed_by) values(:t,cast(:p as jsonb),'permissions:2','fixture')")
      .param("t",proposer.tenantId()).param("p",json.writeValueAsString(base)).update();
  var grants=new ArrayList<>(registry.load("permissions",1).grants());
  grants.addAll(OufRoleCatalogue.compile(base,proposer.tenantId(),ISSUER,caps));
  var draft=admin.create(new PolicyBundle("permissions",2,now,caps,grants),actor(root));
  admin.publish(draft.id(),draft.revision(),actor(root));
  var invalid=semanticRole(List.of(legacy,new OufRoleCatalogue.Permission(BATCH_SEARCH.capabilityId(),LABELS_AND_LEVELS)));
  delegatedPost("propose",PermissionProposalService.PROPOSE,invalid).andExpect(status().isUnprocessableEntity())
      .andExpect(jsonPath("$.violations.length()").value(2))
      .andExpect(jsonPath("$.violations[0].capabilityId").value(BATCH_SEARCH.capabilityId()))
      .andExpect(jsonPath("$.violations[1].capabilityId").value(BATCH_SEARCH.capabilityId()));
  var proposed=semanticRole(List.of(legacy,new OufRoleCatalogue.Permission(BATCH_SEARCH.capabilityId(),null)));
  var response=delegatedPost("propose",PermissionProposalService.PROPOSE,proposed).andExpect(status().isOk()).andReturn();
  var receipt=json.readTree(response.getResponse().getContentAsByteArray());
  var warnings=receipt.required("constraintWarnings");
  assertThat(warnings.size()).isEqualTo(2);
  for(var warning:warnings){
   assertThat(warning.required("kind").asText()).isEqualTo("INERT_UNCHANGED");
   assertThat(warning.required("capabilityId").asText()).isEqualTo(SEARCH);
   assertThat(warning.required("role").asText()).isEqualTo("admin");
  }
  String id=receipt.required("proposalId").asText();
  var replay=delegatedPost("propose",PermissionProposalService.PROPOSE,proposed).andExpect(status().isOk()).andReturn();
  assertThat(json.readTree(replay.getResponse().getContentAsByteArray())).isEqualTo(receipt);
  var status=delegatedPost("status",PermissionProposalService.STATUS,Map.of("proposalId",id)).andExpect(status().isOk()).andReturn();
  assertThat(json.readTree(status.getResponse().getContentAsByteArray()).required("constraintWarnings")).isEqualTo(warnings);
  var card=http.perform(get(THS+id).with(oauth2Login().clientRegistration(registration))).andExpect(status().isOk()).andReturn();
  assertThat(json.readTree(card.getResponse().getContentAsByteArray()).required("card").required("constraintWarnings")).isEqualTo(warnings);
  assertThat(registry.active().orElseThrow().version()).isEqualTo(2);
 }

 private PermissionProposalService.Change constrainedGrant(String capability){
  var grant=new Grant("direct",capability,proposer.tenantId(),proposer.subjectId(),null,null,
      now.minusSeconds(1),now.plusSeconds(3600),LABELS_AND_LEVELS);
  return new PermissionProposalService.Change("UPSERT",grant.grantId(),grant,"Aggiornare i vincoli");
 }

 @Test void pendingGrantFromEarlierReleaseCanBeRejectedButCannotPublishAnInertConstraint()throws Exception{
  var change=constrainedGrant(PermissionProposalService.READ);
  var active=registry.load("permissions",1);
  var grants=new ArrayList<>(active.grants());
  grants.add(change.grant());
  var candidate=new PolicyBundle("permissions",2,now,active.capabilities(),grants);
  var hash=new CanonicalHash(json);
  var id=UUID.randomUUID();
  db.sql("""
      insert into ouf_authorization.permission_proposal(proposal_id,tenant_id,proposed_by,idempotency_key,
        request_hash,base_active_ref,base_hash,proposed_hash,proposed_policy,change_payload,expires_at)
      values(:id,:tenant,:subject,'legacy',:request,'permissions:1',:base,:hash,
        cast(:policy as jsonb),cast(:change as jsonb),clock_timestamp()+interval '15 minutes')
      """).param("id",id).param("tenant",proposer.tenantId()).param("subject",proposer.subjectId())
      .param("request",hash.of(change)).param("base",hash.of(active)).param("hash",hash.of(candidate))
      .param("policy",json.writeValueAsString(candidate)).param("change",json.writeValueAsString(change)).update();
  var card=proposals.card(root,id);
  assertThat(card.constraintViolations()).hasSize(2);
  var confirmation=new PermissionProposalService.Confirmation(card.proposedHash());
  assertThatThrownBy(()->proposals.decide(root,id,0,confirmation,true)).hasMessageContaining("Correggere i vincoli");
  assertThat(proposals.decide(root,id,0,confirmation,false).state()).isEqualTo("REJECTED");
  assertThat(registry.active().orElseThrow().version()).isEqualTo(1);
 }

 @Test void directGrantRejectsKnownMissingAttributesAndWarnsForUndeclaredCapability()throws Exception{
  delegatedPost("propose",PermissionProposalService.PROPOSE,constrainedGrant(PermissionProposalService.READ))
      .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("AUTH_GRANT_CONSTRAINTS_INAPPLICABLE"))
      .andExpect(jsonPath("$.violations[0].grantId").value("direct")).andExpect(jsonPath("$.violations[0].role").isEmpty());
  delegatedPost("propose",PermissionProposalService.PROPOSE,constrainedGrant("ouf.system.status")).andExpect(status().isOk())
      .andExpect(jsonPath("$.constraintWarnings.length()").value(2))
      .andExpect(jsonPath("$.constraintWarnings[0].grantId").value("direct"))
      .andExpect(jsonPath("$.constraintWarnings[0].kind").value("UNVERIFIABLE"));
 }

 @Test void releaseRegistersOnlyNewDescriptorsAndSecondStartupIsReadOnly()throws Exception{
  for(String manifest:List.of("chatbot-source-review-capabilities.json","r4a-semantic-human-capabilities.json")){
   try(var input=new org.springframework.core.io.ClassPathResource("catalogue/"+manifest).getInputStream()){
    for(var entry:json.readTree(input)){
     var descriptor=json.treeToValue(entry.get("descriptor"),CapabilityDescriptor.class);
      if(!DISCOVERY_DESCRIPTORS.contains(descriptor)&&!BATCH_SEARCH.capabilityId().equals(descriptor.capabilityId())
          &&!"ouf.semantic.reject".equals(descriptor.capabilityId()))
      admin.register(entry.get("ownerRef").asText(),descriptor,actor(root));
    }
   }
  }
  var active=registry.load("permissions",1);
  release.run(null);
  assertThat(db.sql("""
      select capability_id from ouf_authorization.capability_registration
      where registered_by='release:catalogue/r4a-semantic-human-capabilities.json'
        and owner_ref='semantic' and registered_at is not null order by capability_id
      """).query(String.class).list()).containsExactly(DISCOVERY,DISCOVERY+".adopt",DISCOVERY+".candidates",DISCOVERY+".status",
          "ouf.semantic.reject",BATCH_SEARCH.capabilityId());
  var readOnly=new TransactionTemplate(transactions);
  readOnly.setReadOnly(true);
  readOnly.executeWithoutResult(tx->release.run(null));
  assertThat(registry.active().orElseThrow().version()).isEqualTo(1);
  assertThat(registry.load("permissions",1)).isEqualTo(active);
 }
 @Test @Transactional void releaseCollisionPreservesExistingDescriptorAndRollsBackWholeRegistration(){
  var other=new CapabilityDescriptor(DISCOVERY,"READ",DISCOVERY,Set.of(PrincipalContext.ActorType.HUMAN));
  admin.register("semantic",other,actor(root));
  // Roll back the release independently of the pre-existing registration in this test transaction.
  var attempt=new TransactionTemplate(transactions);
  attempt.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
  assertThatThrownBy(()->attempt.executeWithoutResult(tx->release.run(null)))
      .hasMessage("AUTH_RELEASE_CAPABILITY_COLLISION "+DISCOVERY+" revision 1")
      .hasCauseInstanceOf(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class);
  assertThat(db.sql("select descriptor->>'operation' from ouf_authorization.capability_registration where capability_id=:id")
      .param("id",DISCOVERY).query(String.class).single()).isEqualTo("READ");
  assertThat(db.sql("select count(*) from ouf_authorization.capability_registration where registered_by like 'release:%'")
      .query(Long.class).single()).isZero();
 }

 @Test void releaseRegistersHumanIncidentExplain()throws Exception{
  String id="operations.incident.explain";
  release.run(null);

  String descriptor=db.sql("""
      select descriptor::text from ouf_authorization.capability_registration
      where capability_id=:id and owner_ref='ingestion'
        and registered_by='release:catalogue/chatbot-source-review-capabilities.json'
      """).param("id",id).query(String.class).single();
  assertThat(json.readValue(descriptor,CapabilityDescriptor.class))
      .isEqualTo(new CapabilityDescriptor(id,"READ",id,Set.of(PrincipalContext.ActorType.HUMAN)));
 }

 @Test void releaseStartsWithTheHistoricalRelatedSearchRegistration(){
  String id="urban.object.related_search";
  admin.register("udp",new CapabilityDescriptor(id,"SEARCH",id,
      Set.of(PrincipalContext.ActorType.SERVICE,PrincipalContext.ActorType.AI_AGENT)),actor(root));
  var historical=db.sql("""
      select owner_ref,descriptor::text as descriptor,registered_by,registered_at
      from ouf_authorization.capability_registration where capability_id=:id
      """).param("id",id).query();
  var before=historical.listOfRows();
  assertThat(before).hasSize(1);

  release.run(null);

  assertThat(historical.listOfRows()).isEqualTo(before);
  assertThat(db.sql("select revision from ouf_authorization.capability_descriptor_registry where capability_id=:id")
      .param("id",id).query(Long.class).list()).containsExactly(1L);
  assertThat(db.sql("""
      select capability_id from ouf_authorization.capability_registration
      where capability_id='operations.incident.explain' and registered_by like 'release:%'
      """).query(String.class).optional()).contains("operations.incident.explain");
 }

 @Test void registrationIsContiguousImmutableAndIdempotentByRevision(){
  var v1=descriptors.getLast();
  var v2=new CapabilityDescriptor(v1.capabilityId(),v1.operation(),v1.requiredScope(),
      Set.of(PrincipalContext.ActorType.HUMAN,PrincipalContext.ActorType.SERVICE),2L);
  var v3=new CapabilityDescriptor(v2.capabilityId(),v2.operation(),v2.requiredScope(),v2.allowedActors(),3L);
  assertThatThrownBy(()->admin.register("authorization",v3,actor(root))).hasMessage("AUTH_CAPABILITY_REVISION_OUT_OF_SEQUENCE");
  assertThatThrownBy(()->admin.register("other-owner",v2,actor(root))).hasMessage("AUTH_CAPABILITY_OWNER_MISMATCH");
  admin.register("authorization",v2,actor(root));
  String registryRows="""
      select revision, owner_ref, descriptor::text, registered_by, registered_at
      from ouf_authorization.capability_descriptor_registry where capability_id=:id order by revision
      """;
  var before=db.sql(registryRows).param("id",v1.capabilityId()).query().listOfRows();
  admin.register("authorization",v1,actor(root));
  admin.register("authorization",v2,actor(root));
  var conflicting=new CapabilityDescriptor(v2.capabilityId(),v2.operation(),"other.scope",v2.allowedActors(),2L);
  assertThatThrownBy(()->admin.register("authorization",conflicting,actor(root))).hasMessage("AUTH_CAPABILITY_REVISION_COLLISION");
  assertThat(db.sql(registryRows).param("id",v1.capabilityId()).query().listOfRows()).isEqualTo(before);
  assertThat(before).extracting(row->row.get("revision")).containsExactly(1L,2L);
  assertThat(before).extracting(row->row.get("registered_by")).containsOnly(root.subjectId());
  assertThat(db.sql("select count(*) from ouf_authorization.admin_audit where action='REGISTER_CAPABILITY' and target_ref=:target")
      .param("target",v2.capabilityId()+":2").query(Long.class).single()).isEqualTo(1);
  assertThatThrownBy(()->db.sql("""
      insert into ouf_authorization.capability_revision(capability_id,revision,descriptor,registered_by)
      values (:id,4,jsonb_build_object('capabilityId',cast(:id as text),'revision',4),'fixture')
      """).param("id",v1.capabilityId()).update()).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
  assertThatThrownBy(()->db.sql("delete from ouf_authorization.capability_revision where capability_id=:id")
      .param("id",v1.capabilityId()).update()).hasRootCauseInstanceOf(java.sql.SQLException.class)
      .hasMessageContaining("authorization history is append-only");
  admin.register("authorization",v3,actor(root));
  assertThat(registry.load("permissions",1).capabilities()).contains(v1).doesNotContain(v2,v3);
 }

 @Test void bridgeBlocksV2PublicationAndStillReadsAnImportedActiveV2()throws Exception{
  var v1=descriptors.getLast();
  var id=v1.capabilityId();
  var v2=new CapabilityDescriptor(id,v1.operation(),"fixture.v2.scope",v1.allowedActors(),2L);
  admin.register("authorization",v2,actor(root));
  var base=registry.load("permissions",1);
  var revised=base.capabilities().stream().map(c->c.equals(v1)?v2:c).toList();
  var change=change();
  var upsert=new PermissionProposalService.Change(change.operation(),change.grantId(),change.grant(),change.reason(),null,Map.of(id,2L));
  var role=adminRole(List.of(id));
  var replaceRoles=new PermissionProposalService.Change(role.operation(),null,null,role.reason(),role.roleCatalogue(),Map.of(id,2L));
  var code="AUTH_CAPABILITY_REVISION_BRIDGE_BLOCKED";
  for(var selected:List.of(upsert,replaceRoles)){
   delegatedPost("propose",PermissionProposalService.PROPOSE,selected)
       .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(code));
  }
  assertThat(db.sql("select count(*) from ouf_authorization.permission_proposal").query(Long.class).single()).isZero();

  var grants=new ArrayList<>(base.grants());
  grants.add(change.grant());
  var candidate=new PolicyBundle(base.bundleId(),2,now,revised,grants);
  var draft=admin.create(candidate,actor(root));
  assertThatThrownBy(()->admin.publish(draft.id(),draft.revision(),actor(root))).hasMessage(code);
  assertThat(admin.get(draft.id()).state()).isEqualTo("DRAFT");
  assertThatThrownBy(()->registry.publishAndActivate(candidate,"fixture")).hasMessage(code);

  // A proposal can already be pending when the bridge starts.
  var hash=new CanonicalHash(json);
  var pending=UUID.randomUUID();
  var proposedHash=hash.of(candidate);
  db.sql("""
      insert into ouf_authorization.permission_proposal(proposal_id,tenant_id,proposed_by,idempotency_key,
        request_hash,base_active_ref,base_hash,proposed_hash,proposed_policy,change_payload,expires_at)
      values(:id,:tenant,:subject,'fixture-pending',:request,'permissions:1',:base,:hash,
        cast(:policy as jsonb),cast(:change as jsonb),clock_timestamp()+interval '15 minutes')
      """).param("id",pending).param("tenant",proposer.tenantId()).param("subject",proposer.subjectId())
      .param("request",hash.of(upsert)).param("base",hash.of(base)).param("hash",proposedHash)
      .param("policy",json.writeValueAsString(candidate)).param("change",json.writeValueAsString(upsert)).update();
  http.perform(post(THS+pending+"/confirm").with(oauth2Login().clientRegistration(registration)).with(csrf())
      .header("If-Match","\"0\"").contentType(MediaType.APPLICATION_JSON)
      .content(json.writeValueAsBytes(new PermissionProposalService.Confirmation(proposedHash))))
      .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(code));
  assertThat(proposals.status(proposer,pending).state()).isEqualTo("PENDING");
  assertThat(registry.active().orElseThrow().version()).isEqualTo(1);
  assertThat(db.sql("select count(*) from ouf_authorization.policy_bundle").query(Long.class).single()).isEqualTo(1);

  var explicitV1=new PermissionProposalService.Change(change.operation(),change.grantId(),change.grant(),change.reason(),null,Map.of(id,1L));
  var receipt=proposals.propose(proposer,explicitV1,"fixture-v1");
  var card=proposals.card(root,receipt.proposalId());
  assertThat(proposals.decide(root,receipt.proposalId(),receipt.revision(),
      new PermissionProposalService.Confirmation(card.proposedHash()),true).state()).isEqualTo("PUBLISHED");
  var payload=db.sql("select bundle_payload::text from ouf_authorization.policy_bundle where version=2").query(String.class).single();
  assertThat(payload).doesNotContain("\"revision\"");
  assertThat(registry.load(base.bundleId(),2).capabilities()).contains(v1).doesNotContain(v2);

  // Import the bundle of a release that already supports v2 publication.
  var imported=new PolicyBundle(base.bundleId(),3,now,revised,grants);
  db.sql("""
      insert into ouf_authorization.policy_bundle(bundle_id,version,published_at,published_by,content_hash,bundle_payload)
      values('permissions',3,clock_timestamp(),'fixture',:hash,cast(:policy as jsonb))
      """).param("hash",hash.of(imported)).param("policy",json.writeValueAsString(imported)).update();
  assertThatThrownBy(()->registry.activate(base.bundleId(),3)).hasMessage(code);
  assertThat(registry.active().orElseThrow().version()).isEqualTo(2);
  db.sql("update ouf_authorization.active_policy_bundle set version=3 where singleton_key=true").update();
  delegatedPost("read",PermissionProposalService.READ,Map.of("view","CAPABILITIES")).andExpect(status().isOk())
      .andExpect(jsonPath("$[?(@.capabilityId == '"+id+"')].revision",org.hamcrest.Matchers.contains(2)));
  var principal=person(proposer.subjectId(),proposer.tenantId(),Set.of(),Set.of(v2.requiredScope()));
  var resource=new ResourceContext("capability",null,principal.tenantId(),null,Map.of());
  assertThat(registry.authorizeActive(principal,resource,id,"READ",Instant.now()).allowed()).isTrue();
  assertThatThrownBy(()->proposals.propose(proposer,change,"fixture-inherits-v2")).hasMessage(code);
 }

 @Test void proposalRejectsNonIntegerCapabilityRevisionsBeforeCoercion()throws Exception{
  var change=change();
  var arguments=(com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(change);
  var selections=arguments.putObject("capabilityRevisions");
  for(var raw:List.of("2.9","1.0","\"1\"","true","null","0","-1","9223372036854775808")){
   selections.set(change.grant().capabilityId(),json.readTree(raw));
   delegatedPost("propose",PermissionProposalService.PROPOSE,arguments)
       .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("AUTH_CAPABILITY_REVISION_INVALID"));
  }
  selections.put(change.grant().capabilityId(),1);
  delegatedPost("propose",PermissionProposalService.PROPOSE,arguments).andExpect(status().isOk());
  assertThat(db.sql("select count(*) from ouf_authorization.permission_proposal").query(Long.class).single()).isEqualTo(1);
 }

 // The chatbot cannot select a revision. A registered capability enters ACTIVE with its
 // first one, as for roles, and only after the confirmation in THS.
 @Test void directGrantOfANewRegisteredCapabilityUsesItsFirstRevision()throws Exception{
  String id="fixture.service.lot.write";
  var grant=new Grant("fixture-service-lot",id,proposer.tenantId(),null,"fixture-service",null,now.minusSeconds(5),now.plusSeconds(3600));
  var change=new PermissionProposalService.Change("UPSERT",grant.grantId(),grant,"Permesso stabile di servizio",null,Map.of());
  delegatedPost("propose",PermissionProposalService.PROPOSE,change).andExpect(status().isConflict())
      .andExpect(jsonPath("$.code").value("AUTH_CAPABILITY_UNREGISTERED"));
  var descriptor=new CapabilityDescriptor(id,"COMMAND",id,Set.of(PrincipalContext.ActorType.SERVICE));
  admin.register("fixture",descriptor,actor(root));
  var base=registry.load("permissions",1);
  var receipt=proposals.propose(proposer,change,"new-capability");
  var explicit=new PermissionProposalService.Change("UPSERT",grant.grantId(),grant,change.reason(),null,Map.of(id,1L));
  for(var replay:List.of(change,explicit))
   assertThat(proposals.propose(proposer,replay,"new-capability").proposalId()).isEqualTo(receipt.proposalId());
  assertThat(registry.active().orElseThrow().version()).isEqualTo(1);
  var card=proposals.card(root,receipt.proposalId());
  assertThat(json.writeValueAsString(card)).contains(id);
  proposals.decide(root,receipt.proposalId(),receipt.revision(),new PermissionProposalService.Confirmation(card.proposedHash()),true);
  var active=registry.load("permissions",2);
  assertThat(active.capabilities()).contains(descriptor).hasSize(base.capabilities().size()+1);
  assertThat(active.grants()).contains(grant).hasSize(base.grants().size()+1);
 }

 @Test void proposalRejectsDuplicateCapabilityRevisionKeys()throws Exception{
  var change=change();
  var arguments=(com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(change);
  var id=change.grant().capabilityId();
  arguments.putObject("capabilityRevisions").put(id,1);
  var revision="\""+id+"\":1";
  byte[] body=json.writeValueAsString(Map.of("Arguments",arguments))
      .replace(revision,revision+".9,"+revision).getBytes(StandardCharsets.UTF_8);
  http.perform(post(API+"propose").contentType(MediaType.APPLICATION_JSON).content(body)
      .header("X-OUF-Authorization-Receipt",receipt("propose",PermissionProposalService.PROPOSE,body,now.plusSeconds(30).getEpochSecond())))
      .andExpect(status().isBadRequest());
  assertThat(db.sql("select count(*) from ouf_authorization.permission_proposal").query(Long.class).single()).isZero();
 }

 @Test void descriptorUpgradeStopsBeforeChangingAnotherTenantsGrantSemantics(){
  var v1=descriptors.getLast();
  var v2=new CapabilityDescriptor(v1.capabilityId(),v1.operation(),"new.scope",v1.allowedActors(),2L);
  admin.register("authorization",v2,actor(root));
  var current=registry.load("permissions",1);
  var grants=new ArrayList<>(current.grants());
  grants.add(new Grant("other-status",v1.capabilityId(),"other-tenant","reader",null,null,now.minusSeconds(5),now.plusSeconds(3600)));
  var base=new PolicyBundle(current.bundleId(),2,now,current.capabilities(),grants);
  registry.publishAndActivate(base,"fixture");
  var revised=base.capabilities().stream().map(c->c.equals(v1)?v2:c).toList();
  assertThatThrownBy(()->admin.create(new PolicyBundle(base.bundleId(),3,now,revised,grants),actor(root)))
      .hasMessage("AUTH_OTHER_TENANT_DESCRIPTORS_PROTECTED");
  assertThat(registry.active().orElseThrow().version()).isEqualTo(base.version());
  assertThat(registry.load(base.bundleId(),base.version()).capabilities()).contains(v1).doesNotContain(v2);
 }

 @Test void releaseDescriptorsAndCompiledGrantsEnterActiveInOneThsPublication()throws Exception{
  verifyReleaseProposal(List.of("ouf.system.status"),DISCOVERY_DESCRIPTORS);
 }
 @Test void batchSearchEntersExistingAdminRoleOnlyAfterThsConfirmation()throws Exception{
  admin.register("semantic",new CapabilityDescriptor(SEARCH,"READ",SEARCH,Set.of(PrincipalContext.ActorType.HUMAN)),actor(root));
  verifyReleaseProposal(List.of(SEARCH),List.of(BATCH_SEARCH));
 }
 void verifyReleaseProposal(List<String> existingPermissions,List<CapabilityDescriptor> additions)throws Exception{
  var existingRole=adminRole(existingPermissions);
  var original=proposals.propose(proposer,existingRole,"existing-admin");
  var originalCard=proposals.card(root,original.proposalId());
  proposals.decide(root,original.proposalId(),original.revision(),new PermissionProposalService.Confirmation(originalCard.proposedHash()),true);
  var base=registry.load("permissions",2);
  var pointer=registry.active().orElseThrow();
  release.run(null);
  var ids=new ArrayList<>(existingPermissions);
  additions.forEach(c->ids.add(c.capabilityId()));
  var change=adminRole(ids);
  byte[] body=json.writeValueAsBytes(Map.of("Arguments",change));
  var response=http.perform(post(API+"propose")
      .header("X-OUF-Authorization-Receipt",receipt("propose",PermissionProposalService.PROPOSE,body,now.plusSeconds(30).getEpochSecond()))
      .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn();
  UUID id=UUID.fromString(json.readTree(response.getResponse().getContentAsString()).get("proposalId").asText());
  var proposed=json.readValue(db.sql("select proposed_policy::text from ouf_authorization.permission_proposal where proposal_id=:id")
      .param("id",id).query(String.class).single(),PolicyBundle.class);
  var expectedCapabilities=new ArrayList<>(base.capabilities());
  expectedCapabilities.addAll(additions);
  var expectedGrants=new ArrayList<>(base.grants());
  expectedGrants.removeIf(g->g.grantId().startsWith(OufRoleCatalogue.PREFIX));
  expectedGrants.addAll(OufRoleCatalogue.compile(change.roleCatalogue(),proposer.tenantId(),ISSUER,expectedCapabilities));
  assertThat(expectedGrants).hasSize(base.grants().size()+additions.size());
  assertThat(proposed.grants()).containsAll(base.grants());
  assertThat(proposed.capabilities()).containsExactlyElementsOf(expectedCapabilities);
  assertThat(proposed.grants()).containsExactlyElementsOf(expectedGrants);
  assertThat(registry.active().orElseThrow()).isEqualTo(pointer);
  assertThat(registry.load("permissions",2)).isEqualTo(base);
  assertThat(proposals.roleCatalogue(proposer)).isEqualTo(existingRole.roleCatalogue());
  var card=proposals.card(root,id);
  assertThat(card.addedCapabilities()).containsExactlyElementsOf(additions);
  var canonical=new CanonicalHash(json);
  assertThat(card.proposedHash()).isEqualTo(canonical.of(Map.of("policy",proposed,"roleCatalogue",change.roleCatalogue())));
  http.perform(post(THS+id+"/confirm").with(oauth2Login().clientRegistration(registration)).with(csrf())
      .header("If-Match","\"0\"").contentType(MediaType.APPLICATION_JSON)
      .content(json.writeValueAsString(new PermissionProposalService.Confirmation(card.proposedHash()))))
      .andExpect(status().isOk()).andExpect(jsonPath("$.finalPolicyRef").value("permissions:3"));
  assertThat(registry.active().orElseThrow().version()).isEqualTo(3);
  var published=registry.load("permissions",3);
  assertThat(published.capabilities()).isEqualTo(proposed.capabilities());
  assertThat(published.grants()).isEqualTo(proposed.grants());
  assertThat(proposals.roleCatalogue(proposer)).isEqualTo(change.roleCatalogue());
  assertThat(db.sql("select count(*) from ouf_authorization.policy_bundle").query(Long.class).single()).isEqualTo(3);
 }
 @Test void unknownProtectedAndServiceOnlyPermissionsCannotBeProposed(){
  assertThatThrownBy(()->proposals.propose(proposer,adminRole(List.of("unknown")),"unknown"))
      .hasMessage("AUTH_ROLE_CAPABILITY_INVALID");
  for(String id:List.of("authorization.bootstrap","authorization.superadmin.transfer")){
   admin.register("authorization",new CapabilityDescriptor(id,"COMMAND",id,Set.of(PrincipalContext.ActorType.HUMAN)),actor(root));
   assertThatThrownBy(()->proposals.propose(proposer,adminRole(List.of(id)),id)).hasMessage("AUTH_ROLE_PROTECTED_AUTHORITY");
  }
  admin.register("owner",new CapabilityDescriptor("workload","READ","workload",Set.of(PrincipalContext.ActorType.SERVICE)),actor(root));
  assertThatThrownBy(()->proposals.propose(proposer,adminRole(List.of("workload")),"workload")).hasMessage("AUTH_ROLE_CAPABILITY_INVALID");
 }
 @Test void bothChangesOfCsvReadersRequireTheExactProposalAndThsConfirmation() throws Exception {
  var routes=new org.springframework.beans.factory.support.DefaultListableBeanFactory();
  routes.registerSingleton("routes",(CsvExecutionRule.Clients)(tenant,producer)->producer.equals("ONBOARDING")?"o":"a");
  var constructor=CsvExecutionRule.class.getDeclaredConstructors()[0];
  constructor.setAccessible(true);
  var clients=routes.getBeanProvider(CsvExecutionRule.Clients.class);
  var initial=constructor.newInstance(true,true,root.tenantId(),"o","i","u",clients);
  var rotated=constructor.newInstance(true,true,root.tenantId(),"o","i","v",clients);
  var from=now.minusSeconds(30);
  var until=now.plusSeconds(3600);
  List<Grant> grants=ReflectionTestUtils.invokeMethod(initial,"compile",root.tenantId(),from,until);
  for(String cap:grants.stream().map(Grant::capabilityId).distinct().toList()) {
   String scope=cap.equals("ouf.object-storage.content.read")?"ouf.internal.object-storage.read":cap;
   admin.register("fixture",new CapabilityDescriptor(cap,cap.endsWith(".read")?"READ":"COMMAND",scope,
       Set.of(PrincipalContext.ActorType.SERVICE)),actor(root));
  }
  var seed=grants.getFirst();
  var grant=new Grant("csv-execution-v2",seed.capabilityId(),root.tenantId(),null,"o",null,from,until,seed.constraints());
  var change=new PermissionProposalService.Change("UPSERT",grant.grantId(),grant,"Aggiornare i lettori UDP");
  var saved=ReflectionTestUtils.getField(proposals,"execution");
  try {
   for(int step=1;step<=3;step++) {
    if(step==2) ReflectionTestUtils.invokeMethod(initial,"overlap","","v");
    ReflectionTestUtils.setField(proposals,"execution",step==3?rotated:initial);
    var id=proposals.propose(proposer,change,"rotation-"+step).proposalId();
    var card=proposals.card(root,id);
    var delta=card.csvExecution();
    assertThat(delta.before()).hasSize(step==1?0:step==2?28:31);
    assertThat(delta.after()).hasSize(step==2?31:28);
    if(step==3) assertThat(delta.after()).filteredOn(g->"v".equals(g.servicePrincipalId()))
        .hasSize(3).allMatch(g->g.grantId().endsWith(":2"));
    var confirmation=new PermissionProposalService.Confirmation(card.proposedHash());
    if(step==2) {
     ReflectionTestUtils.invokeMethod(initial,"overlap","","other");
     assertThatThrownBy(()->proposals.decide(root,id,0,confirmation,true)).hasMessage("AUTH_CSV_WORKLOAD_CHANGED");
     ReflectionTestUtils.invokeMethod(initial,"overlap","","v");
    }
    assertThat(registry.active().orElseThrow().version()).isEqualTo(step);
    http.perform(post(THS+id+"/confirm").with(oauth2Login().clientRegistration(registration)).with(csrf())
        .header("If-Match","\"0\"").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(confirmation)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("PUBLISHED"));
    assertThat(registry.active().orElseThrow().version()).isEqualTo(step+1);
   }
   var catalogue=catalogue(true);
   var temporary=new OufRoleCatalogue.Assignment("it-staff","operator",null,"ente:it",from,now.plusSeconds(300));
   var mixed=new OufRoleCatalogue.Snapshot(ISSUER,catalogue.roles(),List.of(catalogue.assignments().getFirst(),temporary));
   var assign=new PermissionProposalService.Change("REPLACE_ROLES",null,null,"Operatore",mixed);
   var rolesId=proposals.propose(proposer,assign,"assign-before-renew").proposalId();
   // D-256: a person has the working day to read the permissions.
   assertThat(proposals.card(root,rolesId).expiresAt()).isBetween(now.plusSeconds(8*3600-60),now.plusSeconds(8*3600+600));
   proposals.decide(root,rolesId,0,new PermissionProposalService.Confirmation(proposals.card(root,rolesId).proposedHash()),true);
   var renewedUntil=now.plusSeconds(300L*86400);
   var args=json.createObjectNode().put("operation","RENEW_EXPIRY").put("until",renewedUntil.toString());
   var body=json.writeValueAsBytes(Map.of("Arguments",args));
   http.perform(post(API+"propose").header("X-OUF-Authorization-Receipt",
       receipt("propose",PermissionProposalService.PROPOSE,body,now.plusSeconds(30).getEpochSecond()))
       .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest())
       .andExpect(jsonPath("$.detail").value("AUTH_RENEW_FROM_REQUIRED"))
       .andExpect(jsonPath("$.groups[0].count").value(1)).andExpect(jsonPath("$.groups[1].count").value(32));
   var selectedBody=json.writeValueAsBytes(Map.of("Arguments",args.put("from",until.toString())));
   var response=http.perform(post(API+"propose").header("X-OUF-Authorization-Receipt",
       receipt("propose",PermissionProposalService.PROPOSE,selectedBody,now.plusSeconds(30).getEpochSecond()))
       .contentType(MediaType.APPLICATION_JSON).content(selectedBody)).andExpect(status().isOk()).andReturn();
   var rid=UUID.fromString(json.readTree(response.getResponse().getContentAsByteArray()).get("proposalId").asText());
   var review=proposals.card(root,rid);
   assertThat(review.renewal().roles()).containsExactly("Operatore");
   assertThat(review.renewal().count()).isEqualTo(32);
   assertThat(review.renewal().from()).isEqualTo(until);
   assertThat(review.expiresAt()).isAfter(temporary.validUntil());
   assertThat(review.renewal().unchanged()).hasSize(1);
   var kept=registry.load("permissions",5).grants().stream().filter(g->g.validUntil().equals(temporary.validUntil())).findFirst().orElseThrow();
   var original=proposals.roleCatalogue(proposer);
   new TransactionTemplate(transactions).executeWithoutResult(tx->{
    proposals.decide(root,rid,0,new PermissionProposalService.Confirmation(review.proposedHash()),true);
    tx.setRollbackOnly();
   });
   assertThat(proposals.roleCatalogue(proposer)).isEqualTo(original);
   assertThat(registry.active().orElseThrow().version()).isEqualTo(5);
   assertThat(proposals.status(proposer,rid).state()).isEqualTo("PENDING");
   proposals.decide(root,rid,0,new PermissionProposalService.Confirmation(review.proposedHash()),true);
   assertThat(proposals.roleCatalogue(proposer).assignments()).hasSize(2).contains(temporary).anyMatch(a->a.validUntil().equals(renewedUntil));
   assertThat(registry.load("permissions",6).grants()).hasSize(33).contains(kept).filteredOn(g->!g.equals(kept)).allMatch(g->g.validUntil().equals(renewedUntil));
  } finally { ReflectionTestUtils.setField(proposals,"execution",saved); }
 }
 @Test void roleCatalogueIsPublishedWithItsGrantsOnlyAfterThsConfirmation()throws Exception{
  var change=new PermissionProposalService.Change("REPLACE_ROLES",null,null,"Assegnare operatore a persona e ruolo IAM",catalogue(true));
  byte[] body=json.writeValueAsBytes(Map.of("Arguments",change));
  var response=http.perform(post(API+"propose").header("X-OUF-Authorization-Receipt",receipt("propose",PermissionProposalService.PROPOSE,body,now.plusSeconds(30).getEpochSecond())).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn();
  UUID id=UUID.fromString(json.readTree(response.getResponse().getContentAsString()).get("proposalId").asText());
  assertThat(proposals.roleCatalogue(proposer).assignments()).isEmpty();
  http.perform(get(THS+id).with(oauth2Login().clientRegistration(registration))).andExpect(status().isOk()).andExpect(jsonPath("$.card.afterRoles.assignments.length()").value(2));
  var card=proposals.card(root,id);var confirm=json.writeValueAsString(new PermissionProposalService.Confirmation(card.proposedHash()));
  http.perform(post(THS+id+"/confirm").with(oauth2Login().clientRegistration(registration)).with(csrf()).header("If-Match","\"0\"").contentType(MediaType.APPLICATION_JSON).content(confirm)).andExpect(status().isOk());
  assertThat(proposals.roleCatalogue(proposer)).isEqualTo(catalogue(true));
  var active=registry.load("permissions",2);assertThat(active.grants().stream().filter(g->g.grantId().startsWith(OufRoleCatalogue.PREFIX))).hasSize(2);
  var tampered=new PolicyBundle("permissions",3,now,active.capabilities(),active.grants().stream().filter(g->!g.grantId().startsWith(OufRoleCatalogue.PREFIX)).toList());
  assertThatThrownBy(()->admin.create(tampered,actor(root))).hasMessage("AUTH_ROLE_MANAGED_GRANTS_PROTECTED");
  var revoke=proposals.propose(proposer,new PermissionProposalService.Change("REPLACE_ROLES",null,null,"Revoca assegnazioni",catalogue(false)),"revoke-roles");
  var revCard=proposals.card(root,revoke.proposalId());proposals.decide(root,revoke.proposalId(),0,new PermissionProposalService.Confirmation(revCard.proposedHash()),true);
  assertThat(proposals.roleCatalogue(proposer).assignments()).isEmpty();assertThat(registry.load("permissions",3).grants()).noneMatch(g->g.grantId().startsWith(OufRoleCatalogue.PREFIX));
 }
 @Test void rolePublicationRollbackAndStaleProposalsCannotChangeCatalogue(){
  release.run(null);
  var change=discoveryRole();
  var proposal=proposals.propose(proposer,change,"roles-rollback");var card=proposals.card(root,proposal.proposalId());
  new TransactionTemplate(transactions).executeWithoutResult(tx->{proposals.decide(root,proposal.proposalId(),0,new PermissionProposalService.Confirmation(card.proposedHash()),true);tx.setRollbackOnly();});
  assertThat(proposals.roleCatalogue(proposer).assignments()).isEmpty();assertThat(registry.active().orElseThrow().version()).isEqualTo(1);
  var other=proposals.propose(proposer,change(),"independent");var otherCard=proposals.card(root,other.proposalId());proposals.decide(root,other.proposalId(),0,new PermissionProposalService.Confirmation(otherCard.proposedHash()),true);
  assertThatThrownBy(()->proposals.decide(root,proposal.proposalId(),0,new PermissionProposalService.Confirmation(card.proposedHash()),true)).hasMessage("AUTH_ACTIVE_CHANGED_NEW_PROPOSAL_REQUIRED");
  assertThat(proposals.roleCatalogue(proposer).assignments()).isEmpty();
  assertThat(registry.active().orElseThrow().version()).isEqualTo(2);
  assertThat(registry.load("permissions",2).capabilities()).isEqualTo(descriptors);
  assertThat(db.sql("select count(*) from ouf_authorization.policy_bundle").query(Long.class).single()).isEqualTo(2);
 }
 @Tag("installation") @Test void administrativeCsvPolicyAndLogout() throws Exception {
  String path="/api/trusted-human/v1/authorization/permission-proposals";
  String logout="/trusted-human/authorization/logout";
  String bearer="Bearer human-session-only";
  var fixture=new CsvPolicyTest();
  var draft=ReflectionTestUtils.getField(proposals,"csv");
  var execution=ReflectionTestUtils.getField(proposals,"execution");
  try{
   fixture.configure(proposals);
   fixture.descriptors.values().forEach(c->admin.register("fixture",c,actor(root)));
   var batch=fixture.batch(json);
   var body=json.writeValueAsString(Map.of("Arguments",Map.of("operation",batch.operation(),"reason",batch.reason(),"entries",batch.entries())));
   java.util.function.BiFunction<String,String,org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder> prepare=
       (key,input)->post(path).header("Authorization",bearer).header("Idempotency-Key",key).contentType(MediaType.APPLICATION_JSON).content(input);
   http.perform(post(path).with(oauth2Login().clientRegistration(registration)).header("Idempotency-Key","one")
       .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().is4xxClientError());
   assertThatThrownBy(()->proposals.prepareInstallation(proposer,batch,"one")).hasMessage("AUTH_ADMIN_REQUIRED");
   var first=http.perform(prepare.apply("one",body)).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("PENDING")).andReturn();
   String id=json.readTree(first.getResponse().getContentAsByteArray()).required("proposalId").asText();
   http.perform(prepare.apply("one",body)).andExpect(jsonPath("$.proposalId").value(id));
   http.perform(prepare.apply("one",body.replace(batch.reason(),"Altro motivo"))).andExpect(status().isConflict());
   assertThat(registry.active().orElseThrow().version()).isOne();
   assertThat(db.sql("select count(*) from ouf_authorization.permission_proposal").query(Long.class).single()).isOne();
   var other=person("other","tenant-a",Set.of("ente:bootstrap"),Set.of("authorization.policy.admin"));
   assertThatThrownBy(()->proposals.installationStatus(other,UUID.fromString(id))).hasMessage("AUTH_PROPOSAL_NOT_FOUND");
   var hash=proposals.card(root,UUID.fromString(id)).proposedHash();
   var feedback=new PermissionProposalService.Feedback(4,"Ridurre la durata");
   http.perform(post(THS+id+"/reject").with(oauth2Login().clientRegistration(registration)).with(csrf())
       .header("If-Match","\"0\"").contentType(MediaType.APPLICATION_JSON)
       .content(json.writeValueAsBytes(new PermissionProposalService.Confirmation(hash,null,feedback)))).andExpect(status().isOk());
   http.perform(get(path+"/"+id).header("Authorization",bearer)).andExpect(jsonPath("$.reviewOutcome").value("CHANGES_REQUESTED"))
       .andExpect(jsonPath("$.feedback.entry").value(4)).andExpect(jsonPath("$.feedback.comment").value(feedback.comment()));
   var stale=proposals.prepareInstallation(root,batch,"stale");
   var next=proposals.prepareInstallation(root,batch,"two");
   var card=proposals.card(root,next.proposalId());
   assertThat(card.entries()).hasSize(11);
   http.perform(post(THS+next.proposalId()+"/confirm").with(oauth2Login().clientRegistration(registration)).with(csrf())
       .header("If-Match","\"0\"").contentType(MediaType.APPLICATION_JSON)
       .content(json.writeValueAsBytes(new PermissionProposalService.Confirmation(card.proposedHash(),11,null))))
       .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("PUBLISHED"));
   http.perform(prepare.apply("two",body)).andExpect(jsonPath("$.finalPolicyRef").value("permissions:2"));
   http.perform(prepare.apply("stale",body)).andExpect(status().isConflict());
   http.perform(get(path+"/"+stale.proposalId()).header("Authorization",bearer)).andExpect(status().isConflict());
   var session=new org.springframework.mock.web.MockHttpSession();
   http.perform(post(logout).session(session).with(oauth2Login().clientRegistration(registration))).andExpect(status().isForbidden());
   assertThat(session.isInvalid()).isFalse();
   http.perform(post(logout).session(session).with(oauth2Login().clientRegistration(registration)).with(csrf()))
       .andExpect(status().isNoContent());
   assertThat(session.isInvalid()).isTrue();
  }finally{
   ReflectionTestUtils.setField(proposals,"csv",draft);
   ReflectionTestUtils.setField(proposals,"execution",execution);
  }
 }
 @Test void csvPolicyAtomicPublicationAndRecovery() throws Exception {
  var fixture=new CsvPolicyTest();
  var draft=ReflectionTestUtils.getField(proposals,"csv");
  var execution=ReflectionTestUtils.getField(proposals,"execution");
  try{
   fixture.configure(proposals);
   fixture.descriptors.values().forEach(c->admin.register("fixture",c,actor(root)));
   var batch=fixture.batch(json);
   fixture.entries.add(change());
   assertThatThrownBy(()->proposals.propose(proposer,fixture.batch(json),"invalid")).isInstanceOf(IllegalArgumentException.class);
   fixture.entries.removeLast();
   assertThat(db.sql("select count(*) from ouf_authorization.permission_proposal").query(Long.class).single()).isZero();
   var request=json.writeValueAsBytes(Map.of("Arguments",Map.of("operation",batch.operation(),"reason",batch.reason(),"entries",batch.entries())));
   var proof=receipt("propose",PermissionProposalService.PROPOSE,request,now.plusSeconds(30).getEpochSecond());
   var response=http.perform(post(API+"propose").header("X-OUF-Authorization-Receipt",proof)
       .contentType(MediaType.APPLICATION_JSON).content(request)).andExpect(status().isOk()).andReturn();
   var receipt=json.readValue(response.getResponse().getContentAsByteArray(),PermissionProposalService.Receipt.class);
   var altered=new PermissionProposalService.Change(batch.operation(),null,null,"Altro motivo",null,Map.of(),null,null,batch.entries());
   assertThatThrownBy(()->proposals.propose(proposer,altered,"tool-attempt")).hasMessage("AUTH_IDEMPOTENCY_CONFLICT");
   var id=receipt.proposalId();
   var card=proposals.card(root,id);
   assertThat(card.entries()).hasSize(11);
   assertThat(card.entries().get(4).after()).hasSize(5);
   assertThat(card.entries().get(5).after()).hasSize(29);
   var ok=new PermissionProposalService.Confirmation(card.proposedHash(),11,null);
   assertThatThrownBy(()->proposals.decide(root,id,0,new PermissionProposalService.Confirmation(card.proposedHash(),10,null),true))
       .hasMessage("AUTH_REVIEW_INCOMPLETE");
   ReflectionTestUtils.setField(fixture.execution,"openData",false);
   assertThatThrownBy(()->proposals.decide(root,id,0,ok,true)).hasMessage("AUTH_CSV_WORKLOAD_CHANGED");
   ReflectionTestUtils.setField(fixture.execution,"openData",true);
   var tx=new TransactionTemplate(transactions);
   // Force a version collision inside publication, after role staging.
   var base=registry.load("permissions",1);
   tx.executeWithoutResult(status->{
    registry.publish(new PolicyBundle("permissions",2,now,descriptors,base.grants()),"fixture");
    assertThatThrownBy(()->proposals.decide(root,id,0,ok,true)).isInstanceOf(IllegalStateException.class);
    status.setRollbackOnly();
   });
   assertThat(proposals.roleCatalogue(proposer).assignments()).isEmpty();
   assertThat(registry.active().orElseThrow().version()).isOne();
   assertThat(proposals.propose(proposer,batch,"tool-attempt")).isEqualTo(receipt);
   var expected=tx.execute(status->{
    int i=0;
    for(var entry:fixture.entries){
     var single=proposals.propose(proposer,entry,"single-"+(++i));
     var one=proposals.card(root,single.proposalId());
     proposals.decide(root,one.proposalId(),0,new PermissionProposalService.Confirmation(one.proposedHash()),true);
    }
    status.setRollbackOnly();
    return registry.load("permissions",12);
   });
   var stale=proposals.propose(proposer,batch,"stale");
   var feedback=new PermissionProposalService.Feedback(4,"Ridurre la durata");
   var correction=proposals.propose(proposer,batch,"correction");
   proposals.decide(root,correction.proposalId(),0,new PermissionProposalService.Confirmation(
       proposals.card(root,correction.proposalId()).proposedHash(),null,feedback),false);
   assertThat(proposals.status(proposer,correction.proposalId()).feedback()).isEqualTo(feedback);
   var result=proposals.decide(root,id,0,ok,true);
   assertThat(proposals.decide(root,id,0,ok,true)).isEqualTo(result);
   assertThat(proposals.propose(proposer,batch,"tool-attempt")).isEqualTo(result);
   assertThat(registry.load("permissions",2)).usingRecursiveComparison().ignoringFields("version","publishedAt").isEqualTo(expected);
   assertThat(proposals.roleCatalogue(proposer)).isEqualTo(fixture.entries.getFirst().roleCatalogue());
   var old=proposals.card(root,stale.proposalId());
   assertThatThrownBy(()->proposals.decide(root,old.proposalId(),0,new PermissionProposalService.Confirmation(old.proposedHash(),11,null),true))
       .hasMessage("AUTH_ACTIVE_CHANGED_NEW_PROPOSAL_REQUIRED");
  }finally{
   ReflectionTestUtils.setField(proposals,"csv",draft);
   ReflectionTestUtils.setField(proposals,"execution",execution);
  }
 }
}
