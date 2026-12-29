"""Deliberate bugs in code that needs no IntelliJ: compiled with kotlinc alone. plain.py <shard> <shards>; planted/plain.json: {"sources", "tests", "classes", "bugs": [{"name", "file", "old", "new"}]}.
Case 0 of every shard is the code as it is: its tests must pass."""
import json, os, pathlib, re, shutil, subprocess, sys, urllib.request
sys.stdout.reconfigure(encoding='utf-8')
c = json.loads(pathlib.Path('planted/plain.json').read_text('utf8')); me, n = int(sys.argv[1]), int(sys.argv[2]); w = pathlib.Path('planted/lib'); w.mkdir(exist_ok=True); jars = []
for u in ('junit/junit/4.13.2/junit-4.13.2.jar', 'org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar', 'com/google/code/gson/gson/2.11.0/gson-2.11.0.jar'):
    j = w / u.rsplit('/', 1)[1]; jars.append(str(j))
    if not j.exists(): urllib.request.urlretrieve('https://repo1.maven.org/maven2/' + u, j)
cp = os.pathsep.join(jars); kotlinc = shutil.which('kotlinc.bat') or shutil.which('kotlinc'); out = str(w / f'out-{me}.jar')
def run(name):
    pathlib.Path(out).unlink(missing_ok=True)
    args = w / f'args-{me}.txt'; args.write_text('\n'.join('"' + x.replace('\\', '/') + '"' for x in ['-nowarn', '-cp', cp, *c['sources'], *c['tests'], '-include-runtime', '-d', out]), 'utf8')
    r = subprocess.run([kotlinc, '@' + args.as_posix()], capture_output=True, text=True, encoding='utf8', errors='replace')
    if not pathlib.Path(out).exists(): print('NOCOMPILE', name, '|', (r.stdout + r.stderr)[-1500:], flush=True); return
    try: t = subprocess.run(['java', '-Xss1m', '-cp', out + os.pathsep + cp, 'org.junit.runner.JUnitCore', *c['classes']], capture_output=True, text=True, encoding='utf8', errors='replace', timeout=300).stdout
    except subprocess.TimeoutExpired: print('NOTICED', name, '| took too long', flush=True); return
    failed = re.findall(r'^\d+\) (\w+)', t, re.M); print('GREEN' if 'OK (' in t else 'NOTICED' if failed else 'STRANGE ' + t[-500:], name, '|', ', '.join(failed) or re.search(r'OK \(.*\)', t).group(0), flush=True)
    if name == 'as it is' and failed: print(t[:6000], flush=True)
run('as it is')
for b in c['bugs'][me::n]:
    p = pathlib.Path(b['file']); s = p.read_bytes(); t = s.decode('utf8').replace('\r\n', '\n')
    if t.count(b['old']) != 1: print('NOPLACE', b['name'], t.count(b['old']), flush=True); continue
    try: p.write_bytes(t.replace(b['old'], b['new']).encode('utf8')); run(b['name'])
    finally: p.write_bytes(s)
print('END OF RESULT')
