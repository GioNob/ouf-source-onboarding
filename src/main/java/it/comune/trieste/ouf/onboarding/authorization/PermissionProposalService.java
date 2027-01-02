package it.comune.trieste.ouf.onboarding.authorization;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.annotation.JsonInclude;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.onboarding.domain.*;
import it.comune.trieste.ouf.onboarding.application.ReviewCardLifetime;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Delegated and administrative preparation share one compiler. Decisions require THS review. */
@Service
public class PermissionProposalService {
 public static final String READ="authorization.permissions.read", PROPOSE="authorization.permissions.propose", STATUS="authorization.proposal.read";
 @org.springframework.beans.factory.annotation.Value("${ouf.authorization.ths.public-origin:}") private String publicOrigin;
 @org.springframework.beans.factory.annotation.Autowired private CsvDraftRule csv;
 @org.springframework.beans.factory.annotation.Autowired private CsvExecutionRule execution;
 @org.springframework.beans.factory.annotation.Value("${ouf.authorization.renewal.max-days:400}") private int maxDays=400;
 @Value(ReviewCardLifetime.PROPERTY) private Duration lifetime=Duration.ofHours(8);
 private final PermissionConstraintCatalogue constraints;
 private final CapabilityRevisionRegistry descriptors;
 private final JdbcClient db;private final ObjectMapper json;private final CanonicalHash hash;
 private final AuthorizationPolicyRegistry registry;private final AuthorizationAdminService admin;private final AuthorizationReviewService review;private final SuperadminAuthority authority;private final OufRoleCatalogueStore roles;
 public PermissionProposalService(JdbcClient db,ObjectMapper json,CanonicalHash hash,AuthorizationPolicyRegistry registry,
     AuthorizationAdminService admin,AuthorizationReviewService review,SuperadminAuthority authority,
     OufRoleCatalogueStore roles,PermissionConstraintCatalogue constraints,CapabilityRevisionRegistry descriptors){
  this.db=db;this.json=json;this.hash=hash;this.registry=registry;this.admin=admin;
  this.review=review;this.authority=authority;this.roles=roles;this.constraints=constraints;this.descriptors=descriptors;
 }
 public record Change(String operation,String grantId,Grant grant,String reason,OufRoleCatalogue.Snapshot roleCatalogue,
     @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String,Long> capabilityRevisions,
     @JsonInclude(JsonInclude.Include.NON_NULL) Instant until,
     @JsonInclude(JsonInclude.Include.NON_NULL) Instant from,
     @JsonInclude(JsonInclude.Include.NON_NULL) List<Change> entries){
  public Change(String operation,String grantId,Grant grant,String reason,OufRoleCatalogue.Snapshot catalogue,Map<String,Long> revisions,Instant until,Instant from){
   this(operation,grantId,grant,reason,catalogue,revisions,until,from,null);
  }
  boolean installation(){return "INSTALL_CSV_POLICY".equals(operation);}
  OufRoleCatalogue.Snapshot resultingRoles(){
   return installation()?entries.stream().map(Change::roleCatalogue).filter(Objects::nonNull).findFirst().orElse(null):roleCatalogue;
  }
  public Change(String operation,String grantId,Grant grant,String reason,OufRoleCatalogue.Snapshot roleCatalogue,Map<String,Long> revisions,Instant until){
   this(operation,grantId,grant,reason,roleCatalogue,revisions,until,null);
  }
  public Change(String operation,String grantId,Grant grant,String reason,OufRoleCatalogue.Snapshot roleCatalogue,Map<String,Long> revisions){
   this(operation,grantId,grant,reason,roleCatalogue,revisions,null);
  }
  boolean renewal(){return "RENEW_EXPIRY".equals(operation);}
  public Change(String operation,String grantId,Grant grant,String reason){this(operation,grantId,grant,reason,null);}
  public Change(String operation,String grantId,Grant grant,String reason,OufRoleCatalogue.Snapshot roleCatalogue){
   this(operation,grantId,grant,reason,roleCatalogue,Map.of());
  }
  public Change{
   if(entries!=null){
    if(!"INSTALL_CSV_POLICY".equals(operation)||entries.isEmpty()||entries.size()>32||entries.stream().anyMatch(e->e==null||e.installation()))
     throw new IllegalArgumentException("AUTH_POLICY_ENTRIES_INVALID");
    entries=List.copyOf(entries);
   }
   if(capabilityRevisions==null)capabilityRevisions=Map.of();
   for(var entry:capabilityRevisions.entrySet()){
    if(entry.getKey()==null||entry.getKey().isBlank()||entry.getValue()==null||entry.getValue()<1)throw new IllegalArgumentException("AUTH_CAPABILITY_REVISION_INVALID");
   }
   capabilityRevisions=Map.copyOf(capabilityRevisions);
  }
 }
 public record Receipt(UUID proposalId,long revision,String state,Instant expiresAt,String approvalPath,String finalPolicyRef,
     List<PermissionConstraintCatalogue.Finding> constraintWarnings,
     @JsonInclude(JsonInclude.Include.NON_NULL) String reviewOutcome,
     @JsonInclude(JsonInclude.Include.NON_NULL) Feedback feedback){}
 public record Card(UUID proposalId,long revision,String state,String tenant,String proposedBy,String reason,
     String baseActiveRef,String proposedHash,Instant expiresAt,Grant before,Grant after,String finalPolicyRef,
     OufRoleCatalogue.Snapshot beforeRoles,OufRoleCatalogue.Snapshot afterRoles,List<CapabilityDescriptor> addedCapabilities,
     List<PermissionConstraintCatalogue.Finding> constraintWarnings,List<PermissionConstraintCatalogue.Finding> constraintViolations,
     boolean truncated, @JsonInclude(JsonInclude.Include.NON_NULL) Long beforeCapabilityRevision,
     @JsonInclude(JsonInclude.Include.NON_NULL) Long afterCapabilityRevision,
     @JsonInclude(JsonInclude.Include.NON_NULL) CsvChange csvDraft,
     @JsonInclude(JsonInclude.Include.NON_NULL) CsvChange csvExecution,
     @JsonInclude(JsonInclude.Include.NON_NULL) PermissionExpiry.Summary renewal,
     @JsonInclude(JsonInclude.Include.NON_NULL) Integer entryCount,
     @JsonInclude(JsonInclude.Include.NON_NULL) List<Entry> entries,
     @JsonInclude(JsonInclude.Include.NON_NULL) String reviewOutcome){}
 public record Entry(String operation,String grantId,String reason,List<Grant> before,List<Grant> after,int size){}
 public record Feedback(int entry,String comment){}
 public record CsvChange(List<Grant> before,List<Grant> after){}
 public record Confirmation(String expectedHash,Integer shownEntries,Feedback feedback){
  public Confirmation(String expectedHash){this(expectedHash,null,null);}
 }
 private record Proposal(UUID id,String tenant,String subject,String requestHash,String baseRef,String baseHash,String proposedHash,PolicyBundle policy,Change change,OufRoleCatalogue.Snapshot beforeRoles,String state,long revision,Instant expires,String finalRef,String decidedBy,Feedback feedback){
  String outcome(){return feedback==null?null:"CHANGES_REQUESTED";}
 }
 private DomainFailure fail(HttpStatus s,String c){return new DomainFailure(s,c,c);}
 private Instant now(){return db.sql("select clock_timestamp()").query((r,n)->r.getTimestamp(1).toInstant()).single();}
 private String ref(PolicyBundle p){return p.bundleId()+":"+p.version();}
 private String encode(Object v){try{return json.writeValueAsString(v);}catch(Exception e){throw new IllegalArgumentException("AUTH_PROPOSAL_INVALID",e);}}
 private <T>T decode(String v,Class<T> t){try{return json.readValue(v,t);}catch(Exception e){throw new IllegalStateException("stored proposal invalid",e);}}
 private PolicyBundle delegated(PrincipalContext p,String capability,String operation){
  authority.lock();
  if(p==null||p.actorType()!=PrincipalContext.ActorType.HUMAN)throw fail(HttpStatus.FORBIDDEN,"AUTH_DELEGATED_HUMAN_REQUIRED");
  var active=registry.active().orElseThrow(()->fail(HttpStatus.SERVICE_UNAVAILABLE,"AUTH_ACTIVE_REQUIRED"));
  if(!registry.authorizeActive(p,new ResourceContext("capability",null,p.tenantId(),null,Map.of()),capability,operation,now()).allowed())throw fail(HttpStatus.FORBIDDEN,"AUTH_PROPOSAL_DENIED");
  return registry.load(active.bundleId(),active.version());
 }
 private void audit(String action,String target,PrincipalContext p,String policy){db.sql("insert into ouf_authorization.admin_audit values(:id,:action,:target,:subject,:tenant,'HUMAN',:policy,:correlation,transaction_timestamp())").param("id",UUID.randomUUID()).param("action",action).param("target",target).param("subject",p.subjectId()).param("tenant",p.tenantId()).param("policy",policy).param("correlation",UUID.randomUUID().toString()).update();}
 @Transactional public AuthorizationReviewService.GrantPage access(PrincipalContext p,String subject,String role,int limit,String after,String policyRef){return review.projectGrants(p,delegated(p,READ,"READ"),subject,role,limit,after,policyRef);}
 @Transactional public OufRoleCatalogue.Snapshot roleCatalogue(PrincipalContext p){delegated(p,READ,"READ");return roles.current(p.tenantId());}
 @Transactional public PermissionExpiry.Status expiry(PrincipalContext p){
  var active=delegated(p,READ,"READ");
  return PermissionExpiry.status(active,roles.current(p.tenantId()),p.tenantId(),now());
 }
 private List<String> revoked(PolicyBundle base,String tenant){
  return db.sql("""
    select distinct g->>'grantId' as id
    from ouf_authorization.policy_bundle b cross join lateral jsonb_array_elements(b.bundle_payload::jsonb->'grants') g
    where b.bundle_id=:bundle and b.version<:version and g->>'tenantId'=:tenant
      and g->>'validUntil'<>'UNTIL_REVOKED'
      and not exists (select 1 from ouf_authorization.policy_bundle current_bundle
        cross join lateral jsonb_array_elements(current_bundle.bundle_payload::jsonb->'grants') live
        where current_bundle.bundle_id=:bundle and current_bundle.version=:version
          and live->>'tenantId'=:tenant and live->>'grantId'=g->>'grantId')
    order by id limit 201
    """).param("bundle",base.bundleId()).param("version",base.version()).param("tenant",tenant).query(String.class).list();
 }
 @Transactional public List<CapabilityDescriptor> humanCapabilities(PrincipalContext p){
  return delegated(p,READ,"READ").capabilities().stream()
      .filter(c->c.allowedActors().contains(PrincipalContext.ActorType.HUMAN))
      .filter(c->!c.capabilityId().startsWith("authorization.superadmin")&&!c.capabilityId().equals("authorization.bootstrap"))
      .sorted(Comparator.comparing(CapabilityDescriptor::capabilityId)).toList();
 }
 private static boolean csvChange(Change c){return c!=null&&(CsvDraftRule.ID.equals(c.grantId()) || CsvExecutionRule.ID.equals(c.grantId()));}
 private CsvRule template(Change c){return CsvExecutionRule.ID.equals(c.grantId())?execution:csv;}
 private boolean roleChange(Change c){return c!=null&&"REPLACE_ROLES".equals(c.operation());}
 private String proposalHash(PolicyBundle policy,Change c,OufRoleCatalogue.Snapshot before,String tenant,String baseHash,Instant expires){
  if(c.installation())return hash.of(Map.of("contract","ouf.install-csv-policy.v1","tenant",tenant,"baseHash",baseHash,
      "beforeRoles",before,"change",c,"policy",policy,"expiresAt",expires));
  return c.renewal()?hash.of(Map.of("policy",policy,"renewFrom",c.from(),"renewUntil",c.until(),"beforeRoles",before)):roleChange(c)?hash.of(Map.of("policy",policy,"roleCatalogue",c.roleCatalogue())):hash.of(policy);}
 void validate(Change c,PrincipalContext p){
  if(c!=null&&c.installation()){
   if(c.entries()==null||c.grantId()!=null||c.grant()!=null||c.roleCatalogue()!=null||!c.capabilityRevisions().isEmpty()
       ||c.from()!=null||c.until()!=null||c.reason()==null||c.reason().isBlank()||c.reason().length()>1000)
    throw new IllegalArgumentException("AUTH_POLICY_ENTRIES_INVALID");
   var ids=new HashSet<String>();
   for(var entry:c.entries()){
    validate(entry,p);
    entry.capabilityRevisions().values().forEach(CapabilityRevision::requirePublishable);
    if(!ids.add(entry.grantId()))throw new IllegalArgumentException("AUTH_POLICY_DUPLICATE_ENTRY");
    if(roleChange(entry))continue;
    var g=entry.grant();
    if(!"UPSERT".equals(entry.operation())||g.servicePrincipalId()==null||g.servicePrincipalId().isBlank()
        ||g.subjectId()!=null||g.organizationId()!=null||g.constraints()!=null&&g.constraints().externalRoleRef()!=null)
     throw new IllegalArgumentException("AUTH_POLICY_SERVICE_REQUIRED");
   }
   return;
  }
  if(c!=null&&c.renewal()){
   if(c.until()==null||c.grantId()!=null||c.grant()!=null||c.reason()!=null||c.roleCatalogue()!=null||!c.capabilityRevisions().isEmpty())
    throw new IllegalArgumentException("AUTH_RENEW_DATE_ONLY");
   return;
  }
  if(c!=null&&(c.until()!=null||c.from()!=null))throw new IllegalArgumentException("AUTH_UNEXPECTED_EXPIRY");
  if(c!=null && c.grantId()!=null && (c.grantId().startsWith(CsvDraftRule.ID+":") || c.grantId().startsWith(CsvExecutionRule.ID+":")))
   throw new IllegalArgumentException("AUTH_CSV_MANAGED_GRANTS_PROTECTED");
  if(csvChange(c) && !c.capabilityRevisions().isEmpty())throw new IllegalArgumentException("AUTH_CSV_TEMPLATE_INVALID");
  if(roleChange(c)){
   if(c.grantId()!=null||c.grant()!=null||c.roleCatalogue()==null||c.reason()==null||c.reason().isBlank()||c.reason().length()>1000||encode(c).getBytes(java.nio.charset.StandardCharsets.UTF_8).length>48000)throw new IllegalArgumentException("AUTH_ROLE_PROPOSAL_INVALID");
   if(!c.capabilityRevisions().isEmpty()){
    Set<String> ids=new HashSet<>();
    for(var role:c.roleCatalogue().roles())for(var permission:role.permissions())ids.add(permission.capabilityId());
    if(!ids.containsAll(c.capabilityRevisions().keySet()))throw new IllegalArgumentException("AUTH_CAPABILITY_REVISION_TARGET_INVALID");
   }
   return;
  }
  if(c!=null&&(c.roleCatalogue()!=null||(c.grantId()!=null&&c.grantId().startsWith(OufRoleCatalogue.PREFIX))))throw new IllegalArgumentException("AUTH_ROLE_MANAGED_GRANTS_PROTECTED");
  if(c==null||!Set.of("UPSERT","REVOKE").contains(c.operation()==null?"":c.operation())||c.grantId()==null||!c.grantId().matches("[A-Za-z0-9_:.-]{1,128}")||c.reason()==null||c.reason().isBlank()||c.reason().length()>1000||encode(c).length()>16384)throw new IllegalArgumentException("AUTH_PROPOSAL_INVALID");
  if("UPSERT".equals(c.operation())){
   if(c.grant()==null||!c.grantId().equals(c.grant().grantId())||!p.tenantId().equals(c.grant().tenantId()))throw new IllegalArgumentException("AUTH_PROPOSAL_GRANT_INVALID");
   if(!Set.of(c.grant().capabilityId()).containsAll(c.capabilityRevisions().keySet()))throw new IllegalArgumentException("AUTH_CAPABILITY_REVISION_TARGET_INVALID");
  }
  else if(c.grant()!=null)throw new IllegalArgumentException("AUTH_REVOKE_MUST_NOT_HAVE_GRANT");
  else if(!c.capabilityRevisions().isEmpty())throw new IllegalArgumentException("AUTH_CAPABILITY_REVISION_TARGET_INVALID");
 }
 private PolicyBundle basePolicy(Proposal q){
  return registry.load(q.policy().bundleId(),Long.parseLong(q.baseRef().substring(q.baseRef().lastIndexOf(':')+1)));
 }
 private Change withV1Defaults(Change change,PolicyBundle base){
  if(change.capabilityRevisions().isEmpty())return change;
  // An explicit v1 that resolves identically to the legacy request can use its existing idempotency key.
  var selected=new TreeMap<>(change.capabilityRevisions());
  var active=new HashMap<String,Long>();
  for(var c:base.capabilities())active.put(c.capabilityId(),c.descriptorRevision());
  selected.entrySet().removeIf(entry->entry.getValue()==1
      && active.getOrDefault(entry.getKey(),1L)==1);
  return new Change(change.operation(),change.grantId(),change.grant(),change.reason(),change.roleCatalogue(),selected);
 }
 private List<CapabilityDescriptor> selectDescriptors(Change change,List<CapabilityDescriptor> active){
  // A new capability defaults to v1, as for roles and the CSV rules, which add their own.
  String fresh=csvChange(change)||change.grant()==null?null:change.grant().capabilityId();
  boolean add=fresh!=null&&active.stream().noneMatch(c->c.capabilityId().equals(fresh));
  if(change.capabilityRevisions().isEmpty()&&!add)return active;
  var selected=new LinkedHashMap<String,CapabilityDescriptor>();
  for(var descriptor:active)selected.put(descriptor.capabilityId(),descriptor);
  if(add&&!change.capabilityRevisions().containsKey(fresh))selected.put(fresh,descriptors.require(fresh,1));
  new TreeMap<>(change.capabilityRevisions()).forEach((id,revision)->selected.put(id,descriptors.require(id,revision)));
  return List.copyOf(selected.values());
 }
 private Proposal load(UUID id,String tenant){
  return db.sql("select * from ouf_authorization.permission_proposal where proposal_id=:id and tenant_id=:tenant")
      .param("id",id).param("tenant",tenant).query((r,n)->{
       String before=r.getString("before_role_catalogue");
       return new Proposal(r.getObject("proposal_id",UUID.class),r.getString("tenant_id"),r.getString("proposed_by"),
           r.getString("request_hash"),r.getString("base_active_ref"),r.getString("base_hash"),r.getString("proposed_hash"),
           decode(r.getString("proposed_policy"),PolicyBundle.class),decode(r.getString("change_payload"),Change.class),
           before==null?null:decode(before,OufRoleCatalogue.Snapshot.class),r.getString("state"),r.getLong("revision"),
           r.getTimestamp("expires_at").toInstant(),r.getString("final_policy_ref"),r.getString("decided_by"),
           r.getString("review_feedback")==null?null:decode(r.getString("review_feedback"),Feedback.class));
      }).optional().orElseThrow(()->fail(HttpStatus.NOT_FOUND,"AUTH_PROPOSAL_NOT_FOUND"));
 }
 private String state(Proposal q){return q.state().equals("PENDING")&&!now().isBefore(q.expires())?"EXPIRED":q.state();}
 private String approvalPath(UUID id){
  if(publicOrigin==null||publicOrigin.isBlank())throw fail(HttpStatus.SERVICE_UNAVAILABLE,"AUTH_THS_ORIGIN_REQUIRED");
  var uri=java.net.URI.create(publicOrigin);
  if(!"https".equals(uri.getScheme())||uri.getHost()==null||uri.getRawUserInfo()!=null||uri.getRawQuery()!=null||uri.getRawFragment()!=null||(uri.getPath()!=null&&!uri.getPath().isEmpty()&&!uri.getPath().equals("/")))throw new IllegalStateException("invalid THS HTTPS origin");
  return publicOrigin.replaceAll("/+$","")+"/trusted-human/authorization/?proposal="+id;
 }
 private PermissionConstraintCatalogue.Assessment assessment(Proposal q){
  return constraints.assess(q.tenant(),q.beforeRoles(),q.change(),q.policy().grants());
 }
 private Receipt receipt(Proposal q){return new Receipt(q.id(),q.revision(),state(q),q.expires(),approvalPath(q.id()),q.finalRef(),assessment(q).warnings(),q.outcome(),q.feedback());}
 PolicyBundle compile(PrincipalContext p,PolicyBundle base,Change change,OufRoleCatalogue.Snapshot before,Instant time){
  if(!change.installation())return apply(p,base,change,before,time,null,Math.addExact(base.version(),1));
  var services=new HashSet<List<String>>();
  long version=Math.addExact(base.version(),1);
  var policy=base;
  var catalogue=before;
  for(var entry:change.entries()){
   if(!roleChange(entry)&&!csvChange(entry)){
    for(var old:base.grants())if(old.grantId().equals(entry.grantId())&&old.servicePrincipalId()==null)
     throw new IllegalArgumentException("AUTH_POLICY_SERVICE_REQUIRED");
   }
   policy=apply(p,policy,entry,catalogue,time,null,version);
   for(var g:affected(entry,p.tenantId(),policy)){
    if(!services.add(List.of(g.servicePrincipalId(),g.capabilityId())))throw new IllegalArgumentException("AUTH_POLICY_SERVICE_CONFLICT");
   }
   if(roleChange(entry))catalogue=entry.roleCatalogue();
   else if(!csvChange(entry)&&policy.capabilities().stream().noneMatch(d->d.capabilityId().equals(entry.grant().capabilityId())
       &&d.allowedActors().contains(PrincipalContext.ActorType.SERVICE)))throw new IllegalArgumentException("AUTH_POLICY_SERVICE_REQUIRED");
  }
  constraints.assess(p.tenantId(),before,change,policy.grants()).requireApplicable();
  return policy;
 }
 private PolicyBundle apply(PrincipalContext p,PolicyBundle active,Change change,OufRoleCatalogue.Snapshot beforeRoles,Instant time,PermissionExpiry.Plan plan,long version){
  var grantId=change.grantId();
  var previous=active.grants().stream().filter(g->g.grantId().equals(grantId)).findFirst();
  if(previous.isPresent()&&!p.tenantId().equals(previous.get().tenantId()))throw fail(HttpStatus.FORBIDDEN,"AUTH_OTHER_TENANT_GRANTS_PROTECTED");
  if(!csvChange(change)&&change.operation().equals("REVOKE")&&previous.isEmpty())throw fail(HttpStatus.NOT_FOUND,"AUTH_GRANT_NOT_FOUND");
  var grants=new ArrayList<>(active.grants());
  var capabilities=selectDescriptors(change,active.capabilities());
  if(plan!=null){
   grants=new ArrayList<>(plan.grants());
  }else if(csvChange(change)){
   if(previous.isPresent())throw new IllegalArgumentException("AUTH_CSV_ID_CONFLICT");
   template(change).replace(p.tenantId(),grants,change.grant());
   var selected=new LinkedHashMap<String,CapabilityDescriptor>();
   for(var descriptor:capabilities)selected.put(descriptor.capabilityId(),descriptor);
   if(change.grant()!=null)for(var grant:template(change).members(p.tenantId(),grants)){
    String cap=grant.capabilityId();
    var d=selected.computeIfAbsent(cap,key->descriptors.require(key,1));
    if(!d.allowedActors().equals(Set.of(PrincipalContext.ActorType.SERVICE)) || !CsvExecutionRule.scope(cap).equals(d.requiredScope())
        || !(cap.endsWith(".read")?"READ":"COMMAND").equals(d.operation()))throw new SecurityException();
   }
   capabilities=List.copyOf(selected.values());
  }else if(roleChange(change)){
   capabilities=roles.proposalCapabilities(change.roleCatalogue(),capabilities);
   var compiled=roles.compile(change.roleCatalogue(),p,capabilities);
   if(beforeRoles.equals(change.roleCatalogue())&&active.capabilities().equals(capabilities))throw fail(HttpStatus.CONFLICT,"AUTH_PROPOSAL_NO_CHANGE");
   grants.removeIf(g->g.tenantId().equals(p.tenantId())&&g.grantId().startsWith(OufRoleCatalogue.PREFIX));grants.addAll(compiled);
  }else{grants.removeIf(g->g.grantId().equals(grantId));if(change.grant()!=null)grants.add(change.grant());}
  var proposed=new PolicyBundle(active.bundleId(),version,time,capabilities,grants);
  if(!change.renewal()&&!csvChange(change))CsvDraftRule.preserve(active,proposed);
  CapabilityRevision.requirePublishable(proposed);
  constraints.assess(p.tenantId(),beforeRoles,change,proposed.grants()).requireApplicable();
  if(previous.isPresent()&&previous.get().equals(change.grant())&&active.capabilities().equals(capabilities))throw fail(HttpStatus.CONFLICT,"AUTH_PROPOSAL_NO_CHANGE");
  return proposed;
 }
 public record PermissionRow(Grant grant,String assignmentId,String role,String rule) {}
 public record PermissionPage(String policyRef,List<PermissionRow> rows,String nextAfter) {}
 public record RevocationRequest(String policyRef,String grantId,String reason,UUID requestId) {}

 private Map<String,OufRoleCatalogue.Assignment> assignments(String tenant,OufRoleCatalogue.Snapshot catalogue){
  var indexed=new HashMap<String,OufRoleCatalogue.Assignment>();
  for(var assignment:catalogue.assignments()){
   for(var role:catalogue.roles())if(role.roleId().equals(assignment.roleId()))
    for(var permission:role.permissions())
     indexed.put(OufRoleCatalogue.grantId(tenant,assignment,permission),assignment);
  }
  return indexed;
 }

 private PermissionRow permissionRow(Grant grant,Map<String,OufRoleCatalogue.Assignment> assignments){
  var assignment=assignments.get(grant.grantId());
  String rule=null;
  for(String id:List.of(CsvDraftRule.ID,CsvExecutionRule.ID))
   if(grant.grantId().startsWith(id+":"))rule=id;
  return new PermissionRow(grant,assignment==null?null:assignment.assignmentId(),
      assignment==null?null:assignment.roleId(),rule);
 }

 @Transactional public PermissionPage permissions(PrincipalContext p,String expected,String after){
  var active=review.authorized(p);
  if((after!=null||expected!=null)&&!ref(active).equals(expected))
   throw fail(HttpStatus.CONFLICT,"AUTH_ACTIVE_CHANGED_NEW_PROPOSAL_REQUIRED");
  var index=assignments(p.tenantId(),roles.current(p.tenantId()));
  var rows=active.grants().stream().filter(g->p.tenantId().equals(g.tenantId()))
      .filter(g->after==null||g.grantId().compareTo(after)>0)
      .sorted(Comparator.comparing(Grant::grantId)).limit(101).map(g->permissionRow(g,index)).toList();
  audit("READ_PERMISSIONS",p.tenantId(),p,ref(active));
  return new PermissionPage(ref(active),rows.stream().limit(100).toList(),rows.size()>100?rows.get(99).grant().grantId():null);
 }

 // Resolve the target from this exact tenant snapshot. No caller-supplied policy or role catalogue.
 @Transactional public Receipt proposeRevocation(PrincipalContext p,RevocationRequest request){
  var active=review.authorized(p);
  if(request.requestId()==null||!ref(active).equals(request.policyRef()))
   throw fail(HttpStatus.CONFLICT,"AUTH_ACTIVE_CHANGED_NEW_PROPOSAL_REQUIRED");
  var grant=active.grants().stream().filter(g->p.tenantId().equals(g.tenantId())&&g.grantId().equals(request.grantId()))
      .findFirst().orElseThrow(()->fail(HttpStatus.NOT_FOUND,"AUTH_GRANT_NOT_FOUND"));
  var catalogue=roles.current(p.tenantId());
  var row=permissionRow(grant,assignments(p.tenantId(),catalogue));
  Change change;
  if(row.assignmentId()!=null){
   roles.verifyManagedGrants(active);
   var kept=catalogue.assignments().stream().filter(item->!item.assignmentId().equals(row.assignmentId())).toList();
   change=new Change("REPLACE_ROLES",null,null,request.reason(),new OufRoleCatalogue.Snapshot(catalogue.issuer(),catalogue.roles(),kept));
  }else{
   change=new Change("REVOKE",row.rule()==null?grant.grantId():row.rule(),null,request.reason(),null);
  }
  return prepare(p,change,"ths-revoke:"+request.requestId(),active,false);
 }

 @Transactional public Receipt propose(PrincipalContext p,Change change,String idempotency){
  return prepare(p,change,idempotency,delegated(p,PROPOSE,"COMMAND"),false);
 }
 @Transactional public Receipt prepareInstallation(PrincipalContext p,Change change,String key){
  if(change==null||!change.installation())throw new IllegalArgumentException("AUTH_INSTALLATION_REQUIRED");
  return prepare(p,change,key,review.authorized(p),true);
 }
 @Transactional public Receipt installationStatus(PrincipalContext p,UUID id){
  var active=review.authorized(p);
  var q=load(id,p.tenantId());
  if(!q.subject().equals(p.subjectId())||!q.change().installation())throw fail(HttpStatus.NOT_FOUND,"AUTH_PROPOSAL_NOT_FOUND");
  return installationReceipt(q,active);
 }
 private Receipt installationReceipt(Proposal q,PolicyBundle active){
  if(state(q).equals("PENDING")&&(!q.baseRef().equals(ref(active))||!q.baseHash().equals(hash.of(active))))
   throw fail(HttpStatus.CONFLICT,"AUTH_ACTIVE_CHANGED_NEW_PROPOSAL_REQUIRED");
  return receipt(q);
 }
 private Receipt prepare(PrincipalContext p,Change change,String idempotency,PolicyBundle active,boolean administrative){
  validate(change,p);
  change.capabilityRevisions().values().forEach(CapabilityRevision::requirePublishable);
  if(idempotency==null||!idempotency.matches("[A-Za-z0-9_.:-]{1,128}"))throw new IllegalArgumentException("AUTH_IDEMPOTENCY_REQUIRED");
  var existing=db.sql("select proposal_id from ouf_authorization.permission_proposal where tenant_id=:tenant and proposed_by=:subject and idempotency_key=:key").param("tenant",p.tenantId()).param("subject",p.subjectId()).param("key",idempotency).query(UUID.class).optional();
  if(existing.isPresent()){
   var q=load(existing.get(),p.tenantId());
   var replay=change.capabilityRevisions().isEmpty()?change:withV1Defaults(change,basePolicy(q));
   if(!q.requestHash().equals(hash.of(replay)))throw fail(HttpStatus.CONFLICT,"AUTH_IDEMPOTENCY_CONFLICT");
   return administrative?installationReceipt(q,active):receipt(q);
  }
  change=withV1Defaults(change,active);
  var requestHash=hash.of(change);
  if(db.sql("select count(*) from ouf_authorization.permission_proposal where tenant_id=:tenant and state='PENDING' and expires_at>clock_timestamp()").param("tenant",p.tenantId()).query(Long.class).single()>=1000)
   throw new DomainFailure(HttpStatus.TOO_MANY_REQUESTS,"AUTH_PROPOSAL_LIMIT","AUTH_PROPOSAL_LIMIT",Map.of("retryable",true,"retryAfter",60));
  var beforeRoles=roles.current(p.tenantId());
  var time=now();
  var expires=time.plus(ReviewCardLifetime.checked(lifetime));
  PolicyBundle proposed;
  if(change.renewal()){
   roles.verifyManagedGrants(active);
   var plan=PermissionExpiry.plan(active,beforeRoles,p.tenantId(),time,change.from(),change.until(),maxDays);
   change=new Change(change.operation(),null,null,null,null,Map.of(),change.until(),plan.from());
   if(plan.from().isBefore(expires))expires=plan.from();
   proposed=apply(p,active,change,beforeRoles,time,plan,Math.addExact(active.version(),1));
  }else proposed=compile(p,active,change,beforeRoles,time);
  var baseHash=hash.of(active);
  var id=UUID.randomUUID();db.sql("insert into ouf_authorization.permission_proposal(proposal_id,tenant_id,proposed_by,idempotency_key,request_hash,base_active_ref,base_hash,proposed_hash,proposed_policy,change_payload,before_role_catalogue,expires_at) values(:id,:tenant,:subject,:key,:request,:base,:basehash,:hash,cast(:policy as jsonb),cast(:change as jsonb),cast(:before as jsonb),:expires)")
   .param("id",id).param("tenant",p.tenantId()).param("subject",p.subjectId()).param("key",idempotency).param("request",requestHash).param("base",ref(active)).param("basehash",baseHash).param("hash",proposalHash(proposed,change,beforeRoles,p.tenantId(),baseHash,expires)).param("policy",encode(proposed)).param("change",encode(change)).param("before",encode(beforeRoles)).param("expires",Timestamp.from(expires)).update();
  audit("PROPOSE_PERMISSION",id.toString(),p,ref(active));return receipt(load(id,p.tenantId()));
 }
 @Transactional public Receipt status(PrincipalContext p,UUID id){delegated(p,STATUS,"READ");var q=load(id,p.tenantId());if(!q.subject().equals(p.subjectId()))throw fail(HttpStatus.NOT_FOUND,"AUTH_PROPOSAL_NOT_FOUND");return receipt(q);}
 private List<Grant> affected(Change entry,String tenant,PolicyBundle policy){
  if(csvChange(entry))return template(entry).view(tenant,policy);
  if(roleChange(entry))return List.of();
  return policy.grants().stream().filter(g->g.grantId().equals(entry.grantId())).toList();
 }
 private int rows(OufRoleCatalogue.Snapshot catalogue){
  return catalogue.assignments().size()+catalogue.roles().stream().mapToInt(r->1+r.permissions().size()).sum();
 }
 private Entry entry(Proposal q,PolicyBundle base,Change change){
  var before=affected(change,q.tenant(),base);
  var after=affected(change,q.tenant(),q.policy());
  int size=roleChange(change)?rows(q.beforeRoles())+rows(change.roleCatalogue()):before.size()+after.size();
  return new Entry(change.operation(),change.grantId(),change.reason(),before,after,size);
 }
 @Transactional public Card card(PrincipalContext p,UUID id){
  review.authorized(p);
  var q=load(id,p.tenantId());
  var base=basePolicy(q);
  var before=base.grants().stream().filter(g->g.grantId().equals(q.change().grantId())).findFirst().orElse(null);
  var afterRoles=q.change().resultingRoles();
  var beforeRoles=afterRoles==null?null:q.beforeRoles();
  var entries=q.change().installation()?q.change().entries().stream().map(c->entry(q,base,c)).toList():null;
  var checks=assessment(q);
  var baseDescriptors=new HashSet<>(base.capabilities());
  var added=q.policy().capabilities().stream().filter(c->!baseDescriptors.contains(c)).toList();
  audit("READ_PERMISSION_CARD",id.toString(),p,q.baseRef());
  return new Card(q.id(),q.revision(),state(q),q.tenant(),q.subject(),q.change().reason(),q.baseRef(),q.proposedHash(),
      q.expires(),before,q.change().grant(),q.finalRef(),beforeRoles,afterRoles,added,checks.warnings(),checks.violations(),checks.truncated(),
      grantRevision(base,before),grantRevision(q.policy(),q.change().grant()),
      CsvDraftRule.ID.equals(q.change().grantId())?new CsvChange(csv.view(q.tenant(),base),csv.view(q.tenant(),q.policy())):null,
      CsvExecutionRule.ID.equals(q.change().grantId())?new CsvChange(execution.view(q.tenant(),base),execution.view(q.tenant(),q.policy())):null,
      q.change().renewal()?PermissionExpiry.summary(base,q.beforeRoles(),q.tenant(),q.policy().publishedAt(),q.change().from(),q.change().until(),revoked(base,q.tenant())):null,
      entries==null?null:entries.size(),entries,q.outcome());
 }
 private Long grantRevision(PolicyBundle policy,Grant grant){
  if(grant==null)return null;
  return policy.capabilities().stream().filter(c->c.capabilityId().equals(grant.capabilityId()))
      .findFirst().orElseThrow().descriptorRevision();
 }
 @Transactional public Receipt decide(PrincipalContext p,UUID id,long revision,Confirmation confirmation,boolean accept){
  var active=review.authorized(p);var q=load(id,p.tenantId());
  boolean installation=q.change().installation();
  var feedback=confirmation==null?null:confirmation.feedback();
  if(feedback!=null&&(accept||!installation||feedback.entry()<1||feedback.entry()>q.change().entries().size()
      ||feedback.comment()==null||feedback.comment().isBlank()||feedback.comment().length()>1000||feedback.comment().indexOf(0)>=0))
   throw new IllegalArgumentException("AUTH_FEEDBACK_INVALID");
  if((q.change().renewal()||installation)&&Objects.equals(feedback,q.feedback())&&q.revision()==revision+1&&q.state().equals(accept?"PUBLISHED":"REJECTED")
      &&confirmation!=null&&q.proposedHash().equals(confirmation.expectedHash())&&p.subjectId().equals(q.decidedBy()))return receipt(q);
  if(q.revision()!=revision)throw fail(HttpStatus.PRECONDITION_FAILED,"AUTH_STALE_ETAG");
  if(!q.state().equals("PENDING"))throw fail(HttpStatus.CONFLICT,"AUTH_PROPOSAL_ALREADY_DECIDED");
  if(!now().isBefore(q.expires()))throw fail(HttpStatus.GONE,"AUTH_PROPOSAL_EXPIRED");
  if(confirmation==null||!q.proposedHash().equals(confirmation.expectedHash())||!q.proposedHash().equals(proposalHash(q.policy(),q.change(),q.beforeRoles(),q.tenant(),q.baseHash(),q.expires())))throw fail(HttpStatus.CONFLICT,"AUTH_PROPOSAL_HASH_MISMATCH");
  String finalRef=null;
  if(accept){
   if(!q.baseRef().equals(ref(active))||!q.baseHash().equals(hash.of(active)))throw fail(HttpStatus.CONFLICT,"AUTH_ACTIVE_CHANGED_NEW_PROPOSAL_REQUIRED");
   if(installation){
    if(!Objects.equals(confirmation.shownEntries(),q.change().entries().size())||assessment(q).truncated())
     throw fail(HttpStatus.CONFLICT,"AUTH_REVIEW_INCOMPLETE");
    if(!roles.current(q.tenant()).equals(q.beforeRoles()))throw fail(HttpStatus.CONFLICT,"AUTH_ROLE_CATALOGUE_CHANGED");
    try{
     validate(q.change(),p);
     var rebuilt=compile(p,active,q.change(),q.beforeRoles(),q.policy().publishedAt());
     if(!rebuilt.equals(q.policy()))throw fail(HttpStatus.CONFLICT,"AUTH_CSV_WORKLOAD_CHANGED");
    }catch(IllegalArgumentException|SecurityException changed){
     throw fail(HttpStatus.CONFLICT,"AUTH_CSV_WORKLOAD_CHANGED");
    }
   }
   CapabilityRevision.requirePublishable(q.policy());
   if(csvChange(q.change())){
    var expected=new ArrayList<>(active.grants());
    template(q.change()).replace(q.tenant(),expected,q.change().grant());
    if(!expected.equals(q.policy().grants()))throw fail(HttpStatus.CONFLICT,"AUTH_CSV_WORKLOAD_CHANGED");
   }
   assessment(q).requireApplicable(); // Pending proposals may predate the release catalogue.
   var actor=new AuthorizationAdminService.Actor(p.subjectId(),p.tenantId(),"HUMAN",ref(active),UUID.randomUUID().toString(),p);
   PermissionExpiry.Plan renewal=null;
   if(q.change().renewal()){
    validate(q.change(),p);
    if(!roles.current(q.tenant()).equals(q.beforeRoles()))throw fail(HttpStatus.CONFLICT,"AUTH_ROLE_CATALOGUE_CHANGED");
    roles.verifyManagedGrants(active);
    renewal=PermissionExpiry.plan(active,q.beforeRoles(),q.tenant(),q.policy().publishedAt(),q.change().from(),q.change().until(),maxDays);
    renewal.verify(active,q.policy());
    roles.stage(renewal.catalogue(),p,ref(q.policy()),active.capabilities());
   }
   var catalogue=q.change().resultingRoles();
   if(catalogue!=null)roles.stage(catalogue,p,ref(q.policy()),q.policy().capabilities());
   var draft=admin.create(q.policy(),actor);
   if(installation&&!now().isBefore(q.expires()))throw fail(HttpStatus.GONE,"AUTH_PROPOSAL_EXPIRED");
   boolean confirmedCsv=csvChange(q.change())||installation&&q.change().entries().stream().anyMatch(PermissionProposalService::csvChange);
   var published=q.change().renewal()?admin.publishRenewal(draft.id(),draft.revision(),actor,renewal,q.expires())
       :confirmedCsv?admin.publishConfirmedCsv(draft.id(),draft.revision(),actor)
       :admin.publish(draft.id(),draft.revision(),actor);
   finalRef=ref(published.policy());
  }
  if(db.sql("update ouf_authorization.permission_proposal set state=:state,revision=revision+1,decided_by=:subject,final_policy_ref=:final,review_feedback=cast(:feedback as jsonb) where proposal_id=:id and state='PENDING' and revision=:revision")
   .param("revision",revision).param("feedback",feedback==null?null:encode(feedback)).param("state",accept?"PUBLISHED":"REJECTED").param("subject",p.subjectId()).param("final",finalRef).param("id",id).update()!=1)
   throw fail(HttpStatus.PRECONDITION_FAILED,"AUTH_STALE_ETAG");
  audit(feedback!=null?"REQUEST_PERMISSION_CHANGES":accept?"CONFIRM_PERMISSION":"REJECT_PERMISSION",id.toString(),p,ref(active));return receipt(load(id,p.tenantId()));
 }
}
