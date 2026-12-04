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

from datetime import datetime
import importlib.util
from pathlib import Path
import sys
import subprocess
import tempfile
import threading
import unittest
from unittest.mock import patch

sys.dont_write_bytecode = True
spec = importlib.util.spec_from_file_location('watch', Path(__file__).with_name('csn-stall.py'))
watch = importlib.util.module_from_spec(spec)
spec.loader.exec_module(watch)


def observe(out, seconds, advance):
    now = 0

    def tick(_seconds):
        nonlocal now
        now += 1
        advance(now)

    with patch.object(watch, 'STOP') as stop, patch.object(watch.time, 'monotonic', lambda: now), \
            patch.object(watch, 'capture', return_value=True) as collect, \
            patch.object(watch, 'running', return_value=True):
        stop.is_set.side_effect = lambda: now >= seconds
        stop.wait.side_effect = tick
        watch.run(out, 'dc=a', 'cn=domain,cn=monitor', float('inf'))
    return collect


class StallTest(unittest.TestCase):
    def test_only_complete_local_allocations_in_this_domain_advance_the_writer(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            trace = root / 'trace-0.txt'
            trace.write_bytes(b'START 1 writer\nL ZGM9YQ== 000001a1a1e836e4002a00000001\n')
            reader = watch.Trace(root, 'dc=a')
            self.addCleanup(reader.close)
            self.assertEqual(reader.read('writer'), '000001a1a1e836e4002a00000001')
            with trace.open('ab') as out:
                out.write(b'O ZGM9YQ== 000001a1a1e836e4002a00000002\n'
                          b'L ZGM9Yg== 000001a1a1e836e4002a00000003\n'
                          b'L ZGM9YQ== 000001a1a1e836e4002a')
            self.assertEqual(reader.read('writer'), '000001a1a1e836e4002a00000001')
            with trace.open('ab') as out:
                out.write(b'00000004\n')
            self.assertEqual(reader.read('writer'), '000001a1a1e836e4002a00000004')
            (root / 'trace-1.txt').write_bytes(b'START 1 next\n')
            self.assertIsNone(reader.read('next'))

    def test_segments_and_pauses_reset_the_stall_and_progress_rearms_it(self):
        tracker = watch.Activity()
        for active, csn, now, expected in [
            ('segment1', 'a', 0, None), ('segment1', 'b', 1, 0), ('segment1', 'b', 15, 13),
            ('segment1', 'b', 17, 15), ('', 'b', 50, None),
            ('segment2', 'b', 70, None), ('segment2', 'b', 90, None),
            ('segment2', 'c', 91, 0), ('segment2', 'c', 97, 5)]:
            self.assertEqual(tracker.sample(active, csn, now), expected)

    def test_first_submitted_fill_can_stall_before_its_first_csn(self):
        tracker = watch.Activity()
        self.assertEqual(tracker.sample(('generation', 'fill'), None, 10, submitted=True), 0)
        self.assertEqual(tracker.sample(('generation', 'fill'), None, 26, submitted=True), 15)

    def test_slow_ldap_cannot_delay_the_second_dump_and_errors_survive(self):
        second_dump = threading.Event()
        with tempfile.TemporaryDirectory() as tmp:
            capture = Path(tmp) / 'fill'
            def docker_dump(node):
                self.assertEqual(node, 'cv-c0')
                if (capture / 'threads-2.txt').exists():
                    second_dump.set()
                return 'Full thread dump test JVM'

            def busy_ldap(_node, _query, _domain):
                if not second_dump.wait(9):
                    raise AssertionError('second dump waited for LDAP')
                raise subprocess.CalledProcessError(124, 'ldap', stderr=b'timeout=query')

            with patch.object(watch, 'dump', docker_dump), patch.object(watch, 'monitor_query', busy_ldap):
                self.assertFalse(watch.capture(capture, 'cv-c0', 'cn=domain,cn=Replication,cn=monitor'))
            times = []
            for n in (1, 2):
                content = (capture / ('threads-%d.txt' % n)).read_text().splitlines()
                self.assertIn('Full thread dump test JVM', content)
                times.append(datetime.fromisoformat(content[0].removeprefix('started=')))
                self.assertIn('timeout=query', (capture / ('send-window-%d.txt' % n)).read_text())
            self.assertAlmostEqual((times[1] - times[0]).total_seconds(), 5, delta=1)

    def test_failed_reference_dump_keeps_both_peer_snapshots_and_the_observer_dump(self):
        def dump(node):
            if node == 'cv-c1':
                raise ValueError('jcmd unavailable')
            return 'observer threads'

        with tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / 'stall'
            with patch.object(watch, 'dump', dump), patch.object(watch, 'monitor_query',
                    side_effect=lambda node, query, dn: ' '.join((node, query, dn))):
                self.assertFalse(watch.capture_checkpoint(dest, 'cv-c1', 'cv-c2', 'cn=domain'))
            for role, node in [('reference', 'cv-c1'), ('observer', 'cv-c2')]:
                self.assertIn(node + ' rs-peers cn=domain', (dest / (role + '-' + node + '-peers.txt')).read_text())
            self.assertIn('jcmd unavailable', (dest / 'reference-cv-c1-threads.txt').read_text())
            self.assertIn('observer threads', (dest / 'observer-cv-c2-threads.txt').read_text())

    def test_fill_takes_over_rolling_observation_when_ldapmodify_announces_the_request(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            (out / 'load').mkdir()
            (out / 'scale-checkpoint').mkdir()
            (out / 'load/cv-c0.writing').write_text('cv-c0-2')
            (out / 'load/fill.active').touch()
            log = out / 'scale-checkpoint/fill.log'
            log.touch()
            self.assertEqual(watch.writer(out), 'cv-c0-2')
            for separator in (b' ', b'\n'):
                with self.subTest(separator=separator):
                    log.write_bytes(b'Processing MODIFY request for' + separator + b'uid=fill\n')
                    self.assertEqual(watch.writer(out), 'fill')

    def test_observer_captures_fill_while_parked_and_resets_after_a_restart(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            for directory in ('load', '.cv-c0-traces', 'scale-checkpoint', 'csn-trace-tokens'):
                (out / directory).mkdir()
            (out / 'load/cv-c0.pause').touch()
            (out / 'load/cv-c0.parked').touch()
            (out / 'scale-checkpoint/fill.log').write_bytes(
                b'Processing MODIFY request for\nuid=scale-backlog-cv-c3,ou=People,dc=example,dc=com\n')
            token = out / 'csn-trace-tokens/cv-c0'
            trace = out / '.cv-c0-traces/trace-a.txt'
            token.write_text('a')
            trace.write_text('START 1 a\n')

            def advance(now):
                if now == 20:
                    (out / 'load/fill.active').touch()
                if now in (21, 22):
                    with trace.open('a') as f:
                        f.write('L ZGM9YQ== %028x\n' % now)
                if now == 39:
                    (out / 'load/fill.active').unlink()
                    token.write_text('b')
                    (out / '.cv-c0-traces/trace-b.txt').write_text('START 1 b\n')
                if now == 43:
                    (out / 'load/cv-c0.pause').unlink()
                    (out / 'load/cv-c0.parked').unlink()
                    (out / 'load/cv-c0.writing').write_text('cv-c0-2')
                if now == 44:
                    with (out / '.cv-c0-traces/trace-b.txt').open('a') as f:
                        f.write('L ZGM9YQ== %028x\n' % now)

            collect = observe(out, 49, advance)
            collect.assert_called_once_with(out / 'csn-stall/fill', 'cv-c0', 'cn=domain,cn=monitor')
            summary = dict(line.split('=') for line in (out / 'csn-stall/summary.txt').read_text().splitlines())
            self.assertEqual(summary['captures'], '1')
            self.assertEqual(summary['errors'], '0')
            self.assertEqual(float(summary['max-observed-stall-s']), 15)
            self.assertGreater(float(summary['active-s']), 18)

    def test_pending_pause_observes_the_stalled_modrate_until_it_finishes(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            for directory in ('load', '.cv-c0-traces', 'csn-trace-tokens'):
                (out / directory).mkdir()
            (out / 'csn-trace-tokens/cv-c0').write_text('a')
            trace = out / '.cv-c0-traces/trace-a.txt'
            trace.write_text('START 1 a\n')
            writing = out / 'load/cv-c0.writing'
            writing.write_text('cv-c0-2')

            def advance(now):
                if now == 1:
                    with trace.open('a') as f:
                        f.write('L ZGM9YQ== 000001a1a1e836e4002a00000001\n')
                if now == 7:
                    (out / 'load/cv-c0.pause').touch()
                if now == 25:
                    writing.unlink()
                if now == 27:
                    (out / 'load/cv-c0.parked').touch()

            collect = observe(out, 45, advance)
            collect.assert_called_once_with(out / 'csn-stall/rolling', 'cv-c0', 'cn=domain,cn=monitor')
            samples = (out / 'csn-stall/samples.tsv').read_text().splitlines()
            self.assertEqual(samples[-1].split('\t')[-1], '22.000')


if __name__ == '__main__':
    unittest.main()
