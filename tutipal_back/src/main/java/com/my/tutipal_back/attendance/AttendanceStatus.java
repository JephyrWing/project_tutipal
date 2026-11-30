package com.my.tutipal_back.attendance;

/** PT-135: PRESENT = joined in time, LATE = first join after start + late-after, ABSENT = participant never joined. */
public enum AttendanceStatus {
    PRESENT, LATE, ABSENT
}
