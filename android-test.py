#!/usr/bin/env python3
"""Cold-start, rendered Android benchmark controller for Arcane Anvil test APKs."""
import argparse
import csv
import itertools
import json
import math
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import uuid
from datetime import datetime, timezone

PACKAGE = 'forge.app.dev'
ACTIVITY = PACKAGE + '/forge.app.AnvilTestActivity'


def arguments():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--scenario', choices=['storm-herd'], default='storm-herd')
    p.add_argument('--tokens', type=int, nargs='+', default=[101])
    p.add_argument('--variant', choices=['plain', 'warden', 'cleric'], nargs='+', default=['cleric'])
    p.add_argument('--telemetry', choices=['on', 'off', 'both'], default='both')
    p.add_argument('--low-memory', choices=['on', 'off', 'both'], default='on')
    p.add_argument('--runs', type=int, default=1)
    p.add_argument('--seed', type=int, default=42)
    p.add_argument('--timeout', type=float, default=900, help='seconds per run, including cold startup')
    p.add_argument('--stall-timeout', type=float, default=60, help='seconds without recorded trigger progress; 0 disables watchdog')
    p.add_argument('--heap-dump', action='store_true', help='attempt Java HPROF on failure before stopping app (may be denied or perturb heap)')
    p.add_argument('--heap-dump-timeout', type=float, default=120, help='timeout in seconds for each heap dump/transfer command')
    p.add_argument('--keep-frozen', action='store_true', help='leave a failed process running for manual debugging; incompatible with continuing batch')
    p.add_argument('--interval', type=float, default=5, help='seconds between samples (plus ADB latency)')
    p.add_argument('--cooldown', type=float, default=20, help='seconds of post-game monitoring')
    p.add_argument('--device', default=os.environ.get('ANDROID_SERIAL'))
    p.add_argument('--adb', default='adb')
    p.add_argument('--output', type=Path, default=Path(__file__).resolve().parent / 'ForgeBuilds' / 'android-tests')
    p.add_argument('--continue-on-failure', action='store_true', help='continue matrix after failed run')
    p.add_argument('--yes', action='store_true', help='confirm it is safe to force-stop the app before each run')
    a = p.parse_args()
    if any(not 40 <= n <= 500 for n in a.tokens): p.error('tokens must be in 40..500')
    if (a.runs < 1 or not all(math.isfinite(n) for n in (a.timeout, a.interval, a.cooldown, a.stall_timeout, a.heap_dump_timeout))
            or a.timeout <= 0 or a.interval <= 0 or a.cooldown < 0 or a.stall_timeout < 0 or a.heap_dump_timeout <= 0):
        p.error('invalid run count/timing')
    if a.keep_frozen and a.continue_on_failure: p.error('--keep-frozen cannot be combined with --continue-on-failure')
    if not -(2**63) <= a.seed < 2**63: p.error('seed must fit in a signed Java long')
    return a


def choices(value):
    return ['off', 'on'] if value == 'both' else [value]


def cmd(adb, args, timeout=20):
    return subprocess.run([*adb, *map(str, args)], capture_output=True, text=True,
                          errors='replace', timeout=timeout, check=False)


def checked(adb, args, timeout=20):
    r = cmd(adb, args, timeout)
    if r.returncode != 0:
        raise RuntimeError(f'ADB {args[0]} failed: {r.stderr.strip() or r.stdout.strip()}')
    return r.stdout


def parse_memory(text):
    """Read only the detailed Heap Alloc columns, not the Java PSS summary."""
    values = {}
    for line in text.splitlines():
        m = re.match(r'^\s*(Dalvik Heap|Native Heap)\s+((?:\d+\s+){7}\d+)\s*$', line)
        if m:
            cols = list(map(int, m.group(2).split()))
            k = 'java' if m.group(1) == 'Dalvik Heap' else 'native'
            values[k + '_alloc_kib'] = cols[6]
            values[k + '_heap_size_kib'] = cols[5]
        m = re.match(r'^\s*Graphics:\s+(\d+)', line)
        if m: values['graphics_pss_kib'] = int(m.group(1))
        m = re.search(r'TOTAL PSS:\s*(\d+)', line)
        if m: values['total_pss_kib'] = int(m.group(1))
        m = re.search(r'TOTAL RSS:\s*(\d+)', line)
        if m: values['total_rss_kib'] = int(m.group(1))
        m = re.search(r'TOTAL SWAP PSS:\s*(\d+)', line)
        if m: values['swap_pss_kib'] = int(m.group(1))
    return values


def read_markers(path, run_id):
    prefix = 'ANVIL_TEST ' + run_id + ' '
    records = []
    if not path.exists(): return records
    with path.open(errors='replace') as f:
        for line in f:
            if prefix not in line: continue
            body = line.split(prefix, 1)[1].strip()
            if body == 'launcher_error':
                records.append({'stage': 'error', 'stage_detail': 'launcher'})
            elif body.startswith('{'):
                try: records.append(json.loads(body))
                except json.JSONDecodeError: pass  # partial line being written
    return records


def read_device_events(adb, run_id):
    """Read the per-run app journal, independent of logcat availability."""
    path = f'/sdcard/Android/data/{PACKAGE}/files/anvil-tests/{run_id}/events.jsonl'
    try:
        r = cmd(adb, ['shell', 'cat', path], 10)
    except (OSError, subprocess.TimeoutExpired):
        return None
    if r.returncode != 0:
        return None
    records = []
    for line in r.stdout.splitlines():
        try:
            event = json.loads(line)
            if isinstance(event, dict) and isinstance(event.get('stage'), str):
                records.append(event)
        except json.JSONDecodeError:
            pass  # the writer may still be appending the last line
    return records


def collect_events(adb, log, run_id, previous, health=None):
    device = read_device_events(adb, run_id)
    if health is not None:
        health['journal_readable'] = bool(device)
    records = list(previous)
    # Preserve observed events even if ADB temporarily loses the journal.
    for event in (device or []) + read_markers(log, run_id):
        if event not in records:
            records.append(event)
    return records


class TriggerWatchdog:
    """Observe the journal, not UI frame rate or memory sampling success."""
    def __init__(self, tokens, variant, timeout):
        self.expected = tokens * {'plain': 0, 'warden': 1, 'cleric': 2}[variant]
        self.timeout = timeout
        self.count = -1
        self.last_progress = None

    def observe(self, records, now, readable):
        if not self.timeout or not self.expected:
            return False
        if any(r.get('stage') in ('result', 'error') for r in records):
            return False
        if not any(r.get('stage') == 'herd_resolved' for r in records):
            return False
        count = max((r.get('warden_resolved', 0) + r.get('cleric_resolved', 0)
                     for r in records if r.get('stage') == 'trigger_progress'), default=0)
        if count > self.count or self.last_progress is None or not readable:
            self.last_progress = now
            self.count = max(self.count, count)
        # Android emits every ten resolutions. At a nonmultiple of ten the
        # final few resolutions cannot be observed until the result event.
        return readable and self.count < self.expected and now - self.last_progress >= self.timeout


def heap_pressure(records, rows, since):
    """Near-limit evidence, not a diagnosis of an actual OOM exception."""
    events = [r for r in records if isinstance(r.get('heap_max_bytes'), int)
              and r['heap_max_bytes'] > 0 and isinstance(r.get('heap_used_bytes'), int)]
    if not events:
        return {'near_limit': False}
    last = events[-1]
    limit = last['heap_max_bytes']
    app_ratio = last['heap_used_bytes'] / limit
    recent = [r for r in rows if r.get('seconds', -1) >= since
              and 'java_alloc_kib' in r and not r.get('error')]
    ratios = [r['java_alloc_kib'] * 1024 / limit for r in recent]
    sustained = len(ratios) >= 2 and all(n >= .98 for n in ratios[-2:])
    near = bool(ratios and ratios[-1] >= .98 and (app_ratio >= .99 or sustained))
    return dict(near_limit=near, heap_limit_bytes=limit, last_app_heap_fraction=app_ratio,
                latest_sample_heap_fraction=ratios[-1] if ratios else None,
                recent_samples=len(ratios))


def diagnostic_command(adb, out, name, args, timeout=20):
    """All attempts are bounded; save even denials and timeouts."""
    path = out / name
    try:
        r = cmd(adb, args, timeout)
        path.write_text(r.stdout + '\n' + r.stderr)
        return r
    except (OSError, subprocess.TimeoutExpired) as e:
        path.write_text(str(e) + '\n')
        return None


def exit_reason(text, pid):
    # Match the exact process in the history, not an earlier benchmark PID.
    for block in re.split(r'ApplicationExitInfo #\d+:', text):
        if re.search(r'\bpid=' + re.escape(str(pid)) + r'\b', block):
            m = re.search(r'process=' + re.escape(PACKAGE) + r'\s+reason=\d+\s+\(([^)]+)\)', block)
            if m:
                return m.group(1)
    return None


def classify_failure(status, records, logs, reason, pressure):
    messages = '\n'.join(str(r.get('message', '')) for r in records if r.get('stage') == 'error')
    if re.search(r'\b(?:java\.lang\.)?OutOfMemoryError\b', messages + '\n' + logs):
        return 'heap_exhaustion', 'OutOfMemoryError in application error or PID-filtered logs'
    if reason == 'LOW MEMORY':
        return 'low_memory_kill', 'Android exit history reports LOW MEMORY (not necessarily Java heap)'
    if reason in ('CRASH', 'CRASH NATIVE') or re.search(r'FATAL EXCEPTION|Fatal signal \d+', logs):
        return 'process_crash', 'Crash evidence for the original process'
    if status == 'process_exited':
        return status, 'Original process disappeared; no confirmed crash reason'
    if status == 'stalled_gameplay' and pressure.get('near_limit'):
        return 'heap_exhaustion_suspected', 'Trigger watchdog expired with near-limit heap evidence; no OOM exception captured'
    return status, {'stalled_gameplay': 'Trigger watchdog expired without observed progress',
                    'timeout': 'Overall run deadline exceeded'}.get(status, 'Application or runner error')


def try_heap_dump(adb, out, pid, run_id, timeout):
    remote = '/data/local/tmp/anvil-heap-' + run_id + '.hprof'
    local = out / 'heap.hprof'
    report = dict(status='failed', remote=remote)
    print('  Attempting Java heap dump (optional; may be denied)...', flush=True)
    r = diagnostic_command(adb, out, 'heap-dump-command.txt', ['shell', 'am', 'dumpheap', pid, remote], timeout)
    if r is None or r.returncode or re.search(r'error|exception|not debuggable|permission denied', r.stdout + r.stderr, re.I):
        report['reason'] = 'dump command failed, timed out or was denied; see heap-dump-command.txt'
        return report
    stat = diagnostic_command(adb, out, 'heap-dump-size.txt', ['shell', 'stat', '-c', '%s', remote], 15)
    if stat is None or stat.returncode or not stat.stdout.strip().isdigit():
        report['reason'] = 'device dump not readable or not finished'
        return report
    expected = int(stat.stdout.strip())
    pull = diagnostic_command(adb, out, 'heap-dump-pull.txt', ['pull', remote, local], timeout)
    if pull is not None and pull.returncode == 0 and local.is_file():
        with local.open('rb') as f:
            header = f.read(32)
        if local.stat().st_size == expected and expected > 32 and header.startswith(b'JAVA PROFILE '):
            report.update(status='captured', bytes=expected, file=str(local))
            removed = diagnostic_command(adb, out, 'heap-dump-cleanup.txt', ['shell', 'rm', remote], 15)
            report['remote_removed'] = removed is not None and removed.returncode == 0
            return report
    report['reason'] = 'transfer failed or HPROF header/size mismatch; any partial dump is not validated'
    if local.exists():
        local.rename(out / 'heap.hprof.partial')
    return report


def capture_failure(adb, out, pid, run_id, summary, records, rows, a, watchdog, start):
    """Snapshot the original process before any dump/force-stop changes it."""
    print('  Collecting failure diagnostics before stopping application...', flush=True)
    since = max(0, (watchdog.last_progress or start) - start)
    pressure = heap_pressure(records, rows, since)
    summary['heap_pressure'] = pressure
    summary['failure_trigger'] = summary['status']
    summary['last_trigger_count'] = max(0, watchdog.count)
    summary['expected_trigger_count'] = watchdog.expected
    if watchdog.last_progress is not None:
        summary['seconds_without_trigger_progress'] = round(time.monotonic() - watchdog.last_progress, 1)
    diag = out / 'diagnostics'
    diag.mkdir(exist_ok=True)
    # Explicit device-side dump avoids dependence on the live host logcat stream.
    logs = diagnostic_command(adb, diag, 'logcat-pid.txt', ['shell', 'logcat', '-d', '-b', 'main', '-b', 'system', '-b', 'crash', '--pid=' + pid, '-v', 'threadtime'])
    exit_info = diagnostic_command(adb, diag, 'exit-info-before-stop.txt', ['shell', 'dumpsys', 'activity', 'exit-info', PACKAGE])
    reason = exit_reason(exit_info.stdout, pid) if exit_info is not None and exit_info.returncode == 0 else None
    summary['android_exit_reason'] = reason
    text = logs.stdout if logs is not None and logs.returncode == 0 else ''
    if (out / 'logcat.log').is_file():
        text += '\n' + (out / 'logcat.log').read_text(errors='replace')
    summary['status'], summary['failure_evidence'] = classify_failure(summary['status'], records, text, reason, pressure)
    write_progress(out, summary, records, time.monotonic() - start)
    for name, args in [('meminfo.txt', ['shell', 'dumpsys', 'meminfo', pid]),
                       ('threads.txt', ['shell', 'ps', '-T', '-p', pid]),
                       ('cpu.txt', ['shell', 'top', '-b', '-n', '1', '-H', '-p', pid]),
                       ('proc-status.txt', ['shell', 'cat', '/proc/' + pid + '/status'])]:
        diagnostic_command(adb, diag, name, args)
    alive = diagnostic_command(adb, diag, 'pid-before-dump.txt', ['shell', 'pidof', PACKAGE], 10)
    original_alive = alive is not None and alive.returncode == 0 and pid in alive.stdout.split()
    if a.heap_dump:
        summary['heap_dump'] = (try_heap_dump(adb, diag, pid, run_id, a.heap_dump_timeout) if original_alive
                                else {'status': 'unavailable', 'reason': 'original PID no longer confirmed alive'})
    # Re-read the journal after diagnostics so late progress is not discarded.
    return collect_events(adb, out / 'logcat.log', run_id, records)


def write_progress(out, summary, records, elapsed, cooldown_remaining=None):
    data = dict(summary, elapsed_seconds=round(elapsed, 1),
                last_event=records[-1] if records else None,
                cooldown_remaining_seconds=cooldown_remaining)
    for name, value in [('progress.json', data), ('app-events.json', records)]:
        tmp = out / (name + '.tmp')
        tmp.write_text(json.dumps(value, indent=2) + '\n')
        tmp.replace(out / name)


def utc():
    return datetime.now(timezone.utc).isoformat()


def run_one(adb, a, folder, tokens, variant, telemetry, low_memory, rep):
    run_id = uuid.uuid4().hex
    out = folder / f'{tokens}-{variant}-telemetry-{telemetry}-lowmem-{low_memory}-r{rep}-{run_id[:8]}'
    out.mkdir()
    log = out / 'logcat.log'
    raw_mem = out / 'meminfo.log'
    rows = []
    records = []
    summary = dict(run_id=run_id, scenario=a.scenario, tokens=tokens, variant=variant,
                   telemetry=telemetry, low_memory=low_memory, repeat=rep, seed=a.seed,
                   host_started_utc=utc(), status='error', directory=str(out),
                   stall_timeout_seconds=a.stall_timeout, timeout_seconds=a.timeout,
                   heap_dump_requested=a.heap_dump)
    process = None
    pid = None
    start = time.monotonic()
    watchdog = TriggerWatchdog(tokens, variant, a.stall_timeout)
    print(f'\n{out.name}', flush=True)
    try:
        checked(adb, ['shell', 'am', 'force-stop', PACKAGE])
        launch = cmd(adb, ['shell', 'am', 'start', '-W', '-n', ACTIVITY,
                           '--es', 'run_id', run_id, '--ei', 'tokens', tokens,
                           '--es', 'variant', variant, '--ez', 'telemetry', str(telemetry == 'on').lower(),
                           '--ez', 'low_memory', str(low_memory == 'on').lower(), '--el', 'seed', a.seed], 45)
        (out / 'launch.txt').write_text(launch.stdout + '\n' + launch.stderr)
        if launch.returncode or re.search(r'Error:|Error type|Permission Denial|SecurityException', launch.stdout + launch.stderr, re.I):
            raise RuntimeError('Cannot start benchmark activity. See launch.txt; install the opt-in test APK.')
        # Use PID-specific logcat so unrelated tablet activity is not collected.
        for _ in range(20):
            r = cmd(adb, ['shell', 'pidof', PACKAGE], 10)
            if r.returncode == 0 and r.stdout.strip().split():
                pid = r.stdout.strip().split()[0]
                break
            time.sleep(0.5)
        if not pid or not pid.isdigit(): raise RuntimeError('No application PID after launch')
        summary['pid'] = int(pid)
        with log.open('w') as lf, raw_mem.open('w') as mf:
            process = subprocess.Popen([*adb, 'logcat', f'--pid={pid}', '-v', 'threadtime', '-T', '1000'],
                                       stdout=lf, stderr=subprocess.STDOUT)
            last_stage = None
            last_progress_count = -1
            logcat_warning = False
            completed_at = None
            missing_pid = 0
            while True:
                elapsed = time.monotonic() - start
                health = {}
                records = collect_events(adb, log, run_id, records, health)
                observed = time.monotonic()
                stalled = watchdog.observe(records, observed, health['journal_readable'])
                result = next((r for r in records if r.get('stage') == 'result'), None)
                error = next((r for r in records if r.get('stage') == 'error'), None)
                if records and records[-1].get('stage') != last_stage:
                    last_stage = records[-1].get('stage')
                    print(f'  {last_stage}', flush=True)
                if records and records[-1].get('stage') == 'trigger_progress':
                    event = records[-1]
                    count = event.get('warden_resolved', 0) + event.get('cleric_resolved', 0)
                    if count != last_progress_count:
                        print(f"  triggers: Warden {event.get('warden_resolved', 0)}; Cleric {event.get('cleric_resolved', 0)}", flush=True)
                        last_progress_count = count
                if error and not result:
                    summary.update(status='error', app_error=error)
                    break
                if result and completed_at is None:
                    summary.update(status='pass' if result.get('pass') is True else 'fail', app_result=result)
                    completed_at = time.monotonic()
                    print(f"  Game result: {summary['status'].upper()}; collecting cooldown samples", flush=True)
                remaining = None if completed_at is None else max(0, a.cooldown - (time.monotonic() - completed_at))
                if watchdog.last_progress is not None and watchdog.count < watchdog.expected and completed_at is None:
                    summary['seconds_without_trigger_progress'] = round(observed - watchdog.last_progress, 1)
                else:
                    summary.pop('seconds_without_trigger_progress', None)
                write_progress(out, summary, records, elapsed, remaining)
                if remaining is not None:
                    print(f'  Cooldown: {remaining:.0f}s remaining', flush=True)
                    if remaining <= 0 and rows:
                        break
                else:
                    print(f'  {elapsed:.1f}s elapsed; waiting for result', flush=True)
                if process.poll() is not None and not logcat_warning:
                    print('  Warning: logcat exited; continuing with device journal', flush=True)
                    summary['logcat_exit_code'] = process.returncode
                    logcat_warning = True
                try:
                    mem = cmd(adb, ['shell', 'dumpsys', 'meminfo', pid], 20)
                    mf.write(f'===== {utc()} ({elapsed:.2f}s) =====\n{mem.stdout}{mem.stderr}\n')
                    mf.flush()
                    sample = dict(utc=utc(), seconds=round(elapsed, 3), stage=last_stage or 'startup',
                                  **parse_memory(mem.stdout))
                    if mem.returncode or 'Timeout' in mem.stdout or not sample.get('total_pss_kib'):
                        sample['error'] = 'meminfo incomplete'
                    rows.append(sample)
                    if 'java_alloc_kib' in sample:
                        print(f"  {elapsed:6.1f}s  Java {sample['java_alloc_kib']/1024:6.1f} MiB", flush=True)
                except subprocess.TimeoutExpired:
                    rows.append(dict(utc=utc(), seconds=round(elapsed, 3), stage=last_stage or 'startup', error='adb timeout'))
                pid_confirmed = False
                try:
                    alive = cmd(adb, ['shell', 'pidof', PACKAGE], 10)
                    if alive.returncode == 0 and pid in alive.stdout.split():
                        pid_confirmed = True
                        missing_pid = 0
                    elif alive.returncode in (0, 1) and not alive.stderr.strip():
                        missing_pid += 1
                    else:
                        missing_pid = 0
                except subprocess.TimeoutExpired:
                    # A transport timeout is not evidence of a dead process.
                    missing_pid = 0
                if missing_pid >= 2:
                    if completed_at is None: summary['status'] = 'process_exited'
                    break
                if completed_at is None:
                    if stalled and pid_confirmed:
                        summary['status'] = 'stalled_gameplay'
                        print(f'  Watchdog: no trigger progress for {observed - watchdog.last_progress:.0f}s', flush=True)
                        break
                    if time.monotonic() - start >= a.timeout:
                        summary['status'] = 'timeout'
                        break
                time.sleep(a.interval)
    except (RuntimeError, OSError, subprocess.TimeoutExpired) as e:
        summary['error'] = str(e)
    except KeyboardInterrupt:
        summary['status'] = 'interrupted'
        raise
    finally:
        if process is not None:
            process.terminate()
            try: process.wait(timeout=5)
            except subprocess.TimeoutExpired: process.kill(); process.wait()
        print("  Collecting results...", flush=True)
        records = collect_events(adb, log, run_id, records)
        ready = next((r for r in records if r.get('stage') == 'ready'), None)
        result = next((r for r in records if r.get('stage') == 'result'), None)
        if result and summary['status'] in ('timeout', 'stalled_gameplay', 'process_exited', 'logcat_error'):
            summary.update(status='pass' if result.get('pass') is True else 'fail', app_result=result,
                           late_result=True, failure_trigger=summary['status'])
        failure_capture = bool(pid and pid.isdigit() and summary['status'] in ('timeout', 'stalled_gameplay', 'process_exited', 'error') and not result)
        if failure_capture:
            records = capture_failure(adb, out, pid, run_id, summary, records, rows, a, watchdog, start)
            result = next((r for r in records if r.get('stage') == 'result'), None)
            if result:
                # Do not mark an intervened run as an ordinary clean pass.
                summary['late_app_result'] = result
        if ready:
            summary['build'] = ready.get('build')
            summary['mode'] = ready.get('mode')
            summary['actual_low_memory'] = ready.get('low_memory')
            summary['actual_telemetry'] = ready.get('telemetry')
            if ready.get('low_memory') != (low_memory == 'on') or ready.get('telemetry') != (telemetry == 'on'):
                summary['status'] = 'configuration_mismatch'
            remote = ready.get('output', '')
            # Accept only the path generated by the app, ending in our unique run ID.
            if isinstance(remote, str) and remote.startswith('/') and remote.endswith('/anvil-tests/' + run_id):
                try:
                    pull = cmd(adb, ['pull', remote, out / 'device'], 60)
                    (out / 'pull.txt').write_text(pull.stdout + '\n' + pull.stderr)
                    summary['device_export_pulled'] = pull.returncode == 0
                except (OSError, subprocess.TimeoutExpired) as e:
                    summary['device_export_pulled'] = False
                    summary['pull_error'] = str(e)
        journals = list((out / 'device').rglob('game-*.json')) if (out / 'device').exists() else []
        summary['telemetry_files'] = len(journals)
        summary['telemetry_valid'] = None
        if telemetry == 'on' and summary['status'] == 'pass':
            try:
                j = json.loads(journals[0].read_text()) if len(journals) == 1 else {}
                ev = j.get('events', [])
                summary['telemetry_valid'] = bool(j.get('complete') and ev and j.get('dropped_events') == 0
                    and [e.get('seq') for e in ev] == list(range(1, len(ev) + 1))
                    and ev[-1].get('event') == 'game_end')
                # Older or newer journal outcome names are recorded; inspect rather than silently pass.
                summary['telemetry_last_event'] = ev[-1].get('event') if ev else None
            except (OSError, ValueError, TypeError, KeyError):
                summary['telemetry_valid'] = False
        if summary['status'] == 'pass' and telemetry == 'on' and not summary['telemetry_valid']:
            summary['status'] = 'collection_error'
        if summary['status'] == 'pass' and telemetry == 'off' and journals:
            summary['status'] = 'configuration_mismatch'
        (out / 'app-events.json').write_text(json.dumps(records, indent=2) + '\n')
        fields = ['utc', 'seconds', 'stage', 'java_alloc_kib', 'java_heap_size_kib', 'native_alloc_kib',
                  'native_heap_size_kib', 'graphics_pss_kib', 'total_pss_kib', 'total_rss_kib', 'swap_pss_kib', 'error']
        with (out / 'memory.csv').open('w', newline='') as f:
            w = csv.DictWriter(f, fieldnames=fields); w.writeheader(); w.writerows(rows)
        for key in ['java_alloc_kib', 'native_alloc_kib', 'graphics_pss_kib', 'total_pss_kib', 'total_rss_kib']:
            measured = [row[key] for row in rows if key in row]
            summary['peak_' + key] = max(measured) if measured else None
        measured = [r['heap_used_bytes'] for r in records if isinstance(r.get('heap_used_bytes'), int)]
        summary['peak_app_heap_used_bytes'] = max(measured) if measured else None
        summary['memory_samples'] = len(rows)
        summary['memory_sample_errors'] = sum(bool(row.get('error')) for row in rows)
        if summary['status'] == 'pass' and not any('java_alloc_kib' in row for row in rows):
            summary['status'] = 'collection_error'
        if summary['status'] != 'pass':
            try:
                exit_info = cmd(adb, ['shell', 'dumpsys', 'activity', 'exit-info', PACKAGE], 20)
                (out / 'exit-info.txt').write_text(exit_info.stdout + '\n' + exit_info.stderr)
            except (OSError, subprocess.TimeoutExpired): pass
        if failure_capture and not a.keep_frozen:
            diag = out / 'diagnostics'
            alive = diagnostic_command(adb, diag, 'pid-before-stop.txt', ['shell', 'pidof', PACKAGE], 10)
            if alive is not None and alive.returncode == 0 and pid in alive.stdout.split():
                stopped = diagnostic_command(adb, diag, 'force-stop.txt', ['shell', 'am', 'force-stop', PACKAGE], 20)
                summary['runner_force_stop'] = stopped is not None and stopped.returncode == 0
            else:
                summary['runner_force_stop'] = False
        summary['host_finished_utc'] = utc()
        (out / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')
        print(f"  {summary['status'].upper()} — {out}", flush=True)
    return summary


def main():
    a = arguments()
    adb = [a.adb] + (['-s', a.device] if a.device else [])
    try:
        if checked(adb, ['get-state']).strip() != 'device': raise RuntimeError('ADB device is not ready')
        if 'package:' not in checked(adb, ['shell', 'pm', 'path', PACKAGE]): raise RuntimeError('Arcane Anvil not installed')
        matrix = list(itertools.product(a.tokens, a.variant, choices(a.telemetry), choices(a.low_memory), range(1, a.runs+1)))
        print(f'{len(matrix)} cold-start tests; each force-stops {PACKAGE}. Do not run during a real game.')
        if not a.yes and input('Proceed? [y/N] ').strip().lower() != 'y': return 1
        folder = a.output / (datetime.now().strftime('%Y%m%d-%H%M%S') + '-' + uuid.uuid4().hex[:6])
        folder.mkdir(parents=True)
        reports = []
        for case in matrix:
            print(f'\nTest {len(reports)+1}/{len(matrix)}', flush=True)
            report = run_one(adb, a, folder, *case)
            reports.append(report)
            (folder / 'summary.json').write_text(json.dumps(reports, indent=2) + '\n')
            keys = ['run_id', 'scenario', 'tokens', 'variant', 'telemetry', 'low_memory', 'repeat', 'seed', 'status',
                    'peak_java_alloc_kib', 'peak_native_alloc_kib', 'peak_graphics_pss_kib', 'peak_total_pss_kib',
                    'peak_app_heap_used_bytes', 'failure_trigger', 'failure_evidence', 'last_trigger_count', 'expected_trigger_count', 'seconds_without_trigger_progress', 'android_exit_reason', 'runner_force_stop', 'memory_samples', 'memory_sample_errors', 'telemetry_files', 'directory']
            with (folder / 'summary.csv').open('w', newline='') as f:
                w = csv.DictWriter(f, fieldnames=keys, extrasaction='ignore'); w.writeheader(); w.writerows(reports)
            if report['status'] != 'pass' and not a.continue_on_failure: break
        print(f'\nResults: {folder}')
        return 0 if len(reports) == len(matrix) and all(r['status'] == 'pass' for r in reports) else 1
    except (RuntimeError, OSError, subprocess.TimeoutExpired) as e:
        print(e, file=sys.stderr); return 1
    except (KeyboardInterrupt, EOFError):
        print('\nStopped. Existing run diagnostics have been preserved.', file=sys.stderr); return 130


if __name__ == '__main__':
    sys.exit(main())
