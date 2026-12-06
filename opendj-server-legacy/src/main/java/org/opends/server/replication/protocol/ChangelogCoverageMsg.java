/*
 * The contents of this file are subject to the terms of the Common Development and
 * Distribution License (the License). You may not use this file except in compliance with the
 * License.
 *
 * You can obtain a copy of the License at legal/CDDLv1.0.txt. See the License for the
 * specific language governing permission and limitations under the License.
 *
 * When distributing Covered Software, include this CDDL Header Notice in each file and include
 * the License file at legal/CDDLv1.0.txt. If applicable, add the following below the CDDL
 * Header, with the fields enclosed by brackets [] replaced by your own identifying
 * information: "Portions copyright [year] [name of copyright owner]".
 *
 * Copyright 2026 3A Systems, LLC.
 */
package org.opends.server.replication.protocol;

import static org.opends.server.replication.protocol.ProtocolVersion.REPLICATION_PROTOCOL_V10;

import java.util.zip.DataFormatException;

import org.opends.server.replication.common.CSN;

/**
 * An RS-to-RS request for a digest of the changelog CSNs in an interval, or the corresponding reply.
 * The interval covers one origin, excludes its lower bound, and includes its upper bound.
 */
public final class ChangelogCoverageMsg extends ReplicationMsg
{
  private static final int SHA_256_BYTES = 32;

  private final int requestId;
  private final long generationId;
  private final CSN after;
  private final CSN through;
  private final byte[] digest;

  /** Creates a request for the given interval in the replication generation. */
  public ChangelogCoverageMsg(int requestId, long generationId, CSN after, CSN through)
  {
    this.requestId = requestId;
    this.generationId = generationId;
    this.after = after;
    this.through = through;
    this.digest = null;
  }

  /** Creates a response with the digest, or null when the interval could not be verified. */
  public ChangelogCoverageMsg(int requestId, byte[] digest)
  {
    this.requestId = requestId;
    this.generationId = -1;
    this.after = null;
    this.through = null;
    this.digest = digest;
  }

  ChangelogCoverageMsg(byte[] in, short version) throws DataFormatException
  {
    final ByteArrayScanner scanner = new ByteArrayScanner(in);
    if (version < REPLICATION_PROTOCOL_V10 || scanner.nextByte() != MSG_TYPE_CHANGELOG_COVERAGE)
    {
      throw new DataFormatException("Unsupported changelog coverage message");
    }
    requestId = scanner.nextInt();
    if (scanner.nextBoolean())
    {
      generationId = scanner.nextLong();
      after = scanner.nextBoolean() ? scanner.nextCSN() : null;
      through = scanner.nextCSN();
      digest = null;
      if (generationId < 0 || (after != null
          && (after.getServerId() != through.getServerId() || !through.isNewerThan(after))))
      {
        throw new DataFormatException("Invalid interval in changelog coverage request");
      }
    }
    else
    {
      generationId = -1;
      after = null;
      through = null;
      try
      {
        digest = scanner.isEmpty() ? null : scanner.nextByteArray(SHA_256_BYTES);
      }
      catch (IndexOutOfBoundsException e)
      {
        throw new DataFormatException("Truncated digest in changelog coverage reply");
      }
    }
    if (!scanner.isEmpty())
    {
      throw new DataFormatException("Unexpected bytes in changelog coverage message");
    }
  }

  /** Returns whether the message requests a digest. */
  public boolean isRequest()
  {
    return through != null;
  }

  /** Returns the request identifier within the session. */
  public int getRequestId()
  {
    return requestId;
  }

  /** Returns the requested generation. */
  public long getGenerationId()
  {
    return generationId;
  }

  /** Returns the exclusive lower bound, or null to start with the oldest retained CSN. */
  public CSN getAfter()
  {
    return after;
  }

  /** Returns the inclusive upper bound. */
  public CSN getThrough()
  {
    return through;
  }

  /** Returns the digest, or null when the peer could not verify the interval. */
  public byte[] getDigest()
  {
    return digest;
  }

  @Override
  public boolean isEncodableFor(short protocolVersion)
  {
    return protocolVersion >= REPLICATION_PROTOCOL_V10;
  }

  @Override
  public byte[] getBytes(short protocolVersion)
  {
    if (!isEncodableFor(protocolVersion))
    {
      return null;
    }
    final ByteArrayBuilder builder = new ByteArrayBuilder().appendByte(MSG_TYPE_CHANGELOG_COVERAGE)
        .appendInt(requestId).appendBoolean(isRequest());
    if (isRequest())
    {
      builder.appendLong(generationId).appendBoolean(after != null);
      if (after != null)
      {
        builder.appendCSN(after);
      }
      builder.appendCSN(through);
    }
    else if (digest != null)
    {
      builder.appendByteArray(digest);
    }
    return builder.toByteArray();
  }
}
