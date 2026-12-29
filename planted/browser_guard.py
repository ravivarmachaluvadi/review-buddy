"""IntelliJ's browser helper (cef_server) sometimes outlives the test program on Linux. It has the program's output open, so Gradle waits
for it for ever although all tests ended. start() ends such a helper once no test program has been there for 20 seconds."""
import subprocess, sys, threading, time


def start():
    if not sys.platform.startswith('linux'): return
    def watch():
        alone = 0
        while True:
            time.sleep(5); seen = subprocess.run(['ps', '-eo', 'args'], capture_output=True, text=True, errors='replace').stdout
            alone = alone + 5 if 'jbr/lib/cef_server' in seen and 'worker.org.gradle.process.internal.worker.GradleWorkerMain' not in seen else 0
            if alone >= 20: print('BROWSER HELPER left behind: ended', flush=True); subprocess.run(['pkill', '-f', 'jbr/lib/cef_server']); alone = 0
    threading.Thread(target=watch, daemon=True).start()
