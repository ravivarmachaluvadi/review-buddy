"""One case of planted/cases.json: {"name", "test", "bug": {"file", "old", "new"} or none}. Says what each test did, with the whole message of a failure."""
import json, os, pathlib, subprocess, sys, xml.etree.ElementTree as E
import browser_guard; browser_guard.start()
c = json.loads(pathlib.Path('planted/cases.json').read_text('utf8'))[int(sys.argv[1])]
if c.get('bug'):
    p = pathlib.Path(c['bug']['file']); s = p.read_bytes().decode('utf8'); assert s.count(c['bug']['old']) == 1; p.write_bytes(s.replace(c['bug']['old'], c['bug']['new']).encode('utf8'))
names = c['test'].split()   # several classes: one after the other on one machine
r = subprocess.run(['bash', './gradlew', ':test', *[a for n in names for a in ('--tests', '*.' + n)], '--continue', '--console=plain'], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors='replace')
missing = 0
for name in names:
    found = [f for d in (pathlib.Path.home(), pathlib.Path('.').resolve()) for f in d.rglob(f'test-results/test/TEST-*.{name}.xml')]
    print('RESULT', c['name'], '|', name, '| exit', r.returncode)
    if not found: missing += 1; print('NOTHING RAN'); continue
    t = E.parse(found[0]).getroot(); print('TESTS', t.get('tests'), 'failed', int(t.get('failures')) + int(t.get('errors')), 'seconds', t.get('time'))
    for k in t.iter('testcase'):
        for f in [*k.findall('failure'), *k.findall('error')]: print('FAILED', k.get('name'), '\n', (f.text or '')[:6000])
    for k in t.iter('system-out'): print(*[l for l in (k.text or '').splitlines() if 'DIAGNOSIS' in l][:200], sep='\n')
if missing: print(r.stdout[-4000:])
print('END OF RESULT')
sys.exit(1 if missing else 0)
