package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.*;

/** Deployment-owned typed registry. Request data never names an executable class, URL or script. */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class ApplicationScheduleJobs {
    public record Descriptor(
            String jobKey,
            String jobType,
            int schemaVersion,
            String clientId,
            String businessTenant,
            String businessSubject,
            String label,
            JsonNode inputSchema,
            String capabilityId,
            String capabilityVersion,
            boolean durableInvocation) {
        public Descriptor {
            if (jobKey == null
                    || !jobKey.matches("[A-Za-z0-9_.:/=-]{1,128}")
                    || jobType == null
                    || !jobType.matches("[a-z][a-z0-9.-]{0,63}")
                    || schemaVersion != 1
                    || clientId == null
                    || !clientId.matches("[A-Za-z0-9_-]{1,64}")
                    || label == null
                    || label.isBlank()
                    || label.length() > 256)
                throw new IllegalArgumentException("invalid trusted schedule descriptor");
            businessTenant = businessTenant == null ? "" : businessTenant;
            businessSubject = businessSubject == null ? "" : businessSubject;
            new ApiAccess.Principal(clientId, "", Set.of(), businessTenant, businessSubject);
            new org.streamagent.infrastructure.validation.BoundedJsonSchema(inputSchema);
            inputSchema = inputSchema.deepCopy();
        }

        @Override
        public JsonNode inputSchema() {
            return inputSchema.deepCopy();
        }

        public Map<String, Object> view() {
            var v = new LinkedHashMap<String, Object>();
            v.put("job_key", jobKey);
            v.put("job_type", jobType);
            v.put("schema_version", schemaVersion);
            v.put("business_tenant", businessTenant);
            v.put("business_subject", businessSubject);
            v.put("label", label);
            v.put("input_schema", inputSchema());
            if (capabilityId != null) {
                v.put("capability_id", capabilityId);
                v.put("capability_version", capabilityVersion);
            }
            return v;
        }
    }

    public record Selection(
            String client,
            String schedule,
            long revision,
            long dueAt,
            String jobKey,
            String jobType,
            String businessTenant,
            String businessSubject) {}

    public record Frozen(Descriptor descriptor, JsonNode input, JsonNode authority) {}

    public interface Handler {
        String type();

        default Map<String, Object> view(Descriptor d) {
            return d.view();
        }

        /** Return only currently authorized deployment registrations for this client. */
        List<Descriptor> jobs(String client);

        default Descriptor resolve(String client, String key, String tenant, String subject) {
            return jobs(client).stream()
                    .filter(
                            d ->
                                    d.jobKey().equals(key)
                                            && d.businessTenant().equals(tenant)
                                            && d.businessSubject().equals(subject))
                    .findFirst()
                    .orElseThrow(() -> new ApiProblem(403, "SCHEDULE_JOB_NOT_AUTHORIZED"));
        }

        /** Called inside the existing client/configuration transaction. */
        JsonNode freeze(Descriptor job, JsonNode input);

        void execute(Selection selection);

        /** Read only: called while a Run/session lock may be held. */
        default boolean current(JsonNode frozen) {
            return false;
        }
    }

    private final Map<String, Handler> handlers;

    public ApplicationScheduleJobs(List<Handler> handlers) {
        if (handlers.size() > 64) throw new IllegalArgumentException("too many schedule handlers");
        var all = new LinkedHashMap<String, Handler>();
        for (var h : handlers)
            if (h.type() == null
                    || !h.type().matches("[a-z][a-z0-9.-]{0,63}")
                    || all.putIfAbsent(h.type(), h) != null)
                throw new IllegalArgumentException("duplicate or invalid schedule handler");
        this.handlers = Map.copyOf(all);
    }

    private Handler handler(String type) {
        var h = handlers.get(type);
        if (h == null) throw new ApiProblem(400, "UNSUPPORTED_SCHEDULE_JOB");
        return h;
    }

    public List<Descriptor> jobs(String client) {
        var result = new ArrayList<Descriptor>();
        var identities = new HashSet<String>();
        for (var h : handlers.values()) {
            List<Descriptor> available;
            try {
                available = h.jobs(client);
            } catch (org.springframework.dao.DataAccessException unavailable) {
                continue;
            }
            if (available.size() > 256)
                throw new IllegalStateException("too many handler descriptors");
            for (var d : available) {
                if (!client.equals(d.clientId()) || !h.type().equals(d.jobType()))
                    throw new IllegalStateException("schedule descriptor escaped handler/client");
                if (!identities.add(
                        d.jobKey() + "\n" + d.businessTenant() + "\n" + d.businessSubject()))
                    throw new IllegalStateException("ambiguous schedule job");
                result.add(d);
            }
        }
        result.sort(
                Comparator.comparing(Descriptor::jobKey)
                        .thenComparing(Descriptor::businessTenant)
                        .thenComparing(Descriptor::businessSubject));
        return List.copyOf(result);
    }

    public List<Map<String, Object>> views(String client) {
        return jobs(client).stream().map(d -> handler(d.jobType()).view(d)).toList();
    }

    public Frozen freeze(String client, ApplicationSchedules.Editable c) {
        String type =
                c.jobType() == null
                        ? "review.native"
                        : c.jobType(); // original PR API payload compatibility
        if (c.schemaVersion() != null && c.schemaVersion() != 1)
            throw new ApiProblem(400, "UNSUPPORTED_SCHEDULE_SCHEMA");
        handler(type);
        var d = handler(type).resolve(client, c.jobKey(), c.businessTenant(), c.businessSubject());
        if (!client.equals(d.clientId()) || !type.equals(d.jobType()))
            throw new ApiProblem(403, "SCHEDULE_JOB_NOT_AUTHORIZED");
        JsonNode input =
                c.input() == null
                        ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                        : c.input().deepCopy();
        try {
            input =
                    new org.streamagent.infrastructure.validation.BoundedJsonSchema(d.inputSchema())
                            .parse(input.toString(), 4000);
        } catch (IllegalArgumentException invalid) {
            throw new ApiProblem(422, "SCHEDULE_INPUT_INVALID");
        }
        return new Frozen(d, input, handler(type).freeze(d, input));
    }

    public Set<String> types() {
        return handlers.keySet();
    }

    public void execute(Selection selection) {
        handler(selection.jobType()).execute(selection);
    }

    public boolean current(String type, JsonNode frozen) {
        var h = handlers.get(type);
        return h != null && h.current(frozen);
    }
}
