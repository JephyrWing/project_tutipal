"""Manual isolated PT-124 verification. Never loads .env or connects to an existing DB."""
import argparse
import hashlib
import json
import os
import pathlib
import shutil
import socket
import subprocess
import tempfile
import threading
import time
import uuid
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

EXPECTED_SOURCE = 'a567a13cd760fcfaeef05d0d8a5404ea47d7e7a7'
EXISTING = ['tutipal-local-backend-1', 'tutipal-local-tutipal-db-1', 'tutipal-local-fastapi-1', 'tutipal-local-livekit-1']
WORKSPACE = pathlib.Path('D:/Tutipal').resolve()
HIDDEN = getattr(subprocess, 'CREATE_NO_WINDOW', 0)


def command(*args, **kwargs):
    return subprocess.check_output(args, text=True, encoding='utf-8', creationflags=HIDDEN, **kwargs).strip()


def baseline():
    return {name: command('docker', 'inspect', name, '--format', '{{.Id}} {{.Image}} {{.State.StartedAt}}') for name in EXISTING}


def hashes():
    paths = [WORKSPACE / 'infra/.env.local', WORKSPACE / 'tutipal_front/.env.development']
    return {str(p): hashlib.sha256(p.read_bytes()).hexdigest() if p.exists() else None for p in paths}


def free_port():
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        return sock.getsockname()[1]


def port_open(port):
    try:
        with socket.create_connection(('127.0.0.1', port), timeout=.2):
            return True
    except OSError:
        return False


def wait_for(fn, timeout=90):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        try:
            if fn():
                return
        except Exception:
            pass
        time.sleep(.2)
    raise TimeoutError('Isolated resource did not become ready')


def stamp():
    return time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--source-root', required=True)
    parser.add_argument('--output', required=True)
    args = parser.parse_args()
    source = pathlib.Path(args.source_root).resolve()
    output = pathlib.Path(args.output).resolve()
    if WORKSPACE not in source.parents or WORKSPACE not in output.parents:
        raise ValueError('Source and evidence must be inside the intended workspace')
    if command('git', '-C', str(source), 'rev-parse', 'HEAD') != EXPECTED_SOURCE:
        raise ValueError('Unexpected source SHA; re-read Jira and reserve the new target first')
    if command('git', '-C', str(source), 'status', '--porcelain', '--untracked-files=no'):
        raise ValueError('The protected product source must be clean')
    jar = source / 'tutipal_back/build/libs/server.jar'
    if not jar.is_file():
        raise ValueError('Build the verified source bootJar first')
    output.mkdir(parents=True, exist_ok=True)
    before, original_hashes = baseline(), hashes()
    existing_ports = {port: port_open(port) for port in (8080, 11434)}
    runtime = pathlib.Path(tempfile.mkdtemp(prefix='tutipal-pt124-widget-db-')).resolve()
    database = 'tutipal-pt124-widget-db-' + uuid.uuid4().hex[:8]
    image = command('docker', 'inspect', EXISTING[1], '--format', '{{.Image}}')
    db_port, server_port = free_port(), free_port()
    while server_port == db_port:
        server_port = free_port()
    token = uuid.uuid4().hex
    state = {'calls': [], 'holds': {}, 'failed_once': set()}
    mutex = threading.Lock()

    class Provider(BaseHTTPRequestHandler):
        def log_message(self, *_args):
            pass

        def body(self):
            if self.headers.get('Transfer-Encoding', '').lower() == 'chunked':
                data = b''
                while True:
                    size = int(self.rfile.readline().split(b';')[0], 16)
                    if not size:
                        self.rfile.readline()
                        return json.loads(data)
                    data += self.rfile.read(size)
                    self.rfile.read(2)
            return json.loads(self.rfile.read(int(self.headers.get('Content-Length', '0'))) or b'{}')

        def reply(self, value, status=200):
            data = json.dumps(value).encode()
            self.send_response(status)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):
            if self.path != '/_test/state' or self.headers.get('X-PT124-Control') != token:
                return self.reply({}, 403)
            with mutex:
                self.reply({'calls': state['calls'], 'held': list(state['holds'])})

        def do_POST(self):
            value = self.body()
            if self.path == '/_test/release':
                if self.headers.get('X-PT124-Control') != token:
                    return self.reply({}, 403)
                with mutex:
                    event = state['holds'].get(value.get('question'))
                if event:
                    event.set()
                return self.reply({'released': event is not None})
            if self.path != '/v1/agent/chat':
                return self.reply({'message': 'Unexpected isolated provider path'}, 503)
            question = value.get('question', '')
            with mutex:
                item = {'n': len(state['calls']) + 1, 'question': question, 'body': value, 'completed': False}
                state['calls'].append(item)
                fail = question.startswith('DB_FAIL_ONCE') and question not in state['failed_once']
                state['failed_once'].add(question)
            try:
                if fail:
                    return self.reply({'message': 'Controlled provider failure'}, 503)
                self.send_response(200)
                self.send_header('Content-Type', 'application/x-ndjson')
                self.send_header('Connection', 'close')
                self.end_headers()

                def emit(data):
                    self.wfile.write((json.dumps(data) + '\n').encode())
                    self.wfile.flush()

                emit({'start': {'materialIds': []}})
                if question.startswith('DB_HOLD'):
                    event = threading.Event()
                    with mutex:
                        state['holds'][question] = event
                    emit({'delta': 'DB_PARTIAL_' + str(item['n'])})
                    event.wait(30)
                emit({'delta': 'DB_REPLY_' + str(item['n'])})
                emit({'meta': {'agent': value['agent'], 'route': 'concept', 'nodes': ['respond'], 'llmCalls': 1,
                               'hintLevel': 1, 'suggestHelp': False, 'searchRound': 0, 'variant': None,
                               'retryable': False, 'usedMemoryIds': [], 'usedSummaryId': None}})
            except (BrokenPipeError, ConnectionResetError):
                pass
            finally:
                with mutex:
                    item['completed'] = True
                    state['holds'].pop(question, None)
                self.close_connection = True

    provider = ThreadingHTTPServer(('127.0.0.1', 0), Provider)
    provider.daemon_threads = True
    provider_port = provider.server_address[1]
    threading.Thread(target=provider.serve_forever, daemon=True).start()
    backend = None
    container_id = None
    result = {'sourceSha': EXPECTED_SOURCE, 'startedUTC': stamp(), 'databaseImage': image, 'testExit': None}
    result['harnessSha'] = command('git', '-C', str(pathlib.Path(__file__).resolve().parents[2]), 'rev-parse', 'HEAD')
    result['harnessFiles'] = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in
                              (pathlib.Path(__file__), pathlib.Path(__file__).with_name('widget-db.integration.mjs'))}
    result['ports'] = {'db': db_port, 'spring': server_port, 'provider': provider_port}
    result['jarSha256'] = hashlib.sha256(jar.read_bytes()).hexdigest()
    essential = {'PATH', 'JAVA_HOME', 'TEMP', 'TMP', 'SYSTEMROOT', 'WINDIR', 'USERPROFILE', 'LOCALAPPDATA', 'APPDATA',
                 'COMSPEC', 'PATHEXT', 'PROGRAMFILES', 'PROGRAMFILES(X86)', 'HOMEDRIVE', 'HOMEPATH', 'NUMBER_OF_PROCESSORS'}
    env = {k: v for k, v in os.environ.items() if k.upper() in essential}
    try:
        if command('docker', 'ps', '-a', '--filter', 'name=^/' + database + '$', '--format', '{{.ID}}'):
            raise ValueError('Disposable container name already exists')
        db_env = dict(env, POSTGRES_PASSWORD=uuid.uuid4().hex)
        container_id = command('docker', 'run', '--detach', '--rm', '--name', database,
                               '-p', f'127.0.0.1:{db_port}:5432', '-e', 'POSTGRES_DB=tutipal_e2e',
                               '-e', 'POSTGRES_USER=tutipal_e2e', '-e', 'POSTGRES_PASSWORD', image, env=db_env)
        wait_for(lambda: subprocess.run(['docker', 'exec', database, 'pg_isready', '-U', 'tutipal_e2e'],
                                        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, creationflags=HIDDEN).returncode == 0)
        env.update(SPRING_PROFILES_ACTIVE='local', DB_URL=f'jdbc:postgresql://127.0.0.1:{db_port}/tutipal_e2e',
                   DB_USER='tutipal_e2e', DB_PW=db_env['POSTGRES_PASSWORD'], DEV_LOGIN='true', SESSION_COOKIE_SECURE='false',
                   AI_AGENT_ENABLED='true', FAST_API_BASE_URL=f'http://127.0.0.1:{provider_port}', AI_INTERNAL_KEY=uuid.uuid4().hex,
                   LIVEKIT_INTERNAL_URL='http://127.0.0.1:9', LIVEKIT_API_KEY='disposable', LIVEKIT_API_SECRET=uuid.uuid4().hex,
                   MATERIAL_STORAGE='local', MATERIAL_LOCAL_PATH=str(runtime / 'materials'),
                   GOOGLE_CLIENT_ID='', GOOGLE_CLIENT_SECRET='', NAVER_CLIENT_ID='', NAVER_CLIENT_SECRET='',
                   KAKAO_CLIENT_ID='', KAKAO_CLIENT_SECRET='', OPENAI_API_KEY='', AWS_ACCESS_KEY_ID='', AWS_SECRET_ACCESS_KEY='', AWS_SESSION_TOKEN='')
        java = str(pathlib.Path(env['JAVA_HOME']) / 'bin/java.exe')
        with (output / 'spring.log').open('w', encoding='utf-8') as log:
            backend = subprocess.Popen([java, '-jar', str(jar), '--server.address=127.0.0.1', f'--server.port={server_port}'],
                                       cwd=runtime, env=env, stdout=log, stderr=subprocess.STDOUT, creationflags=HIDDEN)
            wait_for(lambda: urllib.request.urlopen(f'http://127.0.0.1:{server_port}/actuator/health', timeout=1).status == 200)
            node_env = dict(env, PT124_SOURCE_ROOT=str(source), PT124_SPRING_URL=f'http://127.0.0.1:{server_port}',
                            PT124_CONTROL_URL=f'http://127.0.0.1:{provider_port}', PT124_CONTROL_TOKEN=token,
                            PT124_DB_CONTAINER=database, PT124_EVIDENCE=str(output))
            script = pathlib.Path(__file__).with_name('widget-db.integration.mjs')
            with (output / 'ui.log').open('w', encoding='utf-8') as ui_log:
                run = subprocess.run(['node', str(script)], cwd=source / 'tutipal_front', env=node_env,
                                     stdout=ui_log, stderr=subprocess.STDOUT, creationflags=HIDDEN, timeout=420)
            result['testExit'] = run.returncode
            if run.returncode:
                raise RuntimeError('Widget/DB verification failed; inspect ui.log')
    except Exception as error:
        result['error'] = str(error)
    finally:
        with mutex:
            for event in state['holds'].values():
                event.set()
        if backend:
            backend.terminate()
            try:
                backend.wait(timeout=15)
            except subprocess.TimeoutExpired:
                backend.kill()
                backend.wait(timeout=5)
        provider.shutdown()
        provider.server_close()
        if container_id:
            actual = command('docker', 'inspect', database, '--format', '{{.Id}}')
            if actual != container_id:
                raise RuntimeError('Disposable container identity changed; cleanup refused')
            command('docker', 'stop', database)
        if runtime.parent != pathlib.Path(tempfile.gettempdir()).resolve() or not runtime.name.startswith('tutipal-pt124-widget-db-'):
            raise RuntimeError('Unexpected temporary runtime path; cleanup refused')
        shutil.rmtree(runtime)
        result['endedUTC'] = stamp()
        result['cleanup'] = {'containersUnchanged': before == baseline(), 'envUnchanged': original_hashes == hashes(),
                             'containerAbsent': not command('docker', 'ps', '-a', '--filter', 'name=^/' + database + '$', '--format', '{{.ID}}'),
                             'runtimeAbsent': not runtime.exists(),
                             'temporaryPortsClosed': all(not port_open(port) for port in (db_port, server_port, provider_port)),
                             'existingPortsUnchanged': existing_ports == {port: port_open(port) for port in existing_ports},
                             'sourceUnchanged': command('git', '-C', str(source), 'rev-parse', 'HEAD') == EXPECTED_SOURCE
                             and not command('git', '-C', str(source), 'status', '--porcelain', '--untracked-files=no')}
        (output / 'provider.json').write_text(json.dumps(state['calls'], ensure_ascii=False, indent=2), encoding='utf-8')
        (output / 'summary.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
        print(json.dumps(result))
    if result.get('error') or not all(result['cleanup'].values()):
        raise SystemExit(1)


if __name__ == '__main__':
    main()
