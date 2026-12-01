package it.comune.trieste.ouf.onboarding.authorization;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.CapabilityDescriptor;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class CapabilityRevisionRegistry {
    private final JdbcClient db;
    private final ObjectMapper json;

    public CapabilityRevisionRegistry(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    private record Registration(String owner, CapabilityDescriptor descriptor) {}

    private Optional<Registration> find(String id, long revision) {
        return db.sql("""
                select owner_ref, descriptor::text from ouf_authorization.capability_descriptor_registry
                where capability_id = :id and revision = :revision
                """).param("id", id).param("revision", revision)
                .query((rs, n) -> new Registration(rs.getString(1), decode(rs.getString(2), id, revision))).optional();
    }

    CapabilityDescriptor require(String id, long revision) {
        return find(id, revision).orElseThrow(() -> conflict("AUTH_CAPABILITY_UNREGISTERED")).descriptor();
    }

    List<CapabilityDescriptor> firstRevisions(Set<String> ids) {
        if (ids.isEmpty()) return List.of();
        return db.sql("""
                select capability_id, descriptor::text from ouf_authorization.capability_registration
                where capability_id in (:ids) order by capability_id
                """).param("ids", ids).query((rs, n) -> decode(rs.getString(2), rs.getString(1), 1)).list();
    }

    List<Map<String,Object>> list(int limit, int offset) {
        return db.sql("""
                select capability_id, owner_ref, descriptor, revision, registered_by, registered_at
                from ouf_authorization.capability_descriptor_registry
                order by capability_id, revision limit :limit offset :offset
                """).param("limit", limit).param("offset", offset).query().listOfRows();
    }

    private CapabilityDescriptor decode(String raw, String id, long revision) {
        try {
            var stored = json.readValue(raw, CapabilityDescriptor.class);
            if (!stored.capabilityId().equals(id) || stored.descriptorRevision() != revision) {
                throw new IllegalStateException("AUTH_CAPABILITY_REGISTRATION_INVALID");
            }
            return stored;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("AUTH_CAPABILITY_REGISTRATION_INVALID", e);
        }
    }

    /** Called inside the registration/audit transaction. Conflicting inserts are reconciled by key. */
    boolean register(String owner, CapabilityDescriptor descriptor, String source) {
        if (owner == null || owner.isBlank()) throw new IllegalArgumentException("ownerRef required");
        if (descriptor == null || descriptor.allowedActors().isEmpty()) throw new IllegalArgumentException("allowedActors required");
        String id = descriptor.capabilityId();
        long revision = descriptor.descriptorRevision();
        var existing = find(id, revision);
        if (existing.isPresent()) return identical(existing.get(), owner, descriptor);

        if (revision > 1) {
            var previous = find(id, revision - 1).orElseThrow(() -> conflict("AUTH_CAPABILITY_REVISION_OUT_OF_SEQUENCE"));
            if (!previous.owner().equals(owner)) throw conflict("AUTH_CAPABILITY_OWNER_MISMATCH");
        }
        String raw;
        try { raw = json.writeValueAsString(descriptor); }
        catch (JsonProcessingException e) { throw new IllegalArgumentException("AUTH_CAPABILITY_REGISTRATION_INVALID", e); }
        int inserted = revision == 1 ? db.sql("""
                insert into ouf_authorization.capability_registration(capability_id, owner_ref, descriptor, registered_by)
                values (:id, :owner, cast(:raw as jsonb), :source) on conflict (capability_id) do nothing
                """).param("id", id).param("owner", owner).param("raw", raw).param("source", source).update()
                : db.sql("""
                insert into ouf_authorization.capability_revision(capability_id, revision, descriptor, registered_by)
                values (:id, :revision, cast(:raw as jsonb), :source) on conflict (capability_id, revision) do nothing
                """).param("id", id).param("revision", revision).param("raw", raw).param("source", source).update();
        if (inserted == 1) return true;
        return identical(find(id, revision).orElseThrow(() -> new IllegalStateException("AUTH_CAPABILITY_REGISTRATION_MISSING")),
                owner, descriptor);
    }

    private static boolean identical(Registration existing, String owner, CapabilityDescriptor descriptor) {
        if (!existing.owner().equals(owner) || !existing.descriptor().equals(descriptor)) {
            throw conflict("AUTH_CAPABILITY_REVISION_COLLISION");
        }
        return false;
    }

    private static DomainFailure conflict(String code) {
        return new DomainFailure(HttpStatus.CONFLICT, code, code);
    }
}
