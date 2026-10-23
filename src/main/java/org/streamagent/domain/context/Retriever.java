package org.streamagent.domain.context;

import java.util.List;

public interface Retriever {
    record Hit(String chunk_id,String document_id,String title,String source,double score,String text){}
    List<Hit> retrieve(String session,String query,int topK,int characterBudget);
}
