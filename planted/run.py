"""Puts one deliberate bug after another into the code and runs the test class that has to notice it: run.py <part> <parts>
A catch is a named test that failed on an assertion, or twice with the same other error. Code that doesn't compile, a class that isn't
found or a broken index of the test IDE is no catch. Each test class has to be green without a bug, before the bugs and after them."""
import json, os, pathlib, re, shutil, subprocess, sys, time, xml.etree.ElementTree as ET
import browser_guard
sys.stdout.reconfigure(encoding='utf-8', line_buffering=True)
root = pathlib.Path(__file__).resolve().parent.parent
base = pathlib.Path(os.environ['LOCALAPPDATA']) / 'ReviewBuddy/build' if os.environ.get('LOCALAPPDATA') else root / 'build'
results = base / 'test-results/test'
ASSERTED = ('AssertionError', 'AssertionFailedError', 'ComparisonFailure', 'FileComparisonFailedError')
MISSING = ('NoClassDefFoundError', 'ClassNotFoundException', 'initializationError', 'ExceptionInInitializerError', 'NoSuchMethodError')
INDEX = ('ServiceNotReadyException', 'REQUIRES_REBUILD', 'CorruptedException', 'StorageException')
gradle = ['cmd', '/c', str(root / 'gradlew.bat')] if os.name == 'nt' else ['bash', str(root / 'gradlew')]


def fresh():
    """Throws the test IDE's index away: a killed test process can damage it, and then searches find less than there is."""
    for d in [*base.parent.rglob('system-test'), *root.glob('.intellijPlatform/**/system-test')]:
        shutil.rmtree(d, ignore_errors=True)


def threads():
    """What each test program that doesn't end is doing."""
    for line in subprocess.run(['jps', '-l'], capture_output=True, text=True).stdout.splitlines():
        pid, _, what = line.partition(' '); print('PROGRAM', line)
        if 'Worker' in what: print(subprocess.run(['jcmd', pid, 'Thread.print', '-l'], capture_output=True, text=True, errors='replace').stdout[:200000]); subprocess.run(['jcmd', pid, 'VM.command_line']); print('END OF THREADS')


def once(test, stop):
    """('OK', tests, failures) | ('NO COMPILE' | 'NO END' | 'NO RESULT', 0, [])"""
    shutil.rmtree(results, ignore_errors=True)
    command = [*gradle, ':test', '--tests', '*.' + test, '--console=plain', '--no-build-cache', *(['--fail-fast'] if stop else [])]
    p = subprocess.Popen(command, cwd=root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding='utf8', errors='replace')
    try: p.stdout_text = p.communicate(timeout=1200)[0]
    except subprocess.TimeoutExpired:
        threads(); p.kill(); subprocess.run([*gradle, '--stop'], cwd=root); fresh()
        return 'NO END', 0, []
    files = list(results.glob('TEST-*.xml'))
    if not files:
        lines = p.stdout_text.splitlines(); at = next((i for i, l in enumerate(lines) if 'went wrong' in l), len(lines))
        print('   ', *[l[:300] for l in [*(l for l in lines if re.search(r'^e: |FAILED', l)), *lines[at:at + 8]]][:14], sep='\n    ')
        return 'NO COMPILE' if re.search(r'compile\w*Kotlin FAILED|compile\w*Java FAILED', p.stdout_text) else 'NO RESULT', 0, []
    ran, failed = 0, []
    for f in files:
        for c in ET.parse(f).getroot().iter('testcase'):
            if c.find('skipped') is not None: continue
            ran += 1
            for e in [*c.findall('failure'), *c.findall('error')]:
                failed.append((c.get('name'), (e.get('type') or '').split('.')[-1], (e.get('message') or '')[:200], (e.text or '')[:4000]))
    return 'OK', ran, failed


def judged(test, stop):
    """(result, tests, failing test, error)"""
    before = None
    for _ in range(4):
        what, ran, failed = once(test, stop)
        if what != 'OK': return what, 0, '', ''
        if not failed: return ('MISSED' if ran else 'NO RESULT'), ran, '', ''
        name, kind, message, text = failed[0]
        if not stop: print('   ', name, kind, message, text[:3000], sep='\n    ')   # without a bug: the whole story
        if any(x in name or x in kind for x in MISSING): return 'BROKEN', ran, name, kind
        if any(x in kind or x in text for x in INDEX): fresh(); before = None; continue
        if kind in ASSERTED or before == (name, kind): return 'CAUGHT', ran, name, kind
        before = (name, kind)
    return ('NOT SURE', 0, *(before or ('', '')))


def main():
    browser_guard.start()
    part, parts = int(sys.argv[1]), int(sys.argv[2])
    bugs = json.loads((root / 'planted/bugs.json').read_text('utf8'))
    for b in bugs: b['test'] = [b['test']] if isinstance(b['test'], str) else b['test']   # one class after another, until one notices it
    bugs.sort(key=lambda b: (b['test'], b['name']))
    weights = json.loads((root / 'planted/seconds.json').read_text('utf8')) if (root / 'planted/seconds.json').exists() else {}
    weigh = lambda b: weights.get(b['test'][0].split('.')[0], 60)
    total, at, mine = sum(map(weigh, bugs)), 0, []
    for b in bugs:   # neighbours stay together, so that a part has few test classes to try without a bug
        if int(at * parts / total) == part: mine.append(b)
        at += weigh(b)
    out = root / f'planted/result-{part}.jsonl'; began = time.time(); classes = list(dict.fromkeys(t.split('.')[0] for b in mine for t in b['test']))
    print(f'part {part} of {parts}: {len(mine)} bugs, classes {classes}')
    def note(**row):
        with open(out, 'a', encoding='utf8') as h: h.write(json.dumps(row, ensure_ascii=False) + '\n')
        print(f"{time.time() - began:6.0f} s  {row['result']:<10} {row['name']}  | {row['tests']} tests, {row['seconds']} s | {row['failed']} | {row['error']}")
    def control(when):
        green = True
        for c in classes:
            s = time.time(); r = judged(c, False)
            for _ in range(2):   # a download can fail
                if r[0] in ('NO RESULT', 'NO END'): print('AGAIN', c, r[0]); time.sleep(30); r = judged(c, False)
            note(name=f'no bug, {when}: {c}', test=c, result='GREEN' if r[0] == 'MISSED' else 'RED ' + r[0], tests=r[1], failed=r[2], error=r[3], seconds=round(time.time() - s)); green &= r[0] == 'MISSED'
        return green
    if not control('before'): sys.exit('Not every test class is green without a bug: nothing tried')
    for b in mine:
        f = root / b['file']; text = f.read_bytes(); s = time.time(); t = text.decode('utf8')
        if t.count(b['old']) != 1: r = (f'TEXT {t.count(b["old"])}x', 0, '', '')
        else:
            f.write_bytes(t.replace(b['old'], b['new']).encode('utf8'))
            try:
                for t in b['test']:
                    r = judged(t, True)
                    if r[0] != 'MISSED': break
            finally: f.write_bytes(text)
        note(name=b['name'], test=' '.join(b['test']), result=r[0], tests=r[1], failed=r[2], error=r[3], seconds=round(time.time() - s))
    if not control('after'): sys.exit('Not every test class was green again after the bugs')


main()
