package it.comune.trieste.ouf.onboarding.authorization;

import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import org.springframework.http.HttpStatus;

public final class CapabilityRevision {
    private CapabilityRevision() {}

    public static void requireJsonInteger(JsonNode revision) {
        if (revision.isMissingNode()) return;
        if (!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() < 1) {
            String code = "AUTH_CAPABILITY_REVISION_INVALID";
            throw new DomainFailure(HttpStatus.BAD_REQUEST, code, code);
        }
    }

    static void requirePublishable(long revision) {
        // ACTIVE publications in the bridge release must remain readable by SDK 1.2.
        if (revision > 1) {
            String code = "AUTH_CAPABILITY_REVISION_BRIDGE_BLOCKED";
            throw new DomainFailure(HttpStatus.CONFLICT, code, code);
        }
    }

    static void requirePublishable(PolicyBundle bundle) {
        for (var descriptor : bundle.capabilities()) requirePublishable(descriptor.descriptorRevision());
    }
}
