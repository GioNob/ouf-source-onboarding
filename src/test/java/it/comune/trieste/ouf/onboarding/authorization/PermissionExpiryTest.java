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
      Set.of(it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN))),List.of(grants));
 }
 @Test void thresholdsUseExactRemainingDuration(){
  for(int days:new int[]{7,14,30,60}){
   var base=policy(1,grant("a","live","one",days));
   assertThat(PermissionExpiry.status(base,roles,"a",now).level()).isEqualTo(days);
   assertThat(PermissionExpiry.status(base,roles,"a",now.minusNanos(1)).level()).isNotEqualTo(Integer.valueOf(days));
  }
 }
 @Test void noResurrectionOrOtherChanges(){
  var expired=grant("a","past","one",0);
  var other=grant("b","foreign","two",30);
  var base=policy(1,expired,other,grant("a","live","one",7));
  var until=now.plus(Duration.ofDays(10));
  var plan=PermissionExpiry.plan(base,roles,"a",now,until,10);
  assertThat(plan.grants()).containsExactly(expired,other,grant("a","live","one",10));
  assertThatIllegalArgumentException().isThrownBy(()->plan.verify(base,policy(2,expired,other,grant("a","live","two",10))));
  assertThatIllegalArgumentException().isThrownBy(()->PermissionExpiry.plan(base,roles,"a",now,until,9));
  assertThatIllegalArgumentException().isThrownBy(()->PermissionExpiry.plan(base,roles,"a",now,now.plus(Duration.ofDays(7)),10));
  var view=PermissionExpiry.summary(base,roles,"a",now,until,List.of("removed"));
  assertThat(view.excluded()).hasSize(2).anyMatch(s->s.contains("scaduto")).anyMatch(s->s.contains("revocato"));
 }
}
