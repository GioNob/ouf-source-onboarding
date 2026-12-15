package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowV2.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;

/** Closed THS request. A separate declaration identifies the reviewed ordinals, never cell values. */
public final class RowCsvAccess {
  public static final String CHECKED="X-OUF-CSV-Personal-Checked";
  public static final String PERSONAL="CSV_PERSONAL_REVIEW_REQUIRED";
  public record Command(String configurationHash,int expectedVersion,UUID key,List<Integer> open,List<Integer> checked) {}

  public static Command parseCommand(byte[] bytes,String declaration) {
    if (bytes.length>16384) throw new DomainFailure(HttpStatus.PAYLOAD_TOO_LARGE,INVALID_SELECTION,INVALID_SELECTION);
    try {
      var body=parse(bytes);
      var hash=body.path("configurationHash").asText("");
      var key=body.path("commandKey").asText("");
      var version=body.path("expectedVersion");
      require(body.size()==4 && hash.matches("sha256:[a-f0-9]{64}") && version.isInt() && version.intValue()>0
          && key.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}"),INVALID_SELECTION);
      var open=ordinals(body.path("openOrdinals"));
      var checked=List.<Integer>of();
      if (declaration!=null) {
        require(declaration.length()<=5120 && declaration.matches("[0-9,]+"),INVALID_SELECTION);
        checked=ordinals(JSON.readTree("["+declaration+"]"));
        require(open.containsAll(checked),INVALID_SELECTION);
      }
      return new Command(hash,version.intValue(),UUID.fromString(key),open,checked);
    } catch (IllegalArgumentException | java.io.IOException invalid) {
      throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,INVALID_SELECTION,INVALID_SELECTION);
    }
  }

  private static List<Integer> ordinals(JsonNode array) {
    require(array.isArray() && array.size()<=1024,INVALID_SELECTION);
    var out=new ArrayList<Integer>();
    for (var item:array) {
      require(item.isInt() && item.intValue()>=0 && (out.isEmpty() || item.intValue()>out.getLast()),INVALID_SELECTION);
      out.add(item.intValue());
    }
    return List.copyOf(out);
  }

  static ObjectNode revise(ObjectNode basis,Command cmd,JsonNode warnings) {
    require(columnPolicy(basis),"ACCESS_POLICY_REQUIRED");
    csvAccess(basis,false);
    var next=basis.deepCopy();
    var leaves=RowModel.index(next.at("/plan/leaves"),"field");
    var header=next.at("/source/projection/header");
    var selected=new HashSet<>(cmd.open());
    var reviewed=new HashSet<>(cmd.checked());
    for (int i=0;i<header.size();i++) {
      String field=header.get(i).asText();
      var leaf=(ObjectNode)leaves.get(field);
      boolean open=selected.remove(i);
      if (open) {
        require(openable(leaf),INVALID_SELECTION);
        require(!warnings.has(field) || reviewed.contains(i),PERSONAL);
      }
      leaf.put("dataAccessLabel",open?"OPEN":"RESTRICTED").put("accessReason",open?OPEN_REASON:RESTRICTED_REASON);
    }
    require(selected.isEmpty(),INVALID_SELECTION);
    csvAccess(next,false);
    if (basis.equals(next)) return basis;
    return next.put("revision",Math.addExact(basis.required("revision").intValue(),1));
  }

  private static final Pattern HEADER=Pattern.compile(
      "(?iu)(?:^|[^\\p{L}])(?:e[ _-]?mail|posta elettronica|telefono|tel|cellulare|fax|recapito|phone|mobile|"
      +"codice[ _-]?fiscale|cf|iban|nome|cognome|nominativo|name|surname|first[ _-]?name|last[ _-]?name)(?:$|[^\\p{L}])");
  private static final Pattern FISCAL=Pattern.compile("(?i)[a-z]{6}[0-9lmnpqrstuv]{2}[a-z][0-9lmnpqrstuv]{2}[a-z][0-9lmnpqrstuv]{3}[a-z]");
  private static final Pattern IBAN=Pattern.compile("(?i)[a-z]{2}\\d{2}(?: ?[a-z0-9]){11,30}");
  private static final Pattern PHONE=Pattern.compile("(?=.{7,28}$)(?=(?:\\D*\\d){7,15}\\D*$)\\+?[\\d ()./-]+");
  private static final Pattern NAME=Pattern.compile("\\p{Lu}[\\p{L}’'-]+(?: +\\p{Lu}[\\p{L}’'-]+){1,4}");

  static String warning(String field,Iterator<String> values) {
    if (HEADER.matcher(field.replaceAll("(\\p{Ll})(\\p{Lu})","$1 $2")).find())
      return "L’intestazione suggerisce un dato personale.";
    while (values.hasNext()) {
      String value=values.next().strip();
      if (value.contains("@") && value.contains(".")) return "Possibile indirizzo di posta elettronica.";
      if (value.length()>128) continue;
      if (FISCAL.matcher(value).matches()) return "Possibile codice fiscale.";
      if (IBAN.matcher(value).matches()) return "Possibile IBAN.";
      if (PHONE.matcher(value).matches()) return "Possibile numero di telefono.";
      if (NAME.matcher(value).matches()) return "Possibile nome e cognome.";
    }
    return null;
  }
}
