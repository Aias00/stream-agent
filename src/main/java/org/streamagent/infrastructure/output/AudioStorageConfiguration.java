package org.streamagent.infrastructure.output;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;

@Configuration(proxyBeanMethods = false)
public class AudioStorageConfiguration {
    @Bean
    @ConditionalOnProperty(
            name = "agent.audio.storage.backend",
            havingValue = "local",
            matchIfMissing = true)
    public AudioBlobs localAudioStorage(
            @Value("${agent.output.blob-dir:./data/audio}") String root) {
        return new AudioBlobs(root);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "agent.audio.storage.backend", havingValue = "s3")
    public S3AudioStorage s3AudioStorage(AudioStorageSettings settings, MeterRegistry meters) {
        return new S3AudioStorage(settings, meters);
    }
}
