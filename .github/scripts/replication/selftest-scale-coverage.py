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

import importlib.util
import io
import os
from pathlib import Path
import sys
import subprocess
import tarfile
import tempfile
import time
import unittest
import zlib

sys.dont_write_bytecode = True
path = Path(__file__).with_name('scale-coverage.py')
if not path.exists():
    raise SystemExit('scale changelog coverage is missing')
spec = importlib.util.spec_from_file_location('scale_coverage', path)
coverage = importlib.util.module_from_spec(spec)
spec.loader.exec_module(coverage)


def make_archive(records):
    stream = bytearray()
    for seq, timestamp, _ in records:
        csn = '%016x%04x%08x' % (timestamp, 1, seq)
        message = b'\x16\x00' + csn.encode('ascii')
        stream.extend(len(message).to_bytes(4, 'big') + message)
    blocks = bytearray(stream[:256])
    for pos in range(256, len(stream), 252):
        blocks.extend(b'\0' * 4 + stream[pos:pos + 252])
    output = io.BytesIO()
    with tarfile.open(fileobj=output, mode='w') as tar:
        for name, data in [('changelogDb/domains.state', b'1:dc=example,dc=com\n'),
                           ('changelogDb/1.dom/1.server/head.log', bytes(blocks))]:
            entry = tarfile.TarInfo(name)
            entry.size = len(data)
            tar.addfile(entry, io.BytesIO(data))
    return output.getvalue()


class CoverageTest(unittest.TestCase):
    def test_requires_both_boundary_records_and_all_intervening_sequences(self):
        first = (10, 1000)
        last = (50010, 2000)
        records = [(seq, 1000 if seq == 10 else 2000 if seq == 50010 else 1500, 'modify')
                   for seq in range(10, 50011)]
        self.assertTrue(coverage.complete(records, first, last))
        self.assertFalse(coverage.complete(records[1:], first, last))
        self.assertFalse(coverage.complete(records[:-1], first, last))
        self.assertFalse(coverage.complete(records[:100] + records[101:], first, last))
        self.assertFalse(coverage.complete(records, (10, 999), last))

    def test_streamed_changelog_checks_the_exact_fill(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            first = root / 'first.ldif'
            last = root / 'last.ldif'
            first.write_text('dn: cn=fill\ndescription: scale-1\nds-sync-hist: '
                             'description:00000000000003e800010000000a:repl:scale-1\n')
            last.write_text('dn: cn=fill\ndescription: scale-50001\nds-sync-hist: '
                            'description:00000000000007d000010000c35a:repl:scale-50001\n')
            command = [sys.executable, str(path), 'dc=example,dc=com', str(first), str(last)]
            records = [(seq, 1000 if seq == 10 else 2000 if seq == 50010 else 1500, 'modify')
                       for seq in range(10, 50011)]
            archive = make_archive(records)
            for omitted, expected in [(None, 0), (10, 1), (100, 1), (50010, 1)]:
                data = archive if omitted is None else make_archive(row for row in records if row[0] != omitted)
                result = subprocess.run(command, input=data, capture_output=True, timeout=30)
                self.assertEqual(result.returncode, expected, result.stderr.decode())

            # FileChangelogDB selects the per-server directory from the header's CSN.
            foreign = archive.replace(b'00000000000003e800010000000a', b'00000000000003e800020000000a')
            result = subprocess.run(command, input=foreign, capture_output=True, timeout=30)
            self.assertEqual(result.returncode, 2, result.stdout + result.stderr)

    def test_rejects_too_short_or_reversed_interval(self):
        with self.assertRaises(ValueError):
            coverage.complete([], (10, 1000), (100, 2000))
        with self.assertRaises(ValueError):
            coverage.complete([], (50010, 1000), (10, 2000))


class LiveCoverageTest(unittest.TestCase):
    base_dn = 'dc=example,dc=com'
    first = (10, 1000)
    last = (50014, 2000)
    last_csn = '00000000000007d000010000c35e'
    gaps = {100, 200}

    @staticmethod
    def line(seq, timestamp, kind, sid=1, dn=b'ZGM9ZXhhbXBsZSxkYz1jb20='):
        return b'%s %s %016x%04x%08x\n' % (kind, dn, timestamp, sid, seq)

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.writer = self.root / 'd0'
        self.writer.mkdir()
        self.manifest = self.root / 'csn-trace-expected.txt'
        self.manifest.write_text('d0 old\nd1 unrelated\nd0 current\n')
        self.old = self.writer / 'a.txt'
        self.old.write_bytes(b'START 1 old\nEND 0 00000000\n')
        self.current = self.writer / 'b.txt'
        self.header = b'START 1 current\n'
        self.records = [(seq, 1000 if seq == 10 else 2000 if seq == 50014 else 1500, 'modify')
                        for seq in range(10, 50015)]
        rows = [self.line(seq, ts, b'O' if seq in self.gaps else b'L') for seq, ts, _ in self.records]
        self.body = b''.join(rows)
        self.current.write_bytes(self.header + self.body)

    def check(self, omit=None):
        missing = self.gaps if omit is None else omit
        stored = [row for row in self.records if row[0] not in missing]
        events = coverage.writer_allocations(self.writer, self.manifest, 'd0', self.base_dn, 1, self.last_csn)
        return coverage.complete(stored, self.first, self.last, events)

    def test_only_offline_allocations_can_fill_a_gap(self):
        self.assertTrue(self.check())
        self.assertFalse(self.check(self.gaps | {101}))
        self.assertFalse(self.check(self.gaps | {10}))
        self.assertFalse(self.check(self.gaps | {50014}))
        self.records[1] = (11, 1501, 'modify')
        self.assertFalse(self.check())  # the sequence exists but the local CSN is missing

    def test_local_reuse_outside_the_fill_prevents_an_exception(self):
        local = self.line(100, 999, b'L')
        self.old.write_bytes(b'START 1 old\n' + local + (b'END 1 %08x\n' % zlib.crc32(local)))
        self.assertFalse(self.check())
        self.old.write_bytes(b'START 1 old\nEND 0 00000000\n')
        self.current.write_bytes(self.header + self.body + self.line(200, 2001, b'L'))
        self.assertFalse(self.check())

    def test_incomplete_or_unexpected_writer_generations_fail(self):
        for old in (b'START 1 old\n', b'START 1 old\nEND 0 deadbeef\n', b'START 1 wrong\nEND 0 00000000\n'):
            with self.subTest(old=old):
                self.old.write_bytes(old)
                with self.assertRaises(ValueError):
                    self.check()
        self.old.unlink()
        with self.assertRaises(ValueError):
            self.check()

    def test_live_prefix_must_cover_the_exact_interval_in_order(self):
        offline = self.line(100, 1500, b'O')
        for name, body in {
                'missing offline': self.body.replace(offline, b''),
                'missing local': self.body.replace(self.line(11, 1500, b'L'), b''),
                'wrong origin': self.body.replace(offline, self.line(100, 1500, b'O', sid=2)),
                'wrong domain': self.body.replace(offline, self.line(100, 1500, b'O', dn=b'b3U9eA==')),
                'wrong first CSN': self.body.replace(self.line(10, 1000, b'L'), self.line(10, 999, b'L')),
                'wrong last CSN': self.body.replace(self.line(50014, 2000, b'L'), self.line(50014, 1999, b'L')),
        }.items():
            with self.subTest(name=name):
                self.current.write_bytes(self.header + body)
                self.assertFalse(self.check())
        for body in (self.body[:-3], self.body + b'END 50005 12345678\n'):
            self.current.write_bytes(self.header + body)
            with self.assertRaises(ValueError):
                self.check()
        # A buffered write may split the event following the final fill CSN.
        self.current.write_bytes(self.header + self.body + b'L ZGM')
        self.assertTrue(self.check())

    def test_ci_copies_the_live_writer_only_for_gaps_on_the_observed_rs(self):
        checkpoint = self.root / 'scale-checkpoint'
        checkpoint.mkdir()
        for filename, value, csn in [('first.ldif', 'scale-1', '00000000000003e800010000000a'),
                                     ('writer.ldif', 'scale-50001', self.last_csn)]:
            (checkpoint / filename).write_text(
                f'dn: cn=fill\ndescription: {value}\nds-sync-hist: description:{csn}:repl:{value}\n')
        archive = self.root / 'changelog.tar'
        archive.write_bytes(make_archive(row for row in self.records if row[0] not in self.gaps))
        docker = self.root / 'docker'
        docker.write_text('''#!/bin/sh
[ "$1" = cp ] || exit 1
case "$2" in
  r1:/opt/opendj/data/changelogDb) cat "$OUT/changelog.tar" ;;
  d0:/opt/opendj/data/csn-trace/.) cp "$OUT"/d0/*.txt "$3/" ;;
  *) exit 1 ;;
esac
''')
        docker.chmod(0o755)
        env = dict(os.environ, PATH=str(self.root) + os.pathsep + os.environ['PATH'],
                   OUT=str(self.root), HERE=str(path.resolve().parent), TOPOLOGY='rs534', SCALE_VOLUME='kept',
                   DS_NODES='d0 d1', RS_ONLY='r1 r2', RS_NODES='r1 r2', ALL_NODES='d0 d1 r1 r2',
                   BASE_DN=self.base_dn, ROLLING_END_MS=str(int(time.time() * 1000) + 60000), CSN_TRACE='1')
        command = ['bash', '-ec', 'set -o pipefail; . "$HERE/disturb-scale.sh"; scale_coverage r1']
        report = checkpoint / 'coverage-r1.txt'
        result = subprocess.run(command, env=env, capture_output=True, timeout=30)
        self.assertEqual(result.returncode, 0, report.read_text())
        self.assertIn('100, 200', report.read_text())
        self.current.unlink()
        result = subprocess.run(command, env=env, capture_output=True, timeout=30)
        self.assertNotEqual(result.returncode, 0, report.read_text())
        archive.write_bytes(make_archive(self.records))
        result = subprocess.run(command, env=env, capture_output=True, timeout=30)
        self.assertEqual(result.returncode, 0, report.read_text())


if __name__ == '__main__':
    unittest.main()
