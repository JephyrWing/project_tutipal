package com.my.tutipal_back.attendance;

import org.springframework.stereotype.Component;

/**
 * PT-135: the one place that decides when a class "starts" for the LATE rule and for ordering history.
 * Today this is the time the teacher opened the room ({@code study_sessions.created_at}). When a scheduled start
 * column exists (PT-134), change only {@link #startSql}, e.g. to {@code COALESCE(s.scheduled_at, s.created_at)}.
 */
@Component
class SessionStartTimeResolver {

    /** SQL expression (TIMESTAMPTZ) for the start of the session aliased {@code alias} in the query. */
    String startSql(String alias) {
        return alias + ".created_at";
    }
}
