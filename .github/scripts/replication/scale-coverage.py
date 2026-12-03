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

"""Check both fill boundaries and every intervening update in a streamed RS changelog.

With --writer-trace, a gap requires positive offline allocation evidence from the writer.
The snapshot applies only to this fill check. Final convergence rechecks all generations.
"""

import argparse
from contextlib import nullcontext
import importlib.util
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile

sys.dont_write_bytecode = True


def load(name, file):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(file))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


fence = load('scale_fence', 'scale-fence.py')
gaps = load('changelog_gaps', 'changelog-gaps.py')
trace = load('csn_trace', 'csn-trace.py')


def writer_allocations(directory, manifest, writer, base_dn, sid, last_csn):
    # Only a gap needs a trace. Copy the writer alone under the changelog reader's
    # deadline. A snapshot can race a flush or end before the final fill record.
    source = tempfile.TemporaryDirectory() if directory is None else nullcontext(directory)
    with source as root:
        if directory is None:
            subprocess.run(['docker', 'cp', writer + ':/opt/opendj/data/csn-trace/.', root], check=True)
        for kind, domain, csn, _, token in trace.allocations(root, manifest, writer=writer,
                                                            through=(base_dn, last_csn)):
            if domain.strip().lower() == base_dn and int(csn[16:20], 16) == sid:
                yield kind, int(csn[20:], 16), int(csn[:16], 16), token


def complete(records, first, last, events=None):
    first_seq, first_time = first
    last_seq, last_time = last
    if last_seq - first_seq < 50000 or last_time < first_time:
        raise ValueError('fill boundaries do not span 50001 changes')
    present = {(seq, timestamp) for seq, timestamp, _ in records
               if first_seq <= seq <= last_seq and first_time <= timestamp <= last_time}
    if first not in present or last not in present:
        return False
    sequences = {seq for seq, _ in present}
    if len(sequences) == last_seq - first_seq + 1:
        return True
    if events is None or len(sequences) < 50001:
        return False

    # CSNs are allocated under a single trace lock. Require every allocation in order
    # between the exact two local writes in one generation, including each intervening
    # LDAP update's full CSN on this RS. A restart may reuse an offline sequence.
    generation = None
    expected_seq = first_seq
    previous_time = first_time
    offline = []
    for kind, seq, timestamp, token in events:
        if kind == 'L' and first_seq <= seq <= last_seq and seq not in sequences:
            print('Missing sequence %d has a local allocation in writer generation %s' % (seq, token))
            return False
        if (seq, timestamp) == first and kind == 'L':
            if generation is not None:
                return False
            generation = token
        if token != generation or expected_seq > last_seq:
            continue
        if seq != expected_seq or not previous_time <= timestamp <= last_time:
            return False
        if kind == 'L':
            if (seq, timestamp) not in present:
                return False
        elif seq in sequences:
            return False
        else:
            offline.append(seq)
        if seq == last_seq and ((seq, timestamp) != last or kind != 'L'):
            return False
        previous_time = timestamp
        expected_seq += 1
    if expected_seq <= last_seq:
        return False
    print('Writer trace confirms offline-only sequences during the fill: ' + ', '.join(map(str, offline)))
    return True


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('base_dn')
    parser.add_argument('first_fill')
    parser.add_argument('last_fill')
    parser.add_argument('--writer-trace', nargs=2, metavar=('NODE', 'MANIFEST'),
                        help='check offline allocations on this writer if the RS has gaps')
    parser.add_argument('--trace-directory', help='use a saved writer trace directory instead of Docker')
    args = parser.parse_args(argv[1:])
    if args.trace_directory and not args.writer_trace:
        parser.error('--trace-directory requires --writer-trace')
    try:
        first_id, first_csn = fence.writer_position(args.first_fill, 'scale-1')
        last_id, last_csn = fence.writer_position(args.last_fill, 'scale-50001')
        if first_id != last_id:
            raise ValueError('fill changed originating replica')
        domains, changes = gaps.read_changelog(gaps.from_tar(sys.stdin.buffer))
        base_dn = args.base_dn.lower()
        domain = domains.get(base_dn)
        if domain is None:
            raise ValueError('base DN missing from changelog')
        first = (int(first_csn[20:28], 16), int(first_csn[:16], 16))
        last = (int(last_csn[20:28], 16), int(last_csn[:16], 16))
        events = None
        if args.writer_trace:
            writer, manifest = args.writer_trace
            events = writer_allocations(args.trace_directory, manifest, writer, base_dn, first_id, last_csn)
        if not complete(changes.get((domain, first_id), []), first, last, events):
            print('fill boundary or intervening change is missing')
            return 1
        print('RS changelog contains both boundaries and every intervening change')
        return 0
    except (OSError, ValueError, subprocess.CalledProcessError, tarfile.TarError, gaps.EncryptedChangelog) as error:
        print('cannot verify RS changelog: %s' % error, file=sys.stderr)
        return 2


if __name__ == '__main__':
    sys.exit(main(sys.argv))
