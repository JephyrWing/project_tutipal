-- PT-146 (PM 2026-11-30): when a course loses its teacher (removed from the org, teacher cleared or changed to an
-- unlinked teacher, or the teacher's account withdrawn) its SCHEDULED occurrences are no longer cancelled at once.
-- They stay SCHEDULED (owner_id unchanged, never opened) for app.org.teacher-grace (default 3 days) while the org
-- admin is warned (GET /api/orgs/{orgId}/admin/alerts); assigning a linked teacher clears the mark and moves the rooms,
-- otherwise the scheduler cancels them (CANCELLED, so the same slot can be re-created).
-- V31..V33 belong to other tracks (merge after them); this migration only adds a nullable column and a partial index.

ALTER TABLE courses ADD COLUMN teacher_missing_since TIMESTAMP(6) WITH TIME ZONE;

-- scheduler (expiry) and the org admin alerts: only the few courses currently without a teacher
CREATE INDEX idx_courses_teacher_missing ON courses (org_id, teacher_missing_since)
    WHERE teacher_missing_since IS NOT NULL;
