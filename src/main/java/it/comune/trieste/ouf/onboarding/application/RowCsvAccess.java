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
  static final String CONFLICT="CSV_PROPERTY_ACCESS_CONFLICT";
  public static final String PERSONAL="CSV_PERSONAL_REVIEW_REQUIRED";
  interface ReviewCommand { String configurationHash(); int expectedVersion(); UUID key(); }
  public record Command(String configurationHash,int expectedVersion,UUID key,List<Integer> open,List<Integer> checked) implements ReviewCommand {}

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

  static void checkOpening(JsonNode leaf,boolean open,boolean checked,JsonNode warnings) {
    if (!open) return;
    require(openable(leaf),INVALID_SELECTION);
    require(!warnings.has(leaf.path("field").asText()) || checked,PERSONAL);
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
      checkOpening(leaf,open,reviewed.contains(i),warnings);
      leaf.put("dataAccessLabel",open?"OPEN":"RESTRICTED").put("accessReason",open?OPEN_REASON:RESTRICTED_REASON);
    }
    require(selected.isEmpty(),INVALID_SELECTION);
    var properties=new RowCsvCompiler.PropertyIndex();
    for(var leaf:leaves.values())
      if("INCLUDE".equals(leaf.path("action").asText()) && !RowLocalKey.technical(leaf)) properties.add(leaf);
    csvAccess(next,false);
    if (basis.equals(next)) return basis;
    ((ObjectNode)next.get("plan")).remove("change");
    return next.put("revision",Math.addExact(basis.required("revision").intValue(),1));
  }

  static void authority(boolean active,boolean human) {
    if (!active || !human) throw new SecurityException();
  }

  static void sameIntent(String digest,String prior) {
    if (!digest.equals(prior)) throw SourceApiConversation.conflict("IDEMPOTENCY_KEY_REUSE");
  }

  static void current(ReviewCommand command,int version,String hash) {
    if (version!=command.expectedVersion() || !hash.equals(command.configurationHash())) throw RowModelArchive.stale();
  }

  static String proposalHash(ObjectNode origin,String sent,String previous,Command cmd,ObjectNode next) {
    return proposalHash(origin,sent,previous,cmd,next,null);
  }

  static String proposalHash(ObjectNode origin,String sent,String previous,Command cmd,ObjectNode next,JsonNode saved) {
    var proposal=origin.deepCopy();
    CodelistPractice.reset(proposal,saved);
    proposal.set("source",CodelistChatProjection.source(origin.required("source")));
    // Undo previousBasis only for the correction that started this access history.
    if (proposal.at("/plan/change") instanceof ObjectNode change && previous!=null && !hash(proposal).equals(sent))
      change.put("previousBasisHash",previous);
    require(hash(proposal).equals(sent),"CODELIST_PIN");
    csvAccess(proposal,true);
    // MCP keeps the original catalog. Only the executable basis can be repinned.
    return hash(selection(proposal,cmd.open(),next));
  }

  private static ObjectNode selection(ObjectNode origin,List<Integer> open,ObjectNode next) {
    var selected=revise(origin,new Command(null,0,null,open,List.of()),JSON.createObjectNode());
    // Closing every column returns the unchanged origin from revise.
    if (selected==origin) selected=origin.deepCopy();
    selected.set("revision",next.required("revision"));
    ((ObjectNode)selected.required("plan")).remove("change");
    return selected;
  }

  static void checkRevision(ObjectNode origin,JsonNode access,ObjectNode next) {
    if (!hash(origin).equals(access.path("originBasisHash").asText())
        || !origin.path("revision").equals(access.get("originRevision"))) throw RowModelArchive.stale();
    var expected=selection(origin,ordinals(access.path("openOrdinals")),next);
    useCatalog(expected,next.required("catalog"));
    if (CodelistPractice.present(expected)) CodelistPractice.copyVerification(expected,next);
    if (origin.path("revision").asInt()>=next.path("revision").asInt() || !expected.equals(next))
      throw RowModelArchive.stale();
  }

  static void useCatalog(ObjectNode basis,JsonNode catalog) {
    var before=basis.required("catalog");
    if (before.equals(catalog)) return;
    var oldSuffix="@"+before.required("publicationSetId").textValue();
    var newSuffix="@"+catalog.required("publicationSetId").textValue();
    for (String section:List.of("valueMaps","leaves")) {
      for (var entry:basis.path("plan").path(section)) {
        if (!entry.has("valueMapRef")) continue;
        var ref=entry.required("valueMapRef").textValue();
        require(ref!=null && ref.endsWith(oldSuffix),"MAP_PIN");
        ((ObjectNode)entry).put("valueMapRef",ref.substring(0,ref.length()-oldSuffix.length())+newSuffix);
      }
    }
    basis.set("catalog",catalog);
  }

  private static final Pattern HEADER=Pattern.compile(
      "(?iu)(?:^|[^\\p{L}])(?:e[ _-]?mail|posta elettronica|telefono|tel|cellulare|fax|recapito|phone|mobile|"
      +"codice[ _-]?fiscale|cf|iban|nome|cognome|nominativo|name|surname|first[ _-]?name|last[ _-]?name)(?:$|[^\\p{L}])");
  private static final Pattern FISCAL=Pattern.compile("(?i)[a-z]{6}[0-9lmnpqrstuv]{2}[a-z][0-9lmnpqrstuv]{2}[a-z][0-9lmnpqrstuv]{3}[a-z]");
  private static final Pattern IBAN=Pattern.compile("(?i)[a-z]{2}\\d{2}(?: ?[a-z0-9]){11,30}");
  private static final Pattern PHONE=Pattern.compile("(?=.{7,28}$)(?=(?:\\D*\\d){7,15}\\D*$)\\+?[\\d ()./-]+");
  private static final Pattern NAME=Pattern.compile("\\p{Lu}[\\p{L}’'-]+(?: +\\p{Lu}[\\p{L}’'-]+){1,4}");

  private static final Pattern DATE=Pattern.compile("([0-9]{4}|[0-9]{1,2})([-./])([0-9]{1,2})\\2([0-9]{4}|[0-9]{1,2})");
  private static boolean calendarDate(String value) {
    var m=DATE.matcher(value);
    if (!m.matches()) return false;
    boolean iso=m.group(1).length()==4;
    if (iso ? m.group(4).length()==4 : m.group(4).length()!=4) return false;
    try {
      java.time.LocalDate.of(Integer.parseInt(m.group(iso?1:4)),Integer.parseInt(m.group(3)),
          Integer.parseInt(m.group(iso?4:1)));
      return true;
    } catch (java.time.DateTimeException invalid) {
      return false;
    }
  }

  private static final String NAMES="Possibile nome e cognome";

  static boolean names(JsonNode warnings) {
    for (var text:warnings) if (text.asText().startsWith(NAMES)) return true;
    return false;
  }

  /** The shape of a name says nothing about a value found in a closed official list. It still does for the others. */
  static ObjectNode unrecognized(ObjectNode warnings,JsonNode summaries) {
    var out=warnings.deepCopy();
    for (var summary:summaries) {
      String field=summary.path("field").asText();
      if (!out.path(field).asText().startsWith(NAMES)) continue;
      var distinct=summary.path("distinct");
      long total=distinct.path("total").asLong()-distinct.path("missing").asLong();
      long known=distinct.path(distinct.has("positive")?"positive":"matched").asLong(), rest=total-known;
      if (known<=0) continue;
      if (rest==0) out.remove(field);
      else out.put(field,NAMES+" fra i valori che l’elenco ufficiale non riconosce: "+rest+
          (rest==1?" valore diverso":" valori diversi")+" su "+total+".");
    }
    return out;
  }

  static String warning(String field,Iterator<String> values) {
    return warning(field,values,false);
  }

  static String warning(String field,Iterator<String> values,boolean dateReader) {
    if (HEADER.matcher(field.replaceAll("(\\p{Ll})(\\p{Lu})","$1 $2")).find())
      return "L’intestazione suggerisce un dato personale.";
    boolean dateSignal=false, otherValue=false;
    int names=0, total=0;
    while (values.hasNext()) {
      String value=values.next().strip();
      if (value.contains("@") && value.contains(".")) return "Possibile indirizzo di posta elettronica.";
      if (value.isEmpty()) continue;
      total++;
      if (value.length()>128) { otherValue=true; continue; }
      if (FISCAL.matcher(value).matches()) return "Possibile codice fiscale.";
      if (IBAN.matcher(value).matches()) return "Possibile IBAN.";
      if (PHONE.matcher(value).matches()) {
        if (!calendarDate(value)) return "Possibile numero di telefono.";
        dateSignal=true;
        continue;
      }
      otherValue=true;
      if (NAME.matcher(value).matches()) names++;
    }
    if (names>0) return NAMES+". Valori diversi con questa forma: "+names+" su "+total+".";
    // Keep the personal review gate even when the number pattern only matched dates.
    if (!dateSignal) return null;
    return dateReader || !otherValue ? "Verifica che le date non siano dati personali."
        : "Possibile numero di telefono.";
  }
}
