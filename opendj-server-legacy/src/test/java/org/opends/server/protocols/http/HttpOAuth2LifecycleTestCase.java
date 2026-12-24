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
package org.opends.server.protocols.http;

import static java.nio.charset.StandardCharsets.UTF_8;

import static org.forgerock.opendj.adapter.server3x.Adapters.newConnection;
import static org.forgerock.opendj.adapter.server3x.Adapters.newRootConnectionFactory;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.forgerock.http.Filter;
import org.forgerock.http.protocol.Request;
import org.forgerock.http.protocol.Response;
import org.forgerock.http.protocol.Status;
import org.forgerock.opendj.ldap.Connection;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.Entry;
import org.forgerock.opendj.ldap.LinkedHashMapEntry;
import org.forgerock.services.context.AttributesContext;
import org.forgerock.services.context.ClientContext;
import org.forgerock.services.context.RootContext;
import org.forgerock.util.promise.NeverThrowsException;
import org.forgerock.util.promise.Promise;
import org.opends.server.DirectoryServerTestCase;
import org.opends.server.TestCaseUtils;
import org.opends.server.core.ServerContext;
import org.opends.server.protocols.http.authz.HttpAuthorizationMechanism;
import org.opends.server.protocols.http.authz.HttpAuthorizationMechanismFactory;
import org.opends.server.protocols.internal.InternalClientConnection;
import org.opends.server.types.AuthenticationInfo;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/** Checks that retiring an HTTP OAuth2 mechanism releases its Apache client threads. */
@Test(groups = { "precommit", "http" }, sequential = true)
public class HttpOAuth2LifecycleTestCase extends DirectoryServerTestCase
{
  private static final String SUFFIX = ",cn=HTTP Authorization Mechanisms,cn=config";

  @BeforeClass
  public void startServer() throws Exception
  {
    TestCaseUtils.startServer();
  }

  @Test
  public void deleteReleasesValidationAndActiveClients() throws Exception
  {
    try (Connection admin = newRootConnectionFactory().getConnection())
    {
      Entry entry = new LinkedHashMapEntry(admin.readEntry("cn=HTTP OAuth2 Token Introspection (RFC7662)" + SUFFIX))
          .setName("cn=Temporary OAuth2" + SUFFIX)
          .replaceAttribute("cn", "Temporary OAuth2")
          .replaceAttribute("ds-cfg-enabled", "true");
      Set<Thread> before = dispatchers();
      admin.add(entry);
      try
      {
        awaitClient(before);
      }
      finally
      {
        admin.delete(entry.getName().toString());
      }
      assertStopped(newDispatchers(before));
    }
  }

  @Test
  public void replacementAndRestartReleasePreviousClients() throws Exception
  {
    DN dn = DN.valueOf("cn=HTTP OAuth2 OpenAM" + SUFFIX);
    Set<Thread> before = dispatchers();
    Set<Thread> replacement;
    try (Connection admin = newRootConnectionFactory().getConnection())
    {
      admin.modify("dn: " + dn, "changetype: modify", "replace: ds-cfg-enabled", "ds-cfg-enabled: true");
      Set<Thread> first = awaitClient(before);
      admin.modify("dn: " + dn, "changetype: modify", "replace: ds-cfg-openam-token-info-url",
          "ds-cfg-openam-token-info-url: http://localhost:8080/tokeninfo");
      assertStopped(first);
      replacement = awaitClient(before);
      assertEquals(TestCaseUtils.getServerContext().getConfigurationHandler().getChangeListeners(dn).size(), 1);
    }
    finally
    {
      // Restart restores the original configuration and may create unrelated dispatchers.
      TestCaseUtils.restartServer();
    }
    assertStopped(replacement);
  }

  @DataProvider
  public Object[][] tokenEndpoints()
  {
    long expires = Instant.now().plusSeconds(600).getEpochSecond();
    return new Object[][] {
      { "HTTP OAuth2 OpenAM", "ds-cfg-openam-token-info-url",
        "{\"access_token\":\"test\",\"scope\":[\"read\"],\"expires_in\":600}",
        "{\"access_token\":\"test\",\"uid\":\"oauth-user\",\"scope\":[\"read\",\"write\",\"uid\"],"
            + "\"expires_in\":600}" },
      { "HTTP OAuth2 Token Introspection (RFC7662)", "ds-cfg-oauth2-token-introspection-url",
        "{\"active\":true,\"scope\":\"read\",\"exp\":" + expires + "}",
        "{\"active\":true,\"sub\":\"oauth-user\",\"scope\":\"read write uid\",\"exp\":" + expires + "}" }
    };
  }

  @Test(dataProvider = "tokenEndpoints")
  public void keyManagerChangePreservesPendingLookup(String name, String urlAttribute, String denied, String allowed)
      throws Exception
  {
    CountDownLatch received = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    ExecutorService workers = Executors.newFixedThreadPool(2);
    server.setExecutor(workers);
    AtomicInteger calls = new AtomicInteger();
    server.createContext("/old", exchange -> {
      int call = calls.incrementAndGet();
      if (call == 1)
      {
        received.countDown();
        try
        {
          if (!release.await(10, TimeUnit.SECONDS))
          {
            throw new IOException("Timed out waiting for the configuration change");
          }
        }
        catch (InterruptedException e)
        {
          Thread.currentThread().interrupt();
          throw new IOException(e);
        }
      }
      reply(exchange, call == 2 ? allowed : denied);
    });
    server.start();
    try (Connection admin = newRootConnectionFactory().getConnection())
    {
      Set<Thread> before = dispatchers();
      String dn = bindEndpoint(admin, name, urlAttribute, url(server, "/old"));
      Set<Thread> original = awaitClient(before);
      Promise<Response, NeverThrowsException> pending = lookup();
      assertTrue(received.await(5, TimeUnit.SECONDS), "The original client did not send the lookup");

      // The LDAP handoff and promise completion must release only the second lookup.
      assertSuccessfulLookup(admin);
      replace(admin, dn, "ds-cfg-key-manager-provider", "cn=Administration,cn=Key Manager Providers,cn=config");
      assertInsufficientScope(lookup());
      assertFalse(pending.isDone(), "The original lookup completed before the server replied");
      release.countDown();
      assertInsufficientScope(pending);
      assertStopped(original);
    }
    finally
    {
      release.countDown();
      server.stop(0);
      workers.shutdownNow();
      TestCaseUtils.restartServer();
    }
  }

  private static void assertSuccessfulLookup(Connection admin) throws Exception
  {
    String dn = "uid=oauth-user,o=test";
    admin.add("dn: " + dn, "objectClass: inetOrgPerson", "uid: oauth-user", "cn: OAuth User", "sn: User");
    try
    {
      ServerContext server = TestCaseUtils.getServerContext();
      Request request = tokenRequest();
      ClientContext client = ClientContext.buildExternalClientContext(new AttributesContext(new RootContext())).build();
      AtomicInteger handoffs = new AtomicInteger();
      LDAPContext context = new LDAPContext(new HttpLogContext(client, server, request), user -> {
        handoffs.incrementAndGet();
        return newConnection(new InternalClientConnection(new AuthenticationInfo(user, false)));
      });
      try (Response response = server.getHTTPRouter().handle(context, request).get(5, TimeUnit.SECONDS))
      {
        assertEquals(response.getStatus(), Status.OK);
        assertEquals(handoffs.get(), 1);
      }
    }
    finally
    {
      admin.delete(dn);
    }
  }

  @Test(dataProvider = "tokenEndpoints")
  public void runningEndpointUsesNewUrl(String name, String urlAttribute, String json, String unused) throws Exception
  {
    AtomicInteger oldCalls = new AtomicInteger();
    AtomicInteger newCalls = new AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/old", exchange -> {
      oldCalls.incrementAndGet();
      reply(exchange, json);
    });
    server.createContext("/new", exchange -> {
      newCalls.incrementAndGet();
      reply(exchange, json);
    });
    server.start();
    try (Connection admin = newRootConnectionFactory().getConnection())
    {
      String dn = bindEndpoint(admin, name, urlAttribute, url(server, "/old"));
      assertInsufficientScope(lookup());
      assertEquals(oldCalls.get(), 1);
      assertEquals(newCalls.get(), 0);

      replace(admin, dn, urlAttribute, url(server, "/new"));
      assertInsufficientScope(lookup());
      assertEquals(oldCalls.get(), 1);
      assertEquals(newCalls.get(), 1);
    }
    finally
    {
      server.stop(0);
      TestCaseUtils.restartServer();
    }
  }

  @Test(dataProvider = "mechanisms")
  public void routeSelectedBeforeRetirementDoesNotReportAnInvalidToken(String name) throws Exception
  {
    ServerContext context = TestCaseUtils.getServerContext();
    Filter selected;
    try (HttpAuthorizationMechanism<?> mechanism = new HttpAuthorizationMechanismFactory(context)
        .newInstance(context.getRootConfig().getHTTPAuthorizationMechanism(name)))
    {
      selected = mechanism.getFilter();
    }

    Response response = selected.filter(new RootContext(), tokenRequest(), (ctx, request) -> {
      throw new AssertionError("A retired mechanism must not forward the request");
    }).get(5, TimeUnit.SECONDS);
    assertEquals(response.getStatus(), Status.SERVICE_UNAVAILABLE);
  }

  private static String bindEndpoint(Connection admin, String name, String urlAttribute, String url) throws Exception
  {
    String dn = "cn=" + name + SUFFIX;
    replace(admin, dn, urlAttribute, url);
    replace(admin, dn, "ds-cfg-enabled", "true");
    replace(admin, "ds-cfg-base-path=/admin,cn=HTTP Endpoints,cn=config", "ds-cfg-http-authorization-mechanism", dn);
    return dn;
  }

  private static void replace(Connection admin, String dn, String attribute, String value) throws Exception
  {
    admin.modify("dn: " + dn, "changetype: modify", "replace: " + attribute, attribute + ": " + value);
  }

  private static String url(HttpServer server, String path)
  {
    return "http://127.0.0.1:" + server.getAddress().getPort() + path;
  }

  private static void reply(HttpExchange exchange, String json) throws IOException
  {
    byte[] body = json.getBytes(UTF_8);
    exchange.getRequestBody().readAllBytes();
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, body.length);
    try (OutputStream output = exchange.getResponseBody())
    {
      output.write(body);
    }
  }

  private static Request tokenRequest() throws Exception
  {
    Request request = new Request().setMethod("GET").setUri("http://localhost/admin/");
    request.getHeaders().put("Authorization", "Bearer test");
    return request;
  }

  private static Promise<Response, NeverThrowsException> lookup() throws Exception
  {
    return TestCaseUtils.getServerContext().getHTTPRouter().handle(new RootContext(), tokenRequest());
  }

  private static void assertInsufficientScope(Promise<Response, NeverThrowsException> lookup) throws Exception
  {
    Response response = lookup.get(5, TimeUnit.SECONDS);
    assertEquals(response.getStatus(), Status.FORBIDDEN);
    assertTrue(response.getHeaders().getFirst("WWW-Authenticate").contains("insufficient_scope"));
  }

  @DataProvider
  public Object[][] mechanisms()
  {
    return new Object[][] { { "HTTP OAuth2 Token Introspection (RFC7662)" }, { "HTTP OAuth2 OpenAM" } };
  }

  @Test(dataProvider = "mechanisms")
  public void disableReleasesValidationAndActiveClients(String name) throws Exception
  {
    String dn = "cn=" + name + SUFFIX;
    try (Connection admin = newRootConnectionFactory().getConnection())
    {
      Set<Thread> before = dispatchers();
      admin.modify("dn: " + dn, "changetype: modify", "replace: ds-cfg-enabled", "ds-cfg-enabled: true");
      try
      {
        awaitClient(before);
      }
      finally
      {
        admin.modify("dn: " + dn, "changetype: modify", "replace: ds-cfg-enabled", "ds-cfg-enabled: false");
      }
      assertStopped(newDispatchers(before));
    }
  }

  private static Set<Thread> awaitClient(Set<Thread> before) throws InterruptedException
  {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    Set<Thread> started = newDispatchers(before);
    while (started.isEmpty() && System.nanoTime() < deadline)
    {
      Thread.sleep(20);
      started = newDispatchers(before);
    }
    assertFalse(started.isEmpty(), "No HTTP client started");
    return started;
  }

  private static Set<Thread> newDispatchers(Set<Thread> before)
  {
    Set<Thread> started = dispatchers();
    started.removeAll(before);
    return started;
  }

  private static void assertStopped(Set<Thread> started) throws InterruptedException
  {
    for (Thread thread : started)
    {
      thread.join(5000);
      assertFalse(thread.isAlive(), "Leaked " + thread);
    }
  }

  private static Set<Thread> dispatchers()
  {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(thread -> thread.getName().startsWith("I/O dispatcher"))
        .collect(Collectors.toSet());
  }
}
