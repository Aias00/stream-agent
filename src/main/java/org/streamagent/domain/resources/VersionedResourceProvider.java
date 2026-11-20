package org.streamagent.domain.resources;

import java.nio.file.Path;
import java.util.List;

/** Read-only versioned file collections. Provider implementations never grant task authority. */
public interface VersionedResourceProvider {
    record Entry(String path, String objectId, long bytes) {}

    record Search(String text, boolean truncated) {}

    String kind();

    void validateVersion(Path location, String version, Runnable guard);

    List<Entry> entries(Path location, String version, Runnable guard);

    String read(Path location, String version, String path, Runnable guard);

    default String diff(Path location, String base, String head, String path, Runnable guard) {
        throw new UnsupportedOperationException(
                "resource provider does not support version comparison");
    }

    record DiffPage(String text, String sha256, int totalCharacters, int nextOffset, String boundedFullText) {}

    default DiffPage diffPage(Path location,String base,String head,String path,int offset,int count,Runnable guard) {
        String full=diff(location,base,head,path,guard);
        if(offset<0 || offset>full.length() || offset>0 && offset<full.length() && Character.isLowSurrogate(full.charAt(offset)))
            throw new IllegalArgumentException("invalid diff cursor");
        int end=Math.min(full.length(),offset+count);
        if(end>offset && end<full.length() && Character.isHighSurrogate(full.charAt(end-1)))end--;
        return new DiffPage(full.substring(offset,end),org.streamagent.domain.access.ApiAccess.hash(full),full.length(),end,full);
    }

    Search search(Path location, String version, String query, Runnable guard);
}
