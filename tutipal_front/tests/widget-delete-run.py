"""Deletion-only fixture selection over the pinned, read-only PR117 isolated runner."""
import hashlib
import importlib.util
import json
import pathlib
import subprocess
import sys

PIN = '98ac060264a807121aeeb37631795cb2390fb9ff'
workspace = pathlib.Path('D:/Tutipal').resolve()
dependency = workspace / '.tmp/pt124-widget-db-validation'
if subprocess.check_output(['git', '-C', str(dependency), 'rev-parse', 'HEAD'], text=True).strip() != PIN:
    raise RuntimeError('Re-read Jira before changing the protected runner dependency')
if subprocess.check_output(['git', '-C', str(dependency), 'status', '--porcelain', '--untracked-files=no'], text=True).strip():
    raise RuntimeError('Protected runner dependency is dirty')
script = pathlib.Path(__file__).resolve().with_name('widget-delete.integration.mjs')
original = dependency / 'tutipal_front/tests/widget-db-run.py'
spec = importlib.util.spec_from_file_location('pt124_pinned_runner', original)
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


class DeletionProcessSelection:
    def __getattr__(self, name):
        return getattr(subprocess, name)

    def run(self, args, **kwargs):
        if args[0] == 'node':
            expected = original.with_name('widget-db.integration.mjs')
            if pathlib.Path(args[1]).resolve() != expected.resolve():
                raise RuntimeError('Unexpected Node fixture: refused')
            args = [args[0], str(script), *args[2:]]
        return subprocess.run(args, **kwargs)


# Only this imported module receives the process selector; no source or global subprocess patch.
runner.subprocess = DeletionProcessSelection()
try:
    runner.main()
finally:
    if '--output' in sys.argv:
        output = pathlib.Path(sys.argv[sys.argv.index('--output') + 1]).resolve()
        if workspace not in output.parents:
            raise RuntimeError('Evidence must remain inside workspace')
        summary = output / 'summary.json'
        if summary.exists():
            data = json.loads(summary.read_text())
            data['deletionHarnessSha'] = subprocess.check_output(
                ['git', '-C', str(script.parents[2]), 'rev-parse', 'HEAD'], text=True).strip()
            data['deletionHarnessFiles'] = {p.name: hashlib.sha256(p.read_bytes()).hexdigest()
                                            for p in (pathlib.Path(__file__), script)}
            data['runnerDependencySha'] = PIN
            summary.write_text(json.dumps(data, indent=2), encoding='utf-8')
