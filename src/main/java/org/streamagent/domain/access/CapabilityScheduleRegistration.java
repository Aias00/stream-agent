package org.streamagent.domain.access;

import java.util.Collection;
import java.util.Set;

/**
 * Trusted deployment registration; there is deliberately no HTTP registration endpoint. No
 * production registrations are supplied by the platform. Credentials stay in the deployment.
 */
public interface CapabilityScheduleRegistration {
    interface Provider {
        Collection<CapabilityScheduleRegistration> registrations();
    }

    record Contract(
            String jobKey,
            String clientId,
            String businessTenant,
            String businessSubject,
            String label,
            String capabilityId,
            String capabilityVersion,
            long revision,
            boolean enabled,
            Set<String> requiredFeatures,
            Integer deadlineSeconds) {
        public Contract {
            businessTenant = businessTenant == null ? "" : businessTenant;
            businessSubject = businessSubject == null ? "" : businessSubject;
            new ApiAccess.Principal(clientId, "", Set.of(), businessTenant, businessSubject);
            if (revision < 1
                    || capabilityId == null
                    || !capabilityId.matches("[A-Za-z0-9_.-]{1,100}")
                    || capabilityVersion == null
                    || !capabilityVersion.matches("[A-Za-z0-9_.-]{1,32}"))
                throw new IllegalArgumentException("invalid capability schedule contract");
            requiredFeatures = requiredFeatures == null ? Set.of() : Set.copyOf(requiredFeatures);
        }
    }

    Contract contract();

    /**
     * Authenticate with an existing deployment-owned secret, retaining key scopes and business
     * scope.
     */
    ApiAccess.Principal authenticate();
}
