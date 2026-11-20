package org.streamagent.domain.review;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
/** Exact immutable discussion material, never a summary or truncation. */
public final class ReviewDiscussion {
    public static final java.util.List<String> FIELDS=java.util.List.of("body","discussion","reviews","review_comments");
    public static String text(JsonNode snapshot) {
        var result=((ObjectNode)snapshot).objectNode();
        for(String key:FIELDS)if(snapshot.has(key))result.set(key,snapshot.get(key));
        return result.toString();
    }
}
