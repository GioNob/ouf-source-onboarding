package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.LocalAuthorization;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ResourceContext;
import it.comune.trieste.ouf.geopackage.GeoPackageReader;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public final class ManagedGeometryPreview {
  private static final String CAPABILITY="ouf.managed-source.preview";
  private final LocalAuthorization authorization;
  private final ObjectProvider<ManagedFileObjectStore> objects;
  private final CanonicalHash hashes;
  private final ObjectMapper json;
  private final String label;

  ManagedGeometryPreview(LocalAuthorization authorization,ObjectProvider<ManagedFileObjectStore> objects,
      CanonicalHash hashes,ObjectMapper json,
      @Value("${ouf.onboarding.files.gpkg.geometry-access-label:}") String label) {
    if(!label.isEmpty() && !Set.of("OPEN","ANONYMOUS","PERSONAL","SENSITIVE","RESTRICTED").contains(label))
      throw new IllegalArgumentException("Invalid GeoPackage intake geometry access label");
    this.authorization=authorization;
    this.objects=objects;
    this.hashes=hashes;
    this.json=json;
    this.label=label;
  }

  boolean allowed(PrincipalContext principal,UUID asset,UUID profile,SourceUnitProfiles.Unit unit) {
    if(principal==null || label.isEmpty() || !unit.layer() || !unit.ready()) return false;
    var resource=new ResourceContext("managed-file-geometry",profile+"/"+unit.ref(),principal.tenantId(),null,
        Map.of("assetId",asset.toString(),"unitRef",unit.ref(),"geometryColumn",(String)unit.evidence().get("geometryColumn"),
            "dataAccessLabel",label,"requiresDataAccessLabel","true","requiresExplicitDataAccessLabelGrant","true"));
    try {
      var snapshot=authorization.currentSnapshot();
      var descriptor=snapshot.bundle().capabilities().stream().filter(cap -> CAPABILITY.equals(cap.capabilityId())).findFirst();
      return descriptor.isPresent()
          && authorization.evaluate(snapshot,principal,resource,CAPABILITY,descriptor.get().operation()).allowed();
    } catch(SecurityException denied) {
      return false;
    }
  }

  Map<String,Object> unitGeometry(PrincipalContext principal,UUID asset,UUID profile,SourceUnitProfiles.Unit unit,
      List<String> extent) {
    var geometry=unit.geometry();
    if(extent==null || extent.size()!=4 || !allowed(principal,asset,profile,unit)) return geometry;
    try {
      var bbox=new LinkedHashMap<String,Double>();
      var names=List.of("minX","minY","maxX","maxY");
      for(int i=0;i<names.size();i++){
        double value=Double.parseDouble(extent.get(i));
        if(!Double.isFinite(value)) return geometry;
        bbox.put(names.get(i),value);
      }
      geometry.put("extent",bbox);
    } catch(NumberFormatException ignored) {
      // An invalid retained bound is omitted.
    }
    return geometry;
  }

  List<Map<String,Object>> samples(Map<String,Object> asset,SourceUnitProfiles.Unit unit,int limit,BooleanSupplier allowed) {
    if(!allowed.getAsBoolean()) return List.of();
    var evidence=unit.evidence();
    try(var reader=GeoPackageReader.open(() -> verifiedBytes(asset))) {
      if(!allowed.getAsBoolean()) return List.of();
      var samples=reader.samples(unit.name(),(String)evidence.get("geometryColumn"),(String)evidence.get("primaryKey"),
          ((Number)evidence.get("srsId")).intValue(),limit,json,allowed);
      // Three samples of at most 8 KiB each leave room for the fixed-size response envelope.
      return allowed.getAsBoolean()?samples:List.of();
    } catch(GeoPackageReader.Failure e) {
      throw GeoPackageFormatAdapter.failure(e);
    }
  }

  private byte[] verifiedBytes(Map<String,Object> asset) {
    var store=objects.getIfAvailable();
    if(store==null) throw unavailable();
    long size=((Number)asset.get("size_bytes")).longValue();
    byte[] bytes;
    try {
      bytes=store.read((String)asset.get("staging_ref"),size);
    } catch(ManagedFileObjectReadFailure e) {
      if(e.retryable()) throw unavailable();
      throw reconciliation();
    }
    if(bytes.length!=size || !hashes.ofBytes(bytes).equals(asset.get("content_hash")))
      throw reconciliation();
    return bytes;
  }

  private static DomainFailure unavailable() {
    return new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"ONB_GPKG_PREVIEW_UNAVAILABLE","GeoPackage preview custody unavailable");
  }

  private static DomainFailure reconciliation() {
    return new DomainFailure(HttpStatus.CONFLICT,"ONB_PROFILE_INPUT_RECONCILIATION_REQUIRED","Cannot verify staged asset against the profile");
  }
}
