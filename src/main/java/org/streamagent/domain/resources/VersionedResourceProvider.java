package org.streamagent.domain.resources;

import java.nio.file.Path;
import java.util.List;

/** Read-only versioned file collections. Provider implementations never grant task authority. */
public interface VersionedResourceProvider {
    record Entry(String path,String objectId,long bytes) {}
    record Search(String text,boolean truncated) {}
    String kind();
    void validateVersion(Path location,String version,Runnable guard);
    List<Entry> entries(Path location,String version,Runnable guard);
    String read(Path location,String version,String path,Runnable guard);
    Search search(Path location,String version,String query,Runnable guard);
}
