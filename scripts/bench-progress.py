"""Measure the same synthetic 17-step conversation on the isolated OnePlus 12 viewport."""
from pathlib import Path
import argparse
import json
import runpy
import subprocess
import time

frame_summary = runpy.run_path(str(Path(__file__).with_name('emulator-v3-benchmark.py')))['frame_summary']
parser = argparse.ArgumentParser()
parser.add_argument('output', type=Path)
parser.add_argument('--rounds', type=int, default=3)
args = parser.parse_args()
serial = 'emulator-5592'
package = 'local.codex.remote.debug'
command = ['adb', '-s', serial]


def read(*params):
    return subprocess.check_output(command + list(params), timeout=45).decode('utf-8', 'replace')


if read('emu', 'avd', 'name').split()[0] != 'Lab370QA':
    raise RuntimeError('Requires Lab370QA')
if '1440x3168' not in read('shell', 'wm', 'size') or '640' not in read('shell', 'wm', 'density'):
    raise RuntimeError('Requires the PJD110 viewport and density')
if read('shell', 'settings', 'get', 'system', 'font_scale').strip() != '1.0':
    raise RuntimeError('Requires the default font scale')
args.output.mkdir(exist_ok=True, parents=True)
results = []
for n in range(args.rounds):
    process = subprocess.Popen(command + ['shell', 'am', 'instrument', '-w', '-e', 'class',
        'local.codex.remote.WorkspaceUiTest#expandedProgressDoesNotInvalidateTheFollowingReply',
        package + '.test/androidx.test.runner.AndroidJUnitRunner'], stdout=subprocess.PIPE)
    best = None
    peak = 0
    while process.poll() is None:
        time.sleep(1.25)
        frames = read('shell', 'dumpsys', 'gfxinfo', package, 'framestats')
        if '---PROFILEDATA---' not in frames:
            continue
        memory = read('shell', 'dumpsys', 'meminfo', package)
        try:
            row = frame_summary(frames, memory)
        except RuntimeError:
            continue
        peak = max(peak, row['pssKiB'] or 0)
        if best is None or row['frames'] >= best['frames']:
            best = row
    report = process.communicate()[0].decode('utf8', 'replace')
    if 'OK (1 test)' not in report or not best:
        raise RuntimeError('Incomplete measurement: ' + report[-800:])
    results.append(dict(best, sampledPeakPssKiB=peak))
    (args.output / 'frames.json').write_text(json.dumps(results, indent=2), encoding='utf8')
    print(results[-1], flush=True)
