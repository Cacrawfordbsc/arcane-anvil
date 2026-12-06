"""Host-only regression checks; fake ADB never communicates with a real tablet."""
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('android_test', ROOT / 'android-test.py')
runner = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(runner)

SAMPLE = '''  Native Heap    18394    17916      444     4386    21188    35248    31741     3506
  Dalvik Heap   171905   171696       20      480   179540   187380   162804    24576
            Graphics:   446496                         446496
           TOTAL PSS:   678078            TOTAL RSS:   764704       TOTAL SWAP PSS:     5398
'''

FAKE = r'''#!/usr/bin/env python3
import json, sys, time
from pathlib import Path
root = Path(__file__).parent
state = root / 'state.json'
a = sys.argv[1:]
if a[0] == 'get-state': print('device')
elif a[:3] == ['shell', 'pm', 'path']: print('package:/data/app/forge.apk')
elif a[:3] == ['shell', 'am', 'force-stop']: pass
elif a[:3] == ['shell', 'am', 'start']:
    def val(key): return a[a.index(key)+1]
    state.write_text(json.dumps(dict(id=val('run_id'), telemetry=val('telemetry')=='true', low=val('low_memory')=='true')))
    print('Status: ok')
elif a[:2] == ['shell', 'pidof']: print('8984')
elif a[0] == 'logcat':
    s=json.loads(state.read_text()); prefix='ANVIL_TEST '+s['id']+' '
    remote='/sdcard/Android/data/forge.app.dev/files/anvil-tests/'+s['id']
    print(prefix+json.dumps(dict(stage='ready', output=remote, build='fake', mode='rendered_ai_puzzle_stack', low_memory=s['low'], telemetry=s['telemetry'], heap_used_bytes=160000000)), flush=True)
    time.sleep(.25)
    print(prefix+json.dumps(dict(stage='result', pass_=True, heap_used_bytes=250000000)).replace('"pass_"','"pass"'), flush=True)
    time.sleep(60)
elif a[:3] == ['shell', 'dumpsys', 'meminfo']:
    print('  Native Heap    18394    17916      444     4386    21188    35248    31741     3506')
    print('  Dalvik Heap   171905   171696       20      480   179540   187380   162804    24576')
    print(' Graphics: 446496 446496')
    print(' TOTAL PSS: 678078 TOTAL RSS: 764704 TOTAL SWAP PSS: 5398')
elif a[0] == 'pull':
    s=json.loads(state.read_text()); dest=Path(a[2]); dest.mkdir(parents=True, exist_ok=True)
    if s['telemetry']:
        (dest/'telemetry').mkdir()
        (dest/'telemetry'/'game-fake.json').write_text(json.dumps(dict(complete=True,dropped_events=0,events=[dict(seq=1,event='game_start'),dict(seq=2,event='game_end')])))
    print('pulled')
else: print('unexpected command '+str(a),file=sys.stderr); sys.exit(2)
'''

# Simulate the real tablet: logcat produces no markers and exits, but the
# device journal is readable, with a temporary missing file on the first poll.
FILE_FAKE = FAKE.replace("elif a[0] == 'logcat':", "elif a[0] == 'logcat': sys.exit(1)\nelif a[:2] == ['shell', 'cat']:")
FILE_FAKE = FILE_FAKE.replace("    print(prefix+json.dumps(dict(stage='ready'", "    poll = root / (s['id'] + '.poll')\n    if not poll.exists():\n        poll.touch(); sys.exit(1)\n    assert a[2] == remote + '/events.jsonl'\n    prefix = ''\n    print(prefix+json.dumps(dict(stage='ready'")
FILE_FAKE = FILE_FAKE.replace("    time.sleep(.25)\n", "").replace("    time.sleep(60)\n", "")

class HostTests(unittest.TestCase):
    def test_meminfo(self):
        data=runner.parse_memory(SAMPLE)
        self.assertEqual(data['java_alloc_kib'],162804)
        self.assertEqual(data['java_heap_size_kib'],187380)
        self.assertEqual(data['native_alloc_kib'],31741)
        self.assertEqual(data['graphics_pss_kib'],446496)
        self.assertEqual(data['total_pss_kib'],678078)
        self.assertEqual(data['total_rss_kib'],764704)
        self.assertEqual(data['swap_pss_kib'],5398)
        self.assertEqual(runner.parse_memory('Got IoException! java.io.IOException: Timeout'),{})

    def test_run_id_filter_and_partial_line(self):
        with tempfile.TemporaryDirectory() as d:
            p=Path(d)/'log'
            p.write_text('ANVIL_TEST other {"stage":"result"}\nANVIL_TEST abc {"stage":"ready"}\nANVIL_TEST abc {"stage":')
            self.assertEqual(runner.read_markers(p,'abc'),[{'stage':'ready'}])

    def test_fake_two_run_matrix(self):
        self.check_matrix(FAKE)

    def test_device_journal_without_logcat(self):
        self.check_matrix(FILE_FAKE)

    def check_matrix(self, fake_source):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); fake=root/'adb'; fake.write_text(fake_source); fake.chmod(0o755)
            output=root/'results'
            result=subprocess.run([sys.executable,str(ROOT/'android-test.py'),'--adb',str(fake),
                '--yes','--telemetry','both','--interval','.1','--timeout','30','--cooldown','0',
                '--output',str(output)],text=True,capture_output=True,timeout=60)
            self.assertEqual(result.returncode,0,result.stdout+result.stderr)
            matrix=json.loads(next(output.glob('*/summary.json')).read_text())
            self.assertEqual([x['status'] for x in matrix],['pass','pass'])
            self.assertEqual([x['telemetry_files'] for x in matrix],[0,1])
            self.assertTrue(matrix[1]['telemetry_valid'])
            self.assertEqual(matrix[0]['peak_java_alloc_kib'],162804)


# A frozen run, followed by a passing one. Host-only HPROF fixture.
STALL_FAKE = r'''#!/usr/bin/env python3
import json, sys
from pathlib import Path
root=Path(__file__).parent
state=root/'state.json'
a=sys.argv[1:]
with (root/'calls').open('a') as f: f.write(' '.join(a)+'\n')
if a[0]=='get-state': print('device')
elif a[:3]==['shell','pm','path']: print('package:/data/app/forge.apk')
elif a[:3]==['shell','am','force-stop']: pass
elif a[:3]==['shell','am','start']:
    def val(k): return a[a.index(k)+1]
    state.write_text(json.dumps({'id':val('run_id'),'variant':val('variant')}))
    print('Status: ok')
elif a[:2]==['shell','pidof']: print('8984')
elif a[0]=='logcat': sys.exit(1)
elif a[:2]==['shell','cat'] and a[2].endswith('events.jsonl'):
    s=json.loads(state.read_text()); remote='/sdcard/Android/data/forge.app.dev/files/anvil-tests/'+s['id']
    print(json.dumps(dict(stage='ready',output=remote,build='fake',mode='rendered_ai_puzzle_stack',telemetry=False,low_memory=True)))
    print(json.dumps(dict(stage='herd_resolved',heap_used_bytes=200000000,heap_max_bytes=536870912)))
    if s['variant']=='cleric':
        print(json.dumps(dict(stage='trigger_progress',warden_resolved=130,cleric_resolved=130,heap_used_bytes=535983256,heap_max_bytes=536870912)))
    else: print(json.dumps({'stage':'result','pass':True}))
elif a[:3]==['shell','dumpsys','meminfo']:
    print(' Dalvik Heap 500000 500000 0 0 500000 524288 520909 3379')
    print(' TOTAL PSS: 1000000 TOTAL RSS: 1100000')
elif a[:3]==['shell','am','dumpheap']: print('Heap dump completed')
elif a[:2]==['shell','stat']: print(64)
elif a[0]=='pull':
    dest=Path(a[2])
    if a[1].endswith('.hprof'): dest.write_bytes(b'JAVA PROFILE 1.0.3\x00'+b'0'*45)
    else: dest.mkdir(parents=True,exist_ok=True)
    print('pulled')
elif a[0]=='shell': print('diagnostic')
else: sys.exit(2)
'''

class WatchdogTests(unittest.TestCase):
    def test_watchdog_progress_and_transport(self):
        w = runner.TriggerWatchdog(150, 'cleric', 60)
        herd = {'stage':'herd_resolved'}
        pair = {'stage':'trigger_progress','warden_resolved':5,'cleric_resolved':5}
        self.assertFalse(w.observe([], 1000, True))
        self.assertFalse(w.observe([herd], 1010, True))
        self.assertFalse(w.observe([herd,pair], 1069, True))
        self.assertFalse(w.observe([herd,pair], 1128, True))
        self.assertTrue(w.observe([herd,pair], 1129, True))
        self.assertFalse(w.observe([herd,pair], 1130, False))
        self.assertFalse(w.observe([herd,pair], 1131, True))
        self.assertTrue(w.observe([herd,pair], 1190, True))
        self.assertFalse(w.observe([herd,pair,{'stage':'result'}], 2000, True))

    def test_watchdog_plain_disabled_and_completed_triggers(self):
        herd = {'stage':'herd_resolved'}
        final = {'stage':'trigger_progress','warden_resolved':150,'cleric_resolved':150}
        for w in (runner.TriggerWatchdog(150,'plain',60), runner.TriggerWatchdog(150,'cleric',0)):
            self.assertFalse(w.observe([herd], 0, True))
            self.assertFalse(w.observe([herd], 100, True))
        w = runner.TriggerWatchdog(150,'cleric',60)
        self.assertFalse(w.observe([herd,final], 0, True))
        self.assertFalse(w.observe([herd,final], 100, True))

    def test_classification_and_pid_scoping(self):
        records = [{'stage':'trigger_progress','heap_used_bytes':535983256,'heap_max_bytes':536870912}]
        rows = [{'seconds':210,'java_alloc_kib':509440},{'seconds':267,'java_alloc_kib':520909}]
        pressure = runner.heap_pressure(records, rows, 215)
        self.assertTrue(pressure['near_limit'])
        self.assertFalse(runner.heap_pressure(records, rows, 300)['near_limit'])
        for original, logs, reason, p, expected in [
            ('stalled_gameplay','','',pressure,'heap_exhaustion_suspected'),
            ('stalled_gameplay','','',{},'stalled_gameplay'),
            ('timeout','','',pressure,'timeout'),
            ('process_exited','','CRASH',{},'process_crash'),
            ('process_exited','','LOW MEMORY',{},'low_memory_kill'),
            ('process_exited','','USER REQUESTED',{},'process_exited'),
            ('stalled_gameplay','java.lang.OutOfMemoryError: failed to allocate',None,pressure,'heap_exhaustion')]:
            self.assertEqual(runner.classify_failure(original,records,logs,reason,p)[0],expected)
        history = ('ApplicationExitInfo #0:\n  pid=111\n  process=forge.app.dev reason=4 (CRASH)\n'
                   'ApplicationExitInfo #1:\n  pid=222\n  process=forge.app.dev reason=10 (USER REQUESTED)')
        self.assertEqual(runner.exit_reason(history,222),'USER REQUESTED')
        self.assertIsNone(runner.exit_reason(history,22))

    def test_failure_matrix_and_optional_heap_dump(self):
        # First run stalls with high heap; second run succeeds. Verify the
        # original process is stopped only after diagnostic capture and pull.
        source = STALL_FAKE
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); fake=root/'adb'; fake.write_text(source); fake.chmod(0o755)
            result=subprocess.run([sys.executable,str(ROOT/'android-test.py'),'--adb',str(fake),
                '--yes','--tokens','150','--variant','cleric','plain','--telemetry','off',
                '--interval','.05','--stall-timeout','.35','--timeout','10','--cooldown','0',
                '--heap-dump','--continue-on-failure','--output',str(root/'results')],
                text=True,capture_output=True,timeout=90)
            self.assertEqual(result.returncode,1,result.stdout+result.stderr)
            matrix=json.loads(next((root/'results').glob('*/summary.json')).read_text())
            self.assertEqual([x['status'] for x in matrix],['heap_exhaustion_suspected','pass'])
            failure=matrix[0]
            self.assertEqual(failure['last_trigger_count'],260)
            self.assertEqual(failure['expected_trigger_count'],300)
            self.assertTrue(failure['runner_force_stop'])
            self.assertEqual(failure['heap_dump']['status'],'captured')
            self.assertTrue((Path(failure['directory'])/'diagnostics'/'heap.hprof').is_file())
            calls = (root/'calls').read_text().splitlines()
            stops = [i for i,line in enumerate(calls) if line.startswith('shell am force-stop')]
            self.assertEqual(len(stops),3)
            self.assertLess(next(i for i,line in enumerate(calls) if line.startswith('shell logcat -d')),stops[1])
            self.assertLess(next(i for i,line in enumerate(calls) if line.startswith('shell am dumpheap')),stops[1])
            self.assertLess(next(i for i,line in enumerate(calls) if line.startswith('pull /data/local/tmp')),stops[1])

    def test_dump_denial_is_nonfatal(self):
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as d:
            with patch.object(runner,'cmd',return_value=subprocess.CompletedProcess([],1,'','Permission denied')):
                report=runner.try_heap_dump(['adb'],Path(d),'123','0'*32,1)
            self.assertEqual(report['status'],'failed')
            self.assertIn('denied',report['reason'])
            self.assertIn('Permission denied',(Path(d)/'heap-dump-command.txt').read_text())

if __name__=='__main__': unittest.main()
