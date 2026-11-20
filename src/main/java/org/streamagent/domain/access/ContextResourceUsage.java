package org.streamagent.domain.access;

import java.util.*;

/**
 * Deployment-owned, metadata-only proof SPI. No external I/O or authority is granted by a ref. Runs
 * under tenant -> client -> resource gates at READ COMMITTED. Implementations must perform bounded
 * reads, recheck immutable owner identity/scope/version and fail closed on missing data.
 */
public interface ContextResourceUsage {
    String id();

    /** Additional business edges, including half-prepared/unstructured receipts. */
    Proof inspect(Resource resource, long at, long floor);

    /** Re-resolve a trusted, explicitly registered owner; never trust a cached lifecycle state. */
    default Owner owner(Resource resource, Reference reference, long at) {
        return Owner.unknown();
    }

    enum Kind {
        TASK,
        RUN,
        WORKFLOW,
        ARTIFACT,
        TOOL_INTENT,
        ACTION_INTENT
    }

    enum State {
        ACTIVE,
        COMPLETED,
        FAILED,
        CANCELLED,
        UNKNOWN
    }

    record Resource(
            String id,
            String client,
            String tenant,
            String subject,
            long revision,
            String sha256,
            long createdAt,
            String idempotencyHash) {
        public Resource {
            new ContextResources.Ref(id, revision, sha256);
            Objects.requireNonNull(client);
            Objects.requireNonNull(tenant);
            Objects.requireNonNull(subject);
        }

        public static Resource from(Map<String, Object> row) {
            return new Resource(
                    (String) row.get("resource_id"),
                    (String) row.get("client_id"),
                    (String) row.get("business_tenant"),
                    (String) row.get("business_subject"),
                    ((Number) row.get("revision")).longValue(),
                    (String) row.get("sha256"),
                    ((Number) row.get("created_at")).longValue(),
                    (String) row.get("idempotency_hash"));
        }
    }

    record Reference(
            String provider,
            Kind kind,
            String ownerId,
            long ownerRevision,
            String ownerFingerprint) {
        public Reference {
            if (provider == null
                    || !provider.matches("[a-z][a-z0-9.-]{0,63}")
                    || kind == null
                    || ownerId == null
                    || !ownerId.matches("[A-Za-z0-9_.:-]{1,128}")
                    || ownerRevision < 1
                    || ownerFingerprint == null
                    || !ownerFingerprint.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("invalid trusted resource owner");
        }
    }

    record Owner(
            String client,
            String tenant,
            String subject,
            long revision,
            String fingerprint,
            State state,
            long createdAt,
            long finishedAt,
            long leaseUntil) {
        public static Owner unknown() {
            return new Owner("", "", "", 0, "", State.UNKNOWN, 0, 0, 0);
        }

        public boolean matches(Resource r, Reference ref, long floor) {
            return r.client().equals(client)
                    && r.tenant().equals(tenant)
                    && r.subject().equals(subject)
                    && revision == ref.ownerRevision()
                    && ref.ownerFingerprint().equals(fingerprint)
                    && createdAt > floor;
        }
    }

    /** Outcomes are a bit mask so the longest applicable success/failure/cancel grace wins. */
    record Proof(long refs, long blocked, long latest, int outcomes, boolean snapshotsAccounted) {
        public static final int SUCCESS = 1, FAILURE = 2, CANCEL = 4;
        public static final Proof EMPTY = new Proof(0, 0, 0, 0, false);

        public Proof {
            if (refs < 0 || blocked < 0 || latest < 0 || outcomes < 0 || outcomes > 7)
                throw new IllegalArgumentException("invalid resource proof");
        }

        public Proof plus(Proof p) {
            return new Proof(
                    Math.addExact(refs, p.refs),
                    Math.addExact(blocked, p.blocked),
                    Math.max(latest, p.latest),
                    outcomes | p.outcomes,
                    snapshotsAccounted || p.snapshotsAccounted);
        }

        public static int outcome(String state) {
            return switch (state) {
                case "COMPLETED", "EXPIRED" -> SUCCESS;
                case "FAILED" -> FAILURE;
                case "CANCELLED" -> CANCEL;
                default -> 0;
            };
        }
    }
}
