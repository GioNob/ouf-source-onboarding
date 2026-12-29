package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnProperty(name="ouf.onboarding.certificate-settings.enabled",havingValue="true")
public class CertificateSettings {
  public static final String MANAGE="ouf.certificate-settings.manage", READ="ouf.certificate-settings.read";
  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final ObjectReader reader;
  private final JsonNode fields, inventory;
  private final ObjectNode standard, empty;
  private final String report;

  public CertificateSettings(JdbcClient db,TransactionTemplate tx,ObjectMapper json,
      @Value("${ouf.onboarding.certificate-settings.rows}") String rows,
      @Value("${ouf.onboarding.certificate-settings.report:}") String report) throws IOException {
    this.db=db;
    this.tx=tx;
    this.report=report;
    reader=json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
        DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    fields=reader.readTree(new ClassPathResource("contracts/ouf.certificate-settings.v1.schema.json")
        .getContentAsByteArray()).at("/$defs/values/properties");
    standard=json.createObjectNode();
    fields.fields().forEachRemaining(e->standard.set(e.getKey(),e.getValue().get("default")));
    empty=json.createObjectNode();
    empty.putObject("defaults");
    empty.putObject("rows");
    inventory=reader.readTree(rows);
    check(inventory.isObject() && !inventory.isEmpty(),"Elenco certificati");
    inventory.fields().forEachRemaining(e->{
      var id=e.getKey();
      var spec=e.getValue();
      check(id.matches("[a-z][a-z0-9-]{0,62}"),"Nome certificato");
      if (id.equals("storage") || id.equals("storage-ca")) {
        check(spec.size()==2 && spec.path("days").isInt() && spec.path("advance").isInt()
            && spec.get("advance").asInt()>=7 && spec.get("advance").asInt()<spec.get("days").asInt(), "Deposito");
      } else check(Set.of("managed","watch").contains(spec.asText()),"Tipo di rinnovo");
    });
    check(inventory.has("storage")==inventory.has("storage-ca")
        && inventory.has("r3-provider")==inventory.has("r3-southbound"),"Coppia incompleta");
    validate(empty);
  }

  private static void check(boolean ok,String message) {
    if (!ok) throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_CERTIFICATE_LIMITS",message);
  }

  private void options(JsonNode values) {
    check(values.isObject(),"Impostazioni non valide.");
    values.fields().forEachRemaining(e->{
      var rule=fields.get(e.getKey());
      var value=e.getValue();
      check(rule!=null,"Campo sconosciuto.");
      if (rule.has("items")) {
        check(value.isArray() && value.size()>=rule.get("minItems").asInt() && value.size()<=rule.get("maxItems").asInt(),
            "Scrivi da 2 a 8 numeri.");
        int last=0;
        for (var n:value) {
          number(n,rule.get("items"));
          check(n.intValue()>last,"I numeri devono crescere, senza ripetizioni.");
          last=n.intValue();
        }
        check(!e.getKey().equals("alerts") || last>=7,"Prevedi almeno un avviso a 7 giorni o più.");
      } else number(value,rule);
    });
  }

  private static void number(JsonNode n,JsonNode rule) {
    check(n.isInt() && n.intValue()>=rule.get("minimum").asInt() && n.intValue()<=rule.get("maximum").asInt()
        && n.intValue()%rule.path("multipleOf").asInt(1)==0,"Controlla i limiti indicati accanto al campo.");
  }

  private static void duration(JsonNode values) {
    check(values.get("advance").asInt()<values.get("days").asInt(),"L’anticipo deve essere inferiore alla durata.");
  }

  // Same precedence and coupled renewals as settings.resolve. Only public scheduling facts enter Onboarding.
  public void validate(JsonNode value) {
    check(value.isObject() && value.size()==2 && value.path("rows").isObject(),"Impostazioni non valide.");
    var defaults=value.path("defaults");
    var rows=value.path("rows");
    options(defaults);
    duration(standard.deepCopy().setAll((ObjectNode)defaults));
    rows.fieldNames().forEachRemaining(id->check(inventory.has(id),"Certificato sconosciuto."));
    var effective=new HashMap<String,ObjectNode>();
    inventory.fields().forEachRemaining(e->{
      String id=e.getKey();
      var local=rows.has(id)?rows.get(id):empty.get("defaults");
      options(local);
      var merged=standard.deepCopy();
      if (id.equals("storage")) merged.setAll((ObjectNode)e.getValue());
      merged.setAll((ObjectNode)defaults);
      merged.setAll((ObjectNode)local);
      if ("watch".equals(e.getValue().asText()) || id.equals("storage-ca"))
        check(!local.has("days") && !local.has("advance"),"La durata e l’anticipo sono fissati dal custode.");
      else duration(merged);
      if (id.equals("storage")) {
        number(merged.get("days"),fields.get("days"));
        check(merged.get("days").asInt()<inventory.at("/storage-ca/advance").asInt(),
            "La durata del deposito deve essere inferiore all’anticipo della sua autorità.");
      }
      effective.put(id,merged);
    });
    for (String first:List.of("storage","r3-provider")) {
      if (!effective.containsKey(first)) continue;
      String second=first.equals("storage")?"storage-ca":"r3-southbound";
      var shared=new ArrayList<>(List.of("hourUTC","frequencyMinutes","windowStartUTC","windowHours","retryMinutes"));
      if (first.equals("r3-provider")) shared.addAll(List.of("days","advance"));
      for (String k:shared) check(effective.get(first).get(k).equals(effective.get(second).get(k)),
          first+" e "+second+" devono avere gli stessi tempi di rinnovo.");
    }
  }

  public record Change(int version,JsonNode from,JsonNode to,String by,String at) {}

  private JsonNode stored(String text) {
    try { return reader.readTree(text); }
    catch (IOException invalid) { throw new IllegalStateException("ONB_CERTIFICATE_INVALID"); }
  }

  private List<Change> history(String tenant,int limit) {
    return db.sql("""
        select version,previous_settings,settings,changed_by,changed_at from ouf_onboarding.certificate_settings
        where tenant_id=:t order by version desc limit :n
        """).param("t",tenant).param("n",limit).query((r,i)->new Change(r.getInt(1),stored(r.getString(2)),
            stored(r.getString(3)),r.getString(4),r.getTimestamp(5).toInstant().toString())).list();
  }

  private Change current(String tenant) {
    var changes=history(tenant,1);
    return changes.isEmpty()?new Change(0,empty,empty,"OUF",Instant.EPOCH.toString()):changes.getFirst();
  }

  private ObjectNode contract(JsonNode settings,String author,String date) {
    return ((ObjectNode)settings).deepCopy().put("schema","ouf.certificate-settings.v1").put("author",author).put("date",date);
  }

  public JsonNode download(String tenant) {
    var change=current(tenant);
    validate(change.to());
    return contract(change.to(),change.by(),change.at());
  }

  public Map<String,Object> page(String tenant) {
    var window=PageWindow.of(history(tenant,21),20);
    return Map.of("changes",window.items(),"historyTruncated",window.more(),
        "fields",fields,"inventory",inventory,"report",observations());
  }

  public void change(PrincipalContext actor,UUID key,int expected,JsonNode value) {
    validate(value);
    String tenant=actor.tenantId(), author=actor.subjectId();
    check(!author.isBlank() && author.codePointCount(0,author.length())<=128,"Autore non valido.");
    // settings.download caps the whole UTF-8 response. Reserve the full timestamp with PostgreSQL microseconds.
    check(contract(value,author,"yyyy-MM-ddTHH:mm:ss.SSSSSSZ").toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length<=65536,
        "Le impostazioni superano la dimensione consentita.");
    tx.executeWithoutResult(status->{
      var before=current(tenant);
      if (before.version()==expected) {
        check(!before.to().equals(value),"Nessuna modifica.");
        int added=db.sql("""
            insert into ouf_onboarding.certificate_settings
              (tenant_id,version,previous_settings,settings,changed_by,issuer,authentication_context_ref,command_key,changed_at)
            values(:t,:v,cast(:old as jsonb),cast(:new as jsonb),:by,:issuer,:auth,:key,
              greatest(clock_timestamp(),cast(:at as timestamptz)+interval '1 microsecond'))
            on conflict do nothing
            """).param("t",tenant).param("v",expected+1).param("old",before.to().toString()).param("new",value.toString())
            .param("by",author).param("issuer",actor.issuer()).param("auth",actor.authenticationContextRef())
            .param("key",key).param("at",before.at()).update();
        if (added==1) return;
      }
      // A lost response or simultaneous replay is safe only for the same actor, intent and base version.
      if (db.sql("""
          select version from ouf_onboarding.certificate_settings where tenant_id=:t and command_key=:key
            and version=:v and changed_by=:by and issuer=:issuer and settings=cast(:new as jsonb)
          """).param("t",tenant).param("key",key).param("v",expected+1).param("by",author).param("issuer",actor.issuer())
          .param("new",value.toString()).query(Integer.class).optional().isEmpty())
        throw new DomainFailure(HttpStatus.CONFLICT,"ONB_CERTIFICATE_STALE","Le impostazioni sono cambiate.");
    });
  }

  // Never return free text from the monitor, even when a report is malformed.
  Map<String,Object> observations() {
    if (report.isBlank()) return Map.of();
    var path=Path.of(report);
    if (!path.endsWith("scadenze.json") || !Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) return Map.of();
    try (var stream=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
      byte[] bytes=stream.readNBytes(1048577);
      if (bytes.length>1048576) return Map.of();
      var data=reader.readTree(bytes);
      var checked=Instant.parse(data.path("checkedAt").asText());
      var items=new TreeMap<String,Object>();
      data.path("items").fields().forEachRemaining(e->{
        if (!inventory.has(e.getKey())) return;
        var item=e.getValue();
        var level=item.path("level");
        String until=item.hasNonNull("until")?Instant.parse(item.get("until").asText()).toString():"";
        String state="in attesa".equals(item.path("phase").asText())?"In attesa":
            until.isEmpty()?"Da verificare":level.isNull()?"Valido":level.isInt() && level.asInt()==0?"Scaduto":
            level.isInt() && level.asInt()>0?"In scadenza":"Da verificare";
        items.put(e.getKey(),Map.of("state",state,"until",until));
      });
      return items.isEmpty()?Map.of():Map.of("checkedAt",checked.toString(),"items",items);
    } catch (IOException | DateTimeException invalid) { return Map.of(); }
  }
}
