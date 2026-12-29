"""hang.py <class> <minutes>: runs one test class again and again; when a run takes much longer than it should, prints what every thread of the test program does."""
import pathlib, subprocess, sys, time
import browser_guard; browser_guard.start()
name, minutes = sys.argv[1], float(sys.argv[2]); began = time.time(); took = []
def out(*a): return subprocess.run(a, capture_output=True, text=True, errors='replace').stdout
while time.time() - began < minutes * 60:
    t = time.time(); log = open('run.log', 'w'); p = subprocess.Popen(['bash', './gradlew', ':test', '--rerun', '--tests', '*.' + name, '--console=plain'], stdout=log, stderr=subprocess.STDOUT)
    limit = 420 if not took else 180
    while p.poll() is None and time.time() - t < limit: time.sleep(2)
    if p.poll() is None:
        print(f'HANG in run {len(took) + 1} after {time.time() - t:.0f} s; before: {took}')
        for line in out('jps', '-l').splitlines():
            pid, _, what = line.partition(' ')
            print('PROGRAM', line)
            if 'Worker' in what or 'junit' in what.lower() or 'idea' in what.lower():
                for turn in range(2): print(f'--- threads, turn {turn + 1}'); print(out('jcmd', pid, 'Thread.print', '-l')[:150000]); time.sleep(5)
        print('PROCESSES', out('ps', '-eo', 'pid,ppid,etimes,args', '--sort=etimes')[:6000]); print('LOG', pathlib.Path('run.log').read_text(errors='replace')[-3000:])
        for f in list(pathlib.Path.home().rglob('idea.log')) + list(pathlib.Path('.').resolve().rglob('idea.log')): print('IDEA', f, f.read_text(errors='replace')[-6000:])
        p.kill(); print('END OF RESULT'); sys.exit(1)
    took.append(round(time.time() - t))
    if p.returncode: print('RED', len(took), pathlib.Path('run.log').read_text(errors='replace')[-2500:])
print('NO HANG in', len(took), 'runs; seconds', took); print('END OF RESULT')
