package org.streamagent.domain.resources;

/**
 * Trusted deployment SPI for read-only virtual diff entries bound to immutable snapshot pairs.
 * Providers must validate frozen digests before returning content and never mutate state.
 */
public interface SnapshotVirtualDiffProvider {
    String virtualPath();

    VersionedResourceProvider.DiffPage readPage(
            String baseId, String headId, int offset, int maxChars, Runnable guard);
}
