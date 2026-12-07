#!/usr/bin/env python3
"""Arcane Anvil parallel Commander test runner, v0.2."""
import argparse
import collections
import csv
import datetime as dt
import hashlib
import json
from pathlib import Path
import random
import shutil
import subprocess
import time
import os
import re
import signal
import threading
from concurrent.futures import ThreadPoolExecutor, wait, FIRST_COMPLETED


def write_json(path, obj):
    tmp = path.with_suffix(path.suffix + '.tmp')
    tmp.write_text(json.dumps(obj, indent=2) + '\n', encoding='utf-8')
    tmp.replace(path)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def deck_info(path):
    section = ''
    counts = collections.Counter()
    name = path.stem
    for line in path.read_text(encoding='utf-8-sig').splitlines():
        line = line.strip()
        if line.startswith('[') and line.endswith(']'):
            section = line[1:-1].lower()
        elif section == 'metadata' and line.lower().startswith('name='):
            name = line.split('=', 1)[1].strip()
        elif section in ('main', 'commander') and line:
            first = line.split(maxsplit=1)[0]
            if first.isdigit():
                counts[section] += int(first)
    return name, counts['main'], counts['commander']


def positive(value):
    n = int(value)
    if n < 1:
        raise argparse.ArgumentTypeError('must be positive')
    return n


def memory_bytes(value):
    m = re.fullmatch(r'([1-9][0-9]*)([KMG]?)', value.upper())
    if not m:
        raise argparse.ArgumentTypeError('Use a positive integer with optional K, M or G suffix')
    return int(m[1]) * 1024 ** {'':0,'K':1,'M':2,'G':3}[m[2]]


def available_memory():
    limits = []
    try:
        for line in Path('/proc/meminfo').read_text().splitlines():
            if line.startswith('MemAvailable:'):
                limits.append(int(line.split()[1])*1024)
    except OSError:
        pass
    try:
        rel = next(x.split(':',2)[2] for x in Path('/proc/self/cgroup').read_text().splitlines() if x.startswith('0::'))
        cg = Path('/sys/fs/cgroup') / rel.lstrip('/')
        for d in [cg, *cg.parents]:
            if not d.is_relative_to('/sys/fs/cgroup'):
                break
            limit = (d/'memory.max').read_text().strip()
            if limit != 'max':
                limits.append(max(0,int(limit)-int((d/'memory.current').read_text())))
    except (OSError, StopIteration, ValueError):
        pass
    return min(limits) if limits else None


def stop_process(proc):
    # Each JVM has its own process group; never signal unrelated Forge sessions.
    try:
        os.killpg(proc.pid, signal.SIGTERM)
    except ProcessLookupError:
        pass
    try:
        proc.wait(timeout=5)
    except subprocess.TimeoutExpired:
        pass
    # Also remove descendants that survived the group TERM.
    try:
        os.killpg(proc.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    proc.wait()


def run_process(cmd, build, log, timeout, stop):
    if stop.is_set():
        raise InterruptedError('User interrupted before launch')
    proc = subprocess.Popen(cmd, cwd=build, stdout=log, stderr=subprocess.STDOUT,
                            start_new_session=True)
    deadline = time.monotonic()+timeout
    try:
        while True:
            if stop.is_set():
                raise InterruptedError('User interrupted')
            remaining = deadline-time.monotonic()
            if remaining <= 0:
                raise subprocess.TimeoutExpired(cmd, timeout)
            try:
                return proc.wait(timeout=min(0.25,remaining))
            except subprocess.TimeoutExpired:
                pass
    finally:
        if proc.poll() is None:
            stop_process(proc)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--root', type=Path, default=Path(__file__).resolve().parent / 'ForgeBuilds')
    p.add_argument('--deck', type=Path)
    p.add_argument('--games', type=positive, default=5)
    p.add_argument('--seed', type=int, default=12345)
    p.add_argument('--timeout', type=positive, default=300)
    p.add_argument('--heap', default='8G', help='Maximum heap per JVM')
    p.add_argument('--parallel', type=positive, default=1, help='Maximum concurrent JVMs')
    p.add_argument('--memory-limit', type=memory_bytes, help='Total estimated JVM memory budget, e.g. 16G')
    p.add_argument('--memory-reserve', type=memory_bytes, default=2*1024**3, help='RAM reserved for other apps (default 2G)')
    p.add_argument('--jvm-overhead', type=memory_bytes, default=1024**3, help='Estimated non-heap RAM per JVM (default 1G)')
    p.add_argument('--java', default='/usr/lib/jvm/java-17-openjdk/bin/java')
    p.add_argument('--pool', type=Path)
    p.add_argument('--schedule', type=Path, help='Reuse a previous schedule.json')
    a = p.parse_args()
    try:
        heap_bytes = memory_bytes(a.heap)
    except argparse.ArgumentTypeError as exc:
        p.error(str(exc))
    available = available_memory()
    budget = a.memory_limit
    if available is not None:
        auto_budget = max(0,available-a.memory_reserve)
        budget = auto_budget if budget is None else min(budget,auto_budget)
    if budget is None and a.parallel > 1:
        p.error('Cannot detect available RAM; specify --memory-limit')
    workers = a.parallel if budget is None else min(a.parallel,budget//(heap_bytes+a.jvm_overhead))
    if workers < 1:
        p.error('Memory budget cannot fit one JVM; reduce --heap or adjust memory settings')
    root = a.root.expanduser().resolve()
    build = (root / 'latest-linux').resolve()
    jars = sorted(build.glob('forge-gui-desktop-*-jar-with-dependencies.jar'))
    if len(jars) != 1:
        p.error(f'Expected one desktop JAR in {build}, found {len(jars)}')
    jar = jars[0]
    deckdir = root / 'development-userdata/decks/commander'
    if a.deck is None:
        decks = sorted(deckdir.rglob('*.dck'))
        if not decks:
            p.error(f'No decks in {deckdir}')
        for i, deck in enumerate(decks, 1):
            print(f'{i}: {deck.stem}')
        try:
            i = int(input('Select your deck: '))
            if not 1 <= i <= len(decks):
                raise ValueError()
            a.deck = decks[i-1]
        except (ValueError, EOFError):
            p.error('Invalid deck selection')
    deck = a.deck.expanduser().resolve()
    name, main_count, commander_count = deck_info(deck)
    if not (main_count + commander_count == 100 and commander_count in (1, 2)):
        p.error(f'Test deck does not have 100 main + commander cards: {deck}')
    pooldir = (a.pool or build / 'res/quest/commanderprecons').expanduser().resolve()
    pool = []
    seen = {digest(deck)}
    for path in sorted(pooldir.rglob('*.dck')):
        try:
            _, m, c = deck_info(path)
            h = digest(path)
        except (OSError, UnicodeError):
            continue
        if m+c == 100 and c in (1, 2) and h not in seen:
            pool.append(path)
            seen.add(h)
    rng = random.Random(a.seed)
    if a.schedule:
        schedule = json.loads(a.schedule.read_text())
        if not isinstance(schedule, list) or not schedule:
            p.error('Empty or invalid schedule')
        for entry in schedule:
            if entry['seat'] not in range(4) or len(entry['opponents']) != 3:
                p.error('Invalid schedule entry')
            for opponent in entry['opponents']:
                path = pooldir / opponent['path']
                if not path.is_file() or digest(path) != opponent['sha256']:
                    p.error(f'Opponent missing or changed: {path}')
    else:
        if len(pool) < 3:
            p.error('Fewer than three eligible opponents')
        schedule = []
        for i in range(1, a.games+1):
            opponents = rng.sample(pool, 3)
            schedule.append({'game': i, 'seat': rng.randrange(4),
                'seed': rng.randrange(1, 2**63), 'opponents': [
                    {'path': str(x.relative_to(pooldir)), 'sha256': digest(x)} for x in opponents]})
    stamp = dt.datetime.now().strftime('%Y%m%d-%H%M%S-%f')
    out = root / 'deck-tests' / f'random-{stamp}'
    out.mkdir(parents=True)
    shutil.copy2(deck, out / 'test-deck.dck')
    write_json(out / 'schedule.json', schedule)
    write_json(out / 'settings.json', {'runner_version':'0.2', 'deck':name, 'deck_sha256':digest(deck),
        'jar':str(jar), 'jar_sha256':digest(jar), 'pool':str(pooldir), 'eligible_pool':len(pool),
        'games':len(schedule), 'master_seed':a.seed if not a.schedule else None, 'timeout':a.timeout, 'heap':a.heap, 'parallel_requested':a.parallel, 'parallel_effective':workers, 'memory_budget_bytes':budget, 'memory_reserve_bytes':a.memory_reserve, 'jvm_overhead_bytes':a.jvm_overhead})
    frozen = out / 'opponent-pool'
    frozen.mkdir()
    for entry in schedule:
        for opponent in entry['opponents']:
            relative = Path(opponent['path'])
            if relative.is_absolute() or '..' in relative.parts:
                p.error('Unsafe opponent path in schedule')
            target = frozen / relative
            if not target.exists():
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(pooldir / relative, target)
            if digest(target) != opponent['sha256']:
                p.error(f'Opponent changed during staging: {relative}')
    print(f'Parallel workers: {workers}/{a.parallel}; estimated budget: {budget}', flush=True)
    print(f'{len(pool)} eligible precons; output: {out}', flush=True)
    results = []
    interrupted = False
    fields = ['game','seed','seat','opponents','status','outcome','reason','turns','personal_turns','life','loss_reason','events','seconds','returncode','error']
    stop = threading.Event()
    def run_game(i, entry):
        folder = out / f'game-{i:04d}'
        staged = folder / 'decks'
        telemetry = folder / 'telemetry'
        staged.mkdir(parents=True)
        telemetry.mkdir()
        sources = [frozen / x['path'] for x in entry['opponents']]
        seat = entry['seat']
        sources.insert(seat, out / 'test-deck.dck')
        filenames = []
        for j, source in enumerate(sources):
            filename = f'player-{j+1}.dck'
            shutil.copy2(source, staged / filename)
            filenames.append(filename)
        cmd = [a.java, '-Xmx'+a.heap, '-Dforge.telemetry.dir='+str(telemetry), '-jar', str(jar), 'sim',
            '-D', str(staged), '-d', *filenames, '-f', 'Commander', '-n', '1', '-c', str(a.timeout), '-s', str(entry['seed']), '-mc', 'off']
        write_json(folder / 'match.json', {'schedule':entry, 'decks':[deck_info(x)[0] for x in sources], 'command':cmd})
        row = dict.fromkeys(fields, '')
        row.update(game=i, seed=entry['seed'], seat=seat+1, opponents=' | '.join(deck_info(frozen/x['path'])[0] for x in entry['opponents']), status='invalid')
        print(f'Game {i}/{len(schedule)} | seat {seat+1} | {row["opponents"]}', flush=True)
        start = time.monotonic()
        try:
            with (folder/'game.log').open('w') as log:
                code = run_process(cmd, build, log, a.timeout+120, stop)
            row['returncode'] = code
            if code:
                raise ValueError(f'Java exit {code}')
            files = list(telemetry.glob('game-*.json'))
            if len(files) != 1:
                raise ValueError(f'Expected one telemetry file, found {len(files)}')
            data = json.loads(files[0].read_text())
            events = data['events']
            starts = [e for e in events if e['event']=='game_start']
            ends = [e for e in events if e['event']=='game_end']
            row['events'] = len(events)
            if data.get('complete') is not True or data.get('dropped_events') != 0 or len(starts)!=1 or len(ends)!=1 or [e.get('seq') for e in events]!=list(range(1,len(events)+1)):
                raise ValueError('Telemetry integrity check failed')
            players = starts[0]['players']
            if len(players)!=4 or starts[0].get('format')!='Commander':
                raise ValueError('Unexpected game format/player count')
            if [x.get('deck') for x in players] != [deck_info(x)[0] for x in sources]:
                raise ValueError('Telemetry deck order/name differs from requested match')
            player = next(x for x in ends[0]['players'] if x['player_id']==players[seat]['player_id'])
            end = ends[0]
            row.update(status='valid', outcome='win' if player.get('won') else 'draw' if end.get('draw') and player.get('loss_reason') in (None,'','IntentionalDraw') else 'loss', reason=end.get('reason'), turns=end.get('turn'), personal_turns=player.get('personal_turn'), life=player.get('life'), loss_reason=player.get('loss_reason'))
        except subprocess.TimeoutExpired:
            row.update(status='timeout', error='External process timeout')
        except InterruptedError:
            row.update(status='interrupted', error='User interrupted')
        except (OSError, ValueError, KeyError, TypeError, StopIteration) as exc:
            row['error'] = str(exc)
        row['seconds'] = round(time.monotonic()-start, 2)
        write_json(folder/'result.json', row)
        return row
    def checkpoint():
        results.sort(key=lambda r:r['game'])
        tmp = out/'results.csv.tmp'
        with tmp.open('w', newline='') as f:
            writer = csv.DictWriter(f, fieldnames=fields)
            writer.writeheader(); writer.writerows(results)
        tmp.replace(out/'results.csv')

    def on_signal(signum, frame):
        stop.set()

    old_handlers = {sig:signal.signal(sig,on_signal) for sig in (signal.SIGINT,signal.SIGTERM)}
    pending = {}
    next_index = 0
    checkpoint()
    try:
        with ThreadPoolExecutor(max_workers=workers) as executor:
            while pending or (next_index < len(schedule) and not stop.is_set()):
                while not stop.is_set() and len(pending)<workers and next_index<len(schedule):
                    i = next_index+1
                    future = executor.submit(run_game,i,schedule[next_index])
                    pending[future] = i
                    next_index += 1
                if not pending:
                    break
                done, _ = wait(pending, timeout=0.25, return_when=FIRST_COMPLETED)
                for future in done:
                    i = pending.pop(future)
                    try:
                        row = future.result()
                    except Exception as exc:
                        entry = schedule[i-1]
                        row = dict.fromkeys(fields,'')
                        row.update(game=i,seed=entry['seed'],seat=entry['seat']+1,status='invalid',error=str(exc))
                        folder = out/f'game-{i:04d}'
                        folder.mkdir(exist_ok=True)
                        write_json(folder/'result.json',row)
                    results.append(row)
                    checkpoint()
                    print(f'Game {i}/{len(schedule)}: {row["status"]}: {row["outcome"] or row["error"]} ({row["seconds"]}s)',flush=True)
        interrupted = stop.is_set()
    finally:
        valid = [r for r in results if r['status']=='valid']
        counts = collections.Counter(r['outcome'] for r in valid)
        summary = {'scheduled':len(schedule),'attempted':len(results),'valid':len(valid), 'invalid':len(results)-len(valid), 'wins':counts['win'], 'losses':counts['loss'], 'draws':counts['draw'], 'win_rate':counts['win']/len(valid) if valid else None, 'interrupted':stop.is_set(), 'unattempted':len(schedule)-len(results), 'parallel_effective':workers}
        write_json(out/'summary.json', summary)
        archive = shutil.make_archive(str(out), 'zip', root_dir=out)
        print(json.dumps(summary, indent=2)); print(f'Export: {archive}')
        for sig,handler in old_handlers.items():
            signal.signal(sig,handler)
    return 130 if stop.is_set() else 0


if __name__ == '__main__':
    raise SystemExit(main())
