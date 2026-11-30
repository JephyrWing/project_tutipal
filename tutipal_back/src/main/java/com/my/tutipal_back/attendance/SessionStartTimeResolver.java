package com.my.tutipal_back.attendance;

import org.springframework.stereotype.Component;

/**
 * PT-135: the one place that decides when a class "starts" for the LATE rule and for ordering history.
 * Org course rooms (PT-134, V29) start at their scheduled time ({@code study_sessions.scheduled_at}); the room is
 * opened a few minutes earlier, so joining before the start counts as on time. Personal rooms have no schedule and
 * start when the teacher opened the room ({@code created_at}).
 */
@Component
class SessionStartTimeResolver {

    /** SQL expression (TIMESTAMPTZ) for the start of the session aliased {@code alias} in the query. */
    String startSql(String alias) {
        return "COALESCE(" + alias + ".scheduled_at, " + alias + ".created_at)";
    }
}
