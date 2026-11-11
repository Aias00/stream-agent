package org.streamagent.domain.model;

/** Published execution inputs. Credentials and upstream URLs are deployment-owned. */
public record ExecutionSelection(
        ModelBinding model,
        ExecutionProfile profile,
        String protocolInstructions,
        @com.fasterxml.jackson.annotation.JsonInclude(
                        com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
                boolean nativeChat) {
    public ExecutionSelection(
            ModelBinding model, ExecutionProfile profile, String protocolInstructions) {
        this(model, profile, protocolInstructions, false);
    }

    public static ExecutionSelection nativeChat(ModelBinding model) {
        return new ExecutionSelection(model, null, null, true);
    }

    /**
     * Internal published text only. Legacy definitions already embed it in the Agent system prompt.
     */
    public static final int MAX_PROTOCOL_INSTRUCTIONS_CHARACTERS = 16512;

    public ExecutionSelection(ModelBinding model, ExecutionProfile profile) {
        this(model, profile, null);
    }

    public ExecutionSelection {
        validateProtocolInstructions(protocolInstructions);
    }

    public static void validateProtocolInstructions(String value) {
        if (value != null
                && (value.isBlank()
                        || value.codePointCount(0, value.length())
                                > MAX_PROTOCOL_INSTRUCTIONS_CHARACTERS))
            throw new IllegalArgumentException("invalid published protocol instructions");
    }

    public record ModelBinding(
            String id, long revision, String name, boolean enabled, String route, String model) {
        public ModelBinding {
            validate(id, revision, name);
            if (route == null
                    || !route.matches("[A-Za-z0-9_-]{1,64}")
                    || model == null
                    || !model.matches("[A-Za-z0-9][A-Za-z0-9_./:@+\\-]{0,199}"))
                throw new IllegalArgumentException("invalid model binding");
        }
    }

    public record ExecutionProfile(
            String id,
            long revision,
            String name,
            boolean enabled,
            int maxTaskSeconds,
            int generationSeconds,
            Integer firstResponseSeconds,
            int idleSeconds,
            int maxInputTokens,
            int maxOutputTokens,
            int maxRunTokens) {
        /** Old constructors and published JSON inherit the configured idle budget. */
        public ExecutionProfile(
                String id,
                long revision,
                String name,
                boolean enabled,
                int maxTaskSeconds,
                int generationSeconds,
                int idleSeconds,
                int maxInputTokens,
                int maxOutputTokens,
                int maxRunTokens) {
            this(
                    id,
                    revision,
                    name,
                    enabled,
                    maxTaskSeconds,
                    generationSeconds,
                    null,
                    idleSeconds,
                    maxInputTokens,
                    maxOutputTokens,
                    maxRunTokens);
        }

        public ExecutionProfile {
            validate(id, revision, name);
            // Boxed input distinguishes an omitted legacy field from an explicit
            // zero. Store the effective value so new snapshots are unambiguous.
            firstResponseSeconds =
                    firstResponseSeconds == null ? idleSeconds : firstResponseSeconds;
            if (maxTaskSeconds < 10
                    || maxTaskSeconds > 3600
                    || generationSeconds < 1
                    || generationSeconds > 3600
                    || generationSeconds > maxTaskSeconds
                    || idleSeconds < 1
                    || idleSeconds > 60
                    || idleSeconds > generationSeconds
                    || firstResponseSeconds < 1
                    || firstResponseSeconds > generationSeconds
                    || maxInputTokens < 64
                    || maxInputTokens > 1000000
                    || maxOutputTokens < 1
                    || maxOutputTokens > 128000
                    || maxRunTokens < maxOutputTokens
                    || maxRunTokens > 10000000)
                throw new IllegalArgumentException("invalid execution profile");
        }
    }

    private static void validate(String id, long revision, String name) {
        if (id == null
                || !id.matches("[A-Za-z0-9_-]{1,64}")
                || revision < 0
                || revision == Long.MAX_VALUE
                || name == null
                || name.isBlank()
                || name.length() > 100
                || name.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("invalid execution configuration");
    }

    private static final ThreadLocal<ExecutionSelection> CURRENT = new ThreadLocal<>();

    public static ExecutionSelection current() {
        return CURRENT.get();
    }

    public static void enter(ExecutionSelection value) {
        if (CURRENT.get() != null) throw new IllegalStateException("nested execution selection");
        if (value != null) CURRENT.set(value);
    }

    public static void clear() {
        CURRENT.remove();
    }
}
