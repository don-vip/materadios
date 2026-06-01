package eu.materadios.api;

import java.time.OffsetDateTime;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record Topic(long id, Boolean announcement, User author, long building_id, OffsetDateTime created_at,
        Integer current_user_unread_messages_count, Boolean draft, List<Integer> follower_ids, List<Message> messages,
        Boolean pinned, Boolean posted_as_council, Long project_id, OffsetDateTime published_at,
        Integer read_states_count, String title, Boolean visible_by_tenants) {
}
