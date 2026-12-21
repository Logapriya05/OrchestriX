package com.orchestrix.events;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Consumer-side deduplication: the primary key (consumer_name, event_id) does the work. */
@Service
public class InboxService {

    private final JdbcTemplate jdbc;

    public InboxService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** True the first time this consumer sees the event, false for every redelivery. */
    @Transactional
    public boolean firstDelivery(String consumer, long eventId, String eventType) {
        return jdbc.update("""
                INSERT INTO inbox_events (consumer_name, event_id, event_type) VALUES (?, ?, ?)
                ON CONFLICT (consumer_name, event_id) DO NOTHING""", consumer, eventId, eventType) == 1;
    }
}
