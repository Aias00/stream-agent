package org.streamagent.infrastructure.output;

import static java.nio.file.StandardOpenOption.*;

import com.google.protobuf.ByteString;

import org.springframework.beans.factory.annotation.Value;
import org.streamagent.proto.ServerEvent;

import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Immutable, content-addressed object storage on a durable local/shared volume. */
public class AudioBlobs implements AudioStorage {
    private final Path root;

    public AudioBlobs(@Value("${agent.output.blob-dir:./data/audio}") String root) {
        this.root = Path.of(root);
    }

    public ServerEvent externalize(ServerEvent event) {
        if (event.getAudio().isEmpty()) return event;
        byte[] bytes = event.getAudio().toByteArray();
        String hash = hash(bytes);
        try {
            Files.createDirectories(root);
            Path target = root.resolve(hash + ".pcm");
            if (!Files.exists(target)) {
                Path temp = Files.createTempFile(root, "pending-", ".pcm");
                try {
                    try (var file = FileChannel.open(temp, WRITE, TRUNCATE_EXISTING)) {
                        var buffer = ByteBuffer.wrap(bytes);
                        while (buffer.hasRemaining()) file.write(buffer);
                        file.force(true);
                    }
                    try {
                        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
                    } catch (FileAlreadyExistsException ignored) {
                    }
                    try (var dir = FileChannel.open(root, READ)) {
                        dir.force(true);
                    }
                } finally {
                    Files.deleteIfExists(temp);
                }
            }
            verify(target, hash, bytes.length);
            return event.toBuilder()
                    .clearAudio()
                    .setAudioRef(hash + ".pcm")
                    .setAudioSha256(hash)
                    .setAudioLength(bytes.length)
                    .build();
        } catch (Exception ex) {
            throw new IllegalStateException("audio blob persistence failed", ex);
        }
    }

    public ServerEvent hydrate(ServerEvent event) {
        if (event.getAudioRef().isEmpty()) return event;
        if (!event.getAudioRef().equals(event.getAudioSha256() + ".pcm")
                || !event.getAudioSha256().matches("[a-f0-9]{64}"))
            throw new IllegalStateException("invalid audio reference");
        try {
            return event.toBuilder()
                    .setAudio(
                            ByteString.copyFrom(
                                    verify(
                                            root.resolve(event.getAudioRef()),
                                            event.getAudioSha256(),
                                            event.getAudioLength())))
                    .build();
        } catch (Exception ex) {
            throw new IllegalStateException("audio blob missing or corrupt", ex);
        }
    }

    private byte[] verify(Path path, String expected, int length) throws Exception {
        if (Files.size(path) != length) throw new IllegalStateException("audio size mismatch");
        byte[] value = Files.readAllBytes(path);
        if (value.length != length || !hash(value).equals(expected))
            throw new IllegalStateException("audio integrity failure");
        return value;
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
