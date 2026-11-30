import { execFile, spawn } from 'node:child_process'
import { promisify } from 'node:util'
import { once } from 'node:events'

export async function request(app, url, body, method = body === undefined ? 'GET' : 'POST') {
  return app.page.evaluate(async ({ url, body, method }) => {
    const options = { method }
    if (method !== 'GET') {
      const csrf = await (await fetch('/api/auth/csrf')).json()
      options.headers = { [csrf.headerName]: csrf.token }
      if (body !== undefined) {
        options.headers['Content-Type'] = 'application/json'
        options.body = JSON.stringify(body)
      }
    }
    const response = await fetch(url, options)
    const text = await response.text()
    return { status: response.status, data: text ? JSON.parse(text) : null }
  }, { url, body, method })
}

function psqlArgs() {
  const container = process.env.E2E_DB_CONTAINER ?? `tutipal-pt24-${process.env.GITHUB_RUN_ID}`
  const db = process.env.E2E_DB_URL?.split('/').at(-1) ?? 'tutipal_e2e'
  if (!/^(tutipal-pt24-\d+|tutipal-pt20-quiz-e2e)$/.test(container)
      || !/^tutipal_e2e(?:_[a-z0-9]+)?$/.test(db)) {
    throw new Error('PT-20 requires its disposable E2E PostgreSQL container/database')
  }
  return [container, 'psql', '-X', '-v', 'ON_ERROR_STOP=1', '-U', 'tutipal_e2e', '-d', db]
}

export async function query(sql) {
  const { stdout } = await promisify(execFile)('docker', ['exec', ...psqlArgs(), '-tAc', sql], { timeout: 10_000 })
  return stdout.trim()
}

export function answerRows(quizId) {
  if (!Number.isSafeInteger(quizId) || quizId < 1) throw new Error('Invalid synthetic quiz ID')
  return query(`SELECT coalesce(json_agg(row_to_json(a)), '[]') FROM
    (SELECT id, user_id, choice_index, text FROM quiz_answers WHERE quiz_id=${quizId} ORDER BY id) a`)
    .then(JSON.parse)
}

export async function blockAnswerInserts() {
  const args = psqlArgs()
  const child = spawn('docker', ['exec', '-i', ...args], { stdio: ['pipe', 'pipe', 'pipe'] })
  let output = '', errors = ''
  child.stdout.on('data', chunk => { output += chunk })
  child.stderr.on('data', chunk => { errors += chunk })
  const closed = once(child, 'close').then(([code]) => {
    if (code !== 0) throw new Error(`PT-20 lock process failed (${code}): ${errors}`)
  })
  // SHARE permits the initial SELECT in both requests and blocks their INSERT locks.
  child.stdin.write('BEGIN;\nSET LOCAL idle_in_transaction_session_timeout=\'20s\';\nLOCK TABLE quiz_answers IN SHARE MODE;\n\\echo PT20_LOCKED\n')
  return {
    ready: () => output.includes('PT20_LOCKED'),
    async waiting() {
      return Number(await query("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND pid<>pg_backend_pid() AND wait_event_type='Lock' AND query ~* 'insert[[:space:]]+into[[:space:]]+quiz_answers'"))
    },
    async release() { child.stdin.end('ROLLBACK;\n'); await closed },
  }
}
