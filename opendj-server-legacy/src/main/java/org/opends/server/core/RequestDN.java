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
 * information: "Portions Copyright [year] [name of copyright owner]".
 *
 * Copyright 2026 3A Systems, LLC.
 */
package org.opends.server.core;

import static org.opends.messages.CoreMessages.ERR_REQUEST_DN_TOO_DEEP;
import static org.opends.messages.CoreMessages.ERR_REQUEST_DN_TOO_LONG;
import static org.opends.server.schema.SchemaConstants.EMR_DN_OID;

import org.forgerock.i18n.LocalizableMessage;
import org.forgerock.i18n.LocalizedIllegalArgumentException;
import org.forgerock.opendj.ldap.ByteString;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.DecodeException;
import org.forgerock.opendj.ldap.RDN;
import org.forgerock.opendj.ldap.schema.Schema;
import org.opends.server.api.ClientConnection;

/** Applies the server's DN limits to LDAP requests and computed ModifyDN destinations. */
public final class RequestDN
{
  private static final int MAX_UNAUTHENTICATED_BYTES = 16 * 1024;
  private static final int MAX_UNAUTHENTICATED_RDNS = 128;
  private static final int MAX_AUTHENTICATED_BYTES = 128 * 1024;
  private static final int MAX_AUTHENTICATED_RDNS = 1024;

  private RequestDN()
  {
  }

  /**
   * Decodes an operation DN using the limits for the connection's authentication state.
   *
   * @param rawDN
   *          The LDAP representation of the DN.
   * @param connection
   *          The connection submitting the operation.
   * @return The decoded DN.
   */
  public static DN decode(ByteString rawDN, ClientConnection connection)
  {
    if (connection.getAuthenticationInfo().isAuthenticated())
    {
      return decode(rawDN, MAX_AUTHENTICATED_BYTES, MAX_AUTHENTICATED_RDNS);
    }
    return decodeBeforeAuthentication(rawDN);
  }

  /** Checks the encoded length before decoding the single RDN of an external ModifyDN request. */
  static RDN decodeRDN(ByteString rawRDN, ClientConnection connection)
  {
    checkLength(rawRDN.length(), connection.getAuthenticationInfo().isAuthenticated()
        ? MAX_AUTHENTICATED_BYTES : MAX_UNAUTHENTICATED_BYTES);
    return RDN.valueOf(rawRDN.toString());
  }

  /**
   * Decodes a SASL bind identity DN using the bind limits.
   *
   * @param rawDN
   *          The DN portion of the identity.
   * @return The decoded DN.
   */
  public static DN decodeBeforeAuthentication(String rawDN)
  {
    // Reject strings that are already too long before allocating their UTF-8 representation.
    checkLength(rawDN.length(), MAX_UNAUTHENTICATED_BYTES);
    return decodeBeforeAuthentication(ByteString.valueOfUtf8(rawDN));
  }

  static DN decodeBeforeAuthentication(ByteString rawDN)
  {
    return decode(rawDN, MAX_UNAUTHENTICATED_BYTES, MAX_UNAUTHENTICATED_RDNS);
  }

  /**
   * Checks that a computed destination can be used in subsequent authenticated LDAP operations.
   *
   * @param dn
   *          The destination DN of an external ModifyDN request.
   * @throws LimitExceededException
   *           If the destination exceeds the length, depth or normalization limit.
   */
  public static void checkModifyDNDestination(DN dn)
  {
    checkDepth(dn, MAX_AUTHENTICATED_RDNS);
    final ByteString rawDN = ByteString.valueOfUtf8(dn.toString());
    checkLength(rawDN.length(), MAX_AUTHENTICATED_BYTES);
    checkNormalization(rawDN, Schema.getDefaultSchema());
  }

  private static DN decode(ByteString rawDN, int maxBytes, int maxRdns)
  {
    checkLength(rawDN.length(), maxBytes);
    final Schema schema = Schema.getDefaultSchema();
    final DN dn = DN.valueOf(rawDN.toString(), schema);
    checkDepth(dn, maxRdns);
    checkNormalization(rawDN, schema);
    return dn;
  }

  private static void checkNormalization(ByteString rawDN, Schema schema)
  {
    // Apply one budget to the whole name, including cached parents. The matching rule uses
    // the server's non-strict schema, so custom and unknown attribute types remain valid.
    try
    {
      schema.getMatchingRule(EMR_DN_OID).normalizeAttributeValue(rawDN);
    }
    catch (DecodeException e)
    {
      throw new LimitExceededException(e.getMessageObject());
    }
  }

  private static void checkDepth(DN dn, int maxRdns)
  {
    if (dn.size() > maxRdns)
    {
      throw new LimitExceededException(ERR_REQUEST_DN_TOO_DEEP.get(maxRdns));
    }
  }

  private static void checkLength(int length, int maxBytes)
  {
    if (length > maxBytes)
    {
      throw new LimitExceededException(ERR_REQUEST_DN_TOO_LONG.get(maxBytes));
    }
  }

  /** Indicates a request limit violation independently of DN syntax errors. */
  public static final class LimitExceededException extends LocalizedIllegalArgumentException
  {
    private static final long serialVersionUID = 1L;

    private LimitExceededException(LocalizableMessage message)
    {
      super(message);
    }
  }
}
