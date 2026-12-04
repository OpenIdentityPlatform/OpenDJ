#!/usr/bin/env python3
#
# The contents of this file are subject to the terms of the Common Development and
# Distribution License (the License). You may not use this file except in compliance with the
# License.
#
# You can obtain a copy of the License at legal/CDDLv1.0.txt. See the License for the
# specific language governing permission and limitations under the License.
#
# When distributing Covered Software, include this CDDL Header Notice in each file and include
# the License file at legal/CDDLv1.0.txt. If applicable, add the following below the CDDL
# Header, with the fields enclosed by brackets [] replaced by your own identifying
# information: "Portions copyright [year] [name of copyright owner]".
#
# Copyright 2026 3A Systems, LLC.

"""Collect evidence for writer allocation stalls and stalled RS changelog checkpoints."""

import base64
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import threading
import time

NODE = 'cv-c0'
HERE = Path(__file__).resolve().parent
STOP = threading.Event()


def utc():
    return datetime.now(timezone.utc).isoformat(timespec='milliseconds')


class Trace:
    def __init__(self, directory, domain):
        self.directory = directory
        self.prefix = b'L ' + base64.b64encode(domain.encode()) + b' '
        self.file = self.token = self.last = None

    def close(self):
        if self.file:
            self.file.close()
        self.file = self.token = self.last = None

    def read(self, token):
        if self.token != token:
            self.close()
            for path in self.directory.glob('trace-*.txt'):
                stream = path.open('rb')
                if stream.readline() == b'START 1 ' + token.encode() + b'\n':
                    self.file, self.token = stream, token
                    break
                stream.close()
            if self.file is None:
                raise ValueError('no live trace for ' + token)
        # A flush can split a line. Leave it for the next sample.
        for line in self.file:
            if not line.endswith(b'\n'):
                self.file.seek(-len(line), 1)
                break
            if line.startswith(self.prefix):
                value = line[len(self.prefix):-1]
                if not re.fullmatch(b'[0-9a-f]{28}', value):
                    raise ValueError('malformed workload CSN')
                self.last = value.decode('ascii')
        return self.last


class Activity:
    """Time silence after writes start in each segment and server generation."""
    def __init__(self):
        self.key = self.last = self.changed = None

    def sample(self, key, csn, now, submitted=False):
        if not key or key != self.key:
            self.key, self.last, self.changed = key, csn, now if submitted else None
        elif csn and csn != self.last:
            self.last, self.changed = csn, now
        if self.changed is not None:
            # One second of allocations could still be buffered after the last flush.
            return max(0, now - self.changed - 1)
        return None


def writer(out):
    load = out / 'load'
    if any((load / marker).exists() for marker in ('stop', 'deadline', NODE + '.failed')):
        return ''
    # A running fill continues even if ordinary writers are parked. Its log starts
    # with LDAPModify announcing a request after opening the connection.
    if (load / 'fill.active').exists():
        try:
            with (out / 'scale-checkpoint/fill.log').open('rb') as stream:
                # LDAPModify may wrap the DN onto the next line.
                if re.search(rb'Processing MODIFY request for\s', stream.read(4096)):
                    return 'fill'
        except FileNotFoundError:
            pass
    # A pause takes effect after the current segment. The worker removes
    # .writing when modrate exits, even if a checkpoint has already requested a pause.
    try:
        return (load / (NODE + '.writing')).read_text().strip()
    except FileNotFoundError:
        return ''


def command(args, timeout=7, **kwargs):
    result = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            timeout=timeout, check=True, **kwargs)
    return result.stdout.decode('utf-8', errors='replace')


def running(active):
    client = 'load-scale-fill' if active == 'fill' else 'load-mod-' + active
    try:
        return command(['docker', 'inspect', '-f', '{{.State.Running}}', client], timeout=3).strip() == 'true'
    except subprocess.CalledProcessError as error:
        if b'No such' in error.stderr:  # Natural exit of --rm fill can race the sample.
            return False
        raise


def monitor_query(node, query, monitor_dn):
    mapping = command(['docker', 'port', node, '4444/tcp'], timeout=3).strip()
    match = re.fullmatch(r'127\.0\.0\.1:(\d+)', mapping)
    if not match:
        raise ValueError('expected a loopback-only administration port')
    deadline = int((time.time() + 4) * 1000)
    return command([sys.executable, '-I', str(HERE / 'scale-monitor.py'), match[1],
                    str(deadline), query, monitor_dn],
                   input=os.environ['ROOT_PASSWORD'].encode(), timeout=6)


def dump(node):
    # Limit the in-container process too. Killing the Docker CLI alone does not
    # cancel docker exec. The server PID comes from the instance itself.
    output = command(['docker', 'exec', node, 'sh', '-ec', """
        read -r pid </opt/opendj/data/logs/server.pid
        case "$pid" in ''|*[!0-9]*|0) exit 1 ;; esac
        for jcmd in /opt/stall-jdk/bin/jcmd "$JAVA_HOME/bin/jcmd"; do
          if [ -x "$jcmd" ]; then exec timeout -k 1 20 "$jcmd" -J-Xmx32m "$pid" Thread.print -l; fi
        done
        echo 'jcmd unavailable: set STALL_JDK to a Linux JDK directory on the Docker host' >&2
        exit 1
    """], timeout=23)
    if 'Full thread dump' not in output or 'JNI global refs:' not in output:
        raise ValueError('jcmd did not produce a complete thread dump: ' + output[-500:])
    return 'jcmd Thread.print -l\n' + output


def evidence(path, action, *args):
    with path.open('w') as stream:
        print('started=' + utc(), file=stream, flush=True)
        try:
            print(action(*args), file=stream)
        except (OSError, ValueError, subprocess.SubprocessError) as error:
            # Preserve LDAP timeout/result errors independently of the thread dumps.
            detail = getattr(error, 'stderr', None)
            print('error=' + str(error), file=stream)
            if detail:
                print(detail.decode(errors='replace'), file=stream)
            return False
        finally:
            print('ended=' + utc(), file=stream)
        return True


def capture(directory, node, monitor_dn):
    directory.mkdir()
    with ThreadPoolExecutor(max_workers=4) as pool:
        tasks = []
        start = time.monotonic()
        for number in (1, 2):
            # Neither a stuck LDAP worker nor a slow first attach shifts the second start.
            if number == 2:
                time.sleep(max(0, start + 5 - time.monotonic()))
            tasks.append(pool.submit(evidence, directory / ('threads-%d.txt' % number), dump, node))
            tasks.append(pool.submit(evidence, directory / ('send-window-%d.txt' % number),
                                     monitor_query, node, 'send-window', monitor_dn))
        return all(task.result() for task in tasks)


def capture_checkpoint(directory, reference, observer, monitor_dn):
    directory.mkdir()
    with ThreadPoolExecutor(max_workers=4) as pool:
        tasks = []
        for role, node in [('reference', reference), ('observer', observer)]:
            prefix = role + '-' + node
            tasks.append(pool.submit(evidence, directory / (prefix + '-threads.txt'), dump, node))
            tasks.append(pool.submit(evidence, directory / (prefix + '-peers.txt'),
                                     monitor_query, node, 'rs-peers', monitor_dn))
        return all(task.result() for task in tasks)


def run(out, domain, monitor_dn, deadline):
    dest = out / 'csn-stall'
    dest.mkdir()
    trace = Trace(out / '.cv-c0-traces', domain)
    activity = Activity()
    samples = errors = active_seconds = maximum = 0
    captured = {}
    previous = None
    with ThreadPoolExecutor(max_workers=2) as captures, (dest / 'samples.tsv').open('w', buffering=1) as log:
        print('utc\twriter\tgeneration\tlast-workload-local-csn\tobserved-stall-s', file=log)
        try:
            while not STOP.is_set() and time.time() < deadline:
                now = time.monotonic()
                active = writer(out)
                key = None
                if active:
                    try:
                        token = (out / 'csn-trace-tokens' / NODE).read_text().strip()
                        try:
                            csn = trace.read(token)
                        except PermissionError:
                            # Docker names its volume files with the container UID.
                            # Only needed when the local runner has a different UID.
                            command(['docker', 'exec', NODE, 'sh', '-ec',
                                     'chmod a+r /opt/opendj/data/csn-trace/trace-*.txt'], timeout=3)
                            csn = trace.read(token)
                        key = (token, active)
                        age = activity.sample(key, csn, now, submitted=active == 'fill')
                        phase = 'fill' if active == 'fill' else 'rolling'
                        if age is not None and age >= 15 and phase not in captured and not running(active):
                            age = activity.sample(None, None, now)
                        print(utc(), active, token, csn or '-', '-' if age is None else '%.3f' % age,
                              sep='\t', file=log)
                        if age is not None:
                            samples += 1
                            maximum = max(maximum, age)
                            if previous is not None:
                                active_seconds += now - previous
                            if age >= 15 and phase not in captured and writer(out) == active:
                                captured[phase] = captures.submit(capture, dest / phase, NODE, monitor_dn)
                        previous = now if age is not None else None
                    except (OSError, ValueError, subprocess.SubprocessError) as error:
                        errors += 1
                        print(utc(), active, 'error', str(error), sep='\t', file=log)
                        key = None
                if not key:
                    previous = None
                    activity.sample(None, None, now)
                STOP.wait(1)
        finally:
            trace.close()
    failed = sum(not task.result() for task in captured.values())
    (dest / 'summary.txt').write_text('max-observed-stall-s=%.3f\nactive-s=%.3f\nsamples=%d\n'
                                      'errors=%d\ncaptures=%d\ncapture-errors=%d\n'
                                      % (maximum, active_seconds, samples, errors, len(captured), failed))


if __name__ == '__main__':
    if sys.argv[1] == 'checkpoint':
        sys.exit(0 if capture_checkpoint(Path(sys.argv[2]), *sys.argv[3:]) else 1)
    signal.signal(signal.SIGTERM, lambda *_: STOP.set())
    signal.signal(signal.SIGINT, lambda *_: STOP.set())
    run(Path(sys.argv[1]), sys.argv[2], sys.argv[3], int(sys.argv[4]) / 1000)
