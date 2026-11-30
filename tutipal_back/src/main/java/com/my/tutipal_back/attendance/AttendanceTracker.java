package com.my.tutipal_back.attendance;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.my.tutipal_back.common.realtime.Presence;
import com.my.tutipal_back.common.realtime.Presence.Online;
import com.my.tutipal_back.common.realtime.Presence.PresenceChanged;
import com.my.tutipal_back.sessions.service.SessionEnded;
import com.my.tutipal_back.sessions.service.StudySessionService.ParticipantRemoved;

/**
 * PT-135: turns the existing presence signal (subscription to /topic/sessions/{id}/events, {@link Presence}) into
 * attendance intervals.
 * <ul>
 *   <li>Every presence change re-reads the current state for that (session, student) under a per-key lock and makes
 *       the row match it: subscribed somewhere → interval open, nowhere → closed. Because each map change is followed
 *       by such a reconcile, the last one always sees the final state, whatever order two tabs connect/disconnect.</li>
 *   <li>Session end and leave/kick close intervals after commit (the sweep is the safety net if that fails).</li>
 *   <li>A sweep every minute refreshes last_seen_at of connected students, re-opens a missing interval of a connected
 *       student, closes intervals of students who are no longer subscribed (lost disconnect, server restart) at
 *       last_seen_at, and closes intervals of ended sessions / removed participants.</li>
 * </ul>
 * ponytail: same single-server memory assumption as Presence.
 */
@Component
class AttendanceTracker {

    private static final Logger log = LoggerFactory.getLogger(AttendanceTracker.class);
    private static final int STRIPES = 64;

    private final AttendanceStore store;
    private final Presence presence;
    private final Clock clock;
    private final Object[] locks = new Object[STRIPES];

    @Autowired
    AttendanceTracker(AttendanceStore store, Presence presence) {
        this(store, presence, Clock.systemUTC());
    }

    AttendanceTracker(AttendanceStore store, Presence presence, Clock clock) {
        this.store = store;
        this.presence = presence;
        this.clock = clock;
        for (int i = 0; i < STRIPES; i++) {
            locks[i] = new Object();
        }
    }

    @EventListener
    void onPresenceChanged(PresenceChanged event) {
        try {
            reconcile(event.sessionId(), event.userId(), false);
        } catch (RuntimeException e) {
            // never break the STOMP subscribe/disconnect path; the sweep repairs the row
            log.warn("attendance update failed: reason={}", e.getClass().getSimpleName());
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onSessionEnded(SessionEnded event) {
        store.closeSession(event.sessionId(), clock.instant());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onParticipantRemoved(ParticipantRemoved event) {
        synchronized (lock(event.sessionId(), event.userId())) {
            store.close(event.sessionId(), event.userId(), clock.instant());
        }
    }

    @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT1M")
    void scheduledSweep() {
        try {
            sweep();
        } catch (RuntimeException e) {
            log.warn("attendance sweep failed: reason={}", e.getClass().getSimpleName());
        }
    }

    /** One sweep pass (see class comment). */
    void sweep() {
        Set<Online> keys = new LinkedHashSet<>(store.openIntervals());
        keys.addAll(presence.onlinePairs());
        for (Online key : keys) {
            reconcile(key.sessionId(), key.userId(), true);
        }
        store.closeIneligible(clock.instant());
    }

    /**
     * Makes the row of (session, user) match the presence map now. {@code sweep} = no disconnect was seen, so a close
     * ends the interval at last_seen_at instead of now.
     */
    void reconcile(Long sessionId, Long userId, boolean sweep) {
        synchronized (lock(sessionId, userId)) {
            Instant now = clock.instant();
            if (presence.isOnline(sessionId, userId)) {
                store.open(sessionId, userId, now);
            } else if (sweep) {
                store.closeAtLastSeen(sessionId, userId, now);
            } else {
                store.close(sessionId, userId, now);
            }
        }
    }

    private Object lock(Long sessionId, Long userId) {
        return locks[Math.floorMod(31 * sessionId.hashCode() + userId.hashCode(), STRIPES)];
    }
}
