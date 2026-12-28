package it.comune.trieste.ouf.onboarding.authorization;

import static org.assertj.core.api.Assertions.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import java.util.*;
import java.time.*;
import org.junit.jupiter.api.Test;

class PermissionExpiryTest {
 private final Instant now=Instant.parse("2027-01-01T00:00:00Z");
 private final OufRoleCatalogue.Snapshot roles=new OufRoleCatalogue.Snapshot("issuer",List.of(),List.of());
 private Grant grant(String tenant,String id,String user,int days){
  return new Grant(id,"read",tenant,user,null,null,now.minusSeconds(1),now.plus(Duration.ofDays(days)));
 }
 private PolicyBundle policy(long version,Grant... grants){
  return new PolicyBundle("site",version,now,List.of(new CapabilityDescriptor("read","READ","read",
      Set.of(it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN,it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.SERVICE))),List.of(grants));
 }
 @Test void thresholdsUseExactRemainingDuration(){
  for(int days:new int[]{7,14,30,60}){
   var base=policy(1,grant("a","live","one",days));
   assertThat(PermissionExpiry.status(base,roles,"a",now).level()).isEqualTo(days);
   assertThat(PermissionExpiry.status(base,roles,"a",now.minusNanos(1)).level()).isNotEqualTo(Integer.valueOf(days));
  }
 }
 @Test void onlyExactGroupCanChange(){
  var temporary=grant("a","short","anna",1);
  var later=grant("a","long","luca",30);
  var foreign=grant("b","foreign","anna",7);
  var selected=grant("a","selected","mario",7);
  var service=new Grant("sync","read","a",null,"worker",null,now,later.validUntil());
  var base=policy(1,temporary,later,foreign,selected,service);
  var from=selected.validUntil();
  var until=now.plus(Duration.ofDays(10));
  var view=PermissionExpiry.status(base,roles,"a",now);
  assertThat(view.until()).isEqualTo(temporary.validUntil());
  assertThat(view.groups()).containsExactly(new PermissionExpiry.Group(temporary.validUntil(),1),
      new PermissionExpiry.Group(from,1),new PermissionExpiry.Group(later.validUntil(),2));
  for(Instant invalid:Arrays.asList(null,from.plusNanos(1)))
   assertThatIllegalArgumentException().isThrownBy(()->PermissionExpiry.plan(base,roles,"a",now,invalid,until,10));
  var plan=PermissionExpiry.plan(base,roles,"a",now,from,until,10);
  var renewed=grant("a","selected","mario",10);
  assertThat(plan.from()).isEqualTo(from);
  plan.verify(base,policy(2,temporary,later,foreign,renewed,service));
  var changedService=new Grant("sync","read","a",null,"worker",null,now,until);
  assertThatIllegalArgumentException().isThrownBy(()->plan.verify(base,policy(2,temporary,later,foreign,renewed,changedService)));
  assertThatIllegalArgumentException().isThrownBy(()->plan.verify(base,policy(2,temporary,later,grant("b","foreign","anna",10),renewed,service)));
  var summary=PermissionExpiry.summary(base,roles,"a",now,from,until,List.of());
  assertThat(summary.count()).isEqualTo(1);
  assertThat(summary.unchanged()).hasSize(3).anyMatch(item->item.label().contains("anna")&&item.until().equals(temporary.validUntil()));
  assertThatIllegalArgumentException().isThrownBy(()->plan.verify(base,policy(2,grant("a","short","anna",10),later,foreign,renewed,service)));
 }
 @Test void noResurrectionOrOtherChanges(){
  var expired=grant("a","past","one",0);
  var other=grant("b","foreign","two",30);
  var base=policy(1,expired,other,grant("a","live","one",7));
  var until=now.plus(Duration.ofDays(10));
  var plan=PermissionExpiry.plan(base,roles,"a",now,null,until,10);
  assertThat(plan.grants()).containsExactly(expired,other,grant("a","live","one",10));
  assertThatIllegalArgumentException().isThrownBy(()->plan.verify(base,policy(2,expired,other,grant("a","live","two",10))));
  assertThatIllegalArgumentException().isThrownBy(()->PermissionExpiry.plan(base,roles,"a",now,null,until,9));
  assertThatIllegalArgumentException().isThrownBy(()->PermissionExpiry.plan(base,roles,"a",now,null,now.plus(Duration.ofDays(7)),10));
  var view=PermissionExpiry.summary(base,roles,"a",now,now.plus(Duration.ofDays(7)),until,List.of("removed"));
  assertThat(view.excluded()).hasSize(2).anyMatch(s->s.contains("scaduto")).anyMatch(s->s.contains("revocato"));
 }
}
