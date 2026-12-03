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

"""Count replay MODIFY responses returning LDAP BUSY in the fill's UTC seconds."""

from datetime import datetime, timezone
from functools import lru_cache
from pathlib import Path
import re
import runpy
import sys

sys.dont_write_bytecode = True
writer_position = runpy.run_path(str(Path(__file__).with_name('scale-fence.py')))['writer_position']


@lru_cache(maxsize=32)
def access_second(stamp):
    return int(datetime.strptime(stamp.decode('ascii'), '%d/%b/%Y:%H:%M:%S %z').timestamp())


def report(directory, stream):
    first_id, first = writer_position(directory / 'first.ldif', 'scale-1')
    last_id, last = writer_position(directory / 'writer.ldif', 'scale-50001')
    if first_id != last_id or last < first:
        raise ValueError('inconsistent fill boundaries')
    start, end = [int(csn[:16], 16) // 1000 for csn in (first, last)]
    requests = {}
    before = after = saw_replay = incomplete = False
    count = 0
    for line in stream:
        stamp, sep, record = line.partition(b'] ')
        if not sep or not stamp.startswith(b'['):
            raise ValueError('unrecognized access log')
        second = access_second(stamp[1:])
        if second > end:
            after = True
            continue
        if second < start:
            before = True
        if not record.startswith(b'MODIFY '):
            continue
        # Each request replaces any stale entry for keys reused across restarts.
        fields = record.split(None, 5)
        if len(fields) != 6 or fields[1] not in (b'REQ', b'RES'):
            incomplete = True
            continue
        key = tuple(fields[2:5])  # conn, op, msgID
        if fields[1] == b'REQ':
            requests[key] = b'type=synchronization' in fields[5].split()
        else:
            replay = requests.pop(key, None)
            if second < start:
                continue
            if replay:
                saw_replay = True
            if re.match(rb'(?:transactionId=\S+ )?result=51(?:\s|$)', fields[5]):
                if replay is None:
                    incomplete = True
                elif replay:
                    count += 1
    window = ' .. '.join(datetime.fromtimestamp(t, timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')
                         for t in (start, end))
    # File-count retention removes the oldest rotation. Require records beyond
    # both rounded endpoint seconds before treating the count as complete.
    complete = before and after and saw_replay and not incomplete
    result = str(count) if complete else f'incomplete ({count} confirmed)'
    return f'{window} | {result}'


if __name__ == '__main__':
    try:
        print(report(Path(sys.argv[1]), sys.stdin.buffer))
    except (OSError, ValueError, OverflowError) as error:
        sys.exit(f'cannot measure replay BUSY during the fill: {error}')
