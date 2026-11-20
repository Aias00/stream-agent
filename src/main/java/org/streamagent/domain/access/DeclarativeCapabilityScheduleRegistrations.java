package org.streamagent.domain.access;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.function.Function;

/** Immutable contracts; credentials are resolved from the process environment only when needed. */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class DeclarativeCapabilityScheduleRegistrations
        implements CapabilityScheduleRegistration.Provider {
    private static final Set<String> REQUIRED =
            Set.of(
                    "job_key",
                    "client_id",
                    "business_tenant",
                    "business_subject",
                    "label",
                    "capability_id",
                    "capability_version",
                    "registration_revision",
                    "enabled",
                    "required_features",
                    "api_key_env");
    private static final Set<String> FIELDS;

    static {
        var fields = new HashSet<>(REQUIRED);
        fields.add("deadline_seconds");
        FIELDS = Set.copyOf(fields);
    }

    private final List<CapabilityScheduleRegistration> registrations;

    @Autowired
    public DeclarativeCapabilityScheduleRegistrations(Environment environment, ApiAccess access) {
        this(
                environment.getProperty("agent.schedules.capability-registrations-file", ""),
                access,
                System::getenv);
    }

    /**
     * Resolver injection is for isolated tests; Spring always uses System.getenv, not properties.
     */
    public DeclarativeCapabilityScheduleRegistrations(
            String file, ApiAccess access, Function<String, String> environment) {
        var result = new ArrayList<CapabilityScheduleRegistration>();
        var identities = new HashSet<List<String>>();
        for (var value : DeclarativeConfiguration.records(file, "registrations")) {
            DeclarativeConfiguration.fields(value, FIELDS, REQUIRED);
            String variable = DeclarativeConfiguration.text(value, "api_key_env");
            if (!variable.matches("[A-Z][A-Z0-9_]{1,63}")) throw DeclarativeConfiguration.invalid();
            credential(environment, variable);
            Integer deadline = null;
            if (value.has("deadline_seconds")) {
                long seconds = DeclarativeConfiguration.integer(value, "deadline_seconds");
                if (seconds < 1 || seconds > 3600) throw DeclarativeConfiguration.invalid();
                deadline = (int) seconds;
            }
            var features =
                    DeclarativeConfiguration.strings(
                            value, "required_features", "[a-z][a-z0-9_]{0,63}", 16);
            if (!Set.of("read_only_tools", "sandbox_execution", "tool_progress")
                    .containsAll(features)) throw DeclarativeConfiguration.invalid();
            CapabilityScheduleRegistration.Contract contract;
            try {
                contract =
                        new CapabilityScheduleRegistration.Contract(
                                DeclarativeConfiguration.text(value, "job_key"),
                                DeclarativeConfiguration.text(value, "client_id"),
                                DeclarativeConfiguration.text(value, "business_tenant"),
                                DeclarativeConfiguration.text(value, "business_subject"),
                                DeclarativeConfiguration.text(value, "label"),
                                DeclarativeConfiguration.text(value, "capability_id"),
                                DeclarativeConfiguration.text(value, "capability_version"),
                                DeclarativeConfiguration.integer(value, "registration_revision"),
                                DeclarativeConfiguration.bool(value, "enabled"),
                                features,
                                deadline);
            } catch (ApiProblem invalid) {
                throw DeclarativeConfiguration.invalid();
            }
            if (!contract.jobKey().matches("[A-Za-z0-9_.:/=-]{1,128}")
                    || !contract.clientId().matches("[A-Za-z0-9_-]{1,64}")
                    || contract.label().isBlank()
                    || contract.label().length() > 256
                    || !identities.add(
                            List.of(
                                    contract.clientId(),
                                    contract.jobKey(),
                                    contract.businessTenant(),
                                    contract.businessSubject())))
                throw DeclarativeConfiguration.invalid();
            result.add(new EnvironmentRegistration(contract, variable, access, environment));
        }
        registrations = List.copyOf(result);
    }

    private static String credential(Function<String, String> environment, String variable) {
        String value = environment.apply(variable);
        if (value == null || value.isBlank()) throw DeclarativeConfiguration.invalid();
        return value;
    }

    // Store the reference and resolver, never the raw key. Do not use a record whose toString could
    // accidentally print a resolver's captured test/deployment state.
    private static final class EnvironmentRegistration implements CapabilityScheduleRegistration {
        private final Contract contract;
        private final String variable;
        private final ApiAccess access;
        private final Function<String, String> environment;

        private EnvironmentRegistration(
                Contract contract,
                String variable,
                ApiAccess access,
                Function<String, String> environment) {
            this.contract = contract;
            this.variable = variable;
            this.access = access;
            this.environment = environment;
        }

        @Override
        public Contract contract() {
            return contract;
        }

        @Override
        public ApiAccess.Principal authenticate() {
            return access.authenticate(
                    credential(environment, variable),
                    "schedules:execute",
                    contract.businessTenant(),
                    contract.businessSubject());
        }
    }

    @Override
    public List<CapabilityScheduleRegistration> registrations() {
        return registrations;
    }
}
