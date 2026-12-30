"""One case of planted/cases.json: what the plugin shows for a public project, which is read, never built. dump.py jars|run <number>
{"name", "sections", "template", "heap", "out"}; "wide@1of2" asks about half of the methods."""
import hashlib, json, os, pathlib, random, shutil, subprocess, sys, time, urllib.error, urllib.request, xml.etree.ElementTree as E
from concurrent.futures import ThreadPoolExecutor
sys.stdout.reconfigure(encoding='utf-8'); here = pathlib.Path('.').resolve(); D = here / 'planted/dump'; T = pathlib.Path(os.environ['RUNNER_TEMP']); what, number = sys.argv[1:3]
c = json.loads((here / 'planted/cases.json').read_text('utf8'))[int(number)]; p = json.loads((D / 'projects.json').read_text('utf8'))[c['name']]; J = T / 'jars'; R = T / 'eval' / c['name']; s = time.time()
REPOS = ('https://repo1.maven.org/maven2/', 'https://packages.confluent.io/maven/', 'https://build.shibboleth.net/maven/releases/')
def whole(url):
    # The 60 seconds are for each piece; a server that sends a few bytes a minute held a machine for an hour (30 Dec)
    b, start = b'', time.time()
    with urllib.request.urlopen(urllib.request.Request(url, headers={'User-Agent': 'jar-fetch'}), timeout=60) as f:
        end = start + max(180, int(f.headers.get('Content-Length') or 0) / 200_000) # playwright's driver has 190 MB
        while piece := f.read1(1 << 20):
            b += piece
            if time.time() > end: raise OSError('too slow')
    return b
GIVEN_UP = []
def jar(x):
    rel, sha = x; f = J / rel
    if f.exists() and hashlib.sha256(f.read_bytes()).hexdigest() == sha: return None
    # Maven Central says 429 to a machine that asks too much (many machines share an address): then only waiting helps, and the other places' 404 says nothing
    why, wait = [], 0
    for go in range(12):
        busy = False
        for r in REPOS:
            try: b = whole(r + rel)
            except urllib.error.HTTPError as e: why.append(str(e.code)); busy |= e.code not in (401, 404); continue
            except OSError as e: why.append(str(e)); busy = True; continue
            if hashlib.sha256(b).hexdigest() == sha: f.parent.mkdir(parents=True, exist_ok=True); f.write_bytes(b); return None
            why.append('another content')
        if not busy and go >= 1: break
        if wait > 1500 or GIVEN_UP: GIVEN_UP.append(rel); break # the machine as a whole, or 230 libraries would wait one after the other
        wait += (pause := min(5 * 2 ** go, 240) * random.uniform(.7, 1.3) if busy else 5); time.sleep(pause)
    why = ', '.join(dict.fromkeys(why))
    return f'{rel}: {why}'
if what == 'jars':
    with ThreadPoolExecutor(8) as t: bad = [x for x in t.map(jar, p['jars']) if x]
    print(len(p['jars']), 'libraries,', len(bad), 'missing', *bad, sep='\n  '); print(round(time.time() - s), 's'); sys.exit(1 if bad else 0)
def git(*a, check=True): return subprocess.run(['git', '-C', str(R), *a], check=check, stdout=subprocess.PIPE, text=True, encoding='utf8').stdout.strip()
R.mkdir(parents=True); git('init', '-q', '-b', 'start'); git('config', 'core.autocrlf', 'false'); git('config', 'core.longpaths', 'true'); git('config', 'diff.algorithm', 'histogram'); git('remote', 'add', 'origin', p['url'])
if not p.get('mergebase'): git('fetch', '-q', '--no-tags', '--depth', '1', 'origin', p['head'])   # only its files are wanted
for depth in ('200', '2000', None) if p.get('mergebase') else ():
    git('fetch', '-q', '--no-tags', *(['--depth', depth] if depth else ['--unshallow']), 'origin', p['head'], p['master'])
    if git('merge-base', p['master'], p['head'], check=False) == p['mergebase']: break
else:
    if p.get('mergebase'): sys.exit('another merge base')
if p.get('master'): git('branch', 'master', p['master'])
git('checkout', '-q', '-b', p['branch'], p['head'])
assert git('rev-parse', 'HEAD^{tree}') == p['tree'] and len(git('ls-files').splitlines()) == p['files'] and not git('status', '--short'), 'not the same files'
print('project ready,', round(time.time() - s), 's', flush=True)
A = pathlib.Path(os.environ['LOCALAPPDATA']); A.mkdir(parents=True, exist_ok=True); O = here / 'planted/out'; O.mkdir(exist_ok=True); sections, _, part = c['sections'].partition('@')
target = O / f'{c["name"]}.{sections.replace(",", "-")}{part}.txt'; lst = T / 'jars.txt'; lst.write_text('\n'.join((J / x[0]).as_posix() for x in p['jars']), 'utf8')
jdk = pathlib.Path(os.environ['FULL_JDK']).as_posix()
(A / 'dump7j.txt').write_text('\n'.join([target.as_posix(), lst.as_posix(), sections, f'{R.as_posix()}|{p["branch"]}'] + ([jdk] if c['template'] != 'Dump7jTest.next.txt' else [])), 'utf8'); shutil.copy(D / 'picked20.txt', A)
if (D / f'tables-{c["name"]}.txt').exists(): shutil.copy(D / f'tables-{c["name"]}.txt', A / 'tables.txt')
if c['template'] in ('Dump7oTest.kt.txt', 'Tables12.kt.txt', 'Events12.kt.txt', 'Entries12.kt.txt', 'Tx12.kt.txt', 'Speed12.kt.txt', 'RealTx12.kt.txt', 'Prof12.kt.txt', 'ProfWays12.kt.txt') and (D / f'modules-{c["name"]}.txt').exists():
    with open(A / 'dump7j.txt', 'a', encoding='utf8') as h: h.write('\n' + (D / f'modules-{c["name"]}.txt').as_posix())  # one module for each Maven module
def share(t):
    if not part: return t
    i, k = map(int, part.split('of')); files = sorted({l.split('\t')[0] for l in t.splitlines() if l.strip()}); mine = set(files[i - 1::k])
    return '\n'.join(('' if l.split('\t')[0] in mine else '-') + l for l in t.splitlines() if l.strip()) + '\n'
if 'wide' in sections: (A / 'wide.txt').write_text(share((D / f'wide-{c["name"]}.txt').read_text('utf8')), 'utf8')
g = here / 'build.gradle.kts'; t = g.read_text('utf8')
for a, b in (('testFramework(TestFrameworkType.Platform)', 'plugin("Lombook Plugin:252.28539.149")\n        testFramework(TestFrameworkType.Platform)'), ('dependsOn(springStubs.classesTaskName)', f'dependsOn(springStubs.classesTaskName); maxHeapSize = "{c["heap"]}"')):
    assert a in t; t = t.replace(a, b, 1)
g.write_text(t, 'utf8'); (here / 'src/test/kotlin/io/github/ravivarmachaluvadi/reviewbuddy/ui/Dump7jTest.kt').write_text((D / c['template']).read_text('utf8'), 'utf8')
r = subprocess.run((['cmd', '/c', 'gradlew.bat'] if os.name == 'nt' else ['bash', './gradlew']) + [':test', '--tests', '*.Dump7jTest', '--console=plain'], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding='utf8', errors='replace')
print('gradle exit', r.returncode, round(time.time() - s), 's in all'); print(*[l for l in r.stdout.splitlines() if l.startswith('e: ')][:20], sep='\n')
k = r.stdout.find('WENTWRONG'); print(r.stdout[k:k + 2500] if k >= 0 else '')
if not target.exists(): print(r.stdout[-6000:]); sys.exit('no output')
lines = target.read_text('utf8').splitlines(); print(len(lines), 'lines'); print(*[l[:400] for l in lines if l.startswith(('TIME', 'ERROR', 'HEAD', 'OVER', 'CHECKED', 'COUNT', 'AGAIN', 'LOGGED', 'MB', 'BLOCKED'))], sep='\n'); sys.exit(r.returncode)
