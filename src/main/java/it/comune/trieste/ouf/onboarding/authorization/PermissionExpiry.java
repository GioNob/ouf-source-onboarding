package it.comune.trieste.ouf.onboarding.authorization;

import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.onboarding.authorization.OufRoleCatalogue.*;
import java.time.*;
import static it.comune.trieste.ouf.authorization.PermissionValidity.UNTIL_REVOKED;
import java.util.*;

public final class PermissionExpiry {
 private PermissionExpiry(){}
 public record Status(String policyRef,Instant checkedAt,Instant until,boolean common,Long daysRemaining,Integer level,List<Group> groups){}
 public record Group(Instant from,int count){}
 public record Unchanged(String label,Instant until){}
 public static final class InvalidExpiry extends IllegalArgumentException {
  public final List<Group> groups;
  InvalidExpiry(String code,List<Group> groups){super(code);this.groups=groups;}
 }
 public record Summary(int count,List<String> roles,Instant from,Instant until,List<Unchanged> unchanged,List<String> included,List<String> excluded){}
 record Plan(List<Grant> grants,Snapshot catalogue,Instant from){
  void verify(PolicyBundle base,PolicyBundle candidate){
   if(!base.bundleId().equals(candidate.bundleId())||Math.addExact(base.version(),1)!=candidate.version()
       ||!base.capabilities().equals(candidate.capabilities())||!grants.equals(candidate.grants()))
    throw new IllegalArgumentException("AUTH_RENEW_DATE_ONLY");
  }
 }
 private static boolean current(Instant start,Instant end,Instant at){
  return !UNTIL_REVOKED.equals(end)&&!start.isAfter(at)&&end.isAfter(at);
 }
 private static List<Group> dates(PolicyBundle base,Snapshot roles,String tenant,Instant at){
  var dates=new TreeMap<Instant,Integer>();
  for(var g:base.grants())if(tenant.equals(g.tenantId())&&current(g.validFrom(),g.validUntil(),at))dates.merge(g.validUntil(),1,Integer::sum);
  for(var a:roles.assignments())if(current(a.validFrom(),a.validUntil(),at))dates.putIfAbsent(a.validUntil(),0);
  return dates.entrySet().stream().map(e->new Group(e.getKey(),e.getValue())).toList();
 }
 static Status status(PolicyBundle base,Snapshot roles,String tenant,Instant at){
  var dates=dates(base,roles,tenant,at);
  String ref=base.bundleId()+":"+base.version();
  if(dates.isEmpty())return new Status(ref,at,null,false,null,null,dates);
  var remaining=Duration.between(at,dates.getFirst().from());
  long days=remaining.toDays()+(remaining.equals(Duration.ofDays(remaining.toDays()))?0:1);
  Integer level=null;
  for(int threshold:new int[]{7,14,30,60})if(days<=threshold){level=threshold;break;}
  return new Status(ref,at,dates.getFirst().from(),dates.size()==1,days,level,dates);
 }
 static Plan plan(PolicyBundle base,Snapshot roles,String tenant,Instant at,Instant requested,Instant until,int maxDays){
  var dates=dates(base,roles,tenant,at);
  Instant from=requested==null&&dates.size()==1?dates.getFirst().from():requested;
  if(from==null&&dates.size()>1)throw new InvalidExpiry("AUTH_RENEW_FROM_REQUIRED",dates);
  if(dates.stream().noneMatch(group->group.from().equals(from))||!until.isAfter(from)
      ||maxDays<1||until.isAfter(at.plus(Duration.ofDays(maxDays))))
   throw new InvalidExpiry("AUTH_RENEW_INVALID_EXPIRY",dates);
  var grants=base.grants().stream().map(g->
      tenant.equals(g.tenantId())&&from.equals(g.validUntil())&&current(g.validFrom(),g.validUntil(),at)
      ?new Grant(g.grantId(),g.capabilityId(),g.tenantId(),g.subjectId(),g.servicePrincipalId(),g.organizationId(),
          g.validFrom(),until,g.constraints()):g).toList();
  var assignments=roles.assignments().stream().map(a->from.equals(a.validUntil())&&current(a.validFrom(),a.validUntil(),at)
      ?new Assignment(a.assignmentId(),a.roleId(),a.subjectId(),a.externalRoleRef(),a.validFrom(),until):a).toList();
  return new Plan(grants,new Snapshot(roles.issuer(),roles.roles(),assignments),from);
 }
 private static String limits(GrantConstraints c){
  if(c==null)return "";
  var parts=new ArrayList<String>();
  if("DENY".equals(c.effect()))parts.add("Divieto");
  if(c.externalRoleRef()!=null)parts.add("Ruolo IAM "+c.externalRoleRef());
  if(c.resourceType()!=null)parts.add("Tipo di risorsa "+c.resourceType());
  if(c.resourceId()!=null)parts.add("Risorsa "+c.resourceId());
  c.resourceAttributes().forEach((key,value)->parts.add("Attributo "+key+" = "+value));
  if(!c.allowedDataLabels().isEmpty())parts.add("Etichette "+c.allowedDataLabels());
  if(!c.allowedDetailLevels().isEmpty())parts.add("Dettaglio "+c.allowedDetailLevels());
  if(c.requiredAcr()!=null)parts.add("Livello di accesso "+c.requiredAcr());
  if(!c.requiredAmr().isEmpty())parts.add("Metodi di accesso "+c.requiredAmr());
  if(c.maxAuthenticationAgeSeconds()!=null)parts.add("Accesso da non più di "+c.maxAuthenticationAgeSeconds()+" secondi");
  return parts.isEmpty()?"":" · "+String.join(" · ",parts);
 }
 static Summary summary(PolicyBundle base,Snapshot catalogue,String tenant,Instant at,Instant from,Instant until,List<String> revoked){
  var unchanged=new ArrayList<Unchanged>();
  var included=new ArrayList<String>();
  var excluded=new ArrayList<String>();
  var names=new TreeSet<String>();
  var services=new TreeMap<String,Integer>();
  var roles=new HashMap<String,Role>();
  for(var role:catalogue.roles())roles.put(role.roleId(),role);
  for(var a:catalogue.assignments()){
   if(UNTIL_REVOKED.equals(a.validUntil()))continue;
   var role=roles.get(a.roleId());
   var label=role.displayName()+" — "+Objects.requireNonNullElse(a.subjectId(),a.externalRoleRef())+" ("+role.permissions().size()+")";
   for(var permission:role.permissions())
    if(permission.constraints()!=null)label+=" · "+permission.capabilityId()+limits(permission.constraints());
   if(current(a.validFrom(),a.validUntil(),at)){
    if(!from.equals(a.validUntil())){unchanged.add(new Unchanged(label,a.validUntil()));continue;}
    names.add(role.displayName());
    included.add(label);
   }else excluded.add(label+(a.validFrom().isAfter(at)?" (non ancora attivo)":" (scaduto)"));
  }
  int count=0;
  for(var g:base.grants()){
   if(!tenant.equals(g.tenantId())||UNTIL_REVOKED.equals(g.validUntil()))continue;
   boolean live=current(g.validFrom(),g.validUntil(),at);
   boolean selected=live&&from.equals(g.validUntil());
   if(selected)count++;
   if(g.grantId().startsWith(OufRoleCatalogue.PREFIX))continue;
   String who=g.servicePrincipalId()!=null?"Servizio "+g.servicePrincipalId():
       g.subjectId()!=null?g.subjectId():g.constraints().externalRoleRef();
   if(g.organizationId()!=null&&!g.organizationId().isBlank())who+=" · Organizzazione "+g.organizationId();
   who+=limits(g.constraints());
   if(selected&&g.servicePrincipalId()!=null){
    String group=g.grantId().startsWith(CsvDraftRule.ID+":")?"Preparazione degli elenchi":
        g.grantId().startsWith(CsvExecutionRule.ID+":")?"Elaborazione e pubblicazione degli elenchi":"Scambio di dati tra servizi";
    services.merge(group+" — "+who,1,Integer::sum);
    continue;
   }
   String label=who+" — "+switch(g.capabilityId()){
    case "authorization.permissions.read" -> "Consultare i permessi";
    case "authorization.permissions.propose" -> "Proporre modifiche ai permessi";
    case "authorization.proposal.read" -> "Verificare le proposte";
    case "authorization.policy.admin" -> "Amministrare le autorizzazioni";
    default -> g.capabilityId();
   };
   if(selected)included.add(label);
   else if(live)unchanged.add(new Unchanged(label,g.validUntil()));
   else excluded.add(label+(g.validFrom().isAfter(at)?" (non ancora attivo)":" (scaduto)"));
  }
  services.forEach((group,n)->included.add(group+" ("+n+")"));
  revoked.stream().limit(200).forEach(id->excluded.add(id+" (revocato)"));
  if(revoked.size()>200)excluded.add("Altre revoche presenti nello storico");
  return new Summary(count,List.copyOf(names),from,until,unchanged,included,excluded);
 }
}
