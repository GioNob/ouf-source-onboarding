package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Drive the real geometry read and MVC advice without a DB or a globally scanned test endpoint. */
public final class InstallerGeometryPreviewFixture {
  public static Object controller(ManagedFileObjectStore store) {
    var beans = new DefaultListableBeanFactory();
    beans.registerSingleton("store", store);
    var json = new ObjectMapper();
    var preview = new ManagedGeometryPreview(null, beans.getBeanProvider(ManagedFileObjectStore.class),
        new CanonicalHash(json), json, "OPEN");
    var unit = new SourceUnitProfiles.Unit("layer:0", "LAYER", "fixture", Map.of(), List.of(), List.of(), Map.of());
    @RestController
    class Preview {
      @GetMapping("/fixture/preview")
      public Object samples() {
        return preview.samples(Map.of("staging_ref", "object://staging/a.gpkg", "size_bytes", 3), unit, 1, () -> true);
      }
    }
    return new Preview();
  }
}
