/** These values select a UI scope only. Spring remains the authority for every stored turn. */
export function widgetStorageContext({ navigation, me, session, settings }) {
  if (!me?.id) throw Object.assign(new Error('메인 창에서 다시 로그인해 주세요.'), { status: 401 })
  if (!settings?.enabled || typeof settings.sourceId !== 'string' || !settings.sourceId) {
    throw new Error('선택 창을 미리보고 분석을 시작해 주세요.')
  }
  if (!navigation || !['personal', 'session'].includes(navigation.mode)) {
    throw new Error('메인 창에서 개인 학습이나 참여 수업을 열어 주세요.')
  }
  const base = { userId: me.id, windowId: settings.sourceId, analysisActive: true }
  if (navigation.mode === 'personal') {
    if (navigation.sessionId != null || !['USER', 'ADMIN'].includes(me.role)) throw new Error('학습 계정을 다시 확인해 주세요.')
    return { ...base, mode: 'personal', role: me.role, topic: navigation.topic }
  }
  if (!Number.isSafeInteger(navigation.sessionId) || navigation.sessionId < 1
      || !session || String(session.id) !== String(navigation.sessionId)) {
    throw new Error('참여 수업을 다시 확인해 주세요.')
  }
  if (session.ended) throw Object.assign(new Error('종료된 수업에서는 새 질문을 보낼 수 없어요.'), { status: 410 })
  if (!['STUDENT', 'TEACHER'].includes(session.myRole)) throw Object.assign(new Error('수업 참여 권한을 확인해 주세요.'), { status: 403 })
  return { ...base, mode: session.myRole === 'TEACHER' ? 'teacher' : 'student', role: session.myRole,
    sessionId: navigation.sessionId, topic: session.topic }
}
