package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import org.springframework.http.HttpStatus;

/** UDP owns the stable slug and distribution hash. Never derive them from an edited title. */
final class OpenDataObjects {
  private OpenDataObjects() {}

  static void current(boolean valid) {
    if(!valid) throw new DomainFailure(HttpStatus.PRECONDITION_FAILED,"OPEN_DATA_DRAFT_CHANGED","OPEN_DATA_DRAFT_CHANGED");
  }

  static void header(String name) {
    if("object_url".equals(name))
      throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"OPEN_DATA_RESERVED_HEADER","OPEN_DATA_RESERVED_HEADER");
  }

  static boolean compatible(JsonNode journal,OpenDataSettings settings) {
    return settings.objectUrlEnabled()?settings.publicBaseUrl().equals(journal.path("objectBase").textValue())
        :!journal.has("objectBase");
  }

  static ObjectNode validate(JsonNode journal,ObjectNode page,String part,JsonNode cursor) {
    var expected=JSON.createArrayNode().add("id").add("object_url");
    for(var column:journal.at("/rule/columns")) {
      var name=column.required("header").textValue();
      header(name);
      expected.add(name);
      if(column.at("/term/vocabularyRef").isTextual()) expected.add(name+"_uri").add(name+"_fino_al");
    }
    try {
      OpenData.checkedPage(page,expected,part,cursor,journal.required("draftHash"));
    } catch(IllegalArgumentException | DomainFailure mismatch) {
      current(false);
    }
    var ids=new HashSet<String>();
    String slug=journal.path("objectSlug").textValue();
    if(slug==null && journal.at("/state/number").asLong(-1)==0)
      slug=journal.at("/rule/name").textValue();
    for(var row:page.get("items")) {
      String id=row.get("id").textValue();
      current(ids.add(id));
      for(var value:row.get("values")) current(value.isTextual());
      var url=row.at("/values/0").textValue();
      if("FILE".equals(part)) {
        String prefix=journal.required("objectBase").asText()+"/",suffix="/oggetti/"+id;
        current(url!=null && url.startsWith(prefix) && url.endsWith(suffix)
            && url.length()>prefix.length()+suffix.length());
        var name=url.substring(prefix.length(),url.length()-suffix.length());
        current(name.length()<=80 && name.matches("[a-z0-9]+(-[a-z0-9]+)*")
            && !Set.of("catalogo","ente","ufficio").contains(name) && (slug==null || slug.equals(name)));
        slug=name;
      } else current("".equals(url));
    }
    return page;
  }

  // Empty fragments do not prove that the reviewer saw a public address.
  static boolean seen(ObjectNode journal,ObjectNode page,String part,JsonNode cursor) {
    if(!"FILE".equals(part)) return cursor.isNull();
    var url=page.at("/items/0/values/0").textValue();
    if(url!=null) {
      var name=url.substring(journal.required("objectBase").asText().length()+1,url.lastIndexOf("/oggetti/"));
      current(!journal.has("objectSlug") || name.equals(journal.get("objectSlug").textValue()));
      journal.put("objectSlug",name);
    }
    if(!cursor.isNull() && !hash(cursor).equals(journal.path("objectCursor").textValue())) return false;
    journal.remove("objectCursor");
    if(url==null) {
      if(page.hasNonNull("nextCursor")) journal.put("objectCursor",hash(page.get("nextCursor")));
      return false;
    }
    var first=hash(page.at("/items/0"));
    current(!journal.has("objectFirst") || first.equals(journal.get("objectFirst").textValue()));
    journal.put("objectFirst",first);
    return true;
  }
}
