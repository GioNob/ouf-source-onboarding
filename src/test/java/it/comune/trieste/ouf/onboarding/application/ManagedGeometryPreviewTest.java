package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.authorization.LocalAuthorization;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.PrincipalContext.ActorType;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

class ManagedGeometryPreviewTest {
  private static final String PREVIEW="ouf.managed-source.preview";
  private static final Instant NOW=Instant.parse("2026-11-29T12:00:00Z");
  @TempDir Path temp;

  @Test void checksTheEffectiveLabelAndNeverOpensCustodyForADeniedGeometry() throws Exception {
    var json=new ObjectMapper().registerModule(new JavaTimeModule());
    var hashes=new CanonicalHash(json);
    var runtime=new LocalAuthorization(Clock.fixed(NOW,ZoneOffset.UTC),Duration.ofMinutes(5));
    UUID asset=UUID.randomUUID(), profile=UUID.randomUUID();
    var descriptor=new CapabilityDescriptor(PREVIEW,"preview",PREVIEW,Set.of(ActorType.HUMAN));
    var scope=new GrantConstraints("ALLOW",null,"managed-file-geometry",profile+"/layer:0",
        Map.of("assetId",asset.toString()),Set.of("OPEN"),Set.of(),null,Set.of(),null);
    var policy=new PolicyBundle("fixture",1,NOW,List.of(descriptor),List.of(
        new Grant("geometry",PREVIEW,"tenant-a","alice",null,null,NOW.minusSeconds(1),NOW.plusSeconds(60),scope),
        new Grant("metadata",PREVIEW,"tenant-a","bob",null,null,NOW.minusSeconds(1),NOW.plusSeconds(60))));
    byte[] payload=json.writeValueAsBytes(policy);
    Path path=Files.write(temp.resolve("policy.json"),payload);
    assertThat(runtime.refresh(new LocalAuthorization.BundleReference(path,"fixture",1,hashes.ofBytes(payload).substring(7),1))
        .installed()).isTrue();
    @SuppressWarnings("unchecked")
    ObjectProvider<ManagedFileObjectStore> objects=mock(ObjectProvider.class);
    var preview=new ManagedGeometryPreview(runtime,objects,hashes,json,"OPEN");
    var input=Map.<String,Object>of("layer","cameras","unitRef","layer:0","geometryColumn","geom","geometryType","POINT",
        "primaryKey","fid","srsId",4326,"sourceCrs","EPSG:4326","featureCount",2);
    var file=Map.<String,Object>of("asset_id",asset,"profile_id",profile,"version",1,"format","GEOPACKAGE",
        "metadata",Map.of("reader",GeoPackageFormatAdapter.READER,"layers",List.of(input)));
    var units=new SourceUnitProfiles(file,hashes);
    var unit=units.find("layer:0");
    var granted=principal("tenant-a","alice");
    var metadataOnly=principal("tenant-a","bob");
    assertThat(preview.allowed(granted,asset,profile,unit)).isTrue();
    assertThat(preview.allowed(metadataOnly,asset,profile,unit)).isFalse();
    assertThat(preview.allowed(principal("tenant-b","alice"),asset,profile,unit)).isFalse();
    assertThat(preview.allowed(granted,UUID.randomUUID(),profile,unit)).isFalse();
    assertThat(new ManagedGeometryPreview(runtime,objects,hashes,json,"").allowed(granted,asset,profile,unit)).isFalse();
    assertThat(new ManagedGeometryPreview(runtime,objects,hashes,json,"RESTRICTED").allowed(granted,asset,profile,unit)).isFalse();
    assertThat(units.geometryView(unit,preview.samples(Map.of(),unit,1,
        ()->preview.allowed(metadataOnly,asset,profile,unit)))).containsEntry("samples",List.of());
    verifyNoInteractions(objects);
    var extent=List.of("1","2","3","4");
    assertThat(preview.unitGeometry(granted,asset,profile,unit,extent))
        .containsEntry("extent",Map.of("minX",1d,"minY",2d,"maxX",3d,"maxY",4d));
    assertThat(preview.unitGeometry(metadataOnly,asset,profile,unit,extent)).doesNotContainKey("extent");
    assertThat(preview.unitGeometry(granted,asset,profile,unit,List.of("NaN","2","3","4"))).doesNotContainKey("extent");
    assertThat(unit.geometry()).doesNotContainKey("extent");
    assertThat(units.header(unit,ManagedFileContentInspector.GPKG).get("schemaHash"))
        .isEqualTo(units.geometryView(unit,List.of()).get("schemaHash"));
  }

  private static PrincipalContext principal(String tenant,String subject){
    return new PrincipalContext(subject,tenant,ActorType.HUMAN,null,"fixture","https://iam.example","ouf",Set.of(PREVIEW));
  }
}
