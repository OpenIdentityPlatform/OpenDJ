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
 * Copyright 2008 Sun Microsystems, Inc.
 * Portions Copyright 2014-2016 ForgeRock AS.
 * Portions Copyright 2026 3A Systems, LLC.
 */
package org.opends.server.crypto;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.forgerock.opendj.ldap.LDAPConnectionFactory.SSL_CONTEXT;
import static org.opends.server.TestCaseUtils.getServerAdminPort;
import static org.opends.server.TestCaseUtils.getServerLdapPort;
import static org.opends.server.TestCaseUtils.getServerLdapsPort;
import static org.opends.server.config.ConfigConstants.ATTR_CRYPTO_SYMMETRIC_KEY;
import static org.opends.server.protocols.internal.InternalClientConnection.getRootConnection;
import static org.opends.server.protocols.internal.Requests.newSearchRequest;
import static org.testng.Assert.*;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.GeneralSecurityException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIMatcher;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

import org.forgerock.opendj.ldap.ByteString;
import org.forgerock.opendj.ldap.Connection;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.LDAPConnectionFactory;
import org.forgerock.opendj.ldap.LdapException;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.ldap.SSLContextBuilder;
import org.forgerock.opendj.ldap.SearchScope;
import org.forgerock.util.Options;
import org.opends.admin.ads.ADSContext;
import org.opends.admin.ads.util.BlindTrustManager;
import org.opends.server.TestCaseUtils;
import org.opends.server.core.DirectoryServer;
import org.opends.server.core.ServerContext;
import org.opends.server.protocols.internal.InternalSearchOperation;
import org.opends.server.util.ServerConstants;
import org.opends.server.util.SetupUtils;
import org.testng.SkipException;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/**
 * A set of test cases for the symmetric key extended operation.
 */
@SuppressWarnings("javadoc")
public class GetSymmetricKeyExtendedOperationTestCase
     extends CryptoTestCase
{
  private static final String LDAPS_PROTOCOLS_PROPERTY = "org.opends.ldaps.protocols";

  private CryptoManagerImpl cryptoManager;
  private String instanceKeyId;
  private String storedKey;
  private Options tlsOptions;

  @BeforeClass
  public void startServer() throws Exception
  {
    TestCaseUtils.startServer();
    cryptoManager = DirectoryServer.getCryptoManager();
    CryptoManagerImpl.publishInstanceKeyEntryInADS();
    instanceKeyId = cryptoManager.getInstanceKeyID();
    cryptoManager.encrypt("AES/CBC/PKCS5Padding", 128, "test data".getBytes(UTF_8));
    DN keys = ADSContext.getAdministrationSuffixDN().child(DN.valueOf("cn=secret keys"));
    InternalSearchOperation search = getRootConnection().processSearch(newSearchRequest(keys,
        SearchScope.SINGLE_LEVEL, "(&(objectClass=ds-cfg-cipher-key)"
            + "(ds-cfg-cipher-transformation-name=AES/CBC/PKCS5Padding)(ds-cfg-key-length-bits=128))")
        .addAttribute(ATTR_CRYPTO_SYMMETRIC_KEY));
    assertEquals(search.getResultCode(), ResultCode.SUCCESS);
    storedKey = search.getSearchEntries().stream()
        .flatMap(entry -> entry.parseAttribute(ATTR_CRYPTO_SYMMETRIC_KEY).asSetOfString().stream())
        .filter(value -> value.startsWith(instanceKeyId + ":"))
        .findFirst().orElseThrow();
    registerDonor("key-exchange-donor", instanceKeyId, String.valueOf(getServerAdminPort()));
    tlsOptions = Options.defaultOptions().set(SSL_CONTEXT,
        new SSLContextBuilder().setTrustManager(new BlindTrustManager()).getSSLContext());
  }

  @Test
  public void rewrapsStoredKeyOverAdminConnector() throws Exception
  {
    String rewrapped = requestKey(getServerAdminPort(), tlsOptions, storedKey);
    assertNotEquals(rewrapped, storedKey);
    assertEquals(cryptoManager.decodeSymmetricKeyAttribute(rewrapped).getEncoded(),
        cryptoManager.decodeSymmetricKeyAttribute(storedKey).getEncoded());
  }

  @Test
  public void authenticatesKeyExchangeDonor() throws Exception
  {
    final CryptoManagerImpl.ImportedKey response = cryptoManager.getSymmetricKey(Set.of(storedKey), 128);
    assertNotNull(response);
    assertEquals(response.key.getEncoded(), cryptoManager.decodeSymmetricKeyAttribute(storedKey).getEncoded());
  }

  @Test
  public void skipsDonorWithInvalidAdminPort() throws Exception
  {
    final String malformedDonorId = "invalid-admin-port";
    registerDonor(malformedDonorId, malformedDonorId, "2147483648");

    final Set<String> candidates = new LinkedHashSet<>(List.of(malformedDonorId + ":unused", storedKey));
    final CryptoManagerImpl.ImportedKey response = cryptoManager.getSymmetricKey(candidates, 128);

    assertNotNull(response);
    assertEquals(response.key.getEncoded(), cryptoManager.decodeSymmetricKeyAttribute(storedKey).getEncoded());
  }

  @Test
  public void rejectsDonorConnectionWhenProtocolPolicyHasNoUsableVersion() throws Exception
  {
    final String host = SetupUtils.getHostNameForCertificate(DirectoryServer.getServerRoot());
    final String previous = System.setProperty(LDAPS_PROTOCOLS_PROPERTY, "unsupported-protocol");
    try
    {
      expectThrows(GeneralSecurityException.class, () -> {
        try (Connection connection = cryptoManager.connectToKeyExchangeDonor(host, getServerAdminPort()))
        {
          assertTrue(connection.isValid());
        }
      });
    }
    finally
    {
      restoreProtocolPolicy(previous);
    }
  }

  @DataProvider
  public Object[][] donorProtocolPolicies()
  {
    return new Object[][] { { "TLSv1.2", true }, { "TLSv1.3", false } };
  }

  @Test(dataProvider = "donorProtocolPolicies")
  public void appliesLdapsPolicyDuringDonorHandshake(String policy, boolean compatible) throws Exception
  {
    final String host = SetupUtils.getHostNameForCertificate(DirectoryServer.getServerRoot());
    final ExecutorService peer = Executors.newSingleThreadExecutor();
    final String previous = System.setProperty(LDAPS_PROTOCOLS_PROPERTY, policy);
    try (SSLServerSocket listener = donorTlsListener())
    {
      listener.setEnabledProtocols(new String[] { "TLSv1.2" });
      final Future<String> negotiated = peer.submit(() -> {
        try (SSLSocket socket = (SSLSocket) listener.accept())
        {
          socket.setSoTimeout(5000);
          socket.startHandshake();
          return socket.getSession().getProtocol();
        }
      });
      if (compatible)
      {
        try (Connection connection = cryptoManager.connectToKeyExchangeDonor(
            host, listener.getLocalPort(), listener.getInetAddress()))
        {
          assertEquals(negotiated.get(5, TimeUnit.SECONDS), "TLSv1.2");
        }
      }
      else
      {
        expectThrows(LdapException.class,
            () -> cryptoManager.connectToKeyExchangeDonor(
                host, listener.getLocalPort(), listener.getInetAddress()).close());
        assertTrue(expectThrows(ExecutionException.class, () -> negotiated.get(5, TimeUnit.SECONDS))
            .getCause() instanceof SSLHandshakeException);
      }
    }
    finally
    {
      peer.shutdownNow();
      restoreProtocolPolicy(previous);
    }
  }

  @Test
  public void preservesDonorSniAfterConnectionRefusal() throws Exception
  {
    final String host = "key-donor.example.invalid";
    final InetAddress refusedAddress = InetAddress.getByName("::1");
    if (NetworkInterface.getByInetAddress(refusedAddress) == null)
    {
      throw new SkipException("Address fallback requires IPv6 loopback in addition to the IPv4 test listener");
    }
    final SNIHostName serverName = new SNIHostName(host);
    final ExecutorService peer = Executors.newSingleThreadExecutor();
    try (SSLServerSocket listener = donorTlsListener())
    {
      final AtomicReference<SNIServerName> requestedName = new AtomicReference<>();
      final SSLParameters parameters = listener.getSSLParameters();
      parameters.setSNIMatchers(List.of(new SNIMatcher(serverName.getType())
      {
        @Override
        public boolean matches(SNIServerName name)
        {
          requestedName.set(name);
          return true;
        }
      }));
      listener.setSSLParameters(parameters);
      final Future<?> handshake = peer.submit(() -> {
        try (SSLSocket socket = (SSLSocket) listener.accept())
        {
          socket.setSoTimeout(5000);
          socket.startHandshake();
          return null;
        }
      });

      // The test certificate has a different name. SNI must reach the second address before
      // the client rejects that certificate.
      expectThrows(LdapException.class, () -> cryptoManager.connectToKeyExchangeDonor(
          host, listener.getLocalPort(), refusedAddress, listener.getInetAddress()).close());
      assertEquals(requestedName.get(), serverName);
      expectThrows(ExecutionException.class, () -> handshake.get(5, TimeUnit.SECONDS));
    }
    finally
    {
      peer.shutdownNow();
    }
  }

  private SSLServerSocket donorTlsListener() throws Exception
  {
    final ServerContext context = DirectoryServer.getInstance().getServerContext();
    final DN provider = context.getRootConfig().getAdministrationConnector().getKeyManagerProviderDN();
    final SSLContext tls = new SSLContextBuilder()
        .setKeyManager(context.getKeyManagerProvider(provider).getKeyManagers()[0]).getSSLContext();
    final InetAddress loopback = InetAddress.getByName("127.0.0.1");
    final SSLServerSocket listener = (SSLServerSocket) tls.getServerSocketFactory().createServerSocket(0, 1, loopback);
    listener.setSoTimeout(5000);
    return listener;
  }

  private void restoreProtocolPolicy(String previous)
  {
    if (previous == null)
    {
      System.clearProperty(LDAPS_PROTOCOLS_PROPERTY);
    }
    else
    {
      System.setProperty(LDAPS_PROTOCOLS_PROPERTY, previous);
    }
  }

  @Test
  public void rejectsUnexpectedKeyExchangeDonorName() throws Exception
  {
    final String host = SetupUtils.getHostNameForCertificate(DirectoryServer.getServerRoot());
    final String otherHost = "127.0.0.1".equals(host) ? "localhost" : "127.0.0.1";
    expectThrows(LdapException.class, () -> cryptoManager.connectToKeyExchangeDonor(otherHost, getServerAdminPort()));
  }

  @Test
  public void rejectsUntrustedKeyExchangeDonorCertificate() throws Exception
  {
    final String host = SetupUtils.getHostNameForCertificate(DirectoryServer.getServerRoot());
    expectThrows(LdapException.class, () -> cryptoManager.connectToKeyExchangeDonor(host, getServerLdapsPort()));
  }

  @Test
  public void rejectsStoredKeyOverLdapListener()
  {
    LdapException rejection = expectThrows(LdapException.class,
        () -> requestKey(getServerLdapPort(), Options.defaultOptions(), storedKey));
    assertEquals(rejection.getResult().getResultCode(), ResultCode.UNWILLING_TO_PERFORM);
  }

  @Test
  public void rejectsStoredKeyOverLdapsListener()
  {
    LdapException rejection = expectThrows(LdapException.class,
        () -> requestKey(getServerLdapsPort(), tlsOptions, storedKey));
    assertEquals(rejection.getResult().getResultCode(), ResultCode.UNWILLING_TO_PERFORM);
  }

  @Test
  public void rejectsUnpublishedKeyOverAdminConnector() throws Exception
  {
    String unpublishedCopy = requestKey(getServerAdminPort(), tlsOptions, storedKey);
    assertNotEquals(unpublishedCopy, storedKey);

    LdapException unpublished = expectThrows(LdapException.class,
        () -> requestKey(getServerAdminPort(), tlsOptions, unpublishedCopy));
    LdapException invalid = expectThrows(LdapException.class,
        () -> requestKey(getServerAdminPort(), tlsOptions, "invalid key"));
    assertEquals(unpublished.getResult().getResultCode(), ResultCode.UNWILLING_TO_PERFORM);
    assertEquals(invalid.getResult().getResultCode(), ResultCode.UNWILLING_TO_PERFORM);
    assertEquals(unpublished.getResult().getDiagnosticMessage(), invalid.getResult().getDiagnosticMessage());
  }

  @Test
  public void rejectsLdapEquivalentValueWithDifferentBytes()
  {
    int wrappedValueStart = storedKey.lastIndexOf(':') + 1;
    String differentCase = storedKey.substring(0, wrappedValueStart)
        + storedKey.substring(wrappedValueStart).toLowerCase(Locale.ROOT);
    assertNotEquals(differentCase, storedKey);
    LdapException rejection = expectThrows(LdapException.class,
        () -> requestKey(getServerAdminPort(), tlsOptions, differentCase));
    assertEquals(rejection.getResult().getResultCode(), ResultCode.UNWILLING_TO_PERFORM);
  }

  @Test
  public void rejectsStoredKeyForUnknownRecipient()
  {
    LdapException rejection = expectThrows(LdapException.class,
        () -> requestKey(getServerAdminPort(), tlsOptions, storedKey, "unknown instance"));
    assertEquals(rejection.getResult().getResultCode(), ResultCode.UNWILLING_TO_PERFORM);
  }

  private void registerDonor(String name, String keyId, String port) throws Exception
  {
    final String host = SetupUtils.getHostNameForCertificate(DirectoryServer.getServerRoot());
    final String servers = "cn=Servers,cn=admin data";
    if (DirectoryServer.getEntry(DN.valueOf(servers)) == null)
    {
      TestCaseUtils.addEntries("dn: " + servers,
          "objectClass: top", "objectClass: ds-cfg-branch", "cn: Servers");
    }
    TestCaseUtils.addEntries("dn: cn=" + name + "," + servers,
        "objectClass: top", "objectClass: ds-cfg-branch", "objectClass: extensibleObject",
        "cn: " + name, "ds-cfg-key-id: " + keyId,
        "hostname: " + host, "adminport: " + port);
  }

  private String requestKey(int port, Options options, String symmetricKey) throws LdapException
  {
    return requestKey(port, options, symmetricKey, instanceKeyId);
  }

  private String requestKey(int port, Options options, String symmetricKey, String recipientId) throws LdapException
  {
    ByteString request = GetSymmetricKeyExtendedOperation.encodeRequestValue(symmetricKey, recipientId);
    try (LDAPConnectionFactory factory = new LDAPConnectionFactory("localhost", port, options);
         Connection connection = factory.getConnection())
    {
      return connection.extendedRequest(ServerConstants.OID_GET_SYMMETRIC_KEY_EXTENDED_OP, request)
          .getValue().toString();
    }
  }
}
