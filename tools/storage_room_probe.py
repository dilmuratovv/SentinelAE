#!/usr/bin/env python3
"""SentinelAE storage-room test (localhost only): a corridor lined with chests in plain sight above thousands of
hidden chests (a big storage base). Viewers leave (long enough for revealed chests to be hidden again), come back,
and the time until every chest in sight is shown again is measured. AE 2.1.2 and older always scanned hidden blocks
from the same place and ran out of budget there, so chests in sight could stay invisible for a long time.

  NODE_PATH=<lab>/node-ae/node_modules python3 tools/storage_room_probe.py --paper paper.jar --java java \\
      --jar SentinelAE.jar --work dir [--via ViaVersion.jar ...] --accept-eula
"""
import argparse, json, os, shutil, socket, sys, time
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
from ae_probe import Proc, events

BOT = Path(__file__).resolve().parent / 'client' / 'viewer.cjs'
# corridor x 0..39 at z 10; chests line both sides (z 8 and z 12), 3 high, walls of stone behind them
ROOM = (0, -60, 8, 39, -58, 12)
SIDES = [(0, -60, 8, 39, -58, 8), (0, -60, 12, 39, -58, 12)]
IN_SIGHT = 2 * 40 * 3


def main():
    p = argparse.ArgumentParser()
    for k in ('--paper', '--jar', '--work'):
        p.add_argument(k, type=Path, required=True)
    p.add_argument('--java', required=True)
    p.add_argument('--via', type=Path, action='append', default=[])
    p.add_argument('--client-version', default='1.21.11')
    p.add_argument('--viewers', type=int, default=3)
    p.add_argument('--limit', type=float, default=10.0, help='seconds allowed until every chest in sight is shown again')
    p.add_argument('--accept-eula', action='store_true')
    a = p.parse_args()
    if not a.accept_eula:
        p.error('accept the Minecraft EULA first')
    d = a.work / 'server'
    if d.exists():
        shutil.rmtree(d)
    (d / 'plugins').mkdir(parents=True)
    for jar in [a.jar] + a.via:
        shutil.copy2(jar, d / 'plugins' / jar.name)
    if os.environ.get('ROOM_DEBUG'):  # every reveal / rehide in the log, with the tick it happened
        import zipfile
        cfg = zipfile.ZipFile(a.jar).read('config.yml').decode().replace('debug: false', 'debug: true')
        (d / 'plugins' / 'SentinelAE').mkdir(parents=True, exist_ok=True)
        (d / 'plugins' / 'SentinelAE' / 'config.yml').write_text(cfg)
    (d / 'eula.txt').write_text('eula=true\n')
    with socket.socket() as s:
        s.bind(('127.0.0.1', 0)); port = s.getsockname()[1]
    (d / 'server.properties').write_text(
        f'server-ip=127.0.0.1\nserver-port={port}\nonline-mode=false\nwhite-list=false\nenforce-whitelist=false\nmax-players=10\nview-distance=6\n'
        'simulation-distance=4\ngenerate-structures=false\nlevel-type=minecraft:flat\nspawn-protection=0\n'
        'difficulty=peaceful\nspawn-monsters=false\nspawn-animals=false\n')
    server = Proc([a.java, '-Xms512M', '-Xmx1500M', '-jar', str(a.paper.resolve()), '--nogui'], cwd=d)
    bots, results = [], []

    def check(name, ok, detail=''):
        results.append(('PASS ' if ok else 'FAIL ') + name + ('' if ok else ': ' + detail))
        print(results[-1], flush=True)

    def shown(bot):
        n = 0
        for box in SIDES:
            mark = len(bot.log)
            bot.send('count ' + ' '.join(map(str, box)) + ' chest')
            bot.pump('"ev":"count"', 10)
            n += next(e['n'] for e in events(bot, mark) if e.get('ev') == 'count')
        return n

    try:
        server.pump('Done (', 600)
        cmds = ['gamerule spawnRadius 0', 'gamerule spawn_radius 0', 'setworldspawn 20 -60 10', 'forceload add -48 -48 96 96',
                # thousands of hidden chests under the whole area (a storage base below the floor)
                'fill -40 -63 -40 79 -62 79 chest',
                # the corridor: stone shell, chests on both sides, open middle
                'fill -1 -61 6 40 -56 14 stone', 'fill 0 -60 8 39 -58 12 air',
                'fill 0 -60 8 39 -58 8 chest', 'fill 0 -60 12 39 -58 12 chest', 'fill 0 -60 7 39 -58 7 stone',
                'fill 0 -60 13 39 -58 13 stone', 'fill -1 -60 9 -1 -57 11 air']
        for c in cmds:
            server.send(c)
        server.pump(seconds=4)
        for i in range(a.viewers):
            b = Proc(['node', str(BOT), str(port), f'View{i}', a.client_version])
            server.pump(f'View{i} joined the game', 60)
            bots.append(b)
        for i, b in enumerate(bots):
            server.send(f'gamemode survival View{i}')
            server.send(f'tp View{i} {4 + 12 * i}.5 -60 10.5 -90 0')
        def until_shown(label):
            t0 = time.time(); times = [None] * len(bots); last = [0] * len(bots); trace = [[] for _ in bots]
            while time.time() - t0 < 40 and None in times:
                server.pump(seconds=0.5)
                for i, b in enumerate(bots):
                    if times[i] is None:
                        last[i] = shown(b)
                        trace[i].append((round(time.time() - t0, 1), last[i]))
                        if last[i] >= IN_SIGHT * 0.9:
                            times[i] = round(time.time() - t0, 1)
            print(label, 'seconds until shown:', times, 'shown:', last, flush=True)
            if os.environ.get('ROOM_TRACE'):
                print(label, 'trace:', trace, flush=True)
            return times, last

        times, last = until_shown('arrive:')
        check(f'in the corridor: chests in sight shown within {a.limit:.0f} s',
              all(t is not None and t <= a.limit for t in times), f'times={times} shown={last} of {IN_SIGHT}')
        # leave: out of sight and far away for longer than rehide-after-ticks (200), so revealed chests are hidden again
        for i in range(len(bots)):
            server.send(f'tp View{i} {20 + i}.5 -60 60.5 0 0')
        server.pump(seconds=14)
        server.send('sae status'); server.pump(seconds=1)
        st = [l for l in server.log if 'storage ESP' in l]
        print('away:', (st[-1].strip() if st else 'no status')[-330:], flush=True)
        # come back into the corridor (still within the same loaded chunks: nothing is resent)
        for i in range(len(bots)):
            server.send(f'tp View{i} {4 + 12 * i}.5 -60 10.5 -90 0')
        times, last = until_shown('back:')
        check(f'back in the corridor: chests in sight shown again within {a.limit:.0f} s',
              all(t is not None and t <= a.limit for t in times), f'times={times} shown={last} of {IN_SIGHT}')
        server.send('mspt'); server.send('sae status'); server.pump(seconds=2)
        st = [l for l in server.log if 'storage ESP' in l]
        print('end:', (st[-1].strip() if st else 'no status')[-330:], flush=True)
    finally:
        for b in bots:
            b.p.kill()
        try:
            server.send('stop'); server.p.wait(60)
        except Exception:
            server.p.kill()
        a.work.mkdir(parents=True, exist_ok=True)
        (a.work / 'server-output.log').write_text(''.join(server.log))
    print('DONE', sum(r.startswith('PASS') for r in results), '/', len(results))
    return 0 if results and all(r.startswith('PASS') for r in results) else 1


if __name__ == '__main__':
    sys.exit(main())
