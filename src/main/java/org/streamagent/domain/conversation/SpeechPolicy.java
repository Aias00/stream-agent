package org.streamagent.domain.conversation;

import org.streamagent.domain.model.ExecutionSelection;

/** Frozen, credential-free media contract. Initial wire format stays PCM16 LE mono. */
public record SpeechPolicy(
        String id,
        String version,
        Output output,
        ExecutionSelection.ModelBinding asr,
        ExecutionSelection.ModelBinding tts,
        String voice,
        double speed,
        int inputSampleRate,
        int outputSampleRate,
        int maxInputSeconds,
        int maxOutputSeconds,
        int firstPacketSeconds,
        int idleSeconds,
        int totalSeconds,
        Recognition recognition) {
    public enum Recognition {
        BATCH,
        STREAMING
    }

    public SpeechPolicy(
            String id,
            String version,
            Output output,
            ExecutionSelection.ModelBinding asr,
            ExecutionSelection.ModelBinding tts,
            String voice,
            double speed,
            int inputSampleRate,
            int outputSampleRate,
            int maxInputSeconds,
            int maxOutputSeconds,
            int firstPacketSeconds,
            int idleSeconds,
            int totalSeconds) {
        this(
                id,
                version,
                output,
                asr,
                tts,
                voice,
                speed,
                inputSampleRate,
                outputSampleRate,
                maxInputSeconds,
                maxOutputSeconds,
                firstPacketSeconds,
                idleSeconds,
                totalSeconds,
                Recognition.BATCH);
    }

    public enum Output {
        TEXT,
        AUDIO,
        TEXT_AND_AUDIO
    }

    public SpeechPolicy {
        if (recognition == null) recognition = Recognition.BATCH;
        if (recognition == Recognition.STREAMING && asr == null)
            throw new IllegalArgumentException("streaming ASR binding required");
        if (id == null
                || !id.matches("[A-Za-z0-9_-]{1,64}")
                || version == null
                || !version.matches("[A-Za-z0-9_.-]{1,32}")
                || output == null
                || voice == null
                || !voice.matches("[A-Za-z0-9_-]{1,64}")
                || !Double.isFinite(speed)
                || speed < 0.25
                || speed > 4
                || inputSampleRate != 16000
                || outputSampleRate != 24000
                || maxInputSeconds < 1
                || maxInputSeconds > 30
                || maxOutputSeconds < 1
                || maxOutputSeconds > 120
                || firstPacketSeconds < 1
                || firstPacketSeconds > 60
                || idleSeconds < 1
                || idleSeconds > 60
                || totalSeconds < 1
                || totalSeconds > 180
                || firstPacketSeconds > totalSeconds
                || idleSeconds > totalSeconds
                || output != Output.TEXT && tts == null
                || asr != null && !asr.enabled()
                || tts != null && !tts.enabled())
            throw new IllegalArgumentException("invalid speech policy");
    }

    public boolean audio() {
        return output != Output.TEXT;
    }

    public boolean text() {
        return output != Output.AUDIO;
    }

    private static final ThreadLocal<SpeechPolicy> CURRENT = new ThreadLocal<>();

    public static SpeechPolicy current() {
        return CURRENT.get();
    }

    public static void enter(SpeechPolicy value) {
        if (CURRENT.get() != null) throw new IllegalStateException("nested speech policy");
        if (value != null) CURRENT.set(value);
    }

    public static void clear() {
        CURRENT.remove();
    }
}
