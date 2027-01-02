package it.comune.trieste.ouf.onboarding.authorization;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ResourceContext;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.GrantConstraints;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

class PermissionConstraintCatalogueTest {
    private final ObjectMapper json = new ObjectMapper();
    private final PermissionConstraintCatalogue catalogue;

    PermissionConstraintCatalogueTest() throws Exception {
        catalogue = new PermissionConstraintCatalogue(json);
    }

    private static GrantConstraints levels(Set<String> values) {
        return new GrantConstraints("ALLOW", null, null, null, Map.of(), Set.of(), values, null, Set.of(), null);
    }

    private static OufRoleCatalogue.Snapshot snapshot(List<OufRoleCatalogue.Role> roles) {
        return new OufRoleCatalogue.Snapshot("fixture-issuer", roles, List.of());
    }

    private PermissionConstraintCatalogue.Assessment assess(OufRoleCatalogue.Snapshot before, List<OufRoleCatalogue.Role> roles) {
        var change = new PermissionProposalService.Change("REPLACE_ROLES", null, null, "fixture", snapshot(roles));
        return catalogue.assess("fixture-tenant", before, change, List.of());
    }

    private static OufRoleCatalogue.Role role(String roleId, String capability, Set<String> values) {
        return new OufRoleCatalogue.Role(roleId, roleId, List.of(new OufRoleCatalogue.Permission(capability, levels(values))));
    }

    @Test void malformedReleaseDataCannotBecomeAnEmptyDeclaration() {
        String valid = "{\"version\":1,\"capabilities\":{\"cap\":[]}}";
        for (String invalid : List.of(valid.replace("1", "2"), valid.replace("[]", "null"),
                valid.replace("[]", "[\"detailLevel\",\"detailLevel\"]"),
                valid.replace("\"cap\":[]", "\"cap\":[],\"cap\":[]"), valid + "{}")) {
            var input = new java.io.ByteArrayInputStream(invalid.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertThatThrownBy(() -> PermissionConstraintCatalogue.read(json, input))
                    .isInstanceOfAny(IllegalStateException.class, java.io.IOException.class);
        }
    }

    @Test void doubtPermissionsExistOnlyWithTheirPageAndAcceptTheLimitsThatUdpChecks() throws Exception {
        var registry = org.mockito.Mockito.mock(CapabilityRevisionRegistry.class);
        var release = new ReleaseCapabilityRegistration(registry, json);
        release.run(null);
        java.util.function.Supplier<List<String>> registered = () -> org.mockito.Mockito.mockingDetails(registry).getInvocations()
                .stream().map(call -> ((it.comune.trieste.ouf.authorization.AuthorizationPolicy.CapabilityDescriptor)
                        call.getArgument(1)).capabilityId()).filter(id -> id.startsWith("codelist.doubt.")).sorted().toList();
        assertThat(registered.get()).isEmpty();
        org.springframework.test.util.ReflectionTestUtils.setField(release, "codelistDoubts", true);
        release.run(null);
        assertThat(registered.get()).containsExactly("codelist.doubt.count", "codelist.doubt.decide", "codelist.doubt.read");
        try (var input = new ClassPathResource(PermissionConstraintCatalogue.RESOURCE).getInputStream()) {
            var declared = PermissionConstraintCatalogue.read(json, input);
            for (String id : registered.get())
                assertThat(declared.get(id)).containsExactlyInAnyOrder("dataAccessLabel", "propertyIri", "sourceRef");
        }
    }

    @Test void theQuestionAboutAnOriginalExistsOnlyWithTheCleanupThatAsksIt() throws Exception {
        var registry = org.mockito.Mockito.mock(CapabilityRevisionRegistry.class);
        var release = new ReleaseCapabilityRegistration(registry, json);
        String id = "ouf.udp.original-custody.read";
        java.util.function.LongSupplier registered = () -> org.mockito.Mockito.mockingDetails(registry).getInvocations().stream()
                .filter(call -> id.equals(((CapabilityDescriptor) call.getArgument(1)).capabilityId())).count();
        release.run(null);
        assertThat(registered.getAsLong()).isZero();
        org.springframework.test.util.ReflectionTestUtils.setField(release, "stagingCleanup", true);
        release.run(null);
        assertThat(registered.getAsLong()).isOne();
        try (var input = new ClassPathResource(PermissionConstraintCatalogue.RESOURCE).getInputStream()) {
            assertThat(PermissionConstraintCatalogue.read(json, input).get(id)).containsExactlyInAnyOrder("module", "sourceRef");
        }
    }

    @Test void everyReleasedSemanticAndOnboardingCapabilityHasAnExplicitDeclaration() throws Exception {
        for (String file : ReleaseCapabilityRegistration.CATALOGUES) {
            try (var input = new ClassPathResource(file).getInputStream()) {
                for (var entry : json.readTree(input)) {
                    if (!Set.of("semantic","onboarding").contains(entry.required("ownerRef").textValue())) continue;
                    String id = entry.required("descriptor").required("capabilityId").textValue();
                    var result = assess(snapshot(List.of()), List.of(role("reader", id, Set.of("TENANT_OPERATIONAL"))));
                    assertThat(result.warnings()).as(id).isEmpty();
                }
            }
        }
    }

    /** The published recovery role must pass the same check as any proposal. */
    @Test void thePublishedRecoveryRoleIsApplicable() throws Exception {
        com.fasterxml.jackson.databind.JsonNode published;
        try (var input = new ClassPathResource("authorization/managed-profile-recovery-role-v1.json").getInputStream()) {
            published = json.readTree(input);
        }
        var ids = new ArrayList<String>();
        for (var permission : published.required("permissions")) {
            String id = permission.required("capabilityId").textValue();
            ids.add(id);
            var levels = new HashSet<String>();
            permission.required("constraints").required("allowedDetailLevels").forEach(level -> levels.add(level.textValue()));
            var result = assess(snapshot(List.of()), List.of(role("recovery", id, levels)));
            assertThat(result.violations()).as(id).isEmpty();
            assertThat(result.warnings()).as(id).isEmpty();
        }
        assertThat(ids).contains("ouf.managed-source.preview", "ouf.managed-source.file.profile", "ouf.onboarding.quarantine.release");
    }

    @Test void labelsApplyAtTheDataDecisionOnly() {
        for (String id : List.of("ouf.onboarding.configuration.read","urban.object.search","urban.object.read",
                "urban.object.history.read","urban.geometry.read","urban.relationship.read",
                "lineage.object.read","lineage.property.read")) {
            for (String type : List.of("capability",id.startsWith("ouf.")?"published-configuration":"object")) {
                var constraints = new GrantConstraints("ALLOW",null,type,null,null,Set.of("RESTRICTED"),null,null,null,null);
                var role = new OufRoleCatalogue.Role("reader","Reader",List.of(new OufRoleCatalogue.Permission(id,constraints)));
                var assessment = assess(snapshot(List.of()),List.of(role));
                assertThat(assessment.warnings()).isEmpty();
                assertThat(assessment.violations()).hasSize(type.equals("capability")?1:0);
            }
        }
    }

    @Test void admissionCannotReleaseRestrictedDataAndDenyWins() {
        var now=java.time.Instant.parse("2026-01-01T00:00:00Z");
        for (String id:List.of("urban.object.search","ouf.onboarding.configuration.read")) {
            var actor=new PrincipalContext("reader","tenant",PrincipalContext.ActorType.HUMAN,null,
                    "acr","issuer","audience",Set.of(id));
            var descriptors=List.of(new CapabilityDescriptor(id,"READ",id,Set.of(actor.actorType())));
            var admission=new Grant("entry",id,"tenant","reader",null,null,now,now.plusSeconds(120));
            var entry=new ResourceContext("capability",null,"tenant",null,Map.of());
            String type=id.startsWith("ouf.")?"published-configuration":"object";
            var data=new ResourceContext(type,"object","tenant",null,
                    Map.of("sourceRef","source","dataAccessLabel","RESTRICTED"));
            var grants=new ArrayList<>(List.of(admission));
            java.util.function.BiPredicate<ResourceContext,java.time.Instant> allowed=(resource,time)->
                    AuthorizationPolicy.evaluate(new PolicyBundle("bundle",1,now,descriptors,grants),
                            actor,resource,id,"READ",time).allowed();
            assertThat(allowed.test(entry,now)).isTrue();
            assertThat(allowed.test(data,now)).isFalse();
            for (String effect:List.of("ALLOW","DENY")) {
                var constraints=new GrantConstraints(effect,null,type,null,Map.of("sourceRef","source"),
                        Set.of("RESTRICTED"),null,null,null,null);
                grants.add(new Grant(effect,id,"tenant","reader",null,null,now,now.plusSeconds(60),constraints));
                assertThat(allowed.test(data,now)).isEqualTo(effect.equals("ALLOW"));
                assertThat(allowed.test(data,now.plusSeconds(60))).isFalse();
                assertThat(allowed.test(new ResourceContext(type,"object","tenant",null,
                        Map.of("sourceRef","other","dataAccessLabel","RESTRICTED")),now)).isFalse();
            }
        }
    }

    @Test void tableDiscoveryCannotPromiseDetailLevelsOrDataLabels() {
        for (String id : List.of("ouf.semantic.discovery.row-classes","ouf.semantic.discovery.assess")) {
            var constraints = new GrantConstraints("ALLOW",null,null,null,null,Set.of("OPEN"),
                    Set.of("PUBLIC_OPERATIONAL"),null,null,null);
            var permission = new OufRoleCatalogue.Permission(id,constraints);
            var proposal = new OufRoleCatalogue.Role("reader","Reader",List.of(permission));
            var result = assess(snapshot(List.of()),List.of(proposal));
            assertThat(result.warnings()).isEmpty();
            assertThat(result.violations()).extracting(PermissionConstraintCatalogue.Finding::missingResourceAttribute)
                    .containsExactlyInAnyOrder("dataAccessLabel","detailLevel");
        }
    }

    @Test void comparisonUsesBothRoleAndCapabilityAndDetectsConstraintChanges() {
        var old = role("reader", "ouf.semantic.search", Set.of("PUBLIC_OPERATIONAL"));
        var changed = role("reader", "ouf.semantic.search", Set.of("TENANT_OPERATIONAL"));
        var additional = role("operator", "ouf.semantic.search", Set.of("PUBLIC_OPERATIONAL"));
        var result = assess(snapshot(List.of(old)), List.of(changed, additional));
        assertThat(result.violations()).extracting(PermissionConstraintCatalogue.Finding::role)
                .containsExactly("reader", "operator");
        assertThat(result.warnings()).isEmpty();
    }

    @Test void declaredDetailLevelAndEmptyListsNeedNoCorrection() {
        var result = assess(snapshot(List.of()), List.of(
                role("reviewer", "ouf.onboarding.quarantine.release", Set.of("TENANT_OPERATIONAL")),
                role("reader", "ouf.semantic.search", Set.of()),
                role("other", "undeclared", Set.of())));
        result.requireApplicable();
        assertThat(result.warnings()).isEmpty();
    }

    @Test void violationLimitReportsWhetherAnotherEntryWasOmitted() {
        var roles = new ArrayList<OufRoleCatalogue.Role>();
        for (int i = 0; i < 65; i++) roles.add(role("reader-" + i, "ouf.semantic.search", Set.of("PUBLIC_OPERATIONAL")));
        for (int count : List.of(64, 65)) {
            var result = assess(snapshot(List.of()), roles.subList(0, count));
            assertThat(result.violations()).hasSize(64);
            assertThatThrownBy(result::requireApplicable).isInstanceOfSatisfying(DomainFailure.class,
                    e -> assertThat(e.properties()).containsEntry("truncated", count > 64));
        }
    }
}
