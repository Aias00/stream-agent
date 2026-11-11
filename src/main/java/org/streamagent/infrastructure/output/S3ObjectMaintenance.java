package org.streamagent.infrastructure.output;

import org.streamagent.proto.ServerEvent;

import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;

import java.util.*;

/**
 * Offline operator access only. Application roles never receive list/delete capabilities from this
 * class.
 */
public final class S3ObjectMaintenance implements AutoCloseable {
    public record ObjectInfo(String ref, long bytes, long modified, String etag, String version) {}

    public record Removal(boolean deleteMarker, String version) {}

    @FunctionalInterface
    public interface Check {
        void run() throws Exception;
    }

    private final AudioStorageSettings settings;
    private final S3Client client;
    private final DefaultCredentialsProvider credentials;
    private final S3AudioStorage storage;

    public S3ObjectMaintenance(AudioStorageSettings settings) {
        this.settings = settings;
        credentials = DefaultCredentialsProvider.builder().build();
        try {
            client = S3AudioStorage.build(settings, credentials);
            storage = new S3AudioStorage(settings, client, null);
        } catch (RuntimeException ex) {
            credentials.close();
            throw new IllegalStateException("object maintenance unavailable");
        }
    }

    public SortedMap<String, ObjectInfo> inventory(int maxObjects, long maxBytes, Check check)
            throws Exception {
        var result = new TreeMap<String, ObjectInfo>();
        String token = null, last = "";
        long bytes = 0;
        do {
            check.run();
            var page =
                    client.listObjectsV2(
                            ListObjectsV2Request.builder()
                                    .bucket(settings.bucket())
                                    .prefix(settings.prefix())
                                    .maxKeys(1000)
                                    .continuationToken(token)
                                    .build());
            for (var item : page.contents()) {
                check.run();
                String key = item.key();
                if (key == null || !key.startsWith(settings.prefix()) || key.compareTo(last) <= 0)
                    throw new IllegalStateException("invalid object listing");
                last = key;
                String ref = key.substring(settings.prefix().length());
                if (!ref.matches("[a-f0-9]{64}\\.pcm") || result.size() >= maxObjects)
                    throw new IllegalStateException("invalid object inventory or limit");
                var info = inspect(ref);
                if (item.size() == null
                        || item.size() != info.bytes()
                        || item.lastModified() == null
                        || item.lastModified().getEpochSecond() * 1000 != info.modified()
                        || !Objects.equals(item.eTag(), info.etag()))
                    throw new IllegalStateException("object changed during listing");
                if (info.bytes() > maxBytes - bytes)
                    throw new IllegalStateException("object inventory byte limit");
                bytes += info.bytes();
                result.put(ref, info);
            }
            String next =
                    Boolean.TRUE.equals(page.isTruncated()) ? page.nextContinuationToken() : null;
            if (next != null && (next.isBlank() || next.equals(token) || page.contents().isEmpty()))
                throw new IllegalStateException("invalid object continuation");
            if (Boolean.TRUE.equals(page.isTruncated()) && next == null)
                throw new IllegalStateException("missing object continuation");
            token = next;
        } while (token != null);
        return result;
    }

    public ObjectInfo inspect(String ref) {
        if (!ref.matches("[a-f0-9]{64}\\.pcm"))
            throw new IllegalStateException("invalid audio reference");
        var head =
                client.headObject(
                        HeadObjectRequest.builder()
                                .bucket(settings.bucket())
                                .key(settings.prefix() + ref)
                                .build());
        if (head.contentLength() == null
                || head.contentLength() < 1
                || head.contentLength() > settings.maxBlobBytes()
                || head.lastModified() == null
                || head.eTag() == null
                || head.eTag().isBlank()
                || Boolean.TRUE.equals(head.deleteMarker()))
            throw new IllegalStateException("invalid object metadata");
        return new ObjectInfo(
                ref,
                head.contentLength(),
                head.lastModified().getEpochSecond() * 1000,
                head.eTag(),
                head.versionId() == null ? "" : head.versionId());
    }

    public byte[] read(String ref, int length) {
        return storage.hydrate(
                        ServerEvent.newBuilder()
                                .setAudioRef(ref)
                                .setAudioSha256(ref.substring(0, 64))
                                .setAudioLength(length)
                                .build())
                .getAudio()
                .toByteArray();
    }

    public Removal retire(ObjectInfo expected) {
        if (!expected.equals(inspect(expected.ref())))
            throw new IllegalStateException("object changed before removal");
        var result =
                client.deleteObject(
                        DeleteObjectRequest.builder()
                                .bucket(settings.bucket())
                                .key(settings.prefix() + expected.ref())
                                .ifMatch(expected.etag())
                                .build());
        try {
            inspect(expected.ref());
            throw new IllegalStateException("object still visible after removal");
        } catch (S3Exception ex) {
            if (ex.statusCode() != 404) throw ex;
        }
        return new Removal(
                Boolean.TRUE.equals(result.deleteMarker()),
                result.versionId() == null ? "" : result.versionId());
    }

    @Override
    public void close() {
        try {
            storage.close();
        } finally {
            credentials.close();
        }
    }
}
