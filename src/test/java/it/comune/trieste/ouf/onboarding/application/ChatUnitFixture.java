package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.JSON;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.util.*;

/** Keep the two identities separate, including in fixtures with a synthetic retained profile. */
public final class ChatUnitFixture {
  private ChatUnitFixture() {}

  /** The person sees the ordered names in THS and confirms this exact file and profile. */
  public static void confirmCsv(ManagedFileService files,UUID asset,UUID profile,String tenant,String subject) {
    var shown=files.csvHeader(asset,profile,tenant,subject);
    org.junit.jupiter.api.Assertions.assertFalse(shown.columns().isEmpty());
    files.confirmCsvHeader(asset,profile,tenant,subject,shown.fingerprint());
  }

  public static SourceUnitProfiles.Reference reference(ManagedFileService files, UUID asset, UUID profile,
      String tenant, String subject, String unit) {
    var actor=new PrincipalContext(subject,tenant,PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",
        Set.of("ouf.managed-source.preview"));
    var page=files.mcpUnitView(asset,profile,actor,"UNIT",unit,0,1,null);
    return new SourceUnitProfiles.Reference(profile,((Number)page.get("profileVersion")).intValue(),unit,
        (String)page.get("schemaHash"));
  }

  // Old workbooks are never exposed in chat. Exercise the mandate verifier with a structural
  // reference while the native file path continues to use the full retained sheet.
  public static SourceUnitProfiles.Reference sheet(ManagedFileService files, UUID asset, UUID profile,String ref) {
    var units=new SourceUnitProfiles(files.fileProfile(asset,profile),new CanonicalHash(JSON));
    var page=units.chatHeader(units.find(ref),ManagedFileContentInspector.XLSX);
    return new SourceUnitProfiles.Reference(profile,((Number)page.get("profileVersion")).intValue(),ref,
        (String)page.get("schemaHash"));
  }

  static ObjectNode proposal(ObjectNode command) {
    var wire=command.deepCopy();
    var basis=wire.withObject("/basis");
    basis.set("source",CodelistChatProjection.source(basis.required("source")));
    RowCsvReaderBinding.references(basis);
    return wire;
  }
}
