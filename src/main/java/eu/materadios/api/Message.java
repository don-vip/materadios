package eu.materadios.api;

import java.time.OffsetDateTime;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record Message(long id, User author, String content, OffsetDateTime created_at,
        List<Document> documents, Boolean posted_as_council, Long topic_id) {
}
