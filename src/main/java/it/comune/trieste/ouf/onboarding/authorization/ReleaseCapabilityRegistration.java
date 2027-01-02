package it.comune.trieste.ouf.onboarding.authorization;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.CapabilityDescriptor;
import it.comune.trieste.ouf.authorization.PrincipalContext.ActorType;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.io.IOException;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.boot.ApplicationArguments;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Release input is bundled with the application. It has no publication authority. */
@Component
public class ReleaseCapabilityRegistration {
    static final List<String> CATALOGUES = List.of(
            "catalogue/chatbot-source-review-capabilities.json",
            "catalogue/r4a-semantic-human-capabilities.json",
            "catalogue/semantic-table-discovery-capabilities.json",
            "catalogue/file-expiry-capabilities.json",
            "catalogue/source-api-capabilities.json");
    static final String CODELIST_DOUBTS = "catalogue/codelist-doubts-capabilities.json";
    static final String ORIGINAL_CUSTODY = "catalogue/original-custody-capabilities.json";
    private final CapabilityRevisionRegistry registry;
    private final ObjectMapper json;
    @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.row-model.enabled:false}")
    private boolean rowModel;
    @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.row-model.v2-enabled:false}")
    private boolean v2;
    @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.open-data.enabled:false}")
    private boolean openData;
    @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.codelist-doubts.enabled:false}")
    private boolean codelistDoubts;
    @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.row-model.references-enabled:false}")
    private boolean references;
    @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.certificate-settings.enabled:false}")
    private boolean certificateSettings;
    @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.row-model.csv-staging-cleanup-enabled:false}")
    private boolean stagingCleanup;

    public ReleaseCapabilityRegistration(CapabilityRevisionRegistry registry, ObjectMapper json) {
        this.registry = registry;
        this.json = json;
    }

    @Transactional
    public void run(ApplicationArguments arguments) {
        Set<RevisionKey> seen = new HashSet<>();
        var catalogues = new java.util.ArrayList<>(CATALOGUES);
        if (rowModel) catalogues.add("catalogue/row-model-capabilities.json");
        if (rowModel && v2) catalogues.add("catalogue/row-model-v2-capabilities.json");
        if (rowModel && v2) catalogues.add("catalogue/quarantine-reminder-capabilities.json");
        if (rowModel && v2 && openData) catalogues.add("catalogue/open-data-capabilities.json");
        if (codelistDoubts) catalogues.add(CODELIST_DOUBTS);
        if (rowModel && v2 && references) catalogues.add("catalogue/reference-capabilities.json");
        if (certificateSettings) catalogues.add("catalogue/certificate-settings-capabilities.json");
        if (stagingCleanup) catalogues.add(ORIGINAL_CUSTODY);
        for (String catalogue : catalogues) {
            try (var input = new ClassPathResource(catalogue).getInputStream()) {
                JsonNode entries = json.reader().withFeatures(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                        DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(input);
                if (entries == null || !entries.isArray() || entries.isEmpty() || entries.size() > 10000)
                    throw new IllegalArgumentException("expected 1..10000 entries");
                for (JsonNode entry : entries) {
                    var revision = entry.get("revision");
                    if (!entry.isObject() || entry.size() != (revision == null ? 2 : 3)
                            || (revision != null && (!revision.isIntegralNumber() || !revision.canConvertToLong())))
                        throw new IllegalArgumentException("invalid entry");
                    String owner = requiredText(entry, "ownerRef");
                    var descriptor = descriptor(entry.path("descriptor"), revision == null ? null : revision.longValue());
                    var key = new RevisionKey(descriptor.capabilityId(), descriptor.descriptorRevision());
                    if (!seen.add(key)) throw new IllegalArgumentException("duplicate capability revision");
                    try {
                        registry.register(owner, descriptor, "release:" + catalogue);
                    } catch (DomainFailure ex) {
                        if ("AUTH_CAPABILITY_REVISION_COLLISION".equals(ex.code())) {
                            throw new IllegalStateException("AUTH_RELEASE_CAPABILITY_COLLISION " + key.id()
                                    + " revision " + key.revision(), ex);
                        }
                        throw ex;
                    }
                }
            } catch (IOException | IllegalArgumentException ex) {
                throw new IllegalStateException("AUTH_RELEASE_CATALOGUE_INVALID " + catalogue, ex);
            }
        }
    }

    private static String requiredText(JsonNode node, String field) {
        String value = node.path(field).textValue();
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field);
        return value;
    }

    private static CapabilityDescriptor descriptor(JsonNode node, Long revision) {
        JsonNode actors = node.path("allowedActors");
        if (!node.isObject() || node.size() != 4 || !actors.isArray() || actors.isEmpty())
            throw new IllegalArgumentException("invalid descriptor");
        Set<ActorType> allowed = EnumSet.noneOf(ActorType.class);
        for (var actor : actors) {
            if (!actor.isTextual() || !allowed.add(ActorType.valueOf(actor.textValue())))
                throw new IllegalArgumentException("invalid allowedActors");
        }
        return new CapabilityDescriptor(requiredText(node, "capabilityId"), requiredText(node, "operation"),
                requiredText(node, "requiredScope"), allowed, revision);
    }

    private record RevisionKey(String id, long revision) {}
}
