package com.my.tutipal_back.learning.tutor.dto;

/** Spring의 기능 플래그이며 모델 준비 상태·품질이나 개별 문항 자격을 보증하지 않는다. */
public record TutorCapabilities(boolean agent, boolean variant) { }
