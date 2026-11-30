import { request } from './client'

const send = (method, body) => ({
  method,
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify(body),
})

/** QuizController */
export const quizzes = {
  // 선생님
  create: (sessionId, req) =>
    request(`/api/sessions/${sessionId}/quizzes`, send('POST', req)),
  generate: (sessionId, type, hint) =>
    request(`/api/sessions/${sessionId}/quizzes/generate`, send('POST', { type, hint })),
  approveDraft: (sessionId, draftId, req) =>
    request(`/api/sessions/${sessionId}/quizzes/drafts/${draftId}/approve`, send('POST', req)),
  sendDraft: (sessionId, draftId, req) =>
    request(`/api/sessions/${sessionId}/quizzes/drafts/${draftId}/send`, send('POST', req)),
  // PT-138 사전 퀴즈 초안 (시작 전 기관 회차 수업)
  predraft: (sessionId) => request(`/api/sessions/${sessionId}/quizzes/predraft`),
  setPredraft: (sessionId, enabled) =>
    request(`/api/sessions/${sessionId}/quizzes/predraft`, send('PUT', { enabled })),
  list: (sessionId) => request(`/api/sessions/${sessionId}/quizzes`),
  reuseTemplates: (sessionId, sourceSessionId) =>
    request(`/api/sessions/${sessionId}/quizzes/reuse/${sourceSessionId}`),
  close: (quizId) => request(`/api/quizzes/${quizId}/close`, { method: 'POST' }),
  answers: (quizId) => request(`/api/quizzes/${quizId}/answers`),
  regrade: (answerId, correct) =>
    request(`/api/quiz-answers/${answerId}`, send('PUT', { correct })),
  // 학생
  open: (sessionId) => request(`/api/sessions/${sessionId}/quizzes/open`),
  get: (quizId) => request(`/api/quizzes/${quizId}`),
  answer: (quizId, body) =>
    request(`/api/quizzes/${quizId}/answers`, send('POST', body)),
}
