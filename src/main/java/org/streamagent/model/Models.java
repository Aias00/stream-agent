package org.streamagent.model;

import reactor.core.publisher.*;
import java.util.List;

public interface Models {
    record Message(String role, String content) { }
    Flux<String> chat(List<Message> messages);
    Mono<String> transcribe(byte[] pcm16);
    /** PCM16 little-endian, mono, 24000 Hz. Empty in fake mode. */
    Flux<byte[]> synthesize(String text);
    String mode();
}
