package com.my.tutipal_back.attendance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.my.tutipal_back.common.realtime.Presence;
import com.my.tutipal_back.common.realtime.Presence.Online;
import com.my.tutipal_back.common.realtime.Presence.PresenceChanged;
import com.my.tutipal_back.sessions.service.SessionEnded;
import com.my.tutipal_back.sessions.service.StudySessionService.ParticipantRemoved;

/**
 * PT-135: interval merge over duplicate tabs and reconnects, lost disconnects closed by the sweep at last_seen_at,
 * and concurrent connect/disconnect of the same student converging to the presence map. The store is an in-memory
 * model of the V30 statements (the SQL itself is covered by AttendancePostgresTest).
 */
class AttendanceTrackerTest {

    private static final long SESSION = 7L;
    private static final long STUDENT = 42L;
    private static final Instant T0 = Instant.parse("2026-11-30T01:00:00Z");

    /** Presence map stand-in: subscription id → (session, user). */
    private final Map<String, Online> subscriptions = new ConcurrentHashMap<>();
    private final Presence presence = mock(Presence.class);
    private final MutableClock clock = new MutableClock(T0);
    private FakeStore store;
    private AttendanceTracker tracker;

    @BeforeEach
    void setUp() {
        when(presence.isOnline(anyLong(), anyLong())).thenAnswer(inv -> subscriptions.containsValue(
                new Online(inv.getArgument(0), inv.getArgument(1))));
        when(presence.onlinePairs()).thenAnswer(inv -> Set.copyOf(subscriptions.values()));
        store = new FakeStore();
        tracker = new AttendanceTracker(store, presence, clock);
    }

    private void subscribe(String id) {
        subscriptions.put(id, new Online(SESSION, STUDENT));
        tracker.onPresenceChanged(new PresenceChanged(SESSION, STUDENT));
    }

    private void unsubscribe(String id) {
        subscriptions.remove(id);
        tracker.onPresenceChanged(new PresenceChanged(SESSION, STUDENT));
    }

    private void advance(Duration d) {
        clock.now.set(clock.now.get().plus(d));
    }

    @Test
    void firstSubscriptionOpensAnIntervalAndTheLastOneClosesIt() {
        subscribe("a");
        advance(Duration.ofMinutes(5));
        unsubscribe("a");

        FakeStore.State s = store.state(SESSION, STUDENT);
        assertThat(s.firstJoinedAt).isEqualTo(T0);
        assertThat(s.openSince).isNull();
        assertThat(s.lastLeftAt).isEqualTo(T0.plus(Duration.ofMinutes(5)));
        assertThat(s.dwellSeconds).isEqualTo(300);
    }

    @Test
    void duplicateTabsShareOneInterval() {
        subscribe("tab1");
        advance(Duration.ofMinutes(1));
        subscribe("tab2");
        advance(Duration.ofMinutes(1));
        unsubscribe("tab1");               // still in class through tab2

        assertThat(store.state(SESSION, STUDENT).openSince).isEqualTo(T0);
        advance(Duration.ofMinutes(1));
        unsubscribe("tab2");

        FakeStore.State s = store.state(SESSION, STUDENT);
        assertThat(s.openSince).isNull();
        assertThat(s.dwellSeconds).isEqualTo(180);
        assertThat(store.opens).isEqualTo(1);   // second tab did not start a new interval
    }

    @Test
    void reconnectAddsToTheSameRowAndKeepsTheFirstJoin() {
        subscribe("a");
        advance(Duration.ofMinutes(10));
        unsubscribe("a");
        advance(Duration.ofMinutes(30));    // away: not counted
        subscribe("b");
        advance(Duration.ofMinutes(5));
        unsubscribe("b");

        FakeStore.State s = store.state(SESSION, STUDENT);
        assertThat(s.firstJoinedAt).isEqualTo(T0);
        assertThat(s.dwellSeconds).isEqualTo(15 * 60);
        assertThat(store.rows()).isEqualTo(1);
    }

    @Test
    void sweepClosesALostDisconnectAtLastSeenNotNow() {
        subscribe("a");
        advance(Duration.ofMinutes(1));
        tracker.sweep();                    // still connected: last seen refreshed to T0+1m
        subscriptions.clear();              // connection gone without a disconnect event (crash, restart)
        advance(Duration.ofMinutes(10));
        tracker.sweep();

        FakeStore.State s = store.state(SESSION, STUDENT);
        assertThat(s.openSince).isNull();
        assertThat(s.lastLeftAt).isEqualTo(T0.plus(Duration.ofMinutes(1)));
        assertThat(s.dwellSeconds).isEqualTo(60);
        assertThat(store.ineligibleSweeps).isEqualTo(2);
    }

    @Test
    void sweepReopensAMissingIntervalOfAConnectedStudent() {
        subscriptions.put("a", new Online(SESSION, STUDENT));   // subscribed, but the open write was lost
        tracker.sweep();

        assertThat(store.state(SESSION, STUDENT).openSince).isEqualTo(T0);
    }

    @Test
    void participantRemovalAndSessionEndCloseNow() {
        subscribe("a");
        advance(Duration.ofMinutes(2));
        tracker.onParticipantRemoved(new ParticipantRemoved(SESSION, STUDENT));
        assertThat(store.state(SESSION, STUDENT).dwellSeconds).isEqualTo(120);

        tracker.onSessionEnded(new SessionEnded(SESSION));
        assertThat(store.endedSessions).containsExactly(SESSION);
    }

    @Test
    void storeFailureDoesNotBreakThePresencePath() {
        store.failNext = true;
        subscribe("a");                     // no exception reaches the STOMP thread
        tracker.sweep();                    // and the sweep repairs it
        assertThat(store.state(SESSION, STUDENT).openSince).isEqualTo(T0);
    }

    @Test
    void concurrentConnectsAndDisconnectsOfOneStudentConvergeToThePresenceMap() throws Exception {
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int round = 0; round < 50; round++) {
                subscriptions.clear();
                store = new FakeStore();
                tracker = new AttendanceTracker(store, presence, clock);
                CyclicBarrier barrier = new CyclicBarrier(threads);
                List<Future<?>> done = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    String tab = "tab" + t;
                    boolean stays = t == 0 && round % 2 == 0;    // even rounds: one tab stays connected
                    done.add(pool.submit(() -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        subscribe(tab);
                        if (!stays) {
                            unsubscribe(tab);
                        }
                        return null;
                    }));
                }
                for (Future<?> f : done) {
                    f.get(10, TimeUnit.SECONDS);
                }
                assertThat(store.overlaps.get()).isZero();
                assertThat(store.rows()).isEqualTo(1);
                boolean online = !subscriptions.isEmpty();
                assertThat(store.state(SESSION, STUDENT).openSince != null).as("round %d", round).isEqualTo(online);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** In-memory model of the AttendanceStore statements the tracker uses. Detects overlapping writes per key. */
    static final class FakeStore extends AttendanceStore {

        static final class State {
            Instant firstJoinedAt;
            Instant lastLeftAt;
            Instant openSince;
            Instant lastSeenAt;
            long dwellSeconds;
        }

        private final Map<Online, State> rows = new HashMap<>();
        private final AtomicInteger inside = new AtomicInteger();
        final AtomicInteger overlaps = new AtomicInteger();
        final List<Long> endedSessions = new ArrayList<>();
        int opens;
        int ineligibleSweeps;
        boolean failNext;

        FakeStore() {
            super(null, null);
        }

        synchronized State state(long s, long u) {
            return rows.get(new Online(s, u));
        }

        synchronized int rows() {
            return rows.size();
        }

        private void enter() {
            if (inside.incrementAndGet() > 1) {
                overlaps.incrementAndGet();
            }
            Thread.yield();
            if (failNext) {
                failNext = false;
                inside.decrementAndGet();
                throw new IllegalStateException("db down");
            }
        }

        private void exit() {
            inside.decrementAndGet();
        }

        private State row(long s, long u) {
            synchronized (this) {
                return rows.get(new Online(s, u));
            }
        }

        @Override
        int open(long s, long u, Instant now) {
            enter();
            try {
                State st = row(s, u);
                if (st == null) {
                    st = new State();
                    st.firstJoinedAt = now;
                    st.lastSeenAt = now;
                    synchronized (this) {
                        rows.put(new Online(s, u), st);
                    }
                }
                if (st.openSince == null) {
                    st.openSince = now;
                    opens++;
                }
                if (now.isAfter(st.lastSeenAt)) {
                    st.lastSeenAt = now;
                }
                return 1;
            } finally {
                exit();
            }
        }

        @Override
        int close(long s, long u, Instant at) {
            enter();
            try {
                return closeAt(row(s, u), at);
            } finally {
                exit();
            }
        }

        @Override
        int closeAtLastSeen(long s, long u, Instant now) {
            enter();
            try {
                State st = row(s, u);
                return st == null ? 0 : closeAt(st, st.lastSeenAt);
            } finally {
                exit();
            }
        }

        private static int closeAt(State st, Instant at) {
            if (st == null || st.openSince == null) {
                return 0;
            }
            Instant end = at.isBefore(st.openSince) ? st.openSince : at;
            st.dwellSeconds += Duration.between(st.openSince, end).toSeconds();
            st.lastLeftAt = end;
            st.openSince = null;
            return 1;
        }

        @Override
        int closeSession(long sessionId, Instant now) {
            endedSessions.add(sessionId);
            return 0;
        }

        @Override
        int closeIneligible(Instant now) {
            ineligibleSweeps++;
            return 0;
        }

        @Override
        synchronized List<Online> openIntervals() {
            return rows.entrySet().stream().filter(e -> e.getValue().openSince != null).map(Map.Entry::getKey)
                    .collect(Collectors.toList());
        }
    }

    static final class MutableClock extends Clock {
        final AtomicReference<Instant> now;

        MutableClock(Instant start) {
            this.now = new AtomicReference<>(start);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}
