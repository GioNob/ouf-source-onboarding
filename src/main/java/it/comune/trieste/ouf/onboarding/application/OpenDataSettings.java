package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import java.net.URI;
import java.util.*;
import org.springframework.boot.context.properties.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;

@ConfigurationProperties("ouf.onboarding.open-data")
record OpenDataSettings(Set<String> personRoots,Set<String> organizationRoots,Set<String> addressRoots,
    String publicBaseUrl,Map<String,String> offices,Map<String,String> themes,Map<String,String> frequencies,
    Map<String,String> hvdCategories,String reviewOffice,String license,
    Map<String,Map<String,String>> indexedChoices,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
    boolean objectUrlEnabled) {
  @Configuration(proxyBeanMethods=false)
  @ConditionalOnProperty(name="ouf.onboarding.open-data.object-url-enabled",havingValue="true")
  static class ObjectsRequireOpenData {
    ObjectsRequireOpenData(OpenDataSettings settings) {
      require(settings.objectUrlEnabled(),"OPEN_DATA_SETTINGS");
    }
  }

  @Configuration(proxyBeanMethods=false)
  @ConditionalOnProperty(name="ouf.onboarding.open-data.enabled",havingValue="true")
  @EnableConfigurationProperties(OpenDataSettings.class)
  static class Registration {}

  static final String THEME="http://publications.europa.eu/resource/authority/data-theme/";
  static final String FREQUENCY="http://publications.europa.eu/resource/authority/frequency/";
  static final String HVD="http://data.europa.eu/bna/";
  OpenDataSettings {
    var roots=roots(personRoots,organizationRoots,addressRoots);
    var base=URI.create(publicBaseUrl);
    require((!objectUrlEnabled || "/opendata".equals(base.getRawPath())) && !personRoots.isEmpty() && !organizationRoots.isEmpty() && !addressRoots.isEmpty()
        && roots.size()<=32 && roots.stream().allMatch(s->URI.create(s).isAbsolute())
        && "https".equals(base.getScheme()) && base.getHost()!=null && base.getUserInfo()==null
        && base.getRawFragment()==null && base.getRawQuery()==null && base.normalize().equals(base)
        && offices.containsKey(reviewOffice) && !themes.isEmpty() && frequencies.containsKey("IRREG")
        && !license.isBlank(),"OPEN_DATA_SETTINGS");
    publicBaseUrl=publicBaseUrl.replaceFirst("/+$","");
    hvdCategories=hvdCategories==null?Map.of():hvdCategories;
    indexedChoices=indexedChoices==null?Map.of():indexedChoices;
  }
  private static SortedSet<String> roots(Set<String> people,Set<String> organizations,Set<String> addresses) {
    var roots=new TreeSet<>(people);
    roots.addAll(organizations);
    roots.addAll(addresses);
    return roots;
  }
  SortedSet<String> roots() { return roots(personRoots,organizationRoots,addressRoots); }
}
