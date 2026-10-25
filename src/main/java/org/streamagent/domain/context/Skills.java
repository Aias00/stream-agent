package org.streamagent.domain.context;

import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.persistence.DurableStore;
import java.util.List;

/** Authorized, execution-scoped guidance; it never grants tool or resource permissions. */
public interface Skills {
    interface Scope extends AutoCloseable {@Override void close();}
    record Applied(String id,long revision,String sha256){}
    Scope open(DurableStore.Run run);
    List<Models.Message> messages(String session);
    List<Applied> provenance(String session);
    void checkActive(String session);
}
